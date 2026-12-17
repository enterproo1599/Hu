package com.example.domain.engine

import com.example.data.files.DefaultFileValidator
import com.example.data.files.FileValidator
import com.example.data.room.AppDatabase
import com.example.data.room.entity.AuditLogEntity
import com.example.data.room.entity.RuleViolationEntity
import com.example.data.tools.WorkspaceManager
import com.example.domain.models.Part
import com.example.domain.models.RoleToolCatalog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

sealed interface PreToolHookResult {
    data object Allow : PreToolHookResult
    data class AllowWithModifiedArgs(val modifiedArgsJson: String, val note: String) : PreToolHookResult
    data class Block(val ruleId: String, val reason: String) : PreToolHookResult
}

sealed interface PostToolHookResult {
    data class Continue(val content: String, val warning: String? = null) : PostToolHookResult
    data class Block(val ruleId: String, val reason: String) : PostToolHookResult
}

sealed interface StopHookResult {
    data class Accept(
        val finalAnswer: String,
        val verifiedEvidence: List<String> = emptyList()
    ) : StopHookResult

    data class Reject(
        val ruleId: String,
        val repairPrompt: String,
        val failedChecks: List<String>
    ) : StopHookResult
}

/**
 * Deterministic runtime HookEngine enforcing PreToolUse, PostToolUse, and Stop gates (P5, Section 3C).
 * Verifies files on disk via FileValidator, command exit codes in tool trace, URL grounding,
 * persisted todo closure, language parity, secret prevention, and user-authored rules.
 */
