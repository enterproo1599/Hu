package com.example.domain.engine

import com.example.data.files.DefaultFileValidator
import com.example.data.files.FileValidator
import com.example.data.room.AppDatabase
import com.example.data.room.entity.AuditLogEntity
import com.example.data.room.entity.MessageEntity
import com.example.data.room.entity.ProjectEntity
import com.example.data.room.entity.TaskEntity
import com.example.data.tools.WorkspaceManager
import com.example.domain.models.ApprovalStatus
import com.example.domain.models.ChangeRequestImpactDto
import com.example.domain.models.EmployeeStatus
import com.example.domain.models.MessageScope
import com.example.domain.models.ProjectBrief
import com.example.domain.models.ProjectPlanDto
import com.example.domain.repository.OrganizationRepository
import com.example.domain.repository.ProviderRepository
import com.example.domain.usecases.EmployeeModelResolver
import com.example.domain.usecases.FallbackLlmExecutor
import kotlinx.coroutines.flow.first
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.util.Locale
import java.util.UUID

sealed class TurnOutcome {
    data class Success(val resultJson: String, val toolTraceJson: String) : TurnOutcome()
    data class Failed(val reason: String) : TurnOutcome()
    data class Paused(val reason: String, val forBudget: Boolean) : TurnOutcome()
}

/**
 * Project-task adapter over [AgentRuntime] preserving existing DAG Scheduler / Automation signatures
 * while enforcing Scope Guard, HookEngine completion gates, checkpoints, and unified AgentRuntime mechanics.
 */
