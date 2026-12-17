package com.example.ui.screens

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.room.dao.AgentV5Dao
import com.example.data.room.entity.ApprovalEntity
import com.example.data.room.entity.ProjectEntity
import com.example.domain.engine.AgentEvent
import com.example.domain.engine.AgentRunOutcome
import com.example.domain.engine.RunClassification
import com.example.domain.engine.RunRouter
import com.example.domain.engine.SoloRunStreamEvent
import com.example.domain.models.AppLanguage
import com.example.domain.models.ClarifyingQuestionItem
import com.example.domain.models.ExecutionMode
import com.example.domain.models.ProjectBrief
import com.example.domain.models.ProjectStatus
import com.example.domain.repository.PendingAttachment
import com.example.domain.repository.ProjectRepository
import com.example.domain.usecases.RoutingSlashCommandHandler
import com.example.domain.usecases.SlashCommandContext
import com.example.domain.usecases.SlashCommandOutcome
import com.example.ui.components.AgentStepUi
import com.example.ui.components.ScreenUiState
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

data class CommandContentData(
    val projects: List<ProjectEntity>,
    val activeProject: ProjectEntity? = null,
    val activeBrief: ProjectBrief? = null,
    val pendingQuestions: List<ClarifyingQuestionItem> = emptyList(),
    val pendingApprovals: List<ApprovalEntity> = emptyList(),
    val isProcessing: Boolean = false,
    val currentClarificationAnswers: Map<Int, String> = emptyMap(),
    val executionMode: ExecutionMode = ExecutionMode.AUTO,
    val soloState: SoloRunUiState = SoloRunUiState()
)

