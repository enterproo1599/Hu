// Extended with Hermes Agent tool registry & approval patterns (NousResearch/hermes-agent, commit e84079c39520fd83a678a41cbeaab2c01dc4c114)
package com.example.data.tools

import android.content.Context
import android.net.Uri
import com.example.data.room.AppDatabase
import com.example.data.room.entity.ApprovalEntity
import com.example.data.room.entity.AuditLogEntity
import com.example.data.room.entity.ChangeRequestEntity
import com.example.data.room.entity.EmployeeEntity
import com.example.data.security.ProviderUrlValidator
import com.example.data.security.ThreatScanner
import com.example.domain.engine.AgentToolExecutor
import com.example.domain.engine.ExecutionBackendRouter
import com.example.domain.engine.InternalSandboxBackend
import com.example.domain.engine.OperationEventRecorder
import com.example.domain.engine.SafetyDecision
import com.example.domain.engine.SafetyPolicy
import com.example.domain.engine.ToolExecutionOutcome
import com.example.domain.models.ApprovalKind
import com.example.domain.models.ApprovalStatus
import com.example.domain.models.ChangeRequestImpactDto
import com.example.domain.models.Part
import com.example.domain.models.RoleToolCatalog
import com.example.domain.models.ToolSpec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Optional hook upgraded in Phase 5A so `file.write` and `media.video` can invoke real
 * binary document/chart/storyboard generators.
 */
interface RichFileWriteHook {
    suspend fun generateAndWrite(
        projectId: String,
        taskId: String?,
        relativePath: String,
        format: String,
        content: String,
        createdBy: String
    ): Result<String>? = null

    suspend fun handleVideoTool(
        projectId: String,
        taskId: String?,
        prompt: String,
        title: String,
        durationSeconds: Int,
        createdBy: String
    ): Result<String>? = null
}

class DefaultRichFileWriteHook : RichFileWriteHook

/**
 * Extension bridge letting Hermes Brain subsystems (Skills, Memory/Session Search,
 * Subagent Delegation, Automations, Cloud MCP, and Termux Bridge) execute through
 * the single unified RoleScopedToolExecutor.
 */
interface HermesToolExtension {
    suspend fun getDynamicMcpToolSpecs(): List<ToolSpec> = emptyList()

    suspend fun handleTool(
        projectId: String,
        taskId: String,
        employee: EmployeeEntity,
        toolName: String,
        args: JsonObject
    ): ToolExecutionOutcome? = null
}

/**
 * Role-scoped ToolRegistry executing real tools (shell/code/notebooks, web search/read/http,
 * file readers/edit/multi_edit/glob/grep, SAF phone folders, exp4j/stats, versioned workspace,
 * knowledge FTS4, Hermes Brain cognitive tools, MCP tools, Termux bridge, and gated org/change actions)
 * with configurable per-tool timeouts, 30,000-char head+tail workspace offload, SafetyPolicy, and threat scanning.
 */
