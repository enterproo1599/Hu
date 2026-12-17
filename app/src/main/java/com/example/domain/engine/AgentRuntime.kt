package com.example.domain.engine

import com.example.data.files.DefaultFileValidator
import com.example.data.files.FileValidator
import com.example.data.providers.ModelPricingCatalog
import com.example.data.room.AppDatabase
import com.example.data.room.entity.AgentTodoEntity
import com.example.data.room.entity.AuditLogEntity
import com.example.data.room.entity.EmployeeEntity
import com.example.data.room.entity.ProjectEntity
import com.example.data.room.entity.RunCheckpointEntity
import com.example.data.room.entity.TaskEntity
import com.example.data.tools.RoleScopedToolExecutor
import com.example.data.tools.WorkspaceManager
import com.example.domain.models.ChatMessage
import com.example.domain.models.CompanyLimitsConfig
import com.example.domain.models.EmployeeStatus
import com.example.domain.models.LlmRequest
import com.example.domain.models.MessageRole
import com.example.domain.models.ModelOutputLimits
import com.example.domain.models.ModelRoute
import com.example.domain.models.Part
import com.example.domain.models.ProjectBrief
import com.example.domain.models.ProjectPlanDto
import com.example.domain.models.ProjectStatus
import com.example.domain.models.ProviderCapabilities
import com.example.domain.models.RoleToolCatalog
import com.example.domain.models.StreamEvent
import com.example.domain.models.ToolSpec
import com.example.domain.repository.OrganizationRepository
import com.example.domain.repository.ProviderRepository
import com.example.domain.usecases.EmployeeModelResolver
import com.example.domain.usecases.FallbackLlmExecutor
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Calendar
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.coroutineContext

enum class AgentRunMode {
    SOLO,
    DM,
    PROJECT_TASK
}

data class AgentRunSpec(
    val runId: String = "run_${UUID.randomUUID().toString().take(10)}",
    val mode: AgentRunMode,
    val employee: EmployeeEntity,
    val goal: String,
    val project: ProjectEntity? = null,
    val task: TaskEntity? = null,
    val replyLanguage: String? = project?.language,
    val historyMessages: List<ChatMessage> = emptyList(),
    val allowedToolsOverride: List<ToolSpec>? = null,
    val maxSteps: Int? = null,
    val requireExplicitTaskComplete: Boolean = (mode == AgentRunMode.SOLO),
    val includeOutputTemplate: Boolean = (mode == AgentRunMode.PROJECT_TASK),
    val briefAndPlanSummary: String? = null,
    val dependencyOutputs: List<DependencyOutputSummary> = emptyList(),
    val extraDirective: String? = null,
    val resumeCheckpoint: RunCheckpointEntity? = null
)

sealed interface AgentEvent {
    data class RunStarted(val runId: String, val mode: AgentRunMode, val employeeId: String, val modelId: String) : AgentEvent
    data class StepStarted(val step: Int, val maxSteps: Int, val modelId: String, val fallbackUsed: Boolean) : AgentEvent
    data class TextDelta(val text: String) : AgentEvent
    data class Thought(val text: String) : AgentEvent
    data class ToolCallStarted(val step: Int, val callId: String, val toolName: String, val argumentsJson: String) : AgentEvent
    data class ToolCallFinished(
        val step: Int,
        val callId: String,
        val toolName: String,
        val success: Boolean,
        val durationMs: Long,
        val source: String,
        val preview: String
    ) : AgentEvent
    data class ChecklistUpdated(val runId: String, val todos: List<AgentTodoEntity>) : AgentEvent
    data class RuleViolation(val ruleId: String, val hookPoint: String, val detail: String, val countInRun: Int) : AgentEvent
    data class LengthContinuation(val step: Int, val continuationCount: Int) : AgentEvent
    data class CheckpointSaved(val checkpointId: String, val stepReached: Int, val reason: String) : AgentEvent
    data class UsageUpdated(val inTokens: Int, val outTokens: Int, val costUsd: Double) : AgentEvent
    data class ContextUpdated(val metrics: ContextMetrics) : AgentEvent
    data class Completed(val outcome: AgentRunOutcome) : AgentEvent
}

sealed class AgentRunOutcome {
    data class Success(
        val runId: String,
        val summary: String,
        val rawOutput: String,
        val modelUsed: String,
        val usedFallback: Boolean,
        val stepsTaken: Int,
        val totalInTokens: Int,
        val totalOutTokens: Int,
        val totalCostUsd: Double,
        val trace: List<ToolCallTraceEntry>,
        val thoughts: List<String>,
        val payloadJson: String,
        val traceJson: String
    ) : AgentRunOutcome()

    data class Failed(
        val runId: String,
        val reason: String,
        val stepsTaken: Int = 0
    ) : AgentRunOutcome()

    data class Paused(
        val runId: String,
        val reason: String,
        val forBudget: Boolean,
        val checkpointId: String? = null
    ) : AgentRunOutcome()
}

@Serializable
private data class CheckpointMessageDto(
    val role: String,
    val texts: List<String> = emptyList(),
    val toolCalls: List<CheckpointToolCallDto> = emptyList(),
    val toolResults: List<CheckpointToolResultDto> = emptyList()
)

@Serializable
private data class CheckpointToolCallDto(
    val id: String,
    val name: String,
    val argumentsJson: String
)

@Serializable
private data class CheckpointToolResultDto(
    val toolCallId: String,
    val name: String,
    val content: String,
    val isError: Boolean
)

/**
 * Unified single runtime engine across Solo Mode, Employee DM, and DAG Project Tasks (P1, P3-P6, P12-P15).
 * Streams live [AgentEvent]s, executes read-only tools in parallel (up to 4), persists todo checklists
 * and resumable run checkpoints, enforces HookEngine gates, and auto-continues truncated outputs.
 */