class CommandViewModel(
    private val projectRepository: ProjectRepository,
    private val demoProjectRunner: com.example.domain.usecases.DemoProjectRunner? = null,
    private val routingSlashCommandHandler: RoutingSlashCommandHandler? = null,
    private val runRouter: RunRouter? = null,
    private val agentV5Dao: AgentV5Dao? = null
) : ViewModel() {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val isProcessing = MutableStateFlow(false)
    private val activeProjectId = MutableStateFlow<String?>(null)
    private val pendingQuestions = MutableStateFlow<List<ClarifyingQuestionItem>>(emptyList())
    private val clarificationAnswers = MutableStateFlow<Map<Int, String>>(emptyMap())
    private val executionMode = MutableStateFlow(ExecutionMode.AUTO)
    private val soloState = MutableStateFlow(SoloRunUiState())
    private val loadError = MutableStateFlow<String?>(null)
    private val _events = MutableSharedFlow<String>()
    val events = _events.asSharedFlow()
    private var soloJob: Job? = null

    val uiState: StateFlow<ScreenUiState<CommandContentData>> = combine(
        projectRepository.observeProjects(),
        projectRepository.observeAllPendingApprovals(),
        activeProjectId,
        pendingQuestions,
        isProcessing,
        clarificationAnswers,
        executionMode,
        soloState,
        loadError
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        val projects = values[0] as List<ProjectEntity>
        @Suppress("UNCHECKED_CAST")
        val approvals = values[1] as List<ApprovalEntity>
        val activeId = values[2] as String?
        @Suppress("UNCHECKED_CAST")
        val questions = values[3] as List<ClarifyingQuestionItem>
        val processing = values[4] as Boolean
        @Suppress("UNCHECKED_CAST")
        val answers = values[5] as Map<Int, String>
        val execMode = values[6] as ExecutionMode
        val solo = values[7] as SoloRunUiState
        val err = values[8] as String?

        val activeProj = projects.firstOrNull { it.id == activeId } ?: projects.firstOrNull()
        val parsedBrief = activeProj?.briefJson?.let { raw ->
            runCatching { json.decodeFromString<ProjectBrief>(raw) }.getOrNull()
        }

        when {
            err != null -> ScreenUiState.Error(err)
            else -> ScreenUiState.Content(
                CommandContentData(
                    projects = projects,
                    activeProject = activeProj,
                    activeBrief = parsedBrief,
                    pendingQuestions = if (activeProj?.status == ProjectStatus.CLARIFYING) questions else emptyList(),
                    pendingApprovals = approvals,
                    isProcessing = processing,
                    currentClarificationAnswers = answers,
                    executionMode = execMode,
                    soloState = solo
                )
            )
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ScreenUiState.Loading
    )

    fun setExecutionMode(mode: ExecutionMode) {
        executionMode.value = mode
    }

    fun submitRequest(
        rawRequest: String,
        language: AppLanguage,
        attachments: List<PendingAttachment> = emptyList(),
        priority: String = "NORMAL",
        deadline: String = ""
    ) {
        val clean = rawRequest.trim()
        if (clean.isEmpty()) return
        if (routingSlashCommandHandler?.isRoutingSlashCommand(clean) == true) {
            viewModelScope.launch {
                isProcessing.value = true
                loadError.value = null
                when (
                    val outcome = routingSlashCommandHandler.handleIfCommand(
                        rawInput = clean,
                        context = SlashCommandContext.COMMAND_DESK,
                        activeProjectId = activeProjectId.value
                    )
                ) {
                    is SlashCommandOutcome.Handled -> _events.emit(outcome.message)
                    is SlashCommandOutcome.Error -> _events.emit(outcome.message)
                    SlashCommandOutcome.NotACommand -> Unit
                }
                isProcessing.value = false
            }
            return
        }
        val metadataLine = buildList {
            if (priority.isNotBlank() && priority != "NORMAL") add("Priority: $priority")
            if (deadline.isNotBlank()) add("Deadline: ${deadline.trim()}")
        }.joinToString(" | ")
        val enrichedRequest = if (metadataLine.isNotEmpty()) "$clean\n[$metadataLine]" else clean

        val router = runRouter
        val decision = router?.classifyRequest(enrichedRequest, executionMode.value)
        if (router != null && decision?.mode == RunClassification.SOLO && attachments.isEmpty()) {
            launchSoloRun(router, enrichedRequest, language)
            return
        }

        viewModelScope.launch {
            isProcessing.value = true
            loadError.value = null
            projectRepository.submitProjectAndRunAutonomously(enrichedRequest, language.code, attachments)
                .onSuccess { projId ->
                    activeProjectId.value = projId
                    pendingQuestions.value = projectRepository.getPendingClarifications(projId)
                    clarificationAnswers.value = emptyMap()
                    val proj = projectRepository.getProject(projId)
                    val msg = when (proj?.status) {
                        ProjectStatus.CLARIFYING -> "External blocker requires Chairman attention."
                        ProjectStatus.AWAITING_APPROVAL -> "Plan ready for Chairman approval."
                        ProjectStatus.DELIVERED -> "Project completed & delivered!"
                        ProjectStatus.FAILED_WITH_REPORT -> "Stopped with failure report — check Timeline & Approvals."
                        else -> "Autonomous execution started!"
                    }
                    _events.emit(msg)
                }
                .onFailure { ex ->
                    loadError.value = ex.message ?: "Failed to submit request"
                    _events.emit(ex.message ?: "Failed to submit request")
                }
            isProcessing.value = false
        }
    }

    private fun launchSoloRun(router: RunRouter, request: String, language: AppLanguage) {
        soloJob?.cancel()
        soloJob = viewModelScope.launch {
            isProcessing.value = true
            loadError.value = null
            soloState.value = SoloRunUiState(isRunning = true)
            runCatching {
                router.runSoloStreaming(request, language.code).collect { ev ->
                    handleSoloStreamEvent(ev)
                }
            }.onFailure { ex ->
                soloState.value = soloState.value.copy(
                    isRunning = false,
                    errorMessage = ex.message ?: "Solo execution failed"
                )
                _events.emit(ex.message ?: "Solo execution failed")
            }
            isProcessing.value = false
        }
    }

    fun resumeSoloCheckpoint(checkpointId: String) {
        val router = runRouter ?: return
        soloJob?.cancel()
        soloJob = viewModelScope.launch {
            isProcessing.value = true
            soloState.value = soloState.value.copy(isRunning = true, errorMessage = null, checkpoint = null)
            runCatching {
                router.resumeSoloStreaming(checkpointId).collect { ev ->
                    handleSoloStreamEvent(ev)
                }
            }.onFailure { ex ->
                soloState.value = soloState.value.copy(isRunning = false, errorMessage = ex.message)
                _events.emit(ex.message ?: "Resume failed")
            }
            isProcessing.value = false
        }
    }

    fun stopSoloRun() {
        soloJob?.cancel()
        soloJob = null
        isProcessing.value = false
        soloState.value = soloState.value.copy(
            isRunning = false,
            errorMessage = "Stopped by Chairman."
        )
    }

    private suspend fun handleSoloStreamEvent(ev: SoloRunStreamEvent) {
        when (ev) {
            is SoloRunStreamEvent.Started -> {
                activeProjectId.value = ev.projectId
                soloState.value = soloState.value.copy(
                    isRunning = true,
                    projectId = ev.projectId,
                    runId = ev.runId,
                    employeeName = ev.employee.name,
                    routingReason = ev.routingReason
                )
            }
            is SoloRunStreamEvent.RuntimeEvent -> when (val ae = ev.event) {
                is AgentEvent.RunStarted -> {
                    soloState.value = soloState.value.copy(modelId = ae.modelId)
                }
                is AgentEvent.StepStarted -> {
                    soloState.value = soloState.value.copy(
                        modelId = ae.modelId,
                        fallbackUsed = ae.fallbackUsed
                    )
                }
                is AgentEvent.TextDelta -> {
                    soloState.value = soloState.value.copy(
                        streamingBuffer = soloState.value.streamingBuffer + ae.text
                    )
                }
                is AgentEvent.Thought -> Unit
                is AgentEvent.ToolCallStarted -> {
                    val item = AgentStepUi(
                        id = ae.callId,
                        step = ae.step,
                        toolName = ae.toolName,
                        argumentsPreview = ae.argumentsJson.take(180),
                        isRunning = true
                    )
                    soloState.value = soloState.value.copy(
                        toolSteps = soloState.value.toolSteps + item
                    )
                }
                is AgentEvent.ToolCallFinished -> {
                    soloState.value = soloState.value.copy(
                        toolSteps = soloState.value.toolSteps.map { stepUi ->
                            if (stepUi.id == ae.callId) {
                                stepUi.copy(
                                    isRunning = false,
                                    success = ae.success,
                                    durationMs = ae.durationMs,
                                    outputPreview = ae.preview
                                )
                            } else stepUi
                        }
                    )
                }
                is AgentEvent.ChecklistUpdated -> {
                    soloState.value = soloState.value.copy(todos = ae.todos)
                }
                is AgentEvent.RuleViolation -> Unit
                is AgentEvent.LengthContinuation -> Unit
                is AgentEvent.CheckpointSaved -> {
                    val cp = agentV5Dao?.getCheckpoint(ae.checkpointId)
                    soloState.value = soloState.value.copy(checkpoint = cp)
                }
                is AgentEvent.UsageUpdated -> {
                    soloState.value = soloState.value.copy(
                        inTokens = ae.inTokens,
                        outTokens = ae.outTokens,
                        costUsd = ae.costUsd
                    )
                }
                is AgentEvent.ContextUpdated -> {
                    soloState.value = soloState.value.copy(
                        contextUtilizationPct = (ae.metrics.utilizationRatio * 100f).toInt().coerceIn(0, 100),
                        contextUsedTokens = ae.metrics.usedTokens,
                        contextWindowTokens = ae.metrics.contextWindowTokens,
                        compactionCount = ae.metrics.compactionCount
                    )
                }
                is AgentEvent.Completed -> when (val outcome = ae.outcome) {
                    is AgentRunOutcome.Success -> {
                        soloState.value = soloState.value.copy(
                            isRunning = false,
                            finalOutput = outcome.rawOutput.ifBlank { outcome.summary },
                            streamingBuffer = "",
                            inTokens = outcome.totalInTokens,
                            outTokens = outcome.totalOutTokens,
                            costUsd = outcome.totalCostUsd
                        )
                        _events.emit("Solo task completed in ${outcome.stepsTaken} step(s)!")
                    }
                    is AgentRunOutcome.Paused -> {
                        val cp = outcome.checkpointId?.let { agentV5Dao?.getCheckpoint(it) }
                        soloState.value = soloState.value.copy(
                            isRunning = false,
                            checkpoint = cp,
                            errorMessage = outcome.reason
                        )
                        _events.emit("Solo run paused: ${outcome.reason}")
                    }
                    is AgentRunOutcome.Failed -> {
                        soloState.value = soloState.value.copy(
                            isRunning = false,
                            errorMessage = outcome.reason
                        )
                        _events.emit(outcome.reason)
                    }
                }
            }
        }
    }

    fun answerClarification(qNum: Int, answer: String) {
        val current = clarificationAnswers.value.toMutableMap()
        current[qNum] = answer
        clarificationAnswers.value = current
    }

    fun submitClarifications(projectId: String) {
        val answers = clarificationAnswers.value
        if (answers.isEmpty()) return
        viewModelScope.launch {
            isProcessing.value = true
            projectRepository.submitClarificationAnswers(projectId, answers)
                .onSuccess { intake ->
                    pendingQuestions.value = if (intake.isReady) emptyList() else intake.questions
                    clarificationAnswers.value = emptyMap()
                    if (intake.isReady) {
                        projectRepository.continueAutonomousPipeline(projectId)
                    }
                    _events.emit(if (intake.isReady) "Brief ready — autonomous pipeline resumed!" else "Clarifications submitted.")
                }
                .onFailure { ex -> _events.emit(ex.message ?: "Failed to submit clarifications") }
            isProcessing.value = false
        }
    }

    fun runCooRouting(projectId: String) {
        viewModelScope.launch {
            isProcessing.value = true
            projectRepository.executeCooRouting(projectId)
                .onSuccess { routing ->
                    _events.emit("COO routed project across ${routing.primaryDepartments.size} departments!")
                }
                .onFailure { ex -> _events.emit(ex.message ?: "Routing failed") }
            isProcessing.value = false
        }
    }

    fun selectProject(projectId: String) {
        activeProjectId.value = projectId
        viewModelScope.launch {
            pendingQuestions.value = projectRepository.getPendingClarifications(projectId)
            clarificationAnswers.value = emptyMap()
        }
    }

    fun runDemoProject(language: AppLanguage, onStarted: (String) -> Unit = {}) {
        val runner = demoProjectRunner ?: return
        viewModelScope.launch {
            isProcessing.value = true
            loadError.value = null
            runner.launchDemoProject(language)
                .onSuccess { projId ->
                    activeProjectId.value = projId
                    pendingQuestions.value = emptyList()
                    clarificationAnswers.value = emptyMap()
                    _events.emit("Demo project launched! Tracking execution in Projects.")
                    onStarted(projId)
                }
                .onFailure { ex ->
                    _events.emit(ex.message ?: "Failed to launch demo project")
                }
            isProcessing.value = false
        }
    }

    fun clearError() {
        loadError.value = null
    }
}