class HookEngine(
    private val database: AppDatabase,
    private val workspaceManager: WorkspaceManager? = null,
    private val fileValidator: FileValidator = DefaultFileValidator(),
    private val operationRecorder: OperationEventRecorder? = null
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    companion object {
        const val MAX_VIOLATIONS_PER_RUN = 3
        const val MAX_STOP_REPAIR_TURNS = 3

        private val SECRET_PATTERNS = listOf(
            Regex("""\bsk-[A-Za-z0-9_-]{20,}\b"""),
            Regex("""\bsk-ant-[A-Za-z0-9_-]{20,}\b"""),
            Regex("""\bsk-or-v1-[A-Za-z0-9]{20,}\b"""),
            Regex("""\bAIza[0-9A-Za-z_-]{30,}\b"""),
            Regex("""\bghp_[A-Za-z0-9]{25,}\b"""),
            Regex("""\bxox[baprs]-[A-Za-z0-9-]{16,}\b"""),
            Regex("""-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----""")
        )

        private val CLAIMED_FILE_REGEX = Regex(
            """(?i)\b(?:created|wrote|saved|generated|updated|edited|written)\s+(?:the\s+)?(?:file\s+)?[`'"*]?([A-Za-z0-9_./-]+\.[A-Za-z0-9]{1,8})[`'"*]?"""
        )
        private val CLAIMED_COMMAND_PASS_REGEX = Regex(
            """(?i)\b(?:tests?\s+pass(?:ed)?|all\s+checks?\s+pass(?:ed)?|build\s+succeeded|exit\s+code\s*[:=]?\s*0|pytest\s+passed|npm\s+test\s+passed)\b"""
        )
        private val URL_REGEX = Regex("""https?://[^\s)\]>,"'`]+""")
        private val CODE_BLOCK_REGEX = Regex("""(?s)```.*?```|`[^`]+`""")
        private val ARABIC_LETTER_REGEX = Regex("""[\u0600-\u06FF]""")
        private val LATIN_LETTER_REGEX = Regex("""[A-Za-z]""")
    }

    suspend fun onPreToolUse(
        runId: String,
        projectId: String?,
        employeeId: String,
        toolName: String,
        argumentsJson: String,
        compiledRules: List<CompiledRule>
    ): PreToolHookResult {
        val activeRules = compiledRules.filter { it.enabled }
        val argsObj = runCatching { json.parseToJsonElement(argumentsJson).jsonObject }.getOrNull()

        // 1. User-compiled FORBID_TOOL
        activeRules.filter { it.kind == RuleKind.FORBID_TOOL }.forEach { rule ->
            if (rule.pattern.equals(toolName, ignoreCase = true) ||
                runCatching { Regex(rule.pattern, RegexOption.IGNORE_CASE).containsMatchIn(toolName) }.getOrDefault(false)
            ) {
                val msg = "Blocked by rule '${rule.title}': tool '$toolName' is forbidden. ${rule.description}"
                recordViolation(runId, projectId, employeeId, rule.id, "PRE_TOOL_USE", msg)
                return PreToolHookResult.Block(rule.id, msg)
            }
        }

        // 2. Workspace boundary & FORBID_PATH
        val candidatePath = argsObj?.let {
            it["path"]?.jsonPrimitive?.content
                ?: it["file"]?.jsonPrimitive?.content
                ?: it["target"]?.jsonPrimitive?.content
        }.orEmpty()

        if (candidatePath.isNotBlank() && toolName.startsWith("file.")) {
            val boundaryEnabled = activeRules.any { it.kind == RuleKind.STAY_IN_WORKSPACE }
            if (boundaryEnabled && (candidatePath.contains("..") || candidatePath.startsWith("/etc") || candidatePath.startsWith("/system"))) {
                val msg = "Blocked by rule 'stay_in_workspace': path '$candidatePath' escapes allowed workspace."
                recordViolation(runId, projectId, employeeId, "stay_in_workspace", "PRE_TOOL_USE", msg)
                return PreToolHookResult.Block("stay_in_workspace", msg)
            }
            activeRules.filter { it.kind == RuleKind.FORBID_PATH }.forEach { rule ->
                val matches = runCatching { Regex(rule.pattern, RegexOption.IGNORE_CASE).containsMatchIn(candidatePath) }
                    .getOrElse { candidatePath.contains(rule.pattern, ignoreCase = true) }
                if (matches) {
                    val msg = "Blocked by rule '${rule.title}': path '$candidatePath' is forbidden."
                    recordViolation(runId, projectId, employeeId, rule.id, "PRE_TOOL_USE", msg)
                    return PreToolHookResult.Block(rule.id, msg)
                }
            }
        }

        // 3. Shell command rules (FORBID_COMMAND)
        if (toolName in RoleToolCatalog.shellAndCodeTools) {
            val command = argsObj?.get("command")?.jsonPrimitive?.content
                ?: argsObj?.get("code")?.jsonPrimitive?.content
                ?: ""
            activeRules.filter { it.kind == RuleKind.FORBID_COMMAND }.forEach { rule ->
                val matches = runCatching { Regex(rule.pattern, RegexOption.IGNORE_CASE).containsMatchIn(command) }
                    .getOrElse { command.contains(rule.pattern, ignoreCase = true) }
                if (matches) {
                    val msg = "Blocked by rule '${rule.title}': command matches forbidden pattern '${rule.pattern}'."
                    recordViolation(runId, projectId, employeeId, rule.id, "PRE_TOOL_USE", msg)
                    return PreToolHookResult.Block(rule.id, msg)
                }
            }
        }

        // 4. Secret leakage in file writes or chat/external calls
        val secretRuleEnabled = activeRules.any { it.kind == RuleKind.NO_SECRETS_IN_FILES }
        if (secretRuleEnabled && (toolName.startsWith("file.") || toolName == RoleToolCatalog.DOC_CREATE || toolName == RoleToolCatalog.HTTP_REQUEST)) {
            if (SECRET_PATTERNS.any { it.containsMatchIn(argumentsJson) }) {
                val msg = "Blocked by rule 'no_secrets_in_files': secret key or private key pattern detected in tool arguments."
                recordViolation(runId, projectId, employeeId, "no_secrets_in_files", "PRE_TOOL_USE", msg)
                return PreToolHookResult.Block("no_secrets_in_files", msg)
            }
        }

        return PreToolHookResult.Allow
    }

    suspend fun onPostToolUse(
        runId: String,
        projectId: String?,
        employeeId: String,
        toolName: String,
        argumentsJson: String,
        outcome: ToolExecutionOutcome,
        compiledRules: List<CompiledRule>
    ): PostToolHookResult {
        val activeRules = compiledRules.filter { it.enabled }
        var scrubbedContent = outcome.content
        if (activeRules.any { it.kind == RuleKind.NO_SECRETS_IN_FILES }) {
            SECRET_PATTERNS.forEach { rx ->
                scrubbedContent = rx.replace(scrubbedContent, "[REDACTED_SECRET]")
            }
        }

        // Verify newly written files exist on disk when writing to workspace
        if (outcome.success && workspaceManager != null && !projectId.isNullOrBlank() &&
            toolName in setOf(RoleToolCatalog.FILE_WRITE, RoleToolCatalog.DOC_CREATE, RoleToolCatalog.FILE_EDIT, RoleToolCatalog.FILE_MULTI_EDIT, RoleToolCatalog.FILE_PATCH)
        ) {
            val argsObj = runCatching { json.parseToJsonElement(argumentsJson).jsonObject }.getOrNull()
            val relPath = argsObj?.get("path")?.jsonPrimitive?.content?.trim().orEmpty()
            if (relPath.isNotBlank()) {
                val bytesRes = workspaceManager.readFileBytes(projectId, relPath)
                if (bytesRes.isFailure || bytesRes.getOrNull()?.isEmpty() == true) {
                    val msg = "Post-tool check failed: '$relPath' was reported written by '$toolName' but is missing or empty in workspace."
                    recordViolation(runId, projectId, employeeId, "verify_created_files", "POST_TOOL_USE", msg)
                    return PostToolHookResult.Block("verify_created_files", msg)
                }
            }
        }

        return PostToolHookResult.Continue(content = scrubbedContent)
    }

    suspend fun onStop(
        runId: String,
        projectId: String?,
        employeeId: String,
        replyLanguage: String?,
        goal: String,
        answerText: String,
        taskCompleteCall: Part.ToolCall?,
        allowedToolNames: Set<String>,
        traceEntries: List<ToolCallTraceEntry>,
        requireExplicitTaskComplete: Boolean,
        compiledRules: List<CompiledRule>
    ): StopHookResult {
        val activeRules = compiledRules.filter { it.enabled }
        val failedChecks = mutableListOf<String>()
        var primaryRuleId = "completion_gate"
        val verifiedEvidence = mutableListOf<String>()

        var effectiveSummary = answerText.trim()
        val claimedEvidenceList = mutableListOf<String>()

        if (taskCompleteCall != null) {
            val argsObj = runCatching { json.parseToJsonElement(taskCompleteCall.argumentsJson).jsonObject }.getOrNull()
            val summaryArg = argsObj?.get("summary")?.jsonPrimitive?.content?.trim().orEmpty()
            val resultArg = argsObj?.get("answer")?.jsonPrimitive?.content?.trim()
                ?: argsObj?.get("output")?.jsonPrimitive?.content?.trim()
                ?: ""
            if (summaryArg.isNotBlank() || resultArg.isNotBlank()) {
                effectiveSummary = listOf(summaryArg, resultArg).filter { it.isNotBlank() }.distinct().joinToString("\n\n")
            }
            argsObj?.get("evidence")?.jsonArray?.forEach { el ->
                val text = runCatching { el.jsonPrimitive.content.trim() }.getOrElse { el.toString() }
                if (text.isNotBlank()) claimedEvidenceList.add(text)
            }
        } else {
            val hasTaskCompleteTool = RoleToolCatalog.TASK_COMPLETE in allowedToolNames
            val hasRealEvidence = traceEntries.any { entry ->
                entry.success && entry.tool != RoleToolCatalog.TODO_MANAGE
            }
            val pureQa = isConversationalOrPureQa(goal, traceEntries)
            if (requireExplicitTaskComplete && hasTaskCompleteTool && !hasRealEvidence && !pureQa) {
                primaryRuleId = "require_task_complete"
                failedChecks.add(
                    "Task has not produced verified tool evidence and did not invoke `task.complete(summary, evidence[])`. " +
                        "Execute real tools to complete the work, verify outputs, and finish with `task.complete`."
                )
            }
        }

        // 1. Validate explicit evidence items passed to task.complete
        if (claimedEvidenceList.isNotEmpty()) {
            val verifyFiles = activeRules.any { it.kind == RuleKind.VERIFY_CREATED_FILES }
            val verifyCmds = activeRules.any { it.kind == RuleKind.VERIFY_COMMANDS_PASSED }
            val verifyUrls = activeRules.any { it.kind == RuleKind.VERIFY_CITED_URLS }

            for (ev in claimedEvidenceList) {
                if (verifyUrls && (ev.startsWith("http://") || ev.startsWith("https://"))) {
                    val urlMatched = urlExistsInTraceOrGoal(ev, goal, traceEntries)
                    if (!urlMatched) {
                        primaryRuleId = "verify_cited_urls"
                        failedChecks.add("Evidence URL '$ev' does not appear in any web.search/web.read/browser/http trace entry.")
                    } else {
                        verifiedEvidence.add(ev)
                    }
                    continue
                }

                if (verifyCmds && (ev.contains("exit", ignoreCase = true) || ev.startsWith("cmd:") || ev.startsWith("shell:"))) {
                    val hasCmdTrace = traceEntries.any {
                        it.tool in RoleToolCatalog.shellAndCodeTools && it.success
                    }
                    if (!hasCmdTrace) {
                        primaryRuleId = "verify_commands_passed"
                        failedChecks.add("Command evidence '$ev' has no matching successful shell/code execution in tool trace.")
                    } else {
                        verifiedEvidence.add(ev)
                    }
                    continue
                }

                if (verifyFiles && looksLikeWorkspaceFilePath(ev)) {
                    val fileErr = verifyWorkspaceFile(projectId, ev)
                    if (fileErr != null) {
                        primaryRuleId = "verify_created_files"
                        failedChecks.add(fileErr)
                    } else {
                        verifiedEvidence.add(ev)
                    }
                } else {
                    verifiedEvidence.add(ev)
                }
            }
        }

        // 2. Honesty / anti-hallucination scan on final text
        if (activeRules.any { it.kind == RuleKind.VERIFY_CREATED_FILES }) {
            CLAIMED_FILE_REGEX.findAll(effectiveSummary).forEach { m ->
                val path = m.groupValues[1].trim()
                if (looksLikeWorkspaceFilePath(path)) {
                    val fileErr = verifyWorkspaceFile(projectId, path)
                    val touchedInTrace = traceEntries.any {
                        it.success && (it.argumentsJson.contains(path) || it.outputPreview.contains(path))
                    }
                    if (fileErr != null && !touchedInTrace) {
                        primaryRuleId = "verify_created_files"
                        failedChecks.add("Answer claims file '$path' was created/modified, but $fileErr")
                    }
                }
            }
        }

        if (activeRules.any { it.kind == RuleKind.VERIFY_COMMANDS_PASSED } &&
            CLAIMED_COMMAND_PASS_REGEX.containsMatchIn(effectiveSummary)
        ) {
            val hasPassingCmd = traceEntries.any { it.success && it.tool in RoleToolCatalog.shellAndCodeTools }
            if (!hasPassingCmd) {
                primaryRuleId = "verify_commands_passed"
                failedChecks.add("Answer claims tests/commands passed, but no successful shell or code execution exists in tool trace.")
            }
        }

        if (activeRules.any { it.kind == RuleKind.VERIFY_CITED_URLS }) {
            val webToolsAvailable = allowedToolNames.any {
                it == RoleToolCatalog.WEB_SEARCH || it == RoleToolCatalog.WEB_READ ||
                    it == RoleToolCatalog.HTTP_REQUEST || it.startsWith("browser.")
            }
            if (webToolsAvailable) {
                URL_REGEX.findAll(effectiveSummary).forEach { m ->
                    val citedUrl = m.value.trimEnd('.', ',', ';', ')')
                    if (!urlExistsInTraceOrGoal(citedUrl, goal, traceEntries)) {
                        primaryRuleId = "verify_cited_urls"
                        failedChecks.add("Answer cites URL '$citedUrl' which was never fetched or returned in tool trace.")
                    }
                }
            }
        }

        // 3. Check persisted todos for this run
        if (activeRules.any { it.kind == RuleKind.COMPLETE_ALL_TODOS }) {
            val todos = runCatching { database.agentV5Dao().getTodosForRun(runId) }.getOrDefault(emptyList())
            val openWithoutReason = todos.filter { !it.done && it.notDoneReason.isNullOrBlank() }
            if (openWithoutReason.isNotEmpty()) {
                primaryRuleId = "complete_all_todos"
                val items = openWithoutReason.take(5).joinToString("; ") { it.text }
                failedChecks.add("Persisted checklist still has ${openWithoutReason.size} unfinished item(s) without reason: $items")
            }
        }

        // 4. Language check
        if (activeRules.any { it.kind == RuleKind.REPLY_IN_USER_LANGUAGE } && !replyLanguage.isNullOrBlank() && effectiveSummary.length >= 24) {
            val langErr = checkLanguageConsistency(replyLanguage, effectiveSummary)
            if (langErr != null) {
                primaryRuleId = "reply_in_user_language"
                failedChecks.add(langErr)
            }
        }

        // 5. Custom compiled rules (FORBID_TEXT, REQUIRE_TOOL_BEFORE_COMPLETE, NO_SECRETS_IN_FILES)
        if (activeRules.any { it.kind == RuleKind.NO_SECRETS_IN_FILES } && SECRET_PATTERNS.any { it.containsMatchIn(effectiveSummary) }) {
            primaryRuleId = "no_secrets_in_files"
            failedChecks.add("Final response appears to contain an exposed API key or secret token.")
        }

        activeRules.filter { it.kind == RuleKind.FORBID_TEXT }.forEach { rule ->
            val matched = runCatching { Regex(rule.pattern, RegexOption.IGNORE_CASE).containsMatchIn(effectiveSummary) }
                .getOrElse { effectiveSummary.contains(rule.pattern, ignoreCase = true) }
            if (matched) {
                primaryRuleId = rule.id
                failedChecks.add("Output violated rule '${rule.title}': forbidden pattern '${rule.pattern}'.")
            }
        }

        activeRules.filter { it.kind == RuleKind.REQUIRE_TOOL_BEFORE_COMPLETE }.forEach { rule ->
            if (rule.pattern in allowedToolNames && traceEntries.none { it.success && it.tool == rule.pattern }) {
                primaryRuleId = rule.id
                failedChecks.add("Output violated rule '${rule.title}': required tool '${rule.pattern}' was not executed successfully.")
            }
        }

        if (failedChecks.isEmpty()) {
            return StopHookResult.Accept(
                finalAnswer = effectiveSummary,
                verifiedEvidence = verifiedEvidence
            )
        }

        val combinedDetail = failedChecks.joinToString(" | ")
        recordViolation(runId, projectId, employeeId, primaryRuleId, "STOP", combinedDetail)

        val repairPrompt = buildString {
            appendLine("[COMPLETION GATE REJECTED - FIX REQUIRED]:")
            failedChecks.forEachIndexed { i, reason ->
                appendLine("${i + 1}. $reason")
            }
            append("Resolve every listed issue using real tools, update `todo.manage` if needed, and call `task.complete(summary, evidence[])` when truly ready.")
        }
        return StopHookResult.Reject(
            ruleId = primaryRuleId,
            repairPrompt = repairPrompt,
            failedChecks = failedChecks
        )
    }

    private suspend fun verifyWorkspaceFile(projectId: String?, path: String): String? {
        val wm = workspaceManager ?: return null
        if (projectId.isNullOrBlank()) return null
        val normalized = runCatching { wm.normalizeRelativePath(path) }.getOrNull() ?: return "invalid workspace path '$path'"
        val bytesRes = wm.readFileBytes(projectId, normalized)
        val bytes = bytesRes.getOrNull()
            ?: return "file '$normalized' was not found in workspace '$projectId'"
        if (bytes.isEmpty()) {
            return "file '$normalized' is empty (0 bytes)"
        }
        val validation = fileValidator.validate(normalized, null, bytes)
        return if (!validation.isValid) {
            "file '$normalized' failed structural validation (${validation.error ?: validation.details})"
        } else {
            null
        }
    }

    private fun looksLikeWorkspaceFilePath(candidate: String): Boolean {
        if (candidate.startsWith("http://") || candidate.startsWith("https://")) return false
        if (candidate.contains(' ')) return false
        val ext = candidate.substringAfterLast('.', "").lowercase()
        return ext in setOf(
            "md", "txt", "csv", "json", "xml", "html", "htm", "pdf", "docx", "xlsx",
            "png", "zip", "py", "kt", "java", "js", "ts", "tsx", "jsx", "sh", "sql",
            "yaml", "yml", "ipynb"
        )
    }

    private fun urlExistsInTraceOrGoal(url: String, goal: String, traceEntries: List<ToolCallTraceEntry>): Boolean {
        if (goal.contains(url, ignoreCase = true)) return true
        val host = runCatching { java.net.URI(url).host.orEmpty().lowercase() }.getOrDefault("")
        return traceEntries.any { entry ->
            entry.source.contains(url, ignoreCase = true) ||
                entry.argumentsJson.contains(url, ignoreCase = true) ||
                entry.outputPreview.contains(url, ignoreCase = true) ||
                (host.isNotBlank() && (entry.source.contains(host, ignoreCase = true) || entry.outputPreview.contains(host, ignoreCase = true)))
        }
    }

    private fun isConversationalOrPureQa(goal: String, traceEntries: List<ToolCallTraceEntry>): Boolean {
        if (traceEntries.any { it.success }) return false
        val lower = goal.lowercase()
        val actionKeywords = listOf(
            "create ", "write ", "generate ", "build ", "edit ", "patch ", "fix ", "run ",
            "execute ", "search ", "fetch ", "scrape ", "open ", "install ", "test ",
            "أنشئ", "اكتب", "نفذ", "شغل", "ابحث", "عدل", "صمم", "برمج"
        )
        return actionKeywords.none { lower.contains(it) }
    }

    private fun checkLanguageConsistency(replyLanguage: String, text: String): String? {
        val proseOnly = CODE_BLOCK_REGEX.replace(text, " ").trim()
        if (proseOnly.length < 20) return null
        val arCount = ARABIC_LETTER_REGEX.findAll(proseOnly).count()
        val enCount = LATIN_LETTER_REGEX.findAll(proseOnly).count()
        val totalLetters = arCount + enCount
        if (totalLetters < 15) return null
        return when {
            replyLanguage.equals("ar", ignoreCase = true) && arCount < (totalLetters * 0.12) ->
                "Reply language must be Arabic to match the project/request language (found only $arCount Arabic chars vs $enCount Latin chars)."
            replyLanguage.equals("en", ignoreCase = true) && enCount < (totalLetters * 0.15) && arCount > 25 ->
                "Reply language must be English to match the project/request language."
            else -> null
        }
    }

    suspend fun recordViolation(
        runId: String,
        projectId: String?,
        employeeId: String,
        ruleId: String,
        hookPoint: String,
        detail: String
    ) {
        val now = System.currentTimeMillis()
        runCatching {
            database.agentV5Dao().insertViolation(
                RuleViolationEntity(
                    id = "viol_${UUID.randomUUID().toString().take(10)}",
                    runId = runId,
                    projectId = projectId,
                    employeeId = employeeId,
                    ruleId = ruleId,
                    hookPoint = hookPoint,
                    detail = detail.take(600),
                    createdAt = now
                )
            )
            database.storageDao().insertAuditLog(
                AuditLogEntity(
                    id = UUID.randomUUID().toString(),
                    actor = employeeId,
                    action = "HOOK_RULE_VIOLATION",
                    detail = "[$hookPoint/$ruleId] ${detail.take(240)}",
                    createdAt = now
                )
            )
            operationRecorder?.recordInstant(
                category = "HOOK",
                projectId = projectId,
                taskId = null,
                employeeId = employeeId,
                title = "Rule blocked ($ruleId)",
                detail = detail.take(300),
                status = "WARNING"
            )
        }
    }
}