class AgentRuntime(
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
    private val contextManager: ContextManager = ContextManager()
) {
    companion object {
        const val DEFAULT_MAX_STEPS = 40
        const val HARD_MAX_STEPS = 200
        const val PARALLEL_READ_CONCURRENCY = 4
        const val TOOL_DOWNGRADE_TTL_MS = 24L * 60L * 60L * 1000L
        const val LOOP_REPEAT_THRESHOLD = 3
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun executeStreaming(spec: AgentRunSpec): Flow<AgentEvent> = channelFlow {
        val outcome = runInternal(spec) { event ->
            send(event)
        }
        send(AgentEvent.Completed(outcome))
    }

    suspend fun executeAndAwait(spec: AgentRunSpec): AgentRunOutcome =
        runInternal(spec) { }

    suspend fun resume(checkpointId: String, extraSteps: Int = 20): Flow<AgentEvent> = channelFlow {
        val cp = database.agentV5Dao().getCheckpoint(checkpointId)
        if (cp == null || !cp.canResume) {
            send(AgentEvent.Completed(AgentRunOutcome.Failed(checkpointId, "Checkpoint '$checkpointId' is unavailable or already finished.")))
            return@channelFlow
        }
        val emp = organizationRepository.getEmployee(cp.employeeId)
            ?: if (cp.employeeId == RunRouter.SOLO_EXECUTOR_ID) RunRouter.buildSoloExecutorEmployee() else null
        if (emp == null) {
            send(AgentEvent.Completed(AgentRunOutcome.Failed(cp.runId, "Assigned employee '${cp.employeeId}' was not found.")))
            return@channelFlow
        }
        val proj = cp.projectId?.let { database.projectDao().getProject(it) }
        val task = cp.taskId?.let { database.projectDao().getTask(it) }
        val mode = runCatching { AgentRunMode.valueOf(cp.mode) }.getOrDefault(AgentRunMode.SOLO)

        val spec = AgentRunSpec(
            runId = cp.runId,
            mode = mode,
            employee = emp,
            goal = cp.goal,
            project = proj,
            task = task,
            maxSteps = (cp.maxSteps + extraSteps).coerceIn(1, HARD_MAX_STEPS),
            resumeCheckpoint = cp
        )
        val outcome = runInternal(spec) { event -> send(event) }
        send(AgentEvent.Completed(outcome))
    }

    suspend fun rewindToCheckpoint(checkpointId: String, extraSteps: Int = 20): Flow<AgentEvent> {
        val cp = database.agentV5Dao().getCheckpoint(checkpointId)
        if (cp != null && !cp.canResume) {
            database.agentV5Dao().upsertCheckpoint(
                cp.copy(canResume = true, updatedAt = System.currentTimeMillis())
            )
        }
        return resume(checkpointId, extraSteps)
    }

    private suspend fun runInternal(
        spec: AgentRunSpec,
        emit: suspend (AgentEvent) -> Unit
    ): AgentRunOutcome {
        val employee = spec.employee
        if (employee.status != EmployeeStatus.ACTIVE) {
            return AgentRunOutcome.Failed(
                spec.runId,
                "Assigned specialist '${employee.name}' is ${employee.status}, not ACTIVE."
            )
        }

        val effectiveProjectId = spec.project?.id ?: when (spec.mode) {
            AgentRunMode.SOLO -> "solo_${spec.runId}"
            AgentRunMode.DM -> "dm_${employee.id}"
            AgentRunMode.PROJECT_TASK -> "global"
        }
        val effectiveTaskId = spec.task?.id ?: spec.runId

        val allowedTools = spec.allowedToolsOverride
            ?: toolExecutor.getAllowedTools(employee, effectiveProjectId)
        val allowedToolNames = allowedTools.map { it.name }.toSet()

        val initialRoutes = modelResolver.resolveForContext(
            employeeId = employee.id,
            projectId = spec.project?.id,
            taskId = spec.task?.id,
            departmentId = employee.departmentId,
            requireTools = allowedTools.isNotEmpty()
        )
        if (initialRoutes.primary == null && initialRoutes.fallback == null) {
            return AgentRunOutcome.Failed(
                spec.runId,
                "No enabled LLM provider/model configured for ${employee.name}."
            )
        }

        val effectiveRulesManager = rulesManager ?: CompanyRulesManager(database)
        val effectiveHookEngine = hookEngine ?: HookEngine(database, workspaceManager, fileValidator, operationRecorder)
        val compiledRules = effectiveRulesManager.getCompiledRules(spec.project?.id)
        val companyRulesMd = effectiveRulesManager.getCompanyRulesMarkdown()
        val projectRulesMd = effectiveRulesManager.getProjectRulesMarkdown(spec.project?.id)
        val agentPromptOverride = database.storageDao().getSetting(PromptAssembler.KEY_AGENT_SYSTEM_PROMPT_OVERRIDE)

        val providers = providerRepository.observeProviders().first()
        val primaryRoute = initialRoutes.primary ?: initialRoutes.fallback!!
        val initialModelMeta = providers
            .firstOrNull { it.provider.id == primaryRoute.providerId }
            ?.models
            ?.firstOrNull { it.entity.modelId == primaryRoute.modelId }
        val contextWindow = initialModelMeta?.capabilities?.contextWindow ?: 128_000
        val nowMs = System.currentTimeMillis()
        val initialDowngradeActive = initialModelMeta?.capabilities?.let { caps ->
            !caps.toolCalling && (caps.toolDowngradeExpiresAt == null || caps.toolDowngradeExpiresAt > nowMs)
        } ?: false
        var supportsToolCalling = if (initialModelMeta == null) false else !initialDowngradeActive
        var useStructuredFallback = allowedTools.isNotEmpty() && !supportsToolCalling

        val handbook = organizationRepository.getCompanyHandbook()
        val memories = organizationRepository.getRelevantMemories(
            employeeId = employee.id,
            query = spec.goal,
            limit = 5
        )
        val hermesEnabled = database.storageDao().getSetting(RoleScopedToolExecutor.KEY_HERMES_BRAIN_ENABLED) != "false"
        val selectedSkills = if (hermesEnabled && skillManager != null) {
            skillManager.selectRelevantSkills("${spec.goal} ${employee.title}", limit = 2)
        } else emptyList()
        val memorySnapshot = if (hermesEnabled && hermesMemoryEngine != null) {
            hermesMemoryEngine.getSnapshot()
        } else null

        if (selectedSkills.isNotEmpty()) {
            operationRecorder?.recordInstant(
                category = "SKILL",
                projectId = spec.project?.id,
                taskId = spec.task?.id,
                employeeId = employee.id,
                title = "${employee.name} activated ${selectedSkills.size} skill(s)",
                detail = selectedSkills.joinToString(", ") { "${it.name} (${it.category})" },
                status = "SUCCESS",
                mirrorToAudit = true
            )
        }

        val turnOpStarted = System.currentTimeMillis()
        val turnOpId = operationRecorder?.startOperation(
            category = "TURN",
            projectId = spec.project?.id,
            taskId = spec.task?.id,
            employeeId = employee.id,
            title = "${employee.name}: ${spec.task?.title ?: spec.goal.take(60)}",
            detail = "Mode=${spec.mode}, Model=${primaryRoute.modelId}, tools=${allowedTools.size}"
        )

        emit(AgentEvent.RunStarted(spec.runId, spec.mode, employee.id, primaryRoute.modelId))

        val configuredSteps = spec.maxSteps
            ?: database.storageDao().getSetting(AgentTurnLoop.KEY_MAX_STEPS_PER_TASK)?.toIntOrNull()
            ?: DEFAULT_MAX_STEPS
        val maxSteps = configuredSteps.coerceIn(1, HARD_MAX_STEPS)

        val perEmployeeCap = database.storageDao().getSetting(AgentTurnLoop.KEY_PER_EMPLOYEE_CAP_USD)
            ?.toDoubleOrNull()?.coerceAtLeast(0.01) ?: AgentTurnLoop.DEFAULT_PER_EMPLOYEE_CAP_USD
        val perTaskCap = database.storageDao().getSetting(AgentTurnLoop.KEY_PER_TASK_CAP_USD)
            ?.toDoubleOrNull()?.coerceAtLeast(0.01) ?: AgentTurnLoop.DEFAULT_PER_TASK_CAP_USD
        val dailyCap = database.storageDao().getSetting(AgentTurnLoop.KEY_DAILY_SPEND_CAP_USD)
            ?.toDoubleOrNull()?.coerceAtLeast(0.05) ?: AgentTurnLoop.DEFAULT_DAILY_SPEND_CAP_USD
        val priorTaskCost = spec.task?.resultJson?.let { raw ->
            runCatching { json.decodeFromString<TaskResultPayload>(raw).totalCostUsd }.getOrNull()
        } ?: 0.0

        val resumeCp = spec.resumeCheckpoint
        val history = mutableListOf<ChatMessage>().apply {
            if (resumeCp != null) {
                addAll(deserializeHistory(resumeCp.historyJson))
                add(ChatMessage(MessageRole.USER, listOf(Part.Text("Resuming from checkpoint at step ${resumeCp.stepReached}. Continue executing until completion."))))
            } else {
                addAll(spec.historyMessages)
                val initialPrompt = if (spec.mode == AgentRunMode.PROJECT_TASK && spec.task != null) {
                    "Execute task '${spec.task.title}' strictly following all handbook rules and acceptance criteria."
                } else {
                    spec.goal
                }
                val alreadyHasGoal = lastOrNull()?.let { msg ->
                    msg.role == MessageRole.USER && msg.parts.any { p -> p is Part.Text && p.text.trim() == spec.goal.trim() }
                } ?: false
                if (!alreadyHasGoal) {
                    add(ChatMessage(MessageRole.USER, listOf(Part.Text(initialPrompt))))
                }
            }
        }

        val traceEntries = mutableListOf<ToolCallTraceEntry>().apply {
            if (resumeCp != null && resumeCp.traceJson.isNotBlank()) {
                runCatching { json.decodeFromString<List<ToolCallTraceEntry>>(resumeCp.traceJson) }
                    .getOrNull()?.let { addAll(it) }
            }
        }
        val accumulatedThoughts = mutableListOf<String>()
        val toolSignatureCounts = mutableMapOf<String, Int>()
        val outputCounts = mutableMapOf<String, Int>()
        var totalIn = resumeCp?.totalInTokens ?: 0
        var totalOut = resumeCp?.totalOutTokens ?: 0
        var totalCost = resumeCp?.totalCostUsd ?: 0.0
        var lastModelUsed = primaryRoute.modelId
        var usedAnyFallback = false
        val downgradedToolRoutes = mutableSetOf<ModelRoute>()
        var validationRepairCount = 0
        var stopRepairCount = 0
        var lengthContinuationCount = 0
        var violationsInRun = 0
        var compactionCount = 0
        var offloadedToolOutputs = 0
        var lastSummary = resumeCp?.summary ?: ""
        var stepStart = (resumeCp?.stepReached ?: 0) + 1
        var turnOpStatus = "FAILED"
        var turnOpDetail = "Turn interrupted"

        try {
            val taskContextBlock = buildString {
                if (!spec.extraDirective.isNullOrBlank()) {
                    appendLine(spec.extraDirective.trim())
                    appendLine()
                }
                if (spec.task != null) {
                    appendLine("Task ID: ${spec.task.id}")
                    appendLine("Title: ${spec.task.title}")
                    appendLine("Description: ${spec.task.description}")
                    appendLine("Risk Level: ${spec.task.riskLevel}")
                    append("Acceptance Criteria: ${spec.task.acceptanceCriteria}")
                } else {
                    append("Goal: ${spec.goal}")
                }
            }.trim()

            for (step in stepStart..maxSteps) {
                coroutineContext.ensureActive()

                if (spec.project != null && isExecutionPaused(spec.project.id)) {
                    val cpId = saveCheckpoint(
                        spec = spec,
                        stepReached = (step - 1).coerceAtLeast(0),
                        maxSteps = maxSteps,
                        history = history,
                        trace = traceEntries,
                        summary = lastSummary,
                        pauseReason = "Execution paused by Chairman.",
                        inTokens = totalIn,
                        outTokens = totalOut,
                        costUsd = totalCost,
                        emit = emit
                    )
                    turnOpStatus = "WARNING"
                    turnOpDetail = "Execution paused by Chairman."
                    return AgentRunOutcome.Paused(spec.runId, "Execution paused by Chairman.", forBudget = false, checkpointId = cpId)
                }

                // Re-resolve routes before each step so mid-run switches take effect
                val stepRoutes = modelResolver.resolveForContext(
                    employeeId = employee.id,
                    projectId = spec.project?.id,
                    taskId = spec.task?.id,
                    departmentId = employee.departmentId,
                    requireTools = allowedTools.isNotEmpty()
                ).takeIf { it.primary != null || it.fallback != null } ?: initialRoutes
                val stepPrimaryRoute = stepRoutes.primary ?: stepRoutes.fallback!!
                val liveProviders = providerRepository.observeProviders().first()
                val stepModelMeta = liveProviders
                    .firstOrNull { it.provider.id == stepPrimaryRoute.providerId }
                    ?.models
                    ?.firstOrNull { it.entity.modelId == stepPrimaryRoute.modelId }
                val stepContextWindow = stepModelMeta?.capabilities?.contextWindow ?: contextWindow
                val stepMaxOutTokens = ModelOutputLimits.safeMaxOutputTokens(
                    modelId = stepPrimaryRoute.modelId,
                    capabilities = stepModelMeta?.capabilities ?: ProviderCapabilities()
                )
                val stepNow = System.currentTimeMillis()
                val downgradeExpired = stepModelMeta?.capabilities?.toolDowngradeExpiresAt?.let { it <= stepNow } ?: false
                val modelSupportsTools = if (stepModelMeta != null) {
                    stepModelMeta.capabilities.toolCalling || downgradeExpired
                } else {
                    supportsToolCalling
                }
                val stepSupportsTools = modelSupportsTools && stepPrimaryRoute !in downgradedToolRoutes
                val stepUseStructuredFallback = allowedTools.isNotEmpty() && !stepSupportsTools

                // Budget caps
                val budgetCapsEnabled = database.storageDao().getSetting(CompanyLimitsConfig.KEY_BUDGET_CAPS_ENABLED) != "false"
                if (budgetCapsEnabled) {
                    val dailySpend = database.storageDao().getSpendSinceUsd(startOfTodayUtcMs())
                    if (dailySpend >= dailyCap) {
                        val reason = "Daily spend cap ($${String.format(Locale.US, "%.2f", dailyCap)}) reached ($${String.format(Locale.US, "%.4f", dailySpend)} spent today)."
                        val cpId = saveCheckpoint(spec, step - 1, maxSteps, history, traceEntries, lastSummary, reason, totalIn, totalOut, totalCost, emit)
                        turnOpStatus = "WARNING"
                        turnOpDetail = reason
                        return AgentRunOutcome.Paused(spec.runId, reason, forBudget = true, checkpointId = cpId)
                    }
                    if (spec.project != null) {
                        val projSpend = database.storageDao().getProjectSpendUsd(spec.project.id)
                        if (spec.project.budgetCapUsd > 0.0 && projSpend >= spec.project.budgetCapUsd) {
                            val reason = "Project budget cap ($${String.format(Locale.US, "%.2f", spec.project.budgetCapUsd)}) reached (spent $${String.format(Locale.US, "%.4f", projSpend)})."
                            val cpId = saveCheckpoint(spec, step - 1, maxSteps, history, traceEntries, lastSummary, reason, totalIn, totalOut, totalCost, emit)
                            turnOpStatus = "WARNING"
                            turnOpDetail = reason
                            return AgentRunOutcome.Paused(spec.runId, reason, forBudget = true, checkpointId = cpId)
                        }
                    }
                    val taskSpendSoFar = priorTaskCost + totalCost
                    if (taskSpendSoFar >= perTaskCap) {
                        val reason = "Per-task budget cap ($${String.format(Locale.US, "%.2f", perTaskCap)}) reached (spent $${String.format(Locale.US, "%.4f", taskSpendSoFar)})."
                        val cpId = saveCheckpoint(spec, step - 1, maxSteps, history, traceEntries, lastSummary, reason, totalIn, totalOut, totalCost, emit)
                        turnOpStatus = "WARNING"
                        turnOpDetail = reason
                        return AgentRunOutcome.Paused(spec.runId, reason, forBudget = true, checkpointId = cpId)
                    }
                    if (spec.project != null) {
                        val empSpend = database.storageDao().getEmployeeProjectSpendUsd(spec.project.id, employee.id)
                        if (empSpend >= perEmployeeCap) {
                            val reason = "Per-employee budget cap ($${String.format(Locale.US, "%.2f", perEmployeeCap)}) reached for ${employee.name} (spent $${String.format(Locale.US, "%.4f", empSpend)})."
                            val cpId = saveCheckpoint(spec, step - 1, maxSteps, history, traceEntries, lastSummary, reason, totalIn, totalOut, totalCost, emit)
                            turnOpStatus = "WARNING"
                            turnOpDetail = reason
                            return AgentRunOutcome.Paused(spec.runId, reason, forBudget = true, checkpointId = cpId)
                        }
                    }
                }

                val currentTodos = database.agentV5Dao().getTodosForRun(spec.runId)
                val todosText = formatTodosForPrompt(currentTodos)

                val stepRequest = PromptAssemblyRequest(
                    companyHandbook = handbook,
                    employee = employee,
                    relevantMemories = memories,
                    projectBriefAndPlanSummary = spec.briefAndPlanSummary,
                    currentTaskAndCriteria = taskContextBlock,
                    dependencyOutputs = spec.dependencyOutputs,
                    allowedTools = allowedTools,
                    includeOutputTemplate = spec.includeOutputTemplate && !stepUseStructuredFallback,
                    useStructuredToolFallback = stepUseStructuredFallback,
                    replyLanguageHint = spec.replyLanguage,
                    contextWindowTokens = stepContextWindow,
                    historyMessages = history,
                    budgets = PromptSectionBudgets.forContextWindow(stepContextWindow, stepMaxOutTokens),
                    relevantSkills = selectedSkills,
                    hermesMemorySnapshot = memorySnapshot,
                    employeeRewards = rewardManager?.getBadgeTitlesForPrompt(employee.id).orEmpty(),
                    companyRulesMarkdown = companyRulesMd,
                    projectRulesMarkdown = projectRulesMd,
                    persistedTodosText = todosText,
                    agentSystemPromptOverride = agentPromptOverride
                )

                var assembled = PromptAssembler.assemble(stepRequest)

                // Threshold-based structured compaction at >= 70% utilization (P12, T30)
                val didCompact = contextManager.compactIfThresholdReached(
                    systemPrompt = assembled.systemPrompt,
                    history = history,
                    contextWindowTokens = stepContextWindow,
                    maxOutputTokens = stepMaxOutTokens,
                    goal = spec.goal,
                    traceEntries = traceEntries,
                    currentTodos = currentTodos,
                    summarizer = { transcript -> summarizeWithUtilityModel(transcript, stepRoutes) }
                )
                if (didCompact) {
                    compactionCount++
                    assembled = PromptAssembler.assemble(stepRequest.copy(historyMessages = history))
                }

                val stepContextMetrics = contextManager.computeMetrics(
                    systemPrompt = assembled.systemPrompt,
                    history = assembled.retainedHistory,
                    contextWindowTokens = stepContextWindow,
                    maxOutputTokens = stepMaxOutTokens,
                    compactionCount = compactionCount,
                    offloadedToolOutputs = offloadedToolOutputs
                )
                emit(AgentEvent.ContextUpdated(stepContextMetrics))

                val requestMessages = listOf(
                    ChatMessage(MessageRole.SYSTEM, listOf(Part.Text(assembled.systemPrompt)))
                ) + assembled.retainedHistory

                val textBuffer = StringBuilder()
                val emittedToolCalls = mutableListOf<Part.ToolCall>()
                var stepInTokens = 0
                var stepOutTokens = 0
                var stepCost = 0.0
                var stepError: String? = null
                var lastFinishReason: String? = null
                var activeRouteForStep = stepPrimaryRoute

                fallbackExecutor.execute(
                    routes = stepRoutes,
                    requestFactory = { route ->
                        LlmRequest(
                            model = route.modelId,
                            messages = requestMessages,
                            tools = if (stepUseStructuredFallback) emptyList() else allowedTools,
                            temperature = stepRoutes.temperature,
                            maxTokens = stepMaxOutTokens
                        )
                    },
                    onRouteActivated = { route, fallbackUsed ->
                        activeRouteForStep = route
                        lastModelUsed = route.modelId
                        if (fallbackUsed) usedAnyFallback = true
                        emit(AgentEvent.StepStarted(step, maxSteps, route.modelId, fallbackUsed))
                    }
                ).collect { event ->
                    when (event) {
                        is StreamEvent.TextDelta -> {
                            textBuffer.append(event.text)
                            emit(AgentEvent.TextDelta(event.text))
                        }
                        is StreamEvent.ToolCall -> emittedToolCalls.add(
                            Part.ToolCall(
                                id = event.id,
                                name = event.name,
                                argumentsJson = event.argumentsJson
                            )
                        )
                        is StreamEvent.Usage -> {
                            stepInTokens = event.inTokens
                            stepOutTokens = event.outTokens
                            stepCost = event.costUsd
                        }
                        is StreamEvent.Error -> stepError = event.message
                        is StreamEvent.Done -> lastFinishReason = event.finishReason
                    }
                }

                if (stepInTokens > 0 || stepOutTokens > 0 || stepCost > 0.0) {
                    val effectiveStepCost = if (stepCost > 0.0) {
                        stepCost
                    } else {
                        val activeProv = liveProviders.firstOrNull { it.provider.id == activeRouteForStep.providerId }?.provider
                        val activeModel = liveProviders.firstOrNull { it.provider.id == activeRouteForStep.providerId }
                            ?.models?.firstOrNull { it.entity.modelId == activeRouteForStep.modelId }?.entity
                        val pricing = ModelPricingCatalog.resolveDefaults(
                            baseUrl = activeProv?.baseUrl.orEmpty(),
                            modelId = activeRouteForStep.modelId,
                            requestedInPrice = activeModel?.inputPricePer1M ?: 0.0,
                            requestedOutPrice = activeModel?.outputPricePer1M ?: 0.0,
                            requestedCaps = stepModelMeta?.capabilities ?: ProviderCapabilities()
                        )
                        ModelPricingCatalog.estimateCostUsd(
                            inTokens = stepInTokens,
                            outTokens = stepOutTokens,
                            inPricePer1M = pricing.inputPricePer1M,
                            outPricePer1M = pricing.outputPricePer1M
                        )
                    }
                    totalIn += stepInTokens
                    totalOut += stepOutTokens
                    totalCost += effectiveStepCost
                    emit(AgentEvent.UsageUpdated(totalIn, totalOut, totalCost))
                    val usageEmployeeId = employee.id.takeIf { it != RunRouter.SOLO_EXECUTOR_ID }
                    providerRepository.recordUsage(
                        employeeId = usageEmployeeId,
                        projectId = spec.project?.id,
                        providerId = activeRouteForStep.providerId,
                        model = activeRouteForStep.modelId,
                        inTokens = stepInTokens,
                        outTokens = stepOutTokens,
                        costUsd = effectiveStepCost
                    )
                    if (spec.project != null) {
                        val updatedTotalProjSpend = database.storageDao().getProjectSpendUsd(spec.project.id)
                        val currentProj = database.projectDao().getProject(spec.project.id)
                        if (currentProj != null) {
                            database.projectDao().upsertProject(currentProj.copy(spentUsd = updatedTotalProjSpend))
                        }
                    }
                }

                val rawStepText = textBuffer.toString().trim()
                if (stepError != null && rawStepText.isEmpty() && emittedToolCalls.isEmpty()) {
                    if (!stepUseStructuredFallback && allowedTools.isNotEmpty() && isNativeToolUnsupportedError(stepError!!)) {
                        autoDowngradeToolCapability(activeRouteForStep, stepError!!)
                        downgradedToolRoutes.add(activeRouteForStep)
                        supportsToolCalling = false
                        useStructuredFallback = true
                        usedAnyFallback = true
                        continue
                    }
                    turnOpDetail = "Provider call failed on step $step: $stepError"
                    return AgentRunOutcome.Failed(spec.runId, turnOpDetail, step)
                }

                val parsedStructured = if (emittedToolCalls.isEmpty()) {
                    StructuredToolCallParser.parseAndValidate(rawStepText, step, allowedTools)
                } else {
                    StructuredParseOutcome.NotStructured
                }

                if (parsedStructured is StructuredParseOutcome.ValidationError && validationRepairCount < 2) {
                    validationRepairCount++
                    history.add(ChatMessage(MessageRole.ASSISTANT, listOf(Part.Text(rawStepText))))
                    history.add(
                        ChatMessage(
                            MessageRole.USER,
                            listOf(
                                Part.Text(
                                    "Tool call validation failed: ${parsedStructured.message} " +
                                        "Output valid JSON: {\"action\":\"tool_call\",\"tool\":\"...\",\"arguments\":{...}} or {\"action\":\"final\",\"answer\":\"...\"}."
                                )
                            )
                        )
                    )
                    continue
                }

                val resolvedCalls = when {
                    emittedToolCalls.isNotEmpty() -> emittedToolCalls
                    parsedStructured is StructuredParseOutcome.ToolCalls -> parsedStructured.calls
                    else -> emptyList()
                }

                // Length cutoff auto-continuation (P12)
                if (resolvedCalls.isEmpty() &&
                    rawStepText.isNotBlank() &&
                    (lastFinishReason.equals("length", ignoreCase = true) || lastFinishReason.equals("max_tokens", ignoreCase = true)) &&
                    lengthContinuationCount < 3
                ) {
                    lengthContinuationCount++
                    emit(AgentEvent.LengthContinuation(step, lengthContinuationCount))
                    history.add(ChatMessage(MessageRole.ASSISTANT, listOf(Part.Text(rawStepText))))
                    history.add(
                        ChatMessage(
                            MessageRole.USER,
                            listOf(Part.Text("Continue seamlessly from exactly where you stopped without repeating prior text."))
                        )
                    )
                    continue
                }

                if (resolvedCalls.isNotEmpty()) {
                    // Loop detection on tool calls
                    for (call in resolvedCalls) {
                        val sig = "${call.name.trim()}:${call.argumentsJson.trim()}"
                        val count = (toolSignatureCounts[sig] ?: 0) + 1
                        toolSignatureCounts[sig] = count
                        if (count >= LOOP_REPEAT_THRESHOLD) {
                            turnOpDetail = "Loop detected: tool '${call.name}' repeated $LOOP_REPEAT_THRESHOLD times with identical arguments."
                            return AgentRunOutcome.Failed(spec.runId, turnOpDetail, step)
                        }
                    }

                    val (extractedThought, _) = extractThoughtBlock(rawStepText)
                    val currentStepThought = extractedThought ?: if (rawStepText.isNotBlank()) rawStepText.take(800) else null
                    if (!currentStepThought.isNullOrBlank()) {
                        accumulatedThoughts.add(currentStepThought)
                        emit(AgentEvent.Thought(currentStepThought))
                        operationRecorder?.recordInstant(
                            category = "THOUGHT",
                            projectId = spec.project?.id,
                            taskId = spec.task?.id,
                            employeeId = employee.id,
                            title = "${employee.name} (تفكير وتخطيط)",
                            detail = currentStepThought.take(500),
                            status = "SUCCESS"
                        )
                    }

                    val assistantParts = buildList {
                        if (rawStepText.isNotEmpty()) add(Part.Text(rawStepText))
                        if (emittedToolCalls.isNotEmpty()) addAll(resolvedCalls)
                    }
                    history.add(ChatMessage(MessageRole.ASSISTANT, assistantParts))

                    // Separate task.complete from normal tool calls if bundled
                    val taskCompleteCall = resolvedCalls.firstOrNull { it.name == RoleToolCatalog.TASK_COMPLETE }
                    val regularCalls = resolvedCalls.filter { it.name != RoleToolCatalog.TASK_COMPLETE }

                    // 1. PreToolUse hooks (sequential)
                    val preDecisions = regularCalls.map { call ->
                        emit(AgentEvent.ToolCallStarted(step, call.id, call.name, call.argumentsJson))
                        val pre = effectiveHookEngine.onPreToolUse(
                            runId = spec.runId,
                            projectId = spec.project?.id,
                            employeeId = employee.id,
                            toolName = call.name,
                            argumentsJson = call.argumentsJson,
                            compiledRules = compiledRules
                        )
                        if (pre is PreToolHookResult.Block) {
                            violationsInRun++
                            emit(AgentEvent.RuleViolation(pre.ruleId, "PRE_TOOL_USE", pre.reason, violationsInRun))
                        }
                        call to pre
                    }

                    if (violationsInRun >= HookEngine.MAX_VIOLATIONS_PER_RUN) {
                        val reason = "Paused after $violationsInRun rule violations during execution."
                        val cpId = saveCheckpoint(spec, step, maxSteps, history, traceEntries, lastSummary, reason, totalIn, totalOut, totalCost, emit)
                        turnOpStatus = "WARNING"
                        turnOpDetail = reason
                        return AgentRunOutcome.Paused(spec.runId, reason, forBudget = false, checkpointId = cpId)
                    }

                    // 2. Parallelize read-only calls (up to 4 concurrent) while keeping mutating calls sequential
                    val outcomesByIndex = arrayOfNulls<Pair<ToolExecutionOutcome, Long>>(preDecisions.size)
                    val readOnlyIndices = preDecisions.indices.filter { idx ->
                        val (call, pre) = preDecisions[idx]
                        pre !is PreToolHookResult.Block && call.name in RoleToolCatalog.readOnlyTools
                    }
                    val sequentialIndices = preDecisions.indices.filter { it !in readOnlyIndices }

                    if (readOnlyIndices.size > 1) {
                        val semaphore = Semaphore(PARALLEL_READ_CONCURRENCY)
                        coroutineScope {
                            readOnlyIndices.map { idx ->
                                async {
                                    semaphore.withPermit {
                                        val (call, pre) = preDecisions[idx]
                                        val effectiveCall = if (pre is PreToolHookResult.AllowWithModifiedArgs) {
                                            call.copy(argumentsJson = pre.modifiedArgsJson)
                                        } else call
                                        val startMs = System.currentTimeMillis()
                                        val res = executeSingleTool(spec, effectiveProjectId, effectiveTaskId, effectiveCall, emit)
                                        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                                        outcomesByIndex[idx] = res to elapsed
                                    }
                                }
                            }.awaitAll()
                        }
                    } else if (readOnlyIndices.size == 1) {
                        val idx = readOnlyIndices.first()
                        val (call, pre) = preDecisions[idx]
                        val effectiveCall = if (pre is PreToolHookResult.AllowWithModifiedArgs) {
                            call.copy(argumentsJson = pre.modifiedArgsJson)
                        } else call
                        val startMs = System.currentTimeMillis()
                        val res = executeSingleTool(spec, effectiveProjectId, effectiveTaskId, effectiveCall, emit)
                        outcomesByIndex[idx] = res to (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                    }

                    for (idx in sequentialIndices) {
                        val (call, pre) = preDecisions[idx]
                        if (pre is PreToolHookResult.Block) {
                            outcomesByIndex[idx] = ToolExecutionOutcome(
                                source = "hook_engine",
                                content = "BLOCKED by rule '${pre.ruleId}': ${pre.reason}",
                                success = false
                            ) to 0L
                        } else {
                            val effectiveCall = if (pre is PreToolHookResult.AllowWithModifiedArgs) {
                                call.copy(argumentsJson = pre.modifiedArgsJson)
                            } else call
                            val startMs = System.currentTimeMillis()
                            val res = executeSingleTool(spec, effectiveProjectId, effectiveTaskId, effectiveCall, emit)
                            outcomesByIndex[idx] = res to (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                        }
                    }

                    val toolResultParts = mutableListOf<Part>()
                    val useTextToolResult = stepUseStructuredFallback || emittedToolCalls.isEmpty()

                    for (idx in preDecisions.indices) {
                        val (call, _) = preDecisions[idx]
                        val (rawOutcome, elapsedMs) = outcomesByIndex[idx]!!
                        val post = effectiveHookEngine.onPostToolUse(
                            runId = spec.runId,
                            projectId = spec.project?.id,
                            employeeId = employee.id,
                            toolName = call.name,
                            argumentsJson = call.argumentsJson,
                            outcome = rawOutcome,
                            compiledRules = compiledRules
                        )
                        val effectiveOutcome = when (post) {
                            is PostToolHookResult.Continue -> rawOutcome.copy(content = post.content)
                            is PostToolHookResult.Block -> {
                                violationsInRun++
                                emit(AgentEvent.RuleViolation(post.ruleId, "POST_TOOL_USE", post.reason, violationsInRun))
                                ToolExecutionOutcome("hook_engine", post.reason, success = false)
                            }
                        }

                        traceEntries.add(
                            ToolCallTraceEntry(
                                step = step,
                                tool = call.name,
                                source = effectiveOutcome.source,
                                argumentsJson = call.argumentsJson,
                                durationMs = elapsedMs,
                                success = effectiveOutcome.success,
                                outputPreview = effectiveOutcome.content.take(400),
                                thought = currentStepThought
                            )
                        )
                        emit(
                            AgentEvent.ToolCallFinished(
                                step = step,
                                callId = call.id,
                                toolName = call.name,
                                success = effectiveOutcome.success,
                                durationMs = elapsedMs,
                                source = effectiveOutcome.source,
                                preview = effectiveOutcome.content.take(300)
                            )
                        )
                        val contentWithGuidance = if (effectiveOutcome.success) {
                            effectiveOutcome.content
                        } else {
                            buildString {
                                appendLine(effectiveOutcome.content)
                                appendLine()
                                append("[PROBLEM-SOLVING PROTOCOL]: Tool execution failed. Inspect the error, adjust inputs or try another approach, and verify.")
                            }
                        }
                        val offloadRes = contextManager.offloadLargeToolResultIfNeeded(
                            workspaceManager = workspaceManager,
                            projectId = effectiveProjectId,
                            employeeId = employee.id,
                            toolName = call.name,
                            callId = call.id,
                            rawContent = contentWithGuidance
                        )
                        if (offloadRes.wasOffloaded) {
                            offloadedToolOutputs++
                        }
                        val wrapped = UntrustedEnvelope.wrap(call.name, effectiveOutcome.source, offloadRes.contentForHistory)
                        if (useTextToolResult) {
                            toolResultParts.add(Part.Text(wrapped))
                        } else {
                            toolResultParts.add(
                                Part.ToolResult(
                                    toolCallId = call.id,
                                    name = call.name,
                                    content = wrapped,
                                    isError = !effectiveOutcome.success
                                )
                            )
                        }
                    }

                    // 3. Check if task.complete was also called in this step
                    if (taskCompleteCall != null) {
                        val stopResult = effectiveHookEngine.onStop(
                            runId = spec.runId,
                            projectId = spec.project?.id,
                            employeeId = employee.id,
                            replyLanguage = spec.replyLanguage,
                            goal = spec.goal,
                            answerText = rawStepText,
                            taskCompleteCall = taskCompleteCall,
                            allowedToolNames = allowedToolNames,
                            traceEntries = traceEntries,
                            requireExplicitTaskComplete = spec.requireExplicitTaskComplete,
                            compiledRules = compiledRules
                        )
                        when (stopResult) {
                            is StopHookResult.Accept -> {
                                traceEntries.add(
                                    ToolCallTraceEntry(
                                        step = step,
                                        tool = RoleToolCatalog.TASK_COMPLETE,
                                        source = "completion_gate",
                                        argumentsJson = taskCompleteCall.argumentsJson,
                                        durationMs = 0L,
                                        success = true,
                                        outputPreview = stopResult.finalAnswer.take(400),
                                        thought = currentStepThought
                                    )
                                )
                                return finalizeSuccess(
                                    spec = spec,
                                    answer = stopResult.finalAnswer,
                                    modelUsed = lastModelUsed,
                                    usedFallback = usedAnyFallback,
                                    stepsTaken = step,
                                    totalIn = totalIn,
                                    totalOut = totalOut,
                                    totalCost = totalCost,
                                    traceEntries = traceEntries,
                                    thoughts = accumulatedThoughts,
                                    hermesEnabled = hermesEnabled,
                                    selectedSkills = selectedSkills,
                                    onFinished = { status, detail ->
                                        turnOpStatus = status
                                        turnOpDetail = detail
                                    }
                                )
                            }
                            is StopHookResult.Reject -> {
                                violationsInRun++
                                stopRepairCount++
                                emit(AgentEvent.RuleViolation(stopResult.ruleId, "STOP", stopResult.repairPrompt, violationsInRun))
                                if (violationsInRun >= HookEngine.MAX_VIOLATIONS_PER_RUN || stopRepairCount > HookEngine.MAX_STOP_REPAIR_TURNS) {
                                    val reason = "Paused at completion gate: ${stopResult.failedChecks.joinToString("; ")}"
                                    val cpId = saveCheckpoint(spec, step, maxSteps, history, traceEntries, lastSummary, reason, totalIn, totalOut, totalCost, emit)
                                    turnOpStatus = "WARNING"
                                    turnOpDetail = reason
                                    return AgentRunOutcome.Paused(spec.runId, reason, forBudget = false, checkpointId = cpId)
                                }
                                val rejectWrapped = UntrustedEnvelope.wrap(RoleToolCatalog.TASK_COMPLETE, "completion_gate", stopResult.repairPrompt)
                                if (useTextToolResult) {
                                    toolResultParts.add(Part.Text(rejectWrapped))
                                } else {
                                    toolResultParts.add(
                                        Part.ToolResult(
                                            toolCallId = taskCompleteCall.id,
                                            name = RoleToolCatalog.TASK_COMPLETE,
                                            content = rejectWrapped,
                                            isError = true
                                        )
                                    )
                                }
                            }
                        }
                    }

                    if (toolResultParts.isNotEmpty()) {
                        val resultRole = if (useTextToolResult) MessageRole.USER else MessageRole.TOOL
                        history.add(ChatMessage(resultRole, toolResultParts))
                    }
                    lastSummary = rawStepText.lineSequence().firstOrNull { it.isNotBlank() }?.take(180) ?: lastSummary
                    continue
                }

                // Plain-text / Final answer path
                val (extractedThoughtAtEnd, cleanFinalRaw) = extractThoughtBlock(rawStepText)
                if (!extractedThoughtAtEnd.isNullOrBlank() && extractedThoughtAtEnd !in accumulatedThoughts) {
                    accumulatedThoughts.add(extractedThoughtAtEnd)
                    emit(AgentEvent.Thought(extractedThoughtAtEnd))
                }
                val finalAnswer = when (parsedStructured) {
                    is StructuredParseOutcome.FinalAnswer -> parsedStructured.answer
                    else -> extractStructuredFinalAnswer(cleanFinalRaw.ifBlank { rawStepText }, useStructuredFallback)
                }
                if (finalAnswer.isBlank()) {
                    turnOpDetail = "Model produced empty output on step $step."
                    return AgentRunOutcome.Failed(spec.runId, turnOpDetail, step)
                }

                // Stop Hook Verification (Completion Gate)
                val stopResult = effectiveHookEngine.onStop(
                    runId = spec.runId,
                    projectId = spec.project?.id,
                    employeeId = employee.id,
                    replyLanguage = spec.replyLanguage,
                    goal = spec.goal,
                    answerText = finalAnswer,
                    taskCompleteCall = null,
                    allowedToolNames = allowedToolNames,
                    traceEntries = traceEntries,
                    requireExplicitTaskComplete = spec.requireExplicitTaskComplete,
                    compiledRules = compiledRules
                )
                if (stopResult is StopHookResult.Reject) {
                    violationsInRun++
                    stopRepairCount++
                    emit(AgentEvent.RuleViolation(stopResult.ruleId, "STOP", stopResult.repairPrompt, violationsInRun))
                    if (violationsInRun >= HookEngine.MAX_VIOLATIONS_PER_RUN || stopRepairCount > HookEngine.MAX_STOP_REPAIR_TURNS) {
                        val reason = "Completion gate paused run: ${stopResult.failedChecks.joinToString("; ")}"
                        val cpId = saveCheckpoint(spec, step, maxSteps, history, traceEntries, finalAnswer.take(180), reason, totalIn, totalOut, totalCost, emit)
                        turnOpStatus = "WARNING"
                        turnOpDetail = reason
                        return AgentRunOutcome.Paused(spec.runId, reason, forBudget = false, checkpointId = cpId)
                    }
                    history.add(ChatMessage(MessageRole.ASSISTANT, listOf(Part.Text(finalAnswer))))
                    history.add(ChatMessage(MessageRole.USER, listOf(Part.Text(stopResult.repairPrompt))))
                    continue
                }

                val acceptedAnswer = (stopResult as StopHookResult.Accept).finalAnswer
                val outCount = (outputCounts[acceptedAnswer] ?: 0) + 1
                outputCounts[acceptedAnswer] = outCount
                if (outCount >= LOOP_REPEAT_THRESHOLD) {
                    turnOpDetail = "Loop detected: identical output repeated $LOOP_REPEAT_THRESHOLD times."
                    return AgentRunOutcome.Failed(spec.runId, turnOpDetail, step)
                }

                return finalizeSuccess(
                    spec = spec,
                    answer = acceptedAnswer,
                    modelUsed = lastModelUsed,
                    usedFallback = usedAnyFallback,
                    stepsTaken = step,
                    totalIn = totalIn,
                    totalOut = totalOut,
                    totalCost = totalCost,
                    traceEntries = traceEntries,
                    thoughts = accumulatedThoughts,
                    hermesEnabled = hermesEnabled,
                    selectedSkills = selectedSkills,
                    onFinished = { status, detail ->
                        turnOpStatus = status
                        turnOpDetail = detail
                    }
                )
            }

            if (selectedSkills.isNotEmpty() && hermesEnabled) {
                skillManager?.recordSkillUsage(selectedSkills.map { it.id }, success = false)
            }
            val limitReason = "Reached max step limit ($maxSteps). Checkpoint saved — tap Continue to resume with +20 steps."
            val cpId = saveCheckpoint(spec, maxSteps, maxSteps, history, traceEntries, lastSummary, limitReason, totalIn, totalOut, totalCost, emit)
            turnOpStatus = "WARNING"
            turnOpDetail = limitReason
            return AgentRunOutcome.Paused(spec.runId, limitReason, forBudget = false, checkpointId = cpId)
        } finally {
            if (turnOpId != null) {
                withContext(NonCancellable) {
                    operationRecorder?.finishOperation(
                        id = turnOpId,
                        category = "TURN",
                        projectId = spec.project?.id,
                        taskId = spec.task?.id,
                        employeeId = employee.id,
                        title = "${employee.name}: ${spec.task?.title ?: spec.goal.take(60)}",
                        detail = turnOpDetail,
                        status = turnOpStatus,
                        durationMs = (System.currentTimeMillis() - turnOpStarted).coerceAtLeast(0L)
                    )
                }
            }
        }
    }

    private suspend fun executeSingleTool(
        spec: AgentRunSpec,
        projectId: String,
        taskId: String,
        call: Part.ToolCall,
        emit: suspend (AgentEvent) -> Unit
    ): ToolExecutionOutcome {
        if (call.name == RoleToolCatalog.TODO_MANAGE) {
            return handlePersistedTodoTool(spec, call.argumentsJson, emit)
        }
        return toolExecutor.executeTool(projectId, taskId, spec.employee, call)
    }

    private suspend fun handlePersistedTodoTool(
        spec: AgentRunSpec,
        argumentsJson: String,
        emit: suspend (AgentEvent) -> Unit
    ): ToolExecutionOutcome {
        val args = runCatching { json.parseToJsonElement(argumentsJson).jsonObject }.getOrElse { JsonObject(emptyMap()) }
        val op = args["operation"]?.jsonPrimitive?.content?.trim()?.lowercase()
            ?: args["action"]?.jsonPrimitive?.content?.trim()?.lowercase()
            ?: "list"
        val dao = database.agentV5Dao()
        val now = System.currentTimeMillis()
        val existing = dao.getTodosForRun(spec.runId).toMutableList()

        when (op) {
            "clear" -> {
                dao.clearTodosForRun(spec.runId)
                existing.clear()
            }
            "set", "replace" -> {
                dao.clearTodosForRun(spec.runId)
                existing.clear()
                val arr = args["items"]?.jsonArray
                arr?.forEachIndexed { idx, el ->
                    val text = runCatching {
                        if (el is JsonObject) el["text"]?.jsonPrimitive?.content ?: el["title"]?.jsonPrimitive?.content ?: ""
                        else el.jsonPrimitive.content
                    }.getOrDefault("").trim()
                    val done = if (el is JsonObject) el["done"]?.jsonPrimitive?.booleanOrNull ?: false else false
                    val notDoneReason = if (el is JsonObject) el["not_done_reason"]?.jsonPrimitive?.content else null
                    if (text.isNotBlank()) {
                        existing.add(
                            AgentTodoEntity(
                                id = "todo_${UUID.randomUUID().toString().take(8)}",
                                runId = spec.runId,
                                taskId = spec.task?.id,
                                position = idx + 1,
                                text = text,
                                done = done,
                                notDoneReason = notDoneReason,
                                updatedAt = now
                            )
                        )
                    }
                }
                if (existing.isNotEmpty()) dao.upsertTodos(existing)
            }
            "add" -> {
                val singleItem = args["item"]?.jsonPrimitive?.content?.trim().orEmpty()
                val batchItems = args["items"]?.jsonArray?.mapNotNull { el ->
                    runCatching { el.jsonPrimitive.content.trim() }.getOrNull()?.takeIf { it.isNotBlank() }
                }.orEmpty()
                val toAdd = if (batchItems.isNotEmpty()) batchItems else listOfNotNull(singleItem.takeIf { it.isNotBlank() })
                if (toAdd.isEmpty()) {
                    return ToolExecutionOutcome("todo.manage", "Provide 'item' or 'items' to add.", success = false)
                }
                var pos = (existing.maxOfOrNull { it.position } ?: 0) + 1
                toAdd.forEach { text ->
                    existing.add(
                        AgentTodoEntity(
                            id = "todo_${UUID.randomUUID().toString().take(8)}",
                            runId = spec.runId,
                            taskId = spec.task?.id,
                            position = pos++,
                            text = text,
                            done = false,
                            updatedAt = now
                        )
                    )
                }
                dao.upsertTodos(existing)
            }
            "complete", "update" -> {
                val itemText = args["item"]?.jsonPrimitive?.content?.trim().orEmpty()
                val todoId = args["id"]?.jsonPrimitive?.content?.trim().orEmpty()
                val pos = args["position"]?.jsonPrimitive?.intOrNull ?: args["index"]?.jsonPrimitive?.intOrNull
                val doneVal = args["done"]?.jsonPrimitive?.booleanOrNull ?: true
                val reasonVal = args["not_done_reason"]?.jsonPrimitive?.content?.trim()
                val targetIdx = existing.indexOfFirst { t ->
                    (todoId.isNotBlank() && t.id == todoId) ||
                        (pos != null && t.position == pos) ||
                        (itemText.isNotBlank() && t.text.equals(itemText, ignoreCase = true)) ||
                        (itemText.isNotBlank() && t.text.contains(itemText, ignoreCase = true))
                }
                if (targetIdx >= 0) {
                    val updated = existing[targetIdx].copy(
                        done = doneVal,
                        notDoneReason = reasonVal,
                        updatedAt = now
                    )
                    existing[targetIdx] = updated
                    dao.upsertTodo(updated)
                } else if (itemText.isNotBlank()) {
                    val added = AgentTodoEntity(
                        id = "todo_${UUID.randomUUID().toString().take(8)}",
                        runId = spec.runId,
                        taskId = spec.task?.id,
                        position = (existing.maxOfOrNull { it.position } ?: 0) + 1,
                        text = itemText,
                        done = doneVal,
                        notDoneReason = reasonVal,
                        updatedAt = now
                    )
                    existing.add(added)
                    dao.upsertTodo(added)
                }
            }
            else -> Unit // "list"
        }

        val fresh = dao.getTodosForRun(spec.runId)
        emit(AgentEvent.ChecklistUpdated(spec.runId, fresh))
        val formatted = if (fresh.isEmpty()) {
            "Checklist is empty."
        } else {
            fresh.joinToString("\n") { t ->
                val mark = if (t.done) "[x]" else "[ ]"
                val reason = if (!t.notDoneReason.isNullOrBlank()) " (${t.notDoneReason})" else ""
                "${t.position}. $mark ${t.text}$reason"
            }
        }
        return ToolExecutionOutcome(source = "todo.manage", content = formatted, success = true)
    }

    private suspend fun finalizeSuccess(
        spec: AgentRunSpec,
        answer: String,
        modelUsed: String,
        usedFallback: Boolean,
        stepsTaken: Int,
        totalIn: Int,
        totalOut: Int,
        totalCost: Double,
        traceEntries: List<ToolCallTraceEntry>,
        thoughts: List<String>,
        hermesEnabled: Boolean,
        selectedSkills: List<com.example.data.room.entity.SkillEntity>,
        onFinished: (String, String) -> Unit
    ): AgentRunOutcome.Success {
        val summary = answer.lineSequence().firstOrNull { it.isNotBlank() }?.take(200) ?: answer.take(200)
        val payload = TaskResultPayload(
            summary = summary,
            rawOutput = answer,
            modelUsed = modelUsed,
            usedFallback = usedFallback,
            stepsTaken = stepsTaken,
            totalInTokens = totalIn,
            totalOutTokens = totalOut,
            totalCostUsd = totalCost,
            thoughts = thoughts
        )
        val payloadJson = json.encodeToString(payload)
        val traceJson = json.encodeToString(traceEntries)

        if (spec.resumeCheckpoint != null) {
            database.agentV5Dao().upsertCheckpoint(spec.resumeCheckpoint.copy(canResume = false, updatedAt = System.currentTimeMillis()))
        }

        if (hermesEnabled) {
            if (selectedSkills.isNotEmpty()) {
                skillManager?.recordSkillUsage(selectedSkills.map { it.id }, success = true)
            }
            if (spec.task != null && spec.project != null) {
                skillManager?.maybeExtractSkillAfterTask(
                    projectId = spec.project.id,
                    taskId = spec.task.id,
                    taskTitle = spec.task.title,
                    taskDescription = spec.task.description,
                    employee = spec.employee,
                    stepsTaken = stepsTaken,
                    traceEntries = traceEntries,
                    finalSummary = payload.summary
                )
                hermesMemoryEngine?.onTaskCompletedNudge(
                    projectId = spec.project.id,
                    taskId = spec.task.id,
                    taskTitle = spec.task.title,
                    employee = spec.employee,
                    summary = payload.summary,
                    projectLanguage = spec.project.language
                )
            }
        }
        if (spec.project != null && spec.task != null) {
            rewardManager?.evaluateAndAward(
                employee = spec.employee,
                projectId = spec.project.id,
                taskId = spec.task.id,
                stepsTaken = stepsTaken,
                traceEntries = traceEntries,
                hasHadFailures = spec.task.reworkCount > 0,
                generatedDoc = traceEntries.any { it.argumentsJson.contains(".pdf", ignoreCase = true) }
            )
        }

        onFinished("SUCCESS", "Completed in $stepsTaken step(s), ${traceEntries.size} tool call(s) — $summary")
        return AgentRunOutcome.Success(
            runId = spec.runId,
            summary = summary,
            rawOutput = answer,
            modelUsed = modelUsed,
            usedFallback = usedFallback,
            stepsTaken = stepsTaken,
            totalInTokens = totalIn,
            totalOutTokens = totalOut,
            totalCostUsd = totalCost,
            trace = traceEntries,
            thoughts = thoughts,
            payloadJson = payloadJson,
            traceJson = traceJson
        )
    }

    private suspend fun saveCheckpoint(
        spec: AgentRunSpec,
        stepReached: Int,
        maxSteps: Int,
        history: List<ChatMessage>,
        trace: List<ToolCallTraceEntry>,
        summary: String,
        pauseReason: String,
        inTokens: Int,
        outTokens: Int,
        costUsd: Double,
        emit: suspend (AgentEvent) -> Unit
    ): String {
        val cpId = spec.resumeCheckpoint?.id ?: "cp_${UUID.randomUUID().toString().take(10)}"
        val todos = runCatching { database.agentV5Dao().getTodosForRun(spec.runId) }.getOrDefault(emptyList())
        val files = if (spec.project != null) {
            runCatching { database.storageDao().observeFileRecords(spec.project.id).first().map { it.path } }.getOrDefault(emptyList())
        } else emptyList()
        val now = System.currentTimeMillis()
        val cp = RunCheckpointEntity(
            id = cpId,
            runId = spec.runId,
            mode = spec.mode.name,
            projectId = spec.project?.id,
            taskId = spec.task?.id,
            employeeId = spec.employee.id,
            goal = spec.goal,
            stepReached = stepReached,
            maxSteps = maxSteps,
            historyJson = serializeHistory(history),
            traceJson = json.encodeToString(trace),
            todosJson = json.encodeToString(todos.map { "${it.position}. [${if (it.done) "x" else " "}] ${it.text}" }),
            filesJson = json.encodeToString(files),
            summary = summary.take(300),
            pauseReason = pauseReason.take(300),
            totalInTokens = inTokens,
            totalOutTokens = outTokens,
            totalCostUsd = costUsd,
            canResume = true,
            createdAt = spec.resumeCheckpoint?.createdAt ?: now,
            updatedAt = now
        )
        database.agentV5Dao().upsertCheckpoint(cp)
        emit(AgentEvent.CheckpointSaved(cpId, stepReached, pauseReason))
        return cpId
    }

    private fun serializeHistory(history: List<ChatMessage>): String {
        val dtos = history.takeLast(40).map { msg ->
            CheckpointMessageDto(
                role = msg.role.name,
                texts = msg.parts.filterIsInstance<Part.Text>().map { it.text.take(4_000) },
                toolCalls = msg.parts.filterIsInstance<Part.ToolCall>().map {
                    CheckpointToolCallDto(it.id, it.name, it.argumentsJson)
                },
                toolResults = msg.parts.filterIsInstance<Part.ToolResult>().map {
                    CheckpointToolResultDto(it.toolCallId, it.name, it.content.take(4_000), it.isError)
                }
            )
        }
        return json.encodeToString(dtos)
    }

    private fun deserializeHistory(rawJson: String): List<ChatMessage> {
        if (rawJson.isBlank()) return emptyList()
        val dtos = runCatching { json.decodeFromString<List<CheckpointMessageDto>>(rawJson) }.getOrDefault(emptyList())
        return dtos.map { dto ->
            val role = runCatching { MessageRole.valueOf(dto.role) }.getOrDefault(MessageRole.USER)
            val parts = buildList {
                dto.texts.forEach { add(Part.Text(it)) }
                dto.toolCalls.forEach { add(Part.ToolCall(it.id, it.name, it.argumentsJson)) }
                dto.toolResults.forEach { add(Part.ToolResult(it.toolCallId, it.name, it.content, it.isError)) }
            }
            ChatMessage(role, parts)
        }
    }

    internal fun isNativeToolUnsupportedError(errorMessage: String): Boolean {
        val lower = errorMessage.lowercase()
        val explicitToolRejectionPhrases = listOf(
            "does not support tool",
            "doesn't support tool",
            "do not support tool",
            "does not support function",
            "tool calling is not supported",
            "tool use is not supported",
            "tools is not supported",
            "tools are not supported",
            "function calling is not supported",
            "tool_choice is not supported"
        )
        if (explicitToolRejectionPhrases.any { lower.contains(it) }) return true
        val schemaFieldReject = lower.contains("unknown field") ||
            lower.contains("unrecognized request argument") ||
            lower.contains("unsupported parameter") ||
            lower.contains("extra inputs are not permitted")
        val mentionsToolField = lower.contains("'tools'") || lower.contains("\"tools\"") ||
            lower.contains("parameter 'tools'") || lower.contains("tools") || lower.contains("function_declarations")
        return schemaFieldReject && mentionsToolField
    }

    private suspend fun autoDowngradeToolCapability(route: ModelRoute, errorDetail: String) {
        val providers = providerRepository.observeProviders().first()
        val model = providers.firstOrNull { it.provider.id == route.providerId }
            ?.models?.firstOrNull { it.entity.modelId == route.modelId }
            ?: return
        if (!model.capabilities.toolCalling) return
        val now = System.currentTimeMillis()
        val updatedCaps = model.capabilities.copy(
            toolCalling = false,
            toolDowngradeExpiresAt = now + TOOL_DOWNGRADE_TTL_MS,
            lastProbedAt = now,
            probeSummary = "auto-downgraded: tools=structured-fallback (24h)"
        )
        providerRepository.saveModel(
            providerId = route.providerId,
            modelId = route.modelId,
            capabilities = updatedCaps,
            inputPricePer1M = model.entity.inputPricePer1M,
            outputPricePer1M = model.entity.outputPricePer1M
        )
        database.storageDao().insertAuditLog(
            AuditLogEntity(
                id = UUID.randomUUID().toString(),
                actor = "agent_runtime",
                action = "CAPABILITY_AUTO_UPDATED",
                detail = "Switched ${route.providerId}/${route.modelId} toolCalling=false (expires in 24h) after native tool error: ${errorDetail.take(160)}",
                createdAt = now
            )
        )
    }

    private suspend fun isExecutionPaused(projectId: String): Boolean {
        if (database.storageDao().getSetting(AgentTurnLoop.KEY_COMPANY_PAUSED) == "true") return true
        if (database.storageDao().getSetting("${AgentTurnLoop.KEY_PROJECT_PAUSED_PREFIX}$projectId") == "true") return true
        val latestProj = database.projectDao().getProject(projectId)
        return latestProj?.status == ProjectStatus.PAUSED || latestProj?.status == ProjectStatus.STOPPED
    }

    private suspend fun summarizeWithUtilityModel(
        transcript: String,
        fallbackRoutes: com.example.domain.models.ResolvedEmployeeRoutes
    ): String? {
        val utility = providerRepository.observeUtilityModel().first()
        val uProv = utility.providerId?.trim().orEmpty()
        val uModel = utility.modelId?.trim().orEmpty()
        val routes = if (uProv.isNotEmpty() && uModel.isNotEmpty()) {
            com.example.domain.models.ResolvedEmployeeRoutes(
                primary = ModelRoute(uProv, uModel),
                fallback = fallbackRoutes.primary,
                temperature = 0.1
            )
        } else {
            fallbackRoutes
        }

        val sb = StringBuilder()
        runCatching {
            fallbackExecutor.execute(
                routes = routes,
                requestFactory = { route ->
                    LlmRequest(
                        model = route.modelId,
                        messages = listOf(
                            ChatMessage(
                                MessageRole.SYSTEM,
                                listOf(Part.Text("Produce a structured state summary preserving: Goal, Completed Steps, Modified Files, Key Errors/Fixes, Decisions, and Next Pending Steps."))
                            ),
                            ChatMessage(MessageRole.USER, listOf(Part.Text(transcript.take(4000))))
                        ),
                        temperature = 0.1
                    )
                }
            ).collect { ev ->
                if (ev is StreamEvent.TextDelta) sb.append(ev.text)
            }
        }
        return sb.toString().trim().takeIf { it.isNotEmpty() }
    }

    private fun extractStructuredFinalAnswer(raw: String, usedFallback: Boolean): String {
        if (!usedFallback) return raw
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return raw
        val candidate = raw.substring(start, end + 1)
        val obj = runCatching { json.parseToJsonElement(candidate).jsonObject }.getOrNull() ?: return raw
        val action = obj["action"]?.jsonPrimitive?.content.orEmpty()
        val ans = obj["answer"]?.jsonPrimitive?.content.orEmpty()
        return if (action.equals("final", ignoreCase = true) && ans.isNotBlank()) ans else raw
    }

    private fun formatTodosForPrompt(todos: List<AgentTodoEntity>): String {
        if (todos.isEmpty()) return ""
        return todos.joinToString("\n") { t ->
            val mark = if (t.done) "[x]" else "[ ]"
            val reason = if (!t.notDoneReason.isNullOrBlank()) " — reason: ${t.notDoneReason}" else ""
            "${t.position}. $mark ${t.text}$reason"
        }
    }

    private fun startOfTodayUtcMs(): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    internal fun extractThoughtBlock(raw: String): Pair<String?, String> {
        if (raw.isBlank()) return null to ""
        val thoughtTagRegex = Regex("(?s)<(thought|thinking|think)>(.*?)</\\1>", RegexOption.IGNORE_CASE)
        val matches = thoughtTagRegex.findAll(raw).toList()
        if (matches.isNotEmpty()) {
            val combinedThought = matches.mapNotNull { it.groupValues[2].trim().takeIf(String::isNotBlank) }.joinToString("\n\n")
            val cleaned = thoughtTagRegex.replace(raw, "").trim()
            return (combinedThought.takeIf { it.isNotBlank() }) to cleaned
        }
        val openTagRegex = Regex("<(thought|thinking|think)>", RegexOption.IGNORE_CASE)
        val openMatch = openTagRegex.find(raw)
        if (openMatch != null) {
            val thought = raw.substring(openMatch.range.last + 1)
                .replace(Regex("</(thought|thinking|think)>", RegexOption.IGNORE_CASE), "")
                .trim()
            val cleaned = raw.substring(0, openMatch.range.first).trim()
            return (thought.takeIf { it.isNotBlank() }) to cleaned
        }
        return null to raw
    }
}
