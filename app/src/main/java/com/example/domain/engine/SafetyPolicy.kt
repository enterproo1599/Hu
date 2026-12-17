package com.example.domain.engine

import com.example.data.room.AppDatabase
import com.example.data.room.entity.ApprovalEntity
import com.example.data.room.entity.AuditLogEntity
import com.example.data.room.entity.SettingEntity
import com.example.data.security.ThreatScanner
import com.example.domain.models.ApprovalKind
import com.example.domain.models.ApprovalStatus
import com.example.domain.models.RoleToolCatalog
import java.util.UUID

enum class SafetyMode {
    CAREFUL,
    AUTO,
    FULL_TRUST;

    companion object {
        fun fromString(raw: String?): SafetyMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

enum class ActionSafetyTier {
    TIER_0_AUTO,
    TIER_1_WORKSPACE_WRITE,
    TIER_2_PRIVILEGED,
    HARD_DENY
}

sealed interface SafetyDecision {
    data class Allow(val tier: ActionSafetyTier) : SafetyDecision
    data class RequireApproval(val tier: ActionSafetyTier, val approvalId: String, val message: String) : SafetyDecision
    data class Deny(val reason: String) : SafetyDecision
}

/**
 * Tiered execution SafetyPolicy (P10, T24):
 * - Modes: Careful, Auto (default), Full-trust (global or per-project)
 * - Hard-Deny list is always blocked regardless of mode
 * - Queues inline ApprovalEntity requests for Tier 1 (in Careful) and Tier 2 (in Careful/Auto)
 */
class SafetyPolicy(
    private val database: AppDatabase,
    private val operationRecorder: OperationEventRecorder? = null
) {
    companion object {
        const val KEY_GLOBAL_SAFETY_MODE = "v5_safety_mode_global"
        const val KEY_PROJECT_SAFETY_MODE_PREFIX = "v5_safety_mode_project_"

        private val HARD_DENY_COMMAND_PATTERNS = listOf(
            Regex("""(?i)\brm\s+-[a-zA-Z]*[rf][a-zA-Z]*\s+/(?:\*|\s|$)"""),
            Regex("""(?i):\s*\(\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;"""),
            Regex("""(?i)\b(?:mkfs|fdisk|parted)\b"""),
            Regex("""(?i)\bdd\s+.*\bof=/dev/"""),
            Regex("""(?i)\bchmod\s+-R\s+777\s+/(?:\s|$)"""),
            Regex("""(?i)\b(?:reboot|shutdown|poweroff|halt)\b"""),
            Regex("""(?i)\b(?:curl|wget|nc|ncat)\b.*(?:/etc/shadow|\.ssh/id_|key_vault|shared_prefs)""")
        )

        private val PROTECTED_ANDROID_PATHS = listOf(
            "/shared_prefs",
            "/datastore/",
            "ai_company_key_vault",
            "/data/system",
            "/etc/shadow",
            "/.ssh/"
        )

        private val READ_ONLY_SHELL_PREFIXES = setOf(
            "ls", "dir", "pwd", "cat", "head", "tail", "wc", "grep", "rg", "find",
            "echo", "date", "uname", "which", "env", "printenv", "stat", "file"
        )

        private val PRIVILEGED_COMMAND_PATTERNS = listOf(
            Regex("""(?i)\b(?:pkg|apt|apt-get|pip|pip3|npm|npx|yarn|pnpm|cargo|gem|brew)\s+install\b"""),
            Regex("""(?i)\bcurl\b.*\|\s*(?:sh|bash)"""),
            Regex("""(?i)\bwget\b.*\|\s*(?:sh|bash)"""),
            Regex("""(?i)\b(?:su|sudo|chmod|chown|iptables|mount|umount)\b""")
        )
    }

    suspend fun isPlanModeActive(projectId: String): Boolean {
        if (projectId.isBlank()) return false
        return database.storageDao().getSetting("v5_plan_mode_active_$projectId") == "true"
    }

    suspend fun setPlanModeActive(projectId: String, active: Boolean) {
        if (projectId.isBlank()) return
        database.storageDao().putSetting(SettingEntity("v5_plan_mode_active_$projectId", active.toString()))
    }

    suspend fun getEffectiveMode(projectId: String?): SafetyMode {
        if (!projectId.isNullOrBlank()) {
            val projOverride = database.storageDao().getSetting("$KEY_PROJECT_SAFETY_MODE_PREFIX$projectId")
            if (!projOverride.isNullOrBlank()) return SafetyMode.fromString(projOverride)
        }
        return SafetyMode.fromString(database.storageDao().getSetting(KEY_GLOBAL_SAFETY_MODE))
    }

    suspend fun setGlobalMode(mode: SafetyMode) {
        database.storageDao().putSetting(SettingEntity(KEY_GLOBAL_SAFETY_MODE, mode.name))
    }

    suspend fun setProjectMode(projectId: String, mode: SafetyMode?) {
        database.storageDao().putSetting(
            SettingEntity("$KEY_PROJECT_SAFETY_MODE_PREFIX$projectId", mode?.name.orEmpty())
        )
    }

    fun classifyToolAndCommand(
        toolName: String,
        commandOrTarget: String = ""
    ): ActionSafetyTier {
        if (commandOrTarget.isNotBlank()) {
            if (ThreatScanner.scanShellCommand(commandOrTarget) != null ||
                HARD_DENY_COMMAND_PATTERNS.any { it.containsMatchIn(commandOrTarget) } ||
                PROTECTED_ANDROID_PATHS.any { commandOrTarget.contains(it, ignoreCase = true) }
            ) {
                return ActionSafetyTier.HARD_DENY
            }
        }

        if (toolName in RoleToolCatalog.readOnlyTools) {
            return ActionSafetyTier.TIER_0_AUTO
        }

        if (toolName in RoleToolCatalog.shellAndCodeTools) {
            val trimmed = commandOrTarget.trim()
            if (PRIVILEGED_COMMAND_PATTERNS.any { it.containsMatchIn(trimmed) }) {
                return ActionSafetyTier.TIER_2_PRIVILEGED
            }
            val firstToken = trimmed.split(Regex("\\s+")).firstOrNull()?.lowercase().orEmpty()
            val hasPipelineWrite = trimmed.contains(">") || trimmed.contains("&&") || trimmed.contains(";")
            return if (!hasPipelineWrite && firstToken in READ_ONLY_SHELL_PREFIXES && !trimmed.contains("..")) {
                ActionSafetyTier.TIER_0_AUTO
            } else if (trimmed.contains("..") || trimmed.contains(" /storage/") || trimmed.contains(" /sdcard/")) {
                ActionSafetyTier.TIER_2_PRIVILEGED
            } else {
                ActionSafetyTier.TIER_1_WORKSPACE_WRITE
            }
        }

        return when (toolName) {
            RoleToolCatalog.DEVICE_WRITE,
            RoleToolCatalog.ORG_PROPOSE_HIRE,
            RoleToolCatalog.PROJECT_CHANGE_REQUEST,
            RoleToolCatalog.NOTIFY_SEND -> ActionSafetyTier.TIER_2_PRIVILEGED

            RoleToolCatalog.FILE_WRITE,
            RoleToolCatalog.FILE_EDIT,
            RoleToolCatalog.FILE_MULTI_EDIT,
            RoleToolCatalog.FILE_PATCH,
            RoleToolCatalog.DOC_CREATE,
            RoleToolCatalog.NOTEBOOK_EDIT,
            RoleToolCatalog.BOARD_CREATE,
            RoleToolCatalog.BOARD_MOVE,
            RoleToolCatalog.BOARD_UPDATE,
            RoleToolCatalog.PROJECT_CREATE -> ActionSafetyTier.TIER_1_WORKSPACE_WRITE

            else -> ActionSafetyTier.TIER_1_WORKSPACE_WRITE
        }
    }

    suspend fun evaluate(
        projectId: String,
        taskId: String,
        employeeId: String,
        employeeName: String,
        toolName: String,
        commandOrTarget: String = "",
        bypassApproval: Boolean = false
    ): SafetyDecision {
        val tier = classifyToolAndCommand(toolName, commandOrTarget)
        if (tier == ActionSafetyTier.HARD_DENY) {
            val reason = "HARD DENY by SafetyPolicy: '$commandOrTarget' matches a prohibited destructive or secret-access pattern."
            database.storageDao().insertAuditLog(
                AuditLogEntity(
                    id = UUID.randomUUID().toString(),
                    actor = employeeId,
                    action = "SAFETY_HARD_DENY",
                    detail = reason.take(300),
                    createdAt = System.currentTimeMillis()
                )
            )
            return SafetyDecision.Deny(reason)
        }

        val mode = getEffectiveMode(projectId)
        val needsApproval = when (mode) {
            SafetyMode.CAREFUL -> tier != ActionSafetyTier.TIER_0_AUTO
            SafetyMode.AUTO -> tier == ActionSafetyTier.TIER_2_PRIVILEGED
            SafetyMode.FULL_TRUST -> false
        }

        if (!needsApproval || bypassApproval) {
            return SafetyDecision.Allow(tier)
        }

        val approvalId = "appr_safe_${UUID.randomUUID().toString().take(8)}"
        val note = "[$mode/$tier] $employeeName requested `$toolName`: ${commandOrTarget.take(220)}"
        database.projectDao().upsertApproval(
            ApprovalEntity(
                id = approvalId,
                projectId = projectId,
                kind = if (toolName in RoleToolCatalog.shellAndCodeTools) ApprovalKind.TERMUX_COMMAND else ApprovalKind.EXTERNAL_ACTION,
                refId = taskId,
                status = ApprovalStatus.PENDING,
                requestedAt = System.currentTimeMillis(),
                decidedAt = null,
                note = note
            )
        )
        operationRecorder?.recordInstant(
            category = "APPROVAL",
            projectId = projectId,
            taskId = taskId,
            employeeId = employeeId,
            title = "Safety approval required ($tier)",
            detail = note,
            status = "PENDING_APPROVAL"
        )
        return SafetyDecision.RequireApproval(
            tier = tier,
            approvalId = approvalId,
            message = "APPROVAL_REQUIRED ($approvalId, $tier): Queued for Chairman approval — $note"
        )
    }
}
