package com.example.domain.engine

import com.example.data.room.AppDatabase
import com.example.data.room.entity.SettingEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class RuleKind {
    NO_SECRETS_IN_FILES,
    VERIFY_CREATED_FILES,
    VERIFY_COMMANDS_PASSED,
    VERIFY_CITED_URLS,
    REPLY_IN_USER_LANGUAGE,
    COMPLETE_ALL_TODOS,
    STAY_IN_WORKSPACE,
    FORBID_TOOL,
    FORBID_COMMAND,
    FORBID_PATH,
    FORBID_TEXT,
    REQUIRE_TOOL_BEFORE_COMPLETE
}

@Serializable
data class CompiledRule(
    val id: String,
    val title: String,
    val description: String,
    val kind: RuleKind,
    val pattern: String = "",
    val source: String = "builtin", // builtin, company, project
    val enabled: Boolean = true
)

@Serializable
data class RuleToggleState(
    val id: String,
    val enabled: Boolean
)

/**
 * Loads, saves, toggles, and compiles deterministic enforceable rules from
 * COMPANY_RULES.md, per-project PROJECT_RULES.md, and built-in toggle settings (Section 3B/3C).
 */
class CompanyRulesManager(
    private val database: AppDatabase
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    companion object {
        const val KEY_COMPANY_RULES_MD = "v5_company_rules_md"
        const val KEY_PROJECT_RULES_PREFIX = "v5_project_rules_md_"
        const val KEY_RULE_TOGGLES_JSON = "v5_rule_toggles_json"

        val DEFAULT_COMPANY_RULES_MD = """
            # COMPANY_RULES.md
            Binding operational rules enforced by the system HookEngine on every agent turn:
            - Never write API keys, tokens, or private keys into workspace files or responses.
            - Never fabricate file paths, command outputs, exit codes, test passes, or source URLs.
            - Reply in the Chairman's language (Arabic or English).
            - Keep file operations inside the allowed project workspace unless Chairman approval is granted.
            - Finish or explain every todo checklist item before completing a task.
        """.trimIndent()

        fun defaultBuiltInRules(): List<CompiledRule> = listOf(
            CompiledRule(
                id = "no_secrets_in_files",
                title = "No Secrets or Keys in Output",
                description = "Block writing API keys, bearer tokens, or private keys to files or chat.",
                kind = RuleKind.NO_SECRETS_IN_FILES,
                source = "builtin",
                enabled = true
            ),
            CompiledRule(
                id = "verify_created_files",
                title = "Verify Claimed Output Files",
                description = "Every file claimed in completion must exist, be non-empty, and pass validation.",
                kind = RuleKind.VERIFY_CREATED_FILES,
                source = "builtin",
                enabled = true
            ),
            CompiledRule(
                id = "verify_commands_passed",
                title = "Verify Command & Test Claims",
                description = "Every command or test pass claim must match a real command trace with exitCode == 0.",
                kind = RuleKind.VERIFY_COMMANDS_PASSED,
                source = "builtin",
                enabled = true
            ),
            CompiledRule(
                id = "verify_cited_urls",
                title = "Verify Cited Source URLs",
                description = "Cited external URLs must appear in real search/fetch/browser tool trace or user prompt.",
                kind = RuleKind.VERIFY_CITED_URLS,
                source = "builtin",
                enabled = true
            ),
            CompiledRule(
                id = "reply_in_user_language",
                title = "Match Chairman Language",
                description = "Ensure deliverables and replies match the active request language (Arabic/English).",
                kind = RuleKind.REPLY_IN_USER_LANGUAGE,
                source = "builtin",
                enabled = true
            ),
            CompiledRule(
                id = "complete_all_todos",
                title = "Complete Persisted Todos",
                description = "Require all todo.manage items to be marked done or carry a notDoneReason.",
                kind = RuleKind.COMPLETE_ALL_TODOS,
                source = "builtin",
                enabled = true
            ),
            CompiledRule(
                id = "stay_in_workspace",
                title = "Enforce Workspace Boundary",
                description = "Block path traversal or unapproved writes outside the project workspace.",
                kind = RuleKind.STAY_IN_WORKSPACE,
                source = "builtin",
                enabled = true
            )
        )
    }

    suspend fun getCompanyRulesMarkdown(): String =
        database.storageDao().getSetting(KEY_COMPANY_RULES_MD)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_COMPANY_RULES_MD

    suspend fun saveCompanyRulesMarkdown(markdown: String) {
        database.storageDao().putSetting(SettingEntity(KEY_COMPANY_RULES_MD, markdown.trim()))
    }

    suspend fun getProjectRulesMarkdown(projectId: String?): String {
        if (projectId.isNullOrBlank()) return ""
        return database.storageDao().getSetting("$KEY_PROJECT_RULES_PREFIX$projectId").orEmpty()
    }

    suspend fun saveProjectRulesMarkdown(projectId: String, markdown: String) {
        database.storageDao().putSetting(SettingEntity("$KEY_PROJECT_RULES_PREFIX$projectId", markdown.trim()))
    }

    suspend fun getToggleMap(): Map<String, Boolean> {
        val raw = database.storageDao().getSetting(KEY_RULE_TOGGLES_JSON).orEmpty()
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            json.decodeFromString<List<RuleToggleState>>(raw).associate { it.id to it.enabled }
        }.getOrDefault(emptyMap())
    }

    suspend fun setRuleEnabled(ruleId: String, enabled: Boolean) {
        val current = getToggleMap().toMutableMap()
        current[ruleId] = enabled
        val list = current.entries.map { RuleToggleState(it.key, it.value) }
        database.storageDao().putSetting(SettingEntity(KEY_RULE_TOGGLES_JSON, json.encodeToString(list)))
    }

    suspend fun getCompiledRules(projectId: String?): List<CompiledRule> {
        val toggles = getToggleMap()
        val companyMd = getCompanyRulesMarkdown()
        val projectMd = getProjectRulesMarkdown(projectId)

        val rules = mutableListOf<CompiledRule>()
        defaultBuiltInRules().forEach { rule ->
            rules.add(rule.copy(enabled = toggles[rule.id] ?: rule.enabled))
        }
        parseMarkdownDirectives(companyMd, source = "company").forEach { rule ->
            rules.add(rule.copy(enabled = toggles[rule.id] ?: true))
        }
        parseMarkdownDirectives(projectMd, source = "project").forEach { rule ->
            rules.add(rule.copy(enabled = toggles[rule.id] ?: true))
        }
        return rules
    }

    internal fun parseMarkdownDirectives(markdown: String, source: String): List<CompiledRule> {
        if (markdown.isBlank()) return emptyList()
        val directiveRegex = Regex("""(?i)(?:\[)?(forbid_tool|forbid_command|forbid_path|forbid_text|require_tool_before_complete)\s*:\s*([^\]\n]+)(?:\])?\s*(.*)""")
        val out = mutableListOf<CompiledRule>()
        markdown.lines().forEachIndexed { idx, rawLine ->
            val line = rawLine.trim().removePrefix("-").removePrefix("*").trim()
            if (line.isBlank() || line.startsWith("#")) return@forEachIndexed
            val match = directiveRegex.find(line) ?: return@forEachIndexed
            val key = match.groupValues[1].lowercase()
            val arg = match.groupValues[2].trim().trim('"', '\'', '`')
            val note = match.groupValues[3].trim()
            if (arg.isBlank()) return@forEachIndexed
            val kind = when (key) {
                "forbid_tool" -> RuleKind.FORBID_TOOL
                "forbid_command" -> RuleKind.FORBID_COMMAND
                "forbid_path" -> RuleKind.FORBID_PATH
                "forbid_text" -> RuleKind.FORBID_TEXT
                "require_tool_before_complete" -> RuleKind.REQUIRE_TOOL_BEFORE_COMPLETE
                else -> return@forEachIndexed
            }
            val safeId = "${source}_${key}_${arg.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(32)}_$idx"
            out.add(
                CompiledRule(
                    id = safeId,
                    title = "$key: $arg",
                    description = note.ifBlank { "Custom rule from $source markdown: $key $arg" },
                    kind = kind,
                    pattern = arg,
                    source = source,
                    enabled = true
                )
            )
        }
        return out
    }
}