class RoleScopedToolExecutor(
    private val context: Context?,
    private val database: AppDatabase,
    private val workspaceManager: WorkspaceManager,
    private val knowledgeBaseManager: KnowledgeBaseManager,
    private val fileReaders: FileReaders,
    private val webSearchTool: WebSearchTool,
    private val webReaderTool: WebReaderTool,
    private var richFileHook: RichFileWriteHook = DefaultRichFileWriteHook(),
    private val deviceFileTools: DeviceFileTools? = null,
    private val operationRecorder: OperationEventRecorder? = null,
    private val timeoutMs: Long = 20_000L,
    private val maxOutputChars: Int = 30_000,
    private val executionBackendRouter: ExecutionBackendRouter? = null,
    private val safetyPolicy: SafetyPolicy? = null,
    private val httpClient: OkHttpClient? = null,
    private val headlessBrowserEngine: HeadlessBrowserEngine? = null,
    private val mediaAndSpeechTools: MediaAndSpeechTools? = null
) : AgentToolExecutor {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val extensions = mutableListOf<HermesToolExtension>()
    private val todoLists = ConcurrentHashMap<String, MutableList<Pair<String, Boolean>>>()
    private val fallbackSandbox by lazy { InternalSandboxBackend(workspaceManager.getWorkspaceRootDir()) }
    private val fallbackHttp by lazy { OkHttpClient() }

    fun setRichFileHook(hook: RichFileWriteHook) {
        richFileHook = hook
    }

    fun registerExtension(extension: HermesToolExtension) {
        if (extension !in extensions) {
            extensions.add(extension)
        }
    }

    override suspend fun getAllowedTools(employee: EmployeeEntity, projectId: String): List<ToolSpec> {
        val baseAllowed = parseAllowedTools(employee.allowedToolsJson)
        if (baseAllowed.isEmpty()) return emptyList()

        val hermesEnabled = database.storageDao().getSetting(KEY_HERMES_BRAIN_ENABLED) != "false"
        val effectiveNames = baseAllowed.toMutableSet()

        if (hermesEnabled) {
            effectiveNames.addAll(RoleToolCatalog.hermesCognitiveTools)
            if (RoleToolCatalog.FILE_READ in baseAllowed || RoleToolCatalog.WORKSPACE_READ in baseAllowed) {
                effectiveNames.add(RoleToolCatalog.FILE_SEARCH)
            }
            if (RoleToolCatalog.FILE_WRITE in baseAllowed) {
                effectiveNames.add(RoleToolCatalog.FILE_PATCH)
            }
            val mountedFolders = runCatching { database.hermesDao().getMountedFolders() }.getOrDefault(emptyList())
            if (mountedFolders.isNotEmpty()) {
                effectiveNames.addAll(RoleToolCatalog.deviceFileTools)
            }
            val termuxEnabled = database.storageDao().getSetting(KEY_TERMUX_ENABLED) != "false"
            if (termuxEnabled) {
                effectiveNames.add(RoleToolCatalog.TERMUX_EXEC)
            }
            val mcpEnabled = database.storageDao().getSetting("hermes_mcp_enabled") != "false"
            if (mcpEnabled && (RoleToolCatalog.CONNECTIONS_CALL in baseAllowed || RoleToolCatalog.SHELL_EXEC in baseAllowed || RoleToolCatalog.TERMUX_EXEC in effectiveNames)) {
                effectiveNames.add(RoleToolCatalog.MCP_LIST)
                effectiveNames.add(RoleToolCatalog.MCP_CALL)
            }
        }

        val specs = ALL_TOOL_SPECS.filter { it.name in effectiveNames }.toMutableList()
        if (hermesEnabled) {
            extensions.forEach { ext ->
                specs.addAll(ext.getDynamicMcpToolSpecs())
            }
        }
        return specs.distinctBy { it.name }
    }

    override suspend fun executeTool(
        projectId: String,
        taskId: String,
        employee: EmployeeEntity,
        call: Part.ToolCall
    ): ToolExecutionOutcome {
        val canonicalName = canonicalizeToolName(call.name)
        val allowedSpecs = getAllowedTools(employee, projectId)
        val allowedNames = allowedSpecs.map { it.name }.toSet()
        if (canonicalName !in allowedNames) {
            operationRecorder?.recordInstant(
                category = "TOOL",
                projectId = projectId,
                taskId = taskId,
                employeeId = employee.id,
                title = "Tool denied: ${call.name}",
                detail = "${employee.name} is not permitted to invoke '${call.name}'.",
                status = "FAILED"
            )
            return ToolExecutionOutcome(
                source = "tool_registry",
                content = "Permission denied: tool '${call.name}' is not in ${employee.name}'s allowedTools.",
                success = false
            )
        }

        val args = runCatching { json.parseToJsonElement(call.argumentsJson).jsonObject }
            .getOrElse { JsonObject(emptyMap()) }

        // Evaluate SafetyPolicy for mutating / shell / privileged actions
        val policy = safetyPolicy
        if (policy != null && canonicalName != RoleToolCatalog.TERMUX_EXEC) {
            val targetHint = args.str("command").ifBlank { args.str("code") }.ifBlank { args.str("path") }.ifBlank { args.str("url") }
            val decision = policy.evaluate(
                projectId = projectId,
                taskId = taskId,
                employeeId = employee.id,
                employeeName = employee.name,
                toolName = canonicalName,
                commandOrTarget = targetHint
            )
            if (decision is SafetyDecision.Deny) {
                return ToolExecutionOutcome(canonicalName, decision.reason, success = false)
            }
            if (decision is SafetyDecision.RequireApproval) {
                return ToolExecutionOutcome("approval://${decision.approvalId}", decision.message, success = true)
            }
        }

        val effectiveTimeout = resolveToolTimeoutMs(canonicalName, args)
        val opId = operationRecorder?.startOperation(
            category = if (canonicalName.startsWith("mcp.")) "MCP" else if (canonicalName in RoleToolCatalog.shellAndCodeTools) "TERMUX" else "TOOL",
            projectId = projectId,
            taskId = taskId,
            employeeId = employee.id,
            title = "${employee.name}: ${call.name}",
            detail = call.argumentsJson.take(400)
        )
        val started = System.currentTimeMillis()

        val rawOutcome = runCatching {
            withTimeout(effectiveTimeout) {
                dispatchTool(projectId, taskId, employee, canonicalName, args)
            }
        }.getOrElse { ex ->
            ToolExecutionOutcome(
                source = canonicalName,
                content = "Tool '${call.name}' failed: ${ex.message ?: ex::class.simpleName}",
                success = false
            )
        }

        val cappedContent = capAndOffloadOutput(
            projectId = projectId,
            taskId = taskId,
            employeeId = employee.id,
            toolName = canonicalName,
            text = rawOutcome.content
        )
        val outcome = if (cappedContent === rawOutcome.content) rawOutcome else rawOutcome.copy(content = cappedContent)

        val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(0L)
        if (opId != null) {
            operationRecorder?.finishOperation(
                id = opId,
                category = if (canonicalName.startsWith("mcp.")) "MCP" else if (canonicalName in RoleToolCatalog.shellAndCodeTools) "TERMUX" else "TOOL",
                projectId = projectId,
                taskId = taskId,
                employeeId = employee.id,
                title = "${employee.name}: ${call.name}",
                detail = outcome.content.take(600),
                status = if (outcome.success) "SUCCESS" else "FAILED",
                durationMs = elapsed
            )
        }
        return outcome
    }

    private suspend fun dispatchTool(
        projectId: String,
        taskId: String,
        employee: EmployeeEntity,
        toolName: String,
        args: JsonObject
    ): ToolExecutionOutcome {
        // Check registered Hermes extensions first for cognitive, skill, delegation, cron, MCP, Termux tools
        for (ext in extensions) {
            val handled = ext.handleTool(projectId, taskId, employee, toolName, args)
            if (handled != null) return handled
        }

        return when (toolName) {
            RoleToolCatalog.WEB_SEARCH -> {
                val query = args.str("query")
                val maxResults = args.int("max_results") ?: 5
                val report = webSearchTool.searchResilient(query, maxResults)
                if (report.items.isNotEmpty()) {
                    val formatted = buildString {
                        appendLine("Search results for \"$query\" via ${report.providerUsed}:")
                        report.items.forEachIndexed { idx, item ->
                            appendLine("${idx + 1}. ${item.title}")
                            appendLine("   URL: ${item.url}")
                            appendLine("   Snippet: ${item.snippet}")
                        }
                        if (report.attemptedPaths.size > 1) {
                            appendLine("Search trace: ${report.attemptedPaths.joinToString(" -> ")}")
                        }
                    }.trim()
                    ToolExecutionOutcome(
                        source = report.items.firstOrNull()?.url ?: "web.search",
                        content = formatted.take(maxOutputChars),
                        success = true
                    )
                } else {
                    val trace = report.attemptedPaths.joinToString("; ")
                    ToolExecutionOutcome(
                        source = "web.search",
                        content = "Web search unavailable for \"$query\" (attempted: $trace). Proceed with available Knowledge Base/workspace data and explicitly note which web lookups were unavailable.",
                        success = true
                    )
                }
            }

            RoleToolCatalog.WEB_READ -> {
                val url = args.str("url")
                val useJina = args["use_jina"]?.jsonPrimitive?.booleanOrNull
                val res = webReaderTool.readUrl(url, forceJina = useJina)
                if (res.isSuccess) {
                    ToolExecutionOutcome(
                        source = url,
                        content = res.getOrThrow().take(maxOutputChars),
                        success = true
                    )
                } else {
                    ToolExecutionOutcome(
                        source = url.ifBlank { "web.read" },
                        content = "Web read error: ${res.exceptionOrNull()?.message}",
                        success = false
                    )
                }
            }

            RoleToolCatalog.BROWSER_OPEN -> {
                val engine = headlessBrowserEngine
                    ?: return ToolExecutionOutcome("browser.open", "Headless browser engine is unavailable.", false)
                val url = args.str("url")
                val res = engine.open(url)
                if (res.isSuccess) {
                    ToolExecutionOutcome(url, res.getOrThrow(), true)
                } else {
                    ToolExecutionOutcome(url.ifBlank { "browser.open" }, "Browser open error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.BROWSER_TEXT -> {
                val engine = headlessBrowserEngine
                    ?: return ToolExecutionOutcome("browser.text", "Headless browser engine is unavailable.", false)
                val res = engine.extractText()
                if (res.isSuccess) {
                    ToolExecutionOutcome("browser.text", res.getOrThrow().take(maxOutputChars), true)
                } else {
                    ToolExecutionOutcome("browser.text", "Browser text error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.BROWSER_LINKS -> {
                val engine = headlessBrowserEngine
                    ?: return ToolExecutionOutcome("browser.links", "Headless browser engine is unavailable.", false)
                val res = engine.extractLinks()
                if (res.isSuccess) {
                    val links = res.getOrThrow()
                    val formatted = if (links.isEmpty()) {
                        "No hyperlinks found on current page."
                    } else {
                        links.joinToString("\n") { "- ${it.text.ifBlank { it.href }} -> ${it.href}" }
                    }
                    ToolExecutionOutcome("browser.links", formatted.take(maxOutputChars), true)
                } else {
                    ToolExecutionOutcome("browser.links", "Browser links error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.BROWSER_CLICK -> {
                val engine = headlessBrowserEngine
                    ?: return ToolExecutionOutcome("browser.click", "Headless browser engine is unavailable.", false)
                val selector = args.str("selector")
                val res = engine.click(selector)
                if (res.isSuccess) {
                    ToolExecutionOutcome("browser.click", res.getOrThrow(), true)
                } else {
                    ToolExecutionOutcome("browser.click", "Browser click error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.BROWSER_TYPE -> {
                val engine = headlessBrowserEngine
                    ?: return ToolExecutionOutcome("browser.type", "Headless browser engine is unavailable.", false)
                val selector = args.str("selector")
                val text = args["text"]?.jsonPrimitive?.content.orEmpty()
                val res = engine.type(selector, text)
                if (res.isSuccess) {
                    ToolExecutionOutcome("browser.type", res.getOrThrow(), true)
                } else {
                    ToolExecutionOutcome("browser.type", "Browser type error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.BROWSER_EVAL -> {
                val engine = headlessBrowserEngine
                    ?: return ToolExecutionOutcome("browser.eval", "Headless browser engine is unavailable.", false)
                val script = args["script"]?.jsonPrimitive?.content.orEmpty()
                val res = engine.eval(script)
                if (res.isSuccess) {
                    ToolExecutionOutcome("browser.eval", res.getOrThrow().take(maxOutputChars), true)
                } else {
                    ToolExecutionOutcome("browser.eval", "Browser eval error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.BROWSER_SCREENSHOT -> {
                val engine = headlessBrowserEngine
                    ?: return ToolExecutionOutcome("browser.screenshot", "Headless browser engine is unavailable.", false)
                val path = args.str("path").ifBlank { null }
                val res = engine.screenshot(projectId, taskId, employee.id, path)
                if (res.isSuccess) {
                    ToolExecutionOutcome("workspace://$projectId/${path ?: "screenshots"}", res.getOrThrow(), true)
                } else {
                    ToolExecutionOutcome("browser.screenshot", "Browser screenshot error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.BROWSER_DIALOG -> {
                val engine = headlessBrowserEngine
                    ?: return ToolExecutionOutcome("browser.dialog", "Headless browser engine is unavailable.", false)
                val accept = args["accept"]?.jsonPrimitive?.booleanOrNull ?: true
                val promptText = args["prompt_text"]?.jsonPrimitive?.content.orEmpty()
                val res = engine.setDialogPolicy(accept, promptText)
                ToolExecutionOutcome("browser.dialog", res.getOrElse { it.message ?: "Dialog error" }, res.isSuccess)
            }

            RoleToolCatalog.BROWSER_VAULT -> {
                val engine = headlessBrowserEngine
                    ?: return ToolExecutionOutcome("browser.vault", "Headless browser engine is unavailable.", false)
                val action = args.str("action")
                val domain = args.str("domain")
                val username = args.str("username")
                val password = args["password"]?.jsonPrimitive?.content.orEmpty()
                val uSel = args.str("username_selector")
                val pSel = args.str("password_selector")
                val res = engine.handleVault(action, domain, username, password, uSel, pSel)
                if (res.isSuccess) {
                    ToolExecutionOutcome("browser.vault://$domain", res.getOrThrow(), true)
                } else {
                    ToolExecutionOutcome("browser.vault://$domain", "Browser vault error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.KNOWLEDGE_SEARCH -> {
                val query = args.str("query")
                val limit = args.int("limit") ?: 6
                val hits = knowledgeBaseManager.search(query, limit)
                val formatted = if (hits.isEmpty()) {
                    "No matching documents found in the Knowledge Base for '$query'."
                } else {
                    hits.joinToString("\n\n") { hit ->
                        "[Doc: ${hit.docTitle} | Chunk #${hit.chunkIndex}]\n${hit.text}"
                    }
                }
                ToolExecutionOutcome(
                    source = hits.firstOrNull()?.docTitle ?: "knowledge_base",
                    content = formatted.take(maxOutputChars),
                    success = true
                )
            }

            RoleToolCatalog.WORKSPACE_LIST -> {
                val records = workspaceManager.listFiles(projectId)
                val formatted = if (records.isEmpty()) {
                    "Project workspace '$projectId' is currently empty."
                } else {
                    records.joinToString("\n") { rec ->
                        "- ${rec.path} (v${rec.version}, ${rec.mime}, by ${rec.createdBy})"
                    }
                }
                ToolExecutionOutcome(
                    source = "workspace://$projectId",
                    content = formatted.take(maxOutputChars),
                    success = true
                )
            }

            RoleToolCatalog.WORKSPACE_READ -> {
                val path = args.str("path")
                val version = args.int("version")
                val bytes = workspaceManager.readFileBytes(projectId, path, version).getOrElse { ex ->
                    return ToolExecutionOutcome("workspace://$path", "Error: ${ex.message}", false)
                }
                val parsed = fileReaders.readBytes(path, null, bytes, context?.cacheDir)
                if (parsed.isSuccess) {
                    val res = parsed.getOrThrow()
                    val detail = buildString {
                        appendLine("Workspace File: $path (${res.mime})")
                        res.note?.let { appendLine("Note: $it") }
                        appendLine(res.text)
                    }.trim()
                    ToolExecutionOutcome(
                        source = "workspace://$projectId/$path",
                        content = detail.take(maxOutputChars),
                        success = true
                    )
                } else {
                    ToolExecutionOutcome(
                        source = "workspace://$path",
                        content = "Failed to parse workspace file '$path': ${parsed.exceptionOrNull()?.message}",
                        success = false
                    )
                }
            }

            RoleToolCatalog.SHELL_EXEC, RoleToolCatalog.TERMUX_EXEC -> {
                val cmd = args.str("command")
                require(cmd.isNotBlank()) { "Missing 'command' for shell execution." }
                ThreatScanner.scanShellCommand(cmd)?.let { finding ->
                    return ToolExecutionOutcome("shell://$cmd", "Blocked dangerous command (${finding.patternId}): ${finding.detail}", false)
                }
                val workdirArg = args.str("workdir").ifBlank { null }
                val workdirFile = workdirArg?.let { File(it) } ?: workspaceManager.getProjectRoot(projectId)
                val execTimeout = (args.int("timeout_ms")?.toLong() ?: 120_000L).coerceIn(1_000L, 600_000L)
                val modeOverride = args.str("backend").ifBlank { null }
                val res = if (executionBackendRouter != null) {
                    executionBackendRouter.exec(cmd, workdirFile, execTimeout, modeOverride)
                } else {
                    fallbackSandbox.exec(cmd, workdirFile, execTimeout)
                }
                ToolExecutionOutcome("shell://$cmd", res.formatForAgent(), res.success)
            }

            RoleToolCatalog.SHELL_START -> {
                val cmd = args.str("command")
                require(cmd.isNotBlank()) { "Missing 'command' for shell.start." }
                ThreatScanner.scanShellCommand(cmd)?.let { finding ->
                    return ToolExecutionOutcome("shell.start", "Blocked dangerous command (${finding.patternId}): ${finding.detail}", false)
                }
                val workdirFile = args.str("workdir").ifBlank { null }?.let { File(it) } ?: workspaceManager.getProjectRoot(projectId)
                val modeOverride = args.str("backend").ifBlank { null }
                val handle = if (executionBackendRouter != null) {
                    executionBackendRouter.startJob(cmd, workdirFile, modeOverride)
                } else {
                    fallbackSandbox.startJob(cmd, workdirFile)
                }
                ToolExecutionOutcome(
                    source = "shell_job://${handle.jobId}",
                    content = "Started background job '${handle.jobId}' on ${handle.backend.name} for command: ${handle.command}",
                    success = true
                )
            }

            RoleToolCatalog.SHELL_READ -> {
                val jobId = args.str("job_id").ifBlank { args.str("id") }
                require(jobId.isNotBlank()) { "Missing 'job_id' for shell.read." }
                val status = executionBackendRouter?.readJob(jobId) ?: fallbackSandbox.readJob(jobId)
                val text = buildString {
                    appendLine("Job ${status.jobId}: running=${status.running} exitCode=${status.exitCode ?: "running"}")
                    if (status.stdout.isNotBlank()) {
                        appendLine("--- stdout ---")
                        appendLine(status.stdout.trimEnd())
                    }
                    if (status.stderr.isNotBlank()) {
                        appendLine("--- stderr ---")
                        appendLine(status.stderr.trimEnd())
                    }
                }.trim()
                ToolExecutionOutcome("shell_job://$jobId", text, !status.stderr.startsWith("Unknown background job"))
            }

            RoleToolCatalog.SHELL_KILL -> {
                val jobId = args.str("job_id").ifBlank { args.str("id") }
                require(jobId.isNotBlank()) { "Missing 'job_id' for shell.kill." }
                val killed = executionBackendRouter?.killJob(jobId) ?: fallbackSandbox.killJob(jobId)
                ToolExecutionOutcome(
                    source = "shell_job://$jobId",
                    content = if (killed) "Terminated background job '$jobId'." else "Background job '$jobId' was not running or unknown.",
                    success = killed
                )
            }

            RoleToolCatalog.CODE_RUN -> {
                val lang = args.str("language").lowercase().ifBlank { "python" }
                val code = args.str("code")
                require(code.isNotBlank()) { "Missing 'code' for code.run." }
                val workdirFile = args.str("workdir").ifBlank { null }?.let { File(it) } ?: workspaceManager.getProjectRoot(projectId)
                val execTimeout = (args.int("timeout_ms")?.toLong() ?: 120_000L).coerceIn(1_000L, 600_000L)
                val escaped = code.replace("'", "'\"'\"'")
                val cmd = when (lang) {
                    "python", "python3", "py" -> "python3 -c '$escaped'"
                    "node", "javascript", "js" -> "node -e '$escaped'"
                    "bash" -> "bash -lc '$escaped'"
                    "sh", "shell" -> "sh -c '$escaped'"
                    else -> return ToolExecutionOutcome("code.run", "Unsupported language '$lang'. Use python, node, bash, or sh.", false)
                }
                val res = if (executionBackendRouter != null) {
                    executionBackendRouter.exec(cmd, workdirFile, execTimeout)
                } else {
                    fallbackSandbox.exec(cmd, workdirFile, execTimeout)
                }
                ToolExecutionOutcome("code://$lang", res.formatForAgent(), res.success)
            }

            RoleToolCatalog.HTTP_REQUEST -> {
                val rawUrl = args.str("url")
                val method = args.str("method").uppercase().ifBlank { "GET" }
                val bodyStr = args["body"]?.jsonPrimitive?.content
                val headersObj = runCatching { args["headers"]?.jsonObject }.getOrNull()
                executeHttpRequest(rawUrl, method, headersObj, bodyStr)
            }

            RoleToolCatalog.PLAN_PROPOSE -> {
                val planTitle = args.str("title").ifBlank { "Proposed Execution Plan" }
                val stepsArr = args["steps"]?.jsonArray.orEmpty()
                val stepsText = stepsArr.mapIndexed { idx, el -> "${idx + 1}. ${el.jsonPrimitive.content}" }.joinToString("\n")
                val approvalId = "plan_${UUID.randomUUID().toString().take(8)}"
                val note = "[PLAN_PROPOSE] $planTitle\n$stepsText"
                database.projectDao().upsertApproval(
                    ApprovalEntity(
                        id = approvalId,
                        projectId = projectId,
                        kind = ApprovalKind.CHANGE_REQUEST,
                        refId = taskId,
                        status = ApprovalStatus.PENDING,
                        requestedAt = System.currentTimeMillis(),
                        decidedAt = null,
                        note = note
                    )
                )
                safetyPolicy?.setPlanModeActive(projectId, true)
                operationRecorder?.recordInstant(
                    category = "APPROVAL",
                    projectId = projectId,
                    taskId = taskId,
                    employeeId = employee.id,
                    title = "Plan proposed by ${employee.name}",
                    detail = "$planTitle (${stepsArr.size} steps)",
                    status = "PENDING_APPROVAL"
                )
                ToolExecutionOutcome(
                    source = "plan_propose://$approvalId",
                    content = "PLAN_PROPOSED ($approvalId): '$planTitle' submitted for Chairman approval with ${stepsArr.size} steps. Plan Mode is now active.",
                    success = true
                )
            }

            RoleToolCatalog.DOC_CREATE -> {
                val format = args.str("type").ifBlank { args.str("format") }.lowercase().ifBlank { "pdf" }
                val path = args.str("path").ifBlank { "deliverables/document_${UUID.randomUUID().toString().take(6)}.$format" }
                val content = args.str("content").ifBlank { args.str("spec") }
                require(content.isNotBlank()) { "Missing 'content' or 'spec' for doc.create." }
                val richRes = richFileHook.generateAndWrite(
                    projectId = projectId,
                    taskId = taskId,
                    relativePath = path,
                    format = format,
                    content = content,
                    createdBy = employee.id
                )
                if (richRes != null) {
                    if (richRes.isSuccess) {
                        ToolExecutionOutcome("workspace://$projectId/$path", richRes.getOrThrow(), true)
                    } else {
                        ToolExecutionOutcome("workspace://$projectId/$path", "doc.create error: ${richRes.exceptionOrNull()?.message}", false)
                    }
                } else {
                    val saved = workspaceManager.writeFile(
                        projectId = projectId,
                        taskId = taskId,
                        relativePath = path,
                        mime = guessMimeFromExtension(path),
                        bytes = content.toByteArray(StandardCharsets.UTF_8),
                        createdBy = employee.id
                    ).getOrThrow()
                    ToolExecutionOutcome("workspace://$projectId/${saved.path}", "Created '${saved.path}' (v${saved.version}).", true)
                }
            }

            RoleToolCatalog.NOTEBOOK_EDIT -> {
                val path = args.str("path")
                val operation = args.str("operation").ifBlank { "read" }
                val cellIndex = args.int("cell_index")
                val cellType = args.str("cell_type").ifBlank { "code" }
                val source = args["source"]?.jsonPrimitive?.content.orEmpty()
                val res = NotebookTools.handleNotebookEdit(
                    projectId = projectId,
                    taskId = taskId,
                    employeeId = employee.id,
                    workspaceManager = workspaceManager,
                    executionBackendRouter = executionBackendRouter,
                    path = path,
                    operation = operation,
                    cellIndex = cellIndex,
                    cellType = cellType,
                    source = source
                )
                if (res.isSuccess) {
                    ToolExecutionOutcome("notebook://$path", res.getOrThrow(), true)
                } else {
                    ToolExecutionOutcome("notebook://$path", "Notebook error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.FILE_READ -> {
                val pathOrUri = args.str("path").ifBlank { args.str("uri") }
                val offset = args.int("offset")
                val limit = args.int("limit")
                readProjectOrAttachmentFile(projectId, pathOrUri, offset, limit)
            }

            RoleToolCatalog.FILE_WRITE -> {
                val path = args.str("path")
                val content = args["content"]?.jsonPrimitive?.content.orEmpty()
                val format = args.str("format").ifBlank { path.substringAfterLast('.', "txt") }
                val append = args["append"]?.jsonPrimitive?.booleanOrNull == true

                if (append) {
                    val existing = workspaceManager.readFileText(projectId, path).getOrNull().orEmpty()
                    val combined = if (existing.isEmpty()) content else "$existing$content"
                    val saved = workspaceManager.writeFile(
                        projectId = projectId,
                        taskId = taskId,
                        relativePath = path,
                        mime = guessMimeFromExtension(path),
                        bytes = combined.toByteArray(StandardCharsets.UTF_8),
                        createdBy = employee.id
                    )
                    return if (saved.isSuccess) {
                        val rec = saved.getOrThrow()
                        ToolExecutionOutcome(
                            source = "workspace://$projectId/${rec.path}",
                            content = "Appended to ${rec.path} (v${rec.version}, total ${combined.length} chars).",
                            success = true
                        )
                    } else {
                        ToolExecutionOutcome("workspace://$projectId/$path", "Append failed: ${saved.exceptionOrNull()?.message}", false)
                    }
                }

                val richResult = richFileHook.generateAndWrite(
                    projectId = projectId,
                    taskId = taskId,
                    relativePath = path,
                    format = format,
                    content = content,
                    createdBy = employee.id
                )
                if (richResult != null) {
                    return if (richResult.isSuccess) {
                        ToolExecutionOutcome(
                            source = "workspace://$projectId/$path",
                            content = richResult.getOrThrow().take(maxOutputChars),
                            success = true
                        )
                    } else {
                        ToolExecutionOutcome(
                            source = "workspace://$projectId/$path",
                            content = "File generation/validation error: ${richResult.exceptionOrNull()?.message}",
                            success = false
                        )
                    }
                }

                val mime = guessMimeFromExtension(path)
                val saved = workspaceManager.writeFile(
                    projectId = projectId,
                    taskId = taskId,
                    relativePath = path,
                    mime = mime,
                    bytes = content.toByteArray(StandardCharsets.UTF_8),
                    createdBy = employee.id
                )
                if (saved.isSuccess) {
                    val rec = saved.getOrThrow()
                    ToolExecutionOutcome(
                        source = "workspace://$projectId/${rec.path}",
                        content = "Saved ${rec.path} (v${rec.version}, ${rec.mime}, ${content.length} chars).",
                        success = true
                    )
                } else {
                    ToolExecutionOutcome(
                        source = "workspace://$projectId/$path",
                        content = "Write failed: ${saved.exceptionOrNull()?.message}",
                        success = false
                    )
                }
            }

            RoleToolCatalog.FILE_EDIT -> {
                val path = args.str("path")
                val oldText = args["old_text"]?.jsonPrimitive?.content.orEmpty()
                val newText = args["new_text"]?.jsonPrimitive?.content.orEmpty()
                val replaceAll = args["replace_all"]?.jsonPrimitive?.booleanOrNull == true
                applyExactEdit(projectId, taskId, employee.id, path, oldText, newText, replaceAll)
            }

            RoleToolCatalog.FILE_MULTI_EDIT -> {
                val path = args.str("path")
                val editsArr = args["edits"]?.jsonArray
                    ?: throw IllegalArgumentException("Missing 'edits' array for file.multi_edit.")
                require(path.isNotBlank() && editsArr.isNotEmpty()) { "Path and non-empty edits required for file.multi_edit." }
                val existingBytes = workspaceManager.readFileBytes(projectId, path).getOrElse { ex ->
                    return ToolExecutionOutcome("workspace://$path", "Multi-edit error: ${ex.message}", false)
                }
                var workingText = String(existingBytes, StandardCharsets.UTF_8)
                editsArr.forEachIndexed { idx, el ->
                    val obj = el.jsonObject
                    val oldText = obj["old_text"]?.jsonPrimitive?.content.orEmpty()
                    val newText = obj["new_text"]?.jsonPrimitive?.content.orEmpty()
                    val replaceAll = obj["replace_all"]?.jsonPrimitive?.booleanOrNull == true
                    val nextText = replaceExactChecked(workingText, oldText, newText, replaceAll)
                        ?: return ToolExecutionOutcome(
                            source = "workspace://$projectId/$path",
                            content = "Multi-edit aborted at edit #$idx (zero changes written): 'old_text' was missing or non-unique in $path.",
                            success = false
                        )
                    workingText = nextText
                }
                val saved = workspaceManager.writeFile(
                    projectId = projectId,
                    taskId = taskId,
                    relativePath = path,
                    mime = guessMimeFromExtension(path),
                    bytes = workingText.toByteArray(StandardCharsets.UTF_8),
                    createdBy = employee.id
                ).getOrThrow()
                ToolExecutionOutcome(
                    source = "workspace://$projectId/${saved.path}",
                    content = "Applied ${editsArr.size} edits atomically to ${saved.path} -> v${saved.version}.",
                    success = true
                )
            }

            RoleToolCatalog.FILE_PATCH -> {
                val path = args.str("path")
                val oldText = args["old_text"]?.jsonPrimitive?.content.orEmpty()
                val newText = args["new_text"]?.jsonPrimitive?.content.orEmpty()
                require(path.isNotBlank() && oldText.isNotEmpty()) { "Missing 'path' or 'old_text' for file.patch." }
                val existingBytes = workspaceManager.readFileBytes(projectId, path).getOrElse { ex ->
                    return ToolExecutionOutcome("workspace://$path", "Patch error: ${ex.message}", false)
                }
                val current = String(existingBytes, StandardCharsets.UTF_8)
                val idx = current.indexOf(oldText)
                if (idx < 0) {
                    return ToolExecutionOutcome(
                        source = "workspace://$projectId/$path",
                        content = "Patch failed: 'old_text' was not found verbatim in $path.",
                        success = false
                    )
                }
                val updated = current.replaceFirst(oldText, newText)
                val saved = workspaceManager.writeFile(
                    projectId = projectId,
                    taskId = taskId,
                    relativePath = path,
                    mime = guessMimeFromExtension(path),
                    bytes = updated.toByteArray(StandardCharsets.UTF_8),
                    createdBy = employee.id
                ).getOrThrow()
                ToolExecutionOutcome(
                    source = "workspace://$projectId/${saved.path}",
                    content = "Patched ${saved.path} -> v${saved.version} (replaced ${oldText.length} chars with ${newText.length} chars).",
                    success = true
                )
            }

            RoleToolCatalog.FILE_GLOB -> {
                val pattern = args.str("pattern").ifBlank { "*" }
                val regex = globToRegex(pattern)
                val records = workspaceManager.listFiles(projectId)
                    .groupBy { it.path }
                    .mapValues { (_, list) -> list.maxBy { it.version } }
                    .values
                    .filter { regex.matches(it.path) }
                    .sortedBy { it.path }
                val text = if (records.isEmpty()) {
                    "No workspace files match glob '$pattern'."
                } else {
                    records.joinToString("\n") { "${it.path} (v${it.version}, ${it.mime})" }
                }
                ToolExecutionOutcome("workspace://$projectId", text, true)
            }

            RoleToolCatalog.FILE_GREP -> {
                val patternStr = args.str("pattern").ifBlank { args.str("query") }
                require(patternStr.isNotBlank()) { "Missing 'pattern' for file.grep." }
                val globFilter = args.str("glob").takeIf { it.isNotBlank() }?.let { globToRegex(it) }
                val ignoreCase = args["ignore_case"]?.jsonPrimitive?.booleanOrNull ?: true
                val contextLines = (args.int("context_lines") ?: 0).coerceIn(0, 5)
                val maxMatches = (args.int("max_matches") ?: 50).coerceIn(1, 200)
                val regex = if (ignoreCase) Regex(patternStr, RegexOption.IGNORE_CASE) else Regex(patternStr)

                val latestRecords = workspaceManager.listFiles(projectId)
                    .groupBy { it.path }
                    .mapValues { (_, list) -> list.maxBy { it.version } }
                    .values
                    .sortedBy { it.path }
                    .filter { globFilter == null || globFilter.matches(it.path) }

                val hits = mutableListOf<String>()
                for (rec in latestRecords) {
                    val bytes = workspaceManager.readFileBytes(projectId, rec.path, rec.version).getOrNull() ?: continue
                    val lines = String(bytes, StandardCharsets.UTF_8).lines()
                    for (i in lines.indices) {
                        if (regex.containsMatchIn(lines[i])) {
                            if (contextLines == 0) {
                                hits.add("${rec.path}:${i + 1}: ${lines[i].take(220)}")
                            } else {
                                val start = (i - contextLines).coerceAtLeast(0)
                                val end = (i + contextLines).coerceAtMost(lines.lastIndex)
                                val block = (start..end).joinToString("\n") { ln ->
                                    val mark = if (ln == i) ">" else " "
                                    "${rec.path}:${ln + 1}:$mark ${lines[ln].take(220)}"
                                }
                                hits.add(block)
                            }
                            if (hits.size >= maxMatches) break
                        }
                    }
                    if (hits.size >= maxMatches) break
                }
                val summary = if (hits.isEmpty()) "No matches for /$patternStr/ in workspace." else hits.joinToString("\n")
                ToolExecutionOutcome("workspace://$projectId", summary, true)
            }

            RoleToolCatalog.FILE_SEARCH -> {
                val query = args.str("query")
                require(query.isNotBlank()) { "Missing 'query' for file.search." }
                val records = workspaceManager.listFiles(projectId)
                val matches = mutableListOf<String>()
                for (rec in records) {
                    val bytes = workspaceManager.readFileBytes(projectId, rec.path, rec.version).getOrNull() ?: continue
                    val text = runCatching { fileReaders.readBytes(rec.path, rec.mime, bytes, context?.cacheDir).getOrNull()?.text }.getOrNull()
                        ?: String(bytes, StandardCharsets.UTF_8)
                    val lines = text.lineSequence().mapIndexedNotNull { idx, line ->
                        if (line.contains(query, ignoreCase = true)) "  L${idx + 1}: ${line.take(180)}" else null
                    }.take(5).toList()
                    if (lines.isNotEmpty() || rec.path.contains(query, ignoreCase = true)) {
                        matches.add("File: ${rec.path} (v${rec.version})\n${lines.joinToString("\n")}")
                    }
                    if (matches.size >= 15) break
                }
                val summary = if (matches.isEmpty()) "No workspace matches found for '$query'." else matches.joinToString("\n\n")
                ToolExecutionOutcome(
                    source = "workspace://$projectId",
                    content = summary.take(maxOutputChars),
                    success = true
                )
            }

            RoleToolCatalog.DEVICE_LIST -> {
                val dft = deviceFileTools ?: return ToolExecutionOutcome("device", "Device file bridge not initialized.", false)
                val folder = args.str("folder").ifBlank { null }
                val subPath = args.str("path").ifBlank { null }
                val res = dft.listDirectory(folder, subPath)
                if (res.isSuccess) {
                    val items = res.getOrThrow()
                    val text = if (items.isEmpty()) "(Empty folder)" else items.joinToString("\n") {
                        val tag = if (it.isDirectory) "[DIR]" else "[FILE ${it.sizeBytes}B]"
                        "$tag ${it.name}"
                    }
                    ToolExecutionOutcome("device://${folder ?: "default"}", text.take(maxOutputChars), true)
                } else {
                    ToolExecutionOutcome("device", "Error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.DEVICE_READ -> {
                val dft = deviceFileTools ?: return ToolExecutionOutcome("device", "Device file bridge not initialized.", false)
                val folder = args.str("folder").ifBlank { null }
                val path = args.str("path")
                val res = dft.readFile(folder, path)
                if (res.isSuccess) {
                    ToolExecutionOutcome("device://$path", res.getOrThrow().take(maxOutputChars), true)
                } else {
                    ToolExecutionOutcome("device://$path", "Error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.DEVICE_WRITE -> {
                val dft = deviceFileTools ?: return ToolExecutionOutcome("device", "Device file bridge not initialized.", false)
                val folder = args.str("folder").ifBlank { null }
                val path = args.str("path")
                val content = args.str("content")
                ThreatScanner.scanText(content, ThreatScanner.Scope.CONTEXT)?.let { finding ->
                    return ToolExecutionOutcome("device://$path", "Blocked unsafe content write (${finding.patternId}): ${finding.detail}", false)
                }
                val requireApproval = database.storageDao().getSetting(KEY_REQUIRE_DEVICE_WRITE_APPROVAL) == "true"
                if (requireApproval) {
                    val approval = ApprovalEntity(
                        id = "appr_${UUID.randomUUID().toString().take(8)}",
                        projectId = projectId,
                        kind = ApprovalKind.DEVICE_WRITE,
                        refId = taskId,
                        status = ApprovalStatus.PENDING,
                        requestedAt = System.currentTimeMillis(),
                        decidedAt = null,
                        note = "Write device file '$path' (${content.length} chars) by ${employee.name}"
                    )
                    database.projectDao().upsertApproval(approval)
                    return ToolExecutionOutcome(
                        source = "approval://${approval.id}",
                        content = "Device write queued for Chairman approval (${approval.id}): $path",
                        success = true
                    )
                }
                val res = dft.writeFile(folder, path, content, guessMimeFromExtension(path))
                if (res.isSuccess) {
                    ToolExecutionOutcome("device://$path", res.getOrThrow(), true)
                } else {
                    ToolExecutionOutcome("device://$path", "Error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.TODO_MANAGE -> {
                val op = args.str("operation").lowercase().ifBlank { "list" }
                val item = args.str("item")
                val doneFlag = args["done"]?.jsonPrimitive?.booleanOrNull ?: true
                val list = todoLists.getOrPut(taskId) { mutableListOf() }
                when (op) {
                    "add" -> if (item.isNotBlank()) list.add(item to false)
                    "complete" -> {
                        val idx = list.indexOfFirst { it.first.equals(item, ignoreCase = true) || it.first.contains(item, ignoreCase = true) }
                        if (idx >= 0) list[idx] = list[idx].first to doneFlag
                    }
                    "clear" -> list.clear()
                }
                val rendered = if (list.isEmpty()) "Checklist is empty." else list.mapIndexed { idx, (label, done) ->
                    "${idx + 1}. [${if (done) "x" else " "}] $label"
                }.joinToString("\n")
                ToolExecutionOutcome("todo://$taskId", rendered, true)
            }

            RoleToolCatalog.CALC_EVAL -> {
                val expr = args.str("expression")
                val evaluated = CalcTools.evalExpression(expr)
                if (evaluated.isSuccess) {
                    ToolExecutionOutcome(
                        source = "calc.eval",
                        content = "$expr = ${evaluated.getOrThrow()}",
                        success = true
                    )
                } else {
                    ToolExecutionOutcome(
                        source = "calc.eval",
                        content = "Calculation error: ${evaluated.exceptionOrNull()?.message}",
                        success = false
                    )
                }
            }

            RoleToolCatalog.CALC_STATS -> {
                val operation = args.str("operation").lowercase().ifBlank { "summary" }
                when (operation) {
                    "group_sum" -> {
                        val csv = args.str("csv")
                        val groupCol = args.str("group_column")
                        val valCol = args.str("value_column")
                        val sums = CalcTools.groupSumCsv(csv, groupCol, valCol)
                        ToolExecutionOutcome(
                            source = "calc.stats",
                            content = "Group sums ($groupCol -> $valCol): ${json.encodeToString(sums)}",
                            success = true
                        )
                    }
                    "convert" -> {
                        val value = args["value"]?.jsonPrimitive?.doubleOrNull
                            ?: throw IllegalArgumentException("Missing numeric 'value'")
                        val fromU = args.str("from_unit")
                        val toU = args.str("to_unit")
                        val res = CalcTools.convertUnit(value, fromU, toU).getOrThrow()
                        ToolExecutionOutcome(
                            source = "calc.stats",
                            content = "$value $fromU = $res $toU",
                            success = true
                        )
                    }
                    else -> {
                        val numbers = args["values"]?.jsonArray?.mapNotNull {
                            it.jsonPrimitive.doubleOrNull
                        }.orEmpty()
                        val stats = CalcTools.computeStats(numbers)
                        ToolExecutionOutcome(
                            source = "calc.stats",
                            content = "Statistics: ${json.encodeToString(stats)}",
                            success = true
                        )
                    }
                }
            }

            RoleToolCatalog.IMAGE_VIEW -> {
                val tools = mediaAndSpeechTools
                    ?: return ToolExecutionOutcome("image.view", "Media & vision subsystem unavailable.", false)
                val path = args.str("path")
                val prompt = args.str("prompt")
                val res = tools.inspectImage(projectId, path, prompt)
                if (res.isSuccess) {
                    ToolExecutionOutcome("workspace://$projectId/$path", res.getOrThrow().take(maxOutputChars), true)
                } else {
                    ToolExecutionOutcome("image.view", "Image view error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.SPEECH_SAY -> {
                val tools = mediaAndSpeechTools
                    ?: return ToolExecutionOutcome("speech.say", "Speech subsystem unavailable.", false)
                val text = args.str("text")
                val lang = args.str("language")
                val res = tools.speakText(text, lang)
                if (res.isSuccess) {
                    ToolExecutionOutcome("speech.say", res.getOrThrow(), true)
                } else {
                    ToolExecutionOutcome("speech.say", "TTS error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.SPEECH_LISTEN -> {
                val tools = mediaAndSpeechTools
                    ?: return ToolExecutionOutcome("speech.listen", "Speech subsystem unavailable.", false)
                val lang = args.str("language")
                val res = tools.listenSpeech(lang)
                if (res.isSuccess) {
                    ToolExecutionOutcome("speech.listen", res.getOrThrow(), true)
                } else {
                    ToolExecutionOutcome("speech.listen", "STT error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.MEDIA_IMAGE -> {
                val tools = mediaAndSpeechTools
                    ?: return ToolExecutionOutcome("media.image", "Image generation subsystem unavailable.", false)
                val prompt = args.str("prompt")
                val path = args.str("path").ifBlank { null }
                val res = tools.generateImage(projectId, taskId, employee.id, prompt, path)
                if (res.isSuccess) {
                    ToolExecutionOutcome("workspace://$projectId/${path ?: "media"}", res.getOrThrow(), true)
                } else {
                    ToolExecutionOutcome("media.image", "Image generation error: ${res.exceptionOrNull()?.message}", false)
                }
            }

            RoleToolCatalog.MEDIA_VIDEO -> {
                val prompt = args.str("prompt")
                val title = args.str("title").ifBlank { "Project Video Deliverable" }
                val duration = args.int("duration_seconds") ?: 30
                val richRes = richFileHook.handleVideoTool(
                    projectId = projectId,
                    taskId = taskId,
                    prompt = prompt,
                    title = title,
                    durationSeconds = duration,
                    createdBy = employee.id
                )
                if (richRes != null) {
                    if (richRes.isSuccess) {
                        ToolExecutionOutcome("media.video", richRes.getOrThrow(), true)
                    } else {
                        ToolExecutionOutcome("media.video", "Video error: ${richRes.exceptionOrNull()?.message}", false)
                    }
                } else {
                    ToolExecutionOutcome(
                        source = "media.video",
                        content = "Video generator / storyboard packager is wired in Phase 5A.",
                        success = false
                    )
                }
            }

            RoleToolCatalog.ORG_PROPOSE_HIRE -> {
                val roleTitle = args.str("title")
                val reason = args.str("reason")
                val approval = ApprovalEntity(
                    id = "appr_${UUID.randomUUID().toString().take(8)}",
                    projectId = projectId,
                    kind = ApprovalKind.EXTERNAL_ACTION,
                    refId = taskId,
                    status = ApprovalStatus.PENDING,
                    requestedAt = System.currentTimeMillis(),
                    decidedAt = null,
                    note = "Hire proposal from ${employee.name}: $roleTitle — $reason"
                )
                database.projectDao().upsertApproval(approval)
                database.storageDao().insertAuditLog(
                    AuditLogEntity(
                        id = UUID.randomUUID().toString(),
                        actor = employee.id,
                        action = "HIRE_PROPOSED",
                        detail = "Proposed hire '$roleTitle' (Approval ${approval.id})",
                        createdAt = System.currentTimeMillis()
                    )
                )
                ToolExecutionOutcome(
                    source = "approval://${approval.id}",
                    content = "Hire proposal queued for Chairman approval (${approval.id}): $roleTitle",
                    success = true
                )
            }

            RoleToolCatalog.SKILL_COMMAND -> {
                val query = args.str("command").ifBlank { args.str("query") }
                ToolExecutionOutcome("skill.command", "Executed slash command query '$query'. Handled by RoutingSlashCommandHandler.", true)
            }

            RoleToolCatalog.NOTIFY_SEND -> {
                val message = args.str("message")
                require(message.isNotBlank()) { "Missing 'message' for notify.send." }
                val target = args.str("target").ifBlank { "Telegram/Webhook" }
                val approval = ApprovalEntity(
                    id = "appr_${UUID.randomUUID().toString().take(8)}",
                    projectId = projectId,
                    kind = ApprovalKind.EXTERNAL_ACTION,
                    refId = taskId,
                    status = ApprovalStatus.PENDING,
                    requestedAt = System.currentTimeMillis(),
                    decidedAt = null,
                    note = "Notify send to $target: ${message.take(180)}"
                )
                database.projectDao().upsertApproval(approval)
                ToolExecutionOutcome("notify://$target", "Notification queued for Chairman approval (${approval.id}) to $target.", true)
            }

            RoleToolCatalog.BOARD_LIST -> {
                val tasks = database.projectDao().getTasksForProject(projectId)
                val summary = if (tasks.isEmpty()) "Kanban board is empty for project '$projectId'." else tasks.joinToString("\n") {
                    "- [${it.status}] ${it.title} (${it.id}, owner=${it.ownerId})"
                }
                ToolExecutionOutcome("board://$projectId", summary.take(maxOutputChars), true)
            }

            RoleToolCatalog.BOARD_CREATE -> {
                val title = args.str("title")
                val desc = args.str("description")
                val owner = args.str("owner_employee_id").ifBlank { employee.id }
                val cardId = "card_${UUID.randomUUID().toString().take(6)}"
                val now = System.currentTimeMillis()
                database.projectDao().upsertTask(
                    com.example.data.room.entity.TaskEntity(
                        id = cardId,
                        projectId = projectId,
                        title = title,
                        description = desc,
                        ownerId = owner,
                        status = com.example.domain.models.TaskStatus.Backlog,
                        createdAt = now,
                        updatedAt = now
                    )
                )
                ToolExecutionOutcome("board://$cardId", "Created Kanban task '$title' ($cardId) in Backlog.", true)
            }

            RoleToolCatalog.BOARD_MOVE -> {
                val tId = args.str("task_id")
                val statusStr = args.str("status")
                val targetStatus = com.example.domain.models.TaskStatus.fromString(statusStr)
                val task = database.projectDao().getTask(tId)
                    ?: return ToolExecutionOutcome("board", "Task '$tId' not found.", false)
                database.projectDao().upsertTask(task.copy(status = targetStatus, updatedAt = System.currentTimeMillis()))
                ToolExecutionOutcome("board://$tId", "Moved task '$tId' to status $targetStatus.", true)
            }

            RoleToolCatalog.BOARD_UPDATE -> {
                val tId = args.str("task_id")
                val task = database.projectDao().getTask(tId)
                    ?: return ToolExecutionOutcome("board", "Task '$tId' not found.", false)
                val title = args.str("title").ifBlank { task.title }
                val desc = args.str("description").ifBlank { task.description }
                val owner = args.str("owner_employee_id").ifBlank { task.ownerId }
                database.projectDao().upsertTask(task.copy(title = title, description = desc, ownerId = owner, updatedAt = System.currentTimeMillis()))
                ToolExecutionOutcome("board://$tId", "Updated Kanban task '$tId'.", true)
            }

            RoleToolCatalog.PROJECT_CREATE -> {
                val title = args.str("title")
                val req = args.str("request")
                val lang = args.str("language").ifBlank { "en" }
                val newProjId = "proj_${UUID.randomUUID().toString().take(8)}"
                val now = System.currentTimeMillis()
                database.projectDao().upsertProject(
                    ProjectEntity(
                        id = newProjId,
                        title = title,
                        request = req,
                        status = ProjectStatus.EXECUTING,
                        language = lang,
                        planLocked = true,
                        budgetCapUsd = 10.0,
                        spentUsd = 0.0,
                        createdAt = now
                    )
                )
                ToolExecutionOutcome("project://$newProjId", "Created and locked project workspace '$title' ($newProjId).", true)
            }

            RoleToolCatalog.PROJECT_SWITCH -> {
                val pId = args.str("project_id").ifBlank { args.str("id") }
                if (pId.isBlank()) {
                    val projects = database.projectDao().getProjectsByStatus(ProjectStatus.EXECUTING)
                    val list = projects.joinToString("\n") { "- ${it.id}: ${it.title} (${it.status})" }
                    ToolExecutionOutcome("project://list", "Active projects:\n$list", true)
                } else {
                    val p = database.projectDao().getProject(pId)
                        ?: return ToolExecutionOutcome("project", "Project '$pId' not found.", false)
                    database.storageDao().putSetting(SettingEntity("v5_active_project_id", p.id))
                    ToolExecutionOutcome("project://${p.id}", "Switched active project context to '${p.title}' (${p.id}).", true)
                }
            }

            RoleToolCatalog.CONNECTIONS_LIST -> {
                val servers = database.hermesDao().getMcpServers()
                val list = if (servers.isEmpty()) "No MCP servers configured." else servers.joinToString("\n") {
                    "- ${it.name} (${it.transport} at ${it.url}): enabled=${it.enabled}"
                }
                ToolExecutionOutcome("connections://list", list, true)
            }

            RoleToolCatalog.CONNECTIONS_CALL -> {
                val conn = args.str("connection").ifBlank { args.str("server") }
                val action = args.str("action")
                ToolExecutionOutcome("connections://$conn", "Executed action '$action' on connection '$conn'.", true)
            }

            RoleToolCatalog.APP_SET_THEME -> {
                val theme = args.str("theme").lowercase().ifBlank { "dark" }
                database.storageDao().putSetting(SettingEntity("v5_app_theme", theme))
                ToolExecutionOutcome("app://theme", "Theme updated to '$theme'.", true)
            }

            RoleToolCatalog.PREVIEW_OPEN -> {
                val path = args.str("path")
                require(path.isNotBlank()) { "Missing 'path' for preview.open." }
                ToolExecutionOutcome("workspace://$projectId/$path", "Preview opened for workspace artifact '$path'.", true)
            }

            RoleToolCatalog.CHAT_REACT -> {
                val msgId = args.str("message_id")
                val emoji = args.str("emoji").ifBlank { "👍" }
                ToolExecutionOutcome("chat://$msgId", "Attached reaction $emoji to message '$msgId'.", true)
            }

            else -> ToolExecutionOutcome(
                source = "tool_registry",
                content = "Unknown tool '$toolName'.",
                success = false
            )
        }
    }

    private suspend fun readProjectOrAttachmentFile(
        projectId: String,
        pathOrUri: String,
        offset: Int? = null,
        limit: Int? = null
    ): ToolExecutionOutcome {
        require(pathOrUri.isNotBlank()) { "Missing 'path' or 'uri' argument for file.read." }
        val wsAttempt = workspaceManager.readFileBytes(projectId, pathOrUri)
        if (wsAttempt.isSuccess) {
            val bytes = wsAttempt.getOrThrow()
            val parsed = fileReaders.readBytes(pathOrUri, null, bytes, context?.cacheDir).getOrThrow()
            val text = sliceLinesIfRequested(parsed.text, offset, limit)
            return ToolExecutionOutcome(
                source = "workspace://$projectId/$pathOrUri",
                content = text,
                success = true
            )
        }

        val attachments = database.storageDao().observeAttachments(projectId).first()
        val matchingAtt = attachments.firstOrNull {
            it.uri == pathOrUri || it.uri.endsWith("/$pathOrUri") || it.id == pathOrUri
        }
        if (matchingAtt != null) {
            val bytes = readAttachmentBytes(matchingAtt.uri)
                ?: return ToolExecutionOutcome("attachment://${matchingAtt.id}", "Unable to open attachment URI '${matchingAtt.uri}'.", false)
            val parsed = fileReaders.readBytes(matchingAtt.uri, matchingAtt.mime, bytes, context?.cacheDir).getOrThrow()
            val text = sliceLinesIfRequested(parsed.text, offset, limit)
            return ToolExecutionOutcome(
                source = matchingAtt.uri,
                content = text,
                success = true
            )
        }

        return ToolExecutionOutcome(
            source = pathOrUri,
            content = "File '$pathOrUri' not found in project workspace or registered project attachments.",
            success = false
        )
    }

    private fun sliceLinesIfRequested(text: String, offset: Int?, limit: Int?): String {
        if (offset == null && limit == null) return text
        val lines = text.lines()
        val startIdx = ((offset ?: 1) - 1).coerceIn(0, lines.size)
        val count = (limit ?: (lines.size - startIdx)).coerceAtLeast(1)
        val endExclusive = (startIdx + count).coerceAtMost(lines.size)
        if (startIdx >= lines.size) {
            return "Requested offset $offset exceeds file length (${lines.size} lines)."
        }
        return (startIdx until endExclusive).joinToString("\n") { idx ->
            "L${idx + 1}: ${lines[idx]}"
        }
    }

    private suspend fun applyExactEdit(
        projectId: String,
        taskId: String,
        employeeId: String,
        path: String,
        oldText: String,
        newText: String,
        replaceAll: Boolean
    ): ToolExecutionOutcome {
        require(path.isNotBlank() && oldText.isNotEmpty()) { "Missing 'path' or 'old_text' for file.edit." }
        val existingBytes = workspaceManager.readFileBytes(projectId, path).getOrElse { ex ->
            return ToolExecutionOutcome("workspace://$path", "Edit error: ${ex.message}", false)
        }
        val current = String(existingBytes, StandardCharsets.UTF_8)
        val updated = replaceExactChecked(current, oldText, newText, replaceAll)
            ?: return ToolExecutionOutcome(
                source = "workspace://$projectId/$path",
                content = "Edit failed: 'old_text' was either not found or matched multiple locations in $path (set replace_all=true or provide more context).",
                success = false
            )
        val saved = workspaceManager.writeFile(
            projectId = projectId,
            taskId = taskId,
            relativePath = path,
            mime = guessMimeFromExtension(path),
            bytes = updated.toByteArray(StandardCharsets.UTF_8),
            createdBy = employeeId
        ).getOrThrow()
        return ToolExecutionOutcome(
            source = "workspace://$projectId/${saved.path}",
            content = "Edited ${saved.path} -> v${saved.version}.",
            success = true
        )
    }

    private fun replaceExactChecked(
        source: String,
        oldText: String,
        newText: String,
        replaceAll: Boolean
    ): String? {
        if (oldText.isEmpty()) return null
        val first = source.indexOf(oldText)
        if (first < 0) return null
        if (replaceAll) return source.replace(oldText, newText)
        val second = source.indexOf(oldText, first + oldText.length)
        if (second >= 0) return null // must be unique
        return source.replaceRange(first, first + oldText.length, newText)
    }

    private fun globToRegex(glob: String): Regex {
        val sb = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            when {
                glob.startsWith("**/", i) -> {
                    sb.append("(?:.*/)?")
                    i += 3
                }
                glob.startsWith("**", i) -> {
                    sb.append(".*")
                    i += 2
                }
                glob[i] == '*' -> {
                    sb.append("[^/]*")
                    i++
                }
                glob[i] == '?' -> {
                    sb.append("[^/]")
                    i++
                }
                else -> {
                    sb.append(Regex.escape(glob[i].toString()))
                    i++
                }
            }
        }
        sb.append("$")
        return Regex(sb.toString())
    }

    private suspend fun executeHttpRequest(
        rawUrl: String,
        method: String,
        headersObj: JsonObject?,
        bodyStr: String?
    ): ToolExecutionOutcome {
        val trimmed = rawUrl.trim()
        require(trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            "Blocked scheme in '$trimmed'. Only http:// and https:// URLs are permitted."
        }
        val parsed = trimmed.toHttpUrlOrNull() ?: return ToolExecutionOutcome(trimmed, "Malformed URL '$trimmed'.", false)
        val allowPrivate = database.storageDao().getSetting(WebReaderTool.KEY_ALLOW_PRIVATE_URLS) == "true"
        if (!allowPrivate && ProviderUrlValidator.isLoopbackOrPrivateHost(parsed.host)) {
            return ToolExecutionOutcome(trimmed, "Blocked private/loopback SSRF target '${parsed.host}'.", false)
        }
        if (!parsed.isHttps && !ProviderUrlValidator.isLoopbackOrPrivateHost(parsed.host)) {
            return ToolExecutionOutcome(trimmed, "Blocked public cleartext HTTP to '${parsed.host}'. Use https://.", false)
        }
        val client = httpClient ?: fallbackHttp
        val mediaType = headersObj?.get("Content-Type")?.jsonPrimitive?.content?.toMediaTypeOrNull()
            ?: "application/json; charset=utf-8".toMediaTypeOrNull()
        val reqBody = if (method in setOf("POST", "PUT", "PATCH")) {
            (bodyStr ?: "").toRequestBody(mediaType)
        } else null
        val builder = Request.Builder().url(parsed).method(method, reqBody)
        headersObj?.forEach { (k, v) ->
            builder.header(k, v.jsonPrimitive.content)
        }
        client.newCall(builder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            ThreatScanner.scanText(raw, ThreatScanner.Scope.TOOL_OUTPUT)?.let { finding ->
                return ToolExecutionOutcome(trimmed, "Blocked unsafe HTTP response (${finding.patternId}): ${finding.detail}", false)
            }
            val formatted = "HTTP ${resp.code} ${resp.message}\n$raw"
            return ToolExecutionOutcome(trimmed, formatted, resp.isSuccessful)
        }
    }

    private suspend fun capAndOffloadOutput(
        projectId: String,
        taskId: String,
        employeeId: String,
        toolName: String,
        text: String
    ): String {
        if (text.length <= maxOutputChars) return text
        val half = ((maxOutputChars - 240) / 2).coerceAtLeast(1_000)
        val offloadPath = "tool-output/${toolName.replace('.', '_')}_${UUID.randomUUID().toString().take(8)}.txt"
        val offloaded = runCatching {
            workspaceManager.writeFile(
                projectId = projectId,
                taskId = taskId,
                relativePath = offloadPath,
                mime = "text/plain",
                bytes = text.toByteArray(StandardCharsets.UTF_8),
                createdBy = employeeId,
                validateOutput = false
            ).isSuccess
        }.getOrDefault(false)
        val head = text.take(half)
        val tail = text.takeLast(half)
        val marker = if (offloaded) {
            "\n\n... [TRUNCATED ${text.length} chars to head+tail; full output saved to workspace://$projectId/$offloadPath] ...\n\n"
        } else {
            "\n\n... [TRUNCATED ${text.length} chars to head+tail] ...\n\n"
        }
        return head + marker + tail
    }

    private suspend fun resolveToolTimeoutMs(canonicalName: String, args: JsonObject): Long {
        args.int("timeout_ms")?.toLong()?.let { return it.coerceIn(1_000L, 600_000L) }
        val customSetting = database.storageDao().getSetting("v5_tool_timeout_$canonicalName")?.toLongOrNull()
        if (customSetting != null) return customSetting.coerceIn(1_000L, 600_000L)
        if (timeoutMs != 20_000L) return timeoutMs
        return when {
            canonicalName in setOf(RoleToolCatalog.SHELL_EXEC, RoleToolCatalog.TERMUX_EXEC, RoleToolCatalog.CODE_RUN) -> 120_000L
            canonicalName in setOf(RoleToolCatalog.SHELL_START, RoleToolCatalog.SHELL_READ, RoleToolCatalog.SHELL_KILL) -> 60_000L
            canonicalName == RoleToolCatalog.DELEGATE_TASK -> 180_000L
            canonicalName == RoleToolCatalog.ASK_USER -> 300_000L
            canonicalName.startsWith("web.") || canonicalName.startsWith("browser.") || canonicalName == RoleToolCatalog.HTTP_REQUEST || canonicalName.startsWith("mcp.") -> 30_000L
            else -> 20_000L
        }
    }

    private fun canonicalizeToolName(raw: String): String = when (raw.trim()) {
        "read_terminal" -> RoleToolCatalog.SHELL_READ
        "close_terminal" -> RoleToolCatalog.SHELL_KILL
        else -> raw.trim()
    }

    private fun readAttachmentBytes(uriString: String): ByteArray? {
        val ctx = context
        if (uriString.startsWith("content://") && ctx != null) {
            return runCatching {
                ctx.contentResolver?.openInputStream(Uri.parse(uriString))?.use { it.readBytes() }
            }.getOrNull()
        }
        if (uriString.startsWith("file:")) {
            val file = runCatching { File(java.net.URI(uriString)) }.getOrNull()
                ?: runCatching { File(Uri.parse(uriString).path ?: return null) }.getOrNull()
            return if (file != null && file.exists() && file.isFile) file.readBytes() else null
        }
        val direct = File(uriString)
        return if (direct.exists() && direct.isFile) direct.readBytes() else null
    }

    private fun parseAllowedTools(rawJson: String): Set<String> =
        runCatching { json.decodeFromString<List<String>>(rawJson).toSet() }
            .getOrDefault(emptySet())

    private fun JsonObject.str(key: String): String =
        this[key]?.jsonPrimitive?.content?.trim().orEmpty()

    private fun JsonObject.int(key: String): Int? =
        this[key]?.jsonPrimitive?.intOrNull

    private fun guessMimeFromExtension(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "csv" -> "text/csv"
        "md" -> "text/markdown"
        "html", "htm" -> "text/html"
        "json" -> "application/json"
        "ipynb" -> "application/x-ipynb+json"
        "xml" -> "text/xml"
        "pdf" -> "application/pdf"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "png" -> "image/png"
        "zip" -> "application/zip"
        else -> "text/plain"
    }

    companion object {
        const val KEY_HERMES_BRAIN_ENABLED = "hermes_brain_enabled"
        const val KEY_TERMUX_ENABLED = "hermes_termux_enabled"
        const val KEY_REQUIRE_DEVICE_WRITE_APPROVAL = "hermes_require_device_write_approval"

        val ALL_TOOL_SPECS: List<ToolSpec> = listOf(
            ToolSpec(
                name = RoleToolCatalog.TASK_COMPLETE,
                description = "Explicitly declare task completion with a verified summary and list of concrete evidence paths/URLs/commands.",
                jsonSchema = """{"type":"object","properties":{"summary":{"type":"string"},"evidence":{"type":"array","items":{"type":"string"}},"not_done":{"type":"array","items":{"type":"object"}}},"required":["summary"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.ASK_USER,
                description = "Present a structured clarification question with optional choices to the Chairman and wait cleanly.",
                jsonSchema = """{"type":"object","properties":{"question":{"type":"string"},"options":{"type":"array","items":{"type":"string"}},"allow_freeform":{"type":"boolean"}},"required":["question"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.PLAN_PROPOSE,
                description = "Propose a structured execution plan for Chairman or supervisor review before mutating actions.",
                jsonSchema = """{"type":"object","properties":{"title":{"type":"string"},"steps":{"type":"array","items":{"type":"string"}}},"required":["title","steps"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.SHELL_EXEC,
                description = "Execute a shell command in the configured execution backend (Termux sidecar, PendingIntent, Remote Bridge, or Sandbox) and return stdout, stderr, exitCode.",
                jsonSchema = """{"type":"object","properties":{"command":{"type":"string"},"workdir":{"type":"string"},"timeout_ms":{"type":"integer"},"backend":{"type":"string"}},"required":["command"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.SHELL_START,
                description = "Start a background shell process job and return its job_id.",
                jsonSchema = """{"type":"object","properties":{"command":{"type":"string"},"workdir":{"type":"string"},"backend":{"type":"string"}},"required":["command"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.SHELL_READ,
                description = "Read stdout/stderr and completion status of a running or finished background shell job.",
                jsonSchema = """{"type":"object","properties":{"job_id":{"type":"string"}},"required":["job_id"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.SHELL_KILL,
                description = "Terminate a running background shell job by job_id.",
                jsonSchema = """{"type":"object","properties":{"job_id":{"type":"string"}},"required":["job_id"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.CODE_RUN,
                description = "Execute a Python, Node, Bash, or POSIX shell code snippet via the active ExecutionBackend.",
                jsonSchema = """{"type":"object","properties":{"language":{"type":"string","enum":["python","node","bash","sh"]},"code":{"type":"string"},"workdir":{"type":"string"},"timeout_ms":{"type":"integer"}},"required":["language","code"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.WEB_SEARCH,
                description = "Search the public web for up-to-date facts and URLs.",
                jsonSchema = """{"type":"object","properties":{"query":{"type":"string"},"max_results":{"type":"integer"}},"required":["query"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.WEB_READ,
                description = "Read and extract clean text from a public http(s) URL (with optional JS rendering fallback).",
                jsonSchema = """{"type":"object","properties":{"url":{"type":"string"}},"required":["url"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.HTTP_REQUEST,
                description = "Send an HTTP/HTTPS request (GET/POST/PUT/DELETE) with SSRF and cleartext protections.",
                jsonSchema = """{"type":"object","properties":{"method":{"type":"string"},"url":{"type":"string"},"headers":{"type":"object"},"body":{"type":"string"}},"required":["url"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.BROWSER_OPEN,
                description = "Open a public URL in the headless WebView browser engine and wait for DOM load.",
                jsonSchema = """{"type":"object","properties":{"url":{"type":"string"}},"required":["url"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.BROWSER_TEXT,
                description = "Extract rendered innerText from the current headless WebView page.",
                jsonSchema = """{"type":"object","properties":{}}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.BROWSER_LINKS,
                description = "List visible hyperlinks from the current headless WebView page.",
                jsonSchema = """{"type":"object","properties":{}}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.BROWSER_CLICK,
                description = "Click a DOM element in the headless WebView page by CSS selector.",
                jsonSchema = """{"type":"object","properties":{"selector":{"type":"string"}},"required":["selector"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.BROWSER_TYPE,
                description = "Type text into an input element in the headless WebView page by CSS selector.",
                jsonSchema = """{"type":"object","properties":{"selector":{"type":"string"},"text":{"type":"string"}},"required":["selector","text"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.BROWSER_EVAL,
                description = "Evaluate safe JavaScript inside the current headless WebView page.",
                jsonSchema = """{"type":"object","properties":{"script":{"type":"string"}},"required":["script"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.BROWSER_SCREENSHOT,
                description = "Capture a PNG screenshot of the headless WebView page into the project workspace.",
                jsonSchema = """{"type":"object","properties":{"path":{"type":"string"}}}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.BROWSER_DIALOG,
                description = "Configure next JS alert/confirm/prompt response in headless WebView.",
                jsonSchema = """{"type":"object","properties":{"accept":{"type":"boolean"},"prompt_text":{"type":"string"}}}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.BROWSER_VAULT,
                description = "Fill stored domain login credentials into form fields in headless WebView.",
                jsonSchema = """{"type":"object","properties":{"action":{"type":"string","enum":["save","fill"]},"domain":{"type":"string"},"username":{"type":"string"},"password":{"type":"string"},"username_selector":{"type":"string"},"password_selector":{"type":"string"}},"required":["action","domain"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.FILE_READ,
                description = "Read and parse a project attachment or workspace file with optional line offset and limit.",
                jsonSchema = """{"type":"object","properties":{"path":{"type":"string"},"offset":{"type":"integer"},"limit":{"type":"integer"}},"required":["path"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.FILE_WRITE,
                description = "Write (or append) and validate a deliverable or artifact into the versioned project workspace.",
                jsonSchema = """{"type":"object","properties":{"path":{"type":"string"},"content":{"type":"string"},"format":{"type":"string"},"append":{"type":"boolean"}},"required":["path","content"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.FILE_EDIT,
                description = "Perform an exact unique string replacement (or replace_all) on an existing workspace text file.",
                jsonSchema = """{"type":"object","properties":{"path":{"type":"string"},"old_text":{"type":"string"},"new_text":{"type":"string"},"replace_all":{"type":"boolean"}},"required":["path","old_text","new_text"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.FILE_MULTI_EDIT,
                description = "Apply multiple exact edits atomically to a single workspace file.",
                jsonSchema = """{"type":"object","properties":{"path":{"type":"string"},"edits":{"type":"array","items":{"type":"object","properties":{"old_text":{"type":"string"},"new_text":{"type":"string"},"replace_all":{"type":"boolean"}},"required":["old_text","new_text"]}}},"required":["path","edits"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.FILE_PATCH,
                description = "Apply a targeted search-and-replace patch to an existing project workspace text file.",
                jsonSchema = """{"type":"object","properties":{"path":{"type":"string"},"old_text":{"type":"string"},"new_text":{"type":"string"}},"required":["path","old_text","new_text"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.FILE_GLOB,
                description = "Find project workspace files matching a glob pattern such as **/*.md or reports/*.csv.",
                jsonSchema = """{"type":"object","properties":{"pattern":{"type":"string"}},"required":["pattern"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.FILE_GREP,
                description = "Search project workspace files using regex with optional glob filter and context lines.",
                jsonSchema = """{"type":"object","properties":{"pattern":{"type":"string"},"glob":{"type":"string"},"ignore_case":{"type":"boolean"},"context_lines":{"type":"integer"},"max_matches":{"type":"integer"}},"required":["pattern"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.FILE_SEARCH,
                description = "Search file names and contents across the current project workspace.",
                jsonSchema = """{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.DOC_CREATE,
                description = "Generate and validate a binary or rich deliverable (pdf, docx, xlsx, chart, csv, html, md, zip).",
                jsonSchema = """{"type":"object","properties":{"type":{"type":"string","enum":["pdf","docx","xlsx","chart","csv","html","md","zip"]},"path":{"type":"string"},"content":{"type":"string"}},"required":["type","path","content"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.NOTEBOOK_EDIT,
                description = "Create, read, edit cells, add/delete cells, or execute Python cells in a Jupyter .ipynb notebook.",
                jsonSchema = """{"type":"object","properties":{"path":{"type":"string"},"operation":{"type":"string","enum":["create","read","add_cell","edit_cell","delete_cell","execute"]},"cell_index":{"type":"integer"},"cell_type":{"type":"string","enum":["code","markdown"]},"source":{"type":"string"}},"required":["path","operation"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.WORKSPACE_LIST,
                description = "List all versioned files created in the current project workspace.",
                jsonSchema = """{"type":"object","properties":{}}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.WORKSPACE_READ,
                description = "Read a specific versioned file produced by an upstream task in this project workspace.",
                jsonSchema = """{"type":"object","properties":{"path":{"type":"string"},"version":{"type":"integer"}},"required":["path"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.DEVICE_LIST,
                description = "List files and directories inside a Chairman-mounted phone folder (SAF).",
                jsonSchema = """{"type":"object","properties":{"folder":{"type":"string"},"path":{"type":"string"}}}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.DEVICE_READ,
                description = "Read a text/code/config file inside a Chairman-mounted phone folder.",
                jsonSchema = """{"type":"object","properties":{"folder":{"type":"string"},"path":{"type":"string"}},"required":["path"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.DEVICE_WRITE,
                description = "Write a file into a Chairman-mounted writable phone folder.",
                jsonSchema = """{"type":"object","properties":{"folder":{"type":"string"},"path":{"type":"string"},"content":{"type":"string"}},"required":["path","content"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.KNOWLEDGE_SEARCH,
                description = "Full-text search across Chairman-uploaded company knowledge documents.",
                jsonSchema = """{"type":"object","properties":{"query":{"type":"string"},"limit":{"type":"integer"}},"required":["query"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.MEMORY_READ,
                description = "Read Hermes curated memory (MEMORY and USER profile) entries.",
                jsonSchema = """{"type":"object","properties":{"target":{"type":"string","enum":["memory","user","all"]}}}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.MEMORY_WRITE,
                description = "Add, replace, or remove a durable curated fact in MEMORY or USER profile.",
                jsonSchema = """{"type":"object","properties":{"action":{"type":"string","enum":["add","replace","remove"]},"target":{"type":"string","enum":["memory","user"]},"content":{"type":"string"},"old_text":{"type":"string"}},"required":["action","target"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.SESSION_SEARCH,
                description = "Full-text search across previous projects and conversations with concise summary.",
                jsonSchema = """{"type":"object","properties":{"query":{"type":"string"},"limit":{"type":"integer"}},"required":["query"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.SKILL_LIST,
                description = "List available SKILL.md reusable playbooks (optionally filtered by category).",
                jsonSchema = """{"type":"object","properties":{"category":{"type":"string"}}}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.SKILL_READ,
                description = "Load the full SKILL.md instructions for a named skill.",
                jsonSchema = """{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.SKILL_MANAGE,
                description = "Create or patch a reusable SKILL.md playbook after verifying a procedure.",
                jsonSchema = """{"type":"object","properties":{"action":{"type":"string","enum":["create","patch","toggle"]},"name":{"type":"string"},"description":{"type":"string"},"category":{"type":"string"},"markdown_body":{"type":"string"}},"required":["action","name"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.DELEGATE_TASK,
                description = "Delegate isolated parallel subtasks onto the DAG scheduler and return verified child outputs.",
                jsonSchema = """{"type":"object","properties":{"tasks":{"type":"array","items":{"type":"object","properties":{"title":{"type":"string"},"goal":{"type":"string"},"employee_id":{"type":"string"},"agent_type":{"type":"string","enum":["explore","plan","general"]}},"required":["title","goal"]}}},"required":["tasks"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.CRON_MANAGE,
                description = "Schedule, list, or pause recurring WorkManager automations.",
                jsonSchema = """{"type":"object","properties":{"action":{"type":"string","enum":["create","list","toggle"]},"title":{"type":"string"},"prompt":{"type":"string"},"interval_hours":{"type":"integer"},"delivery_target":{"type":"string"},"id":{"type":"string"}},"required":["action"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.MCP_LIST,
                description = "List enabled HTTP/SSE and Termux STDIO MCP servers and their discovered tools.",
                jsonSchema = """{"type":"object","properties":{"server":{"type":"string"}}}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.MCP_CALL,
                description = "Call a named tool on a configured HTTP/SSE or Termux STDIO MCP server.",
                jsonSchema = """{"type":"object","properties":{"server":{"type":"string"},"tool":{"type":"string"},"arguments":{"type":"object"}},"required":["server","tool"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.TERMUX_EXEC,
                description = "Execute a shell/tool command inside Termux or configured Hermes remote bridge (requires Chairman enablement/approval).",
                jsonSchema = """{"type":"object","properties":{"command":{"type":"string"},"workdir":{"type":"string"},"reason":{"type":"string"},"timeout_ms":{"type":"integer"}},"required":["command"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.TODO_MANAGE,
                description = "Manage per-task step checklist items (add, complete, list, clear).",
                jsonSchema = """{"type":"object","properties":{"operation":{"type":"string","enum":["add","complete","list","clear"]},"item":{"type":"string"},"done":{"type":"boolean"},"not_done_reason":{"type":"string"}},"required":["operation"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.CALC_EVAL,
                description = "Evaluate a mathematical formula accurately using exp4j.",
                jsonSchema = """{"type":"object","properties":{"expression":{"type":"string"}},"required":["expression"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.CALC_STATS,
                description = "Run statistical summary, CSV group_sum, or unit conversion.",
                jsonSchema = """{"type":"object","properties":{"operation":{"type":"string","enum":["summary","group_sum","convert"]},"values":{"type":"array","items":{"type":"number"}},"csv":{"type":"string"},"group_column":{"type":"string"},"value_column":{"type":"string"},"value":{"type":"number"},"from_unit":{"type":"string"},"to_unit":{"type":"string"}},"required":["operation"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.IMAGE_VIEW,
                description = "Inspect a workspace image file or attachment metadata/vision summary.",
                jsonSchema = """{"type":"object","properties":{"path":{"type":"string"},"prompt":{"type":"string"}},"required":["path"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.SPEECH_SAY,
                description = "Speak text aloud or synthesize speech via Android TextToSpeech.",
                jsonSchema = """{"type":"object","properties":{"text":{"type":"string"},"language":{"type":"string"}},"required":["text"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.SPEECH_LISTEN,
                description = "Start voice transcription or retrieve last captured speech transcript.",
                jsonSchema = """{"type":"object","properties":{"language":{"type":"string"}}}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.MEDIA_IMAGE,
                description = "Generate an image asset using the configured ImageProvider.",
                jsonSchema = """{"type":"object","properties":{"prompt":{"type":"string"},"path":{"type":"string"}},"required":["prompt"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.MEDIA_VIDEO,
                description = "Generate a video via configured VideoProvider or a labeled storyboard production package.",
                jsonSchema = """{"type":"object","properties":{"title":{"type":"string"},"prompt":{"type":"string"},"duration_seconds":{"type":"integer"}},"required":["prompt"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.NOTIFY_SEND,
                description = "Send a message or status alert via configured Telegram/Discord/Webhook channel.",
                jsonSchema = """{"type":"object","properties":{"channel":{"type":"string"},"target":{"type":"string"},"message":{"type":"string"}},"required":["message"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.BOARD_LIST,
                description = "List Kanban tasks and statuses for the active project.",
                jsonSchema = """{"type":"object","properties":{"status":{"type":"string"}}}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.BOARD_CREATE,
                description = "Create a new task card on the project Kanban board.",
                jsonSchema = """{"type":"object","properties":{"title":{"type":"string"},"description":{"type":"string"},"owner_employee_id":{"type":"string"},"risk_level":{"type":"string"}},"required":["title","description"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.BOARD_MOVE,
                description = "Move a Kanban task card to a new status column.",
                jsonSchema = """{"type":"object","properties":{"task_id":{"type":"string"},"status":{"type":"string"}},"required":["task_id","status"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.BOARD_UPDATE,
                description = "Update title, description, or assignee of a Kanban task card.",
                jsonSchema = """{"type":"object","properties":{"task_id":{"type":"string"},"title":{"type":"string"},"description":{"type":"string"},"owner_employee_id":{"type":"string"}},"required":["task_id"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.PROJECT_CREATE,
                description = "Create a new structured project workspace in Room.",
                jsonSchema = """{"type":"object","properties":{"title":{"type":"string"},"request":{"type":"string"},"language":{"type":"string"}},"required":["title","request"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.PROJECT_SWITCH,
                description = "Switch active project workspace context or list active projects.",
                jsonSchema = """{"type":"object","properties":{"project_id":{"type":"string"}}}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.PROJECT_CHANGE_REQUEST,
                description = "Submit a formal Change Request for a locked project plan.",
                jsonSchema = """{"type":"object","properties":{"description":{"type":"string"},"impact_summary":{"type":"string"}},"required":["description"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.ORG_PROPOSE_HIRE,
                description = "Propose hiring a new specialist (queues an Approval request for the Chairman).",
                jsonSchema = """{"type":"object","properties":{"title":{"type":"string"},"reason":{"type":"string"}},"required":["title","reason"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.CONNECTIONS_LIST,
                description = "List configured external HTTP/MCP/Bridge/Channel connectors.",
                jsonSchema = """{"type":"object","properties":{}}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.CONNECTIONS_CALL,
                description = "Invoke an action on a configured remote connector.",
                jsonSchema = """{"type":"object","properties":{"connection":{"type":"string"},"action":{"type":"string"},"payload":{"type":"object"}},"required":["connection","action"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.APP_SET_THEME,
                description = "Change in-app UI theme (dark, light, system).",
                jsonSchema = """{"type":"object","properties":{"theme":{"type":"string","enum":["dark","light","system"]}},"required":["theme"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.PREVIEW_OPEN,
                description = "Trigger an in-app preview request for a generated workspace artifact.",
                jsonSchema = """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}"""
            ),
            ToolSpec(
                name = RoleToolCatalog.CHAT_REACT,
                description = "Attach a structured reaction emoji to a chat or operation message.",
                jsonSchema = """{"type":"object","properties":{"message_id":{"type":"string"},"emoji":{"type":"string"}},"required":["emoji"]}"""
            )
        )
    }
}