class AgentTurnLoop(
    private val database: AppDatabase,
    private val organizationRepository: OrganizationRepository,
    private val providerRepository: ProviderRepository,
    private val modelResolver: EmployeeModelResolver,
    private val fallbackExecutor: FallbackLlmExecutor,
    private val toolExecutor: AgentToolExecutor = EmptyToolExecutor(),
    private val skillManager: SkillManager? = null,
    private val hermesMemoryEngine: HermesMemoryEngine? = null,
    private val operationRecorder: OperationEventRecorder? = null,
    private val rewardManager: EmployeeRewardManager? = null,
    private val rulesManager: CompanyRulesManager? = null,
    private val hookEngine: HookEngine? = null,
    private val workspaceManager: WorkspaceManager? = null,
    private val fileValidator: FileValidator = DefaultFileValidator(),
    private val sharedRuntime: AgentRuntime? = null
) {
    companion object {
        const val KEY_MAX_STEPS_PER_TASK = "limit_max_steps_per_task"
        const val KEY_PER_EMPLOYEE_CAP_USD = "limit_per_employee_usd"
        const val KEY_PER_TASK_CAP_USD = "limit_per_task_usd"
        const val KEY_DAILY_SPEND_CAP_USD = "limit_daily_spend_usd"
        const val KEY_COMPANY_PAUSED = "company_paused"
        const val KEY_PROJECT_PAUSED_PREFIX = "project_paused_"
        const val DEFAULT_MAX_STEPS = AgentRuntime.DEFAULT_MAX_STEPS
        const val DEFAULT_PER_EMPLOYEE_CAP_USD = 5.00
        const val DEFAULT_PER_TASK_CAP_USD = 3.00
        const val DEFAULT_DAILY_SPEND_CAP_USD = 25.00
        const val LOOP_REPEAT_THRESHOLD = 3
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val runtime: AgentRuntime by lazy {
        sharedRuntime ?: AgentRuntime(
            database = database,
            organizationRepository = organizationRepository,
            providerRepository = providerRepository,
            modelResolver = modelResolver,
            fallbackExecutor = fallbackExecutor,
            toolExecutor = toolExecutor,
            skillManager = skillManager,
            hermesMemoryEngine = hermesMemoryEngine,
            operationRecorder = operationRecorder,
            rewardManager = rewardManager,
            rulesManager = rulesManager,
            hookEngine = hookEngine,
            workspaceManager = workspaceManager,
            fileValidator = fileValidator
        )
    }

    suspend fun executeTask(
        project: ProjectEntity,
        task: TaskEntity
    ): TurnOutcome {
        val ownerId = task.ownerId
            ?: return TurnOutcome.Failed("Task '${task.title}' has no assigned ownerId.")
        val employee = organizationRepository.getEmployee(ownerId)
            ?: return TurnOutcome.Failed("Assigned specialist '$ownerId' was not found.")
        if (employee.status != EmployeeStatus.ACTIVE) {
            return TurnOutcome.Failed("Assigned specialist '${employee.name}' is ${employee.status}, not ACTIVE.")
        }

        verifyScopeAlignment(project, task)?.let { blockReason ->
            return TurnOutcome.Failed(blockReason)
        }

        val briefAndPlanSummary = buildBriefAndPlanSummary(project)
        val depOutputs = loadDependencyOutputs(project.id, task.id)
        val priorReviews = if (task.reworkCount > 0) {
            database.collaborationDao().getReviewsForTask(task.id).filter { it.verdict != "PASS" }
        } else emptyList()

        val reworkDirective = if (task.reworkCount > 0 || !task.blockedReason.isNullOrBlank() || priorReviews.isNotEmpty()) {
            buildString {
                appendLine("REWORK REQUIRED / CORRECTIVE FEEDBACK (Attempt #${task.reworkCount + 1}):")
                if (!task.blockedReason.isNullOrBlank()) {
                    appendLine("- Feedback: ${task.blockedReason}")
                }
                priorReviews.take(3).forEach { rev ->
                    appendLine("- ${rev.tier.name} Review (${String.format(Locale.US, "%.1f", rev.average)}/10): fixes=${rev.fixesJson}")
                }
                append("Address every listed issue with verified tool outputs and concrete files.")
            }
        } else null

        val runId = "task_${task.id}_r${task.reworkCount}"
        val spec = AgentRunSpec(
            runId = runId,
            mode = AgentRunMode.PROJECT_TASK,
            employee = employee,
            goal = "${task.title}\n${task.description}".trim(),
            project = project,
            task = task,
            replyLanguage = project.language,
            requireExplicitTaskComplete = true,
            includeOutputTemplate = true,
            briefAndPlanSummary = briefAndPlanSummary,
            dependencyOutputs = depOutputs,
            extraDirective = reworkDirective
        )

        return when (val outcome = runtime.executeAndAwait(spec)) {
            is AgentRunOutcome.Success -> TurnOutcome.Success(
                resultJson = outcome.payloadJson,
                toolTraceJson = outcome.traceJson
            )
            is AgentRunOutcome.Failed -> TurnOutcome.Failed(outcome.reason)
            is AgentRunOutcome.Paused -> TurnOutcome.Paused(outcome.reason, outcome.forBudget)
        }
    }

    private suspend fun verifyScopeAlignment(
        project: ProjectEntity,
        task: TaskEntity
    ): String? {
        val latestProj = database.projectDao().getProject(project.id) ?: project
        if (!latestProj.planLocked) return null
        if (task.id.contains("_sub_")) return null
        val plan = latestProj.planJson?.let { raw ->
            runCatching { json.decodeFromString<ProjectPlanDto>(raw) }.getOrNull()
        }
        val approvedCrTaskIds = database.projectDao().observeChangeRequests(project.id).first()
            .filter { it.status == ApprovalStatus.APPROVED }
            .flatMap { cr ->
                runCatching { json.decodeFromString<ChangeRequestImpactDto>(cr.impactJson).addedTasks }
                    .getOrDefault(emptyList())
                    .map { it.id }
            }
            .toSet()

        if (plan != null && plan.tasks.isNotEmpty()) {
            val plannedIds = plan.tasks.map { it.id }.toSet()
            if (task.id !in plannedIds && task.id !in approvedCrTaskIds) {
                val reason = "Scope Guard blocked task '${task.title}' (${task.id}): not part of the locked plan or an approved Change Request."
                recordScopeGuardBlock(project.id, reason)
                return reason
            }
        }

        val scopeGuard = organizationRepository.getEmployee("emp_scope_guard")
        if (scopeGuard?.status == EmployeeStatus.ACTIVE && task.id !in approvedCrTaskIds) {
            val brief = project.briefJson?.let { raw ->
                runCatching { json.decodeFromString<ProjectBrief>(raw) }.getOrNull()
            }
            val taskText = "${task.title} ${task.description}".lowercase()
            val violatedClause = brief?.scopeOut
                ?.map { clause -> clause.trim() }
                ?.firstOrNull { clause -> clause.length >= 4 && taskText.contains(clause.lowercase()) }
            if (violatedClause != null) {
                val reason = "Scope Guard (${scopeGuard.name}) blocked task '${task.title}': matches out-of-scope brief constraint '$violatedClause'."
                recordScopeGuardBlock(project.id, reason)
                return reason
            }
        }
        return null
    }

    private suspend fun recordScopeGuardBlock(projectId: String, reason: String) {
        val now = System.currentTimeMillis()
        database.storageDao().insertAuditLog(
            AuditLogEntity(
                id = UUID.randomUUID().toString(),
                actor = "emp_scope_guard",
                action = "SCOPE_GUARD_BLOCKED",
                detail = reason,
                createdAt = now
            )
        )
        database.collaborationDao().insertMessage(
            MessageEntity(
                id = UUID.randomUUID().toString(),
                scope = MessageScope.OPS,
                scopeId = projectId,
                authorId = "emp_scope_guard",
                content = reason,
                createdAt = now
            )
        )
    }

    private fun buildBriefAndPlanSummary(project: ProjectEntity): String {
        val brief = project.briefJson?.let { runCatching { json.decodeFromString<ProjectBrief>(it) }.getOrNull() }
        val plan = project.planJson?.let { runCatching { json.decodeFromString<ProjectPlanDto>(it) }.getOrNull() }
        return buildString {
            appendLine("Project: ${project.title} (Language: ${project.language})")
            if (brief != null) {
                appendLine("Objective: ${brief.objective}")
                if (brief.deliverables.isNotEmpty()) {
                    appendLine("Deliverables: ${brief.deliverables.joinToString(", ")}")
                }
            }
            if (plan != null) {
                appendLine("Plan Summary: ${plan.summary}")
            }
        }.trim()
    }

    private suspend fun loadDependencyOutputs(
        projectId: String,
        taskId: String
    ): List<DependencyOutputSummary> {
        val deps = database.projectDao().getDependenciesForTask(taskId)
        if (deps.isEmpty()) return emptyList()
        val filesByTask = database.storageDao().observeFileRecords(projectId).first()
            .groupBy { it.taskId }

        return deps.mapNotNull { dep ->
            val predTask = database.projectDao().getTask(dep.dependsOnTaskId) ?: return@mapNotNull null
            val predFiles = filesByTask[predTask.id].orEmpty()
            val resultSummary = predTask.resultJson?.let { raw ->
                runCatching { json.decodeFromString<TaskResultPayload>(raw).summary }.getOrNull()
            } ?: "Completed upstream task '${predTask.title}'"
            if (predFiles.isNotEmpty()) {
                val latestFile = predFiles.maxByOrNull { it.version }!!
                DependencyOutputSummary(
                    fileName = latestFile.path,
                    version = latestFile.version,
                    summary = resultSummary
                )
            } else {
                DependencyOutputSummary(
                    fileName = "${predTask.id}_result.json",
                    version = 1,
                    summary = resultSummary
                )
            }
        }
    }

    internal fun extractThoughtBlock(raw: String): Pair<String?, String> =
        AgentRuntime::class.java.let {
            val thoughtTagRegex = Regex("(?s)<(thought|thinking|think)>(.*?)</\\1>", RegexOption.IGNORE_CASE)
            val matches = thoughtTagRegex.findAll(raw).toList()
            if (matches.isNotEmpty()) {
                val combinedThought = matches.mapNotNull { it.groupValues[2].trim().takeIf(String::isNotBlank) }.joinToString("\n\n")
                val cleaned = thoughtTagRegex.replace(raw, "").trim()
                return (combinedThought.takeIf { it.isNotBlank() }) to cleaned
            }
            null to raw
        }
}
