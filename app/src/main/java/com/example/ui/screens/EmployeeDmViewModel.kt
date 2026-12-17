package com.example.ui.screens

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.room.dao.AgentV5Dao
import com.example.data.room.dao.CollaborationDao
import com.example.data.room.entity.AgentTodoEntity
import com.example.data.room.entity.EmployeeEntity
import com.example.data.room.entity.MessageEntity
import com.example.data.room.entity.RunCheckpointEntity
import com.example.domain.engine.AgentEvent
import com.example.domain.engine.AgentRunMode
import com.example.domain.engine.AgentRunOutcome
import com.example.domain.engine.AgentRunSpec
import com.example.domain.engine.AgentRuntime
import com.example.domain.engine.PromptAssembler
import com.example.domain.engine.PromptAssemblyRequest
import com.example.domain.models.AppLanguage
import com.example.domain.models.ChatMessage
import com.example.domain.models.LlmRequest
import com.example.domain.models.MessageRole
import com.example.domain.models.MessageScope
import com.example.domain.models.Part
import com.example.domain.models.ProviderType
import com.example.domain.models.StreamEvent
import com.example.domain.models.ToolSpec
import com.example.domain.repository.OrganizationRepository
import com.example.domain.repository.ProviderRepository
import com.example.domain.usecases.EmployeeModelResolver
import com.example.domain.usecases.FallbackLlmExecutor
import com.example.domain.usecases.RoutingSlashCommandHandler
import com.example.domain.usecases.SlashCommandContext
import com.example.domain.usecases.SlashCommandOutcome
import com.example.ui.components.AgentStepUi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.util.UUID

data class EmployeeDmUiState(
    val employee: EmployeeEntity? = null,
    val activeProviderLabel: String = "",
    val activeModelId: String = "",
    val fallbackActivated: Boolean = false,
    val messages: List<MessageEntity> = emptyList(),
    val streamingBuffer: String = "",
    val isStreaming: Boolean = false,
    val lastInTokens: Int = 0,
    val lastOutTokens: Int = 0,
    val lastCostUsd: Double = 0.0,
    val lastUsageEstimated: Boolean = false,
    val errorMessage: String? = null,
    val toolSteps: List<AgentStepUi> = emptyList(),
    val activeTodos: List<AgentTodoEntity> = emptyList(),
    val activeCheckpoint: RunCheckpointEntity? = null
)

private data class DmRuntimeState(
    val streamingBuffer: String = "",
    val isStreaming: Boolean = false,
    val activeProviderLabel: String = "",
    val activeModelId: String = "",
    val fallbackActivated: Boolean = false,
    val lastInTokens: Int = 0,
    val lastOutTokens: Int = 0,
    val lastCostUsd: Double = 0.0,
    val lastUsageEstimated: Boolean = false,
    val errorMessage: String? = null,
    val toolSteps: List<AgentStepUi> = emptyList(),
    val activeTodos: List<AgentTodoEntity> = emptyList()
)

@OptIn(ExperimentalCoroutinesApi::class)
class EmployeeDmViewModel(
    private val organizationRepository: OrganizationRepository,
    private val providerRepository: ProviderRepository,
    private val collaborationDao: CollaborationDao,
    private val modelResolver: EmployeeModelResolver,
    private val fallbackExecutor: FallbackLlmExecutor,
    private val routingSlashCommandHandler: RoutingSlashCommandHandler? = null,
    private val agentRuntime: AgentRuntime? = null,
    private val agentV5Dao: AgentV5Dao? = null
) : ViewModel() {

    private val json = Json { ignoreUnknownKeys = true }
    private val activeEmployeeId = MutableStateFlow<String?>(null)
    private val runtime = MutableStateFlow(DmRuntimeState())
    private var activeJob: Job? = null

    val uiState: StateFlow<EmployeeDmUiState> = activeEmployeeId
        .flatMapLatest { empId ->
            if (empId.isNullOrBlank()) {
                flowOf(EmployeeDmUiState())
            } else {
                val checkpointFlow = agentV5Dao?.observeLatestResumableForEmployee(empId) ?: flowOf(null)
                combine(
                    organizationRepository.observeEmployee(empId),
                    providerRepository.observeProviders(),
                    providerRepository.observeDefaultModel(),
                    collaborationDao.observeMessages(MessageScope.DM, empId),
                    combine(runtime, checkpointFlow) { rt, cp -> rt to cp }
                ) { emp, providers, defaultModel, messages, (rt, cp) ->
                    val enabledIds = providers
                        .filter { it.provider.enabled && it.provider.type != ProviderType.VIDEO_ENDPOINT }
                        .map { it.provider.id }
                        .toSet()
                    val resolved = modelResolver.resolve(emp, defaultModel, enabledIds)
                    val primaryProvName = resolved.primary?.providerId?.let { pid ->
                        providers.firstOrNull { it.provider.id == pid }?.provider?.name
                    } ?: ""
                    EmployeeDmUiState(
                        employee = emp,
                        activeProviderLabel = rt.activeProviderLabel.ifBlank { primaryProvName },
                        activeModelId = rt.activeModelId.ifBlank { resolved.primary?.modelId.orEmpty() },
                        fallbackActivated = rt.fallbackActivated,
                        messages = messages,
                        streamingBuffer = rt.streamingBuffer,
                        isStreaming = rt.isStreaming,
                        lastInTokens = rt.lastInTokens,
                        lastOutTokens = rt.lastOutTokens,
                        lastCostUsd = rt.lastCostUsd,
                        lastUsageEstimated = rt.lastUsageEstimated,
                        errorMessage = rt.errorMessage,
                        toolSteps = rt.toolSteps,
                        activeTodos = rt.activeTodos,
                        activeCheckpoint = cp
                    )
                }
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = EmployeeDmUiState()
        )

    fun openEmployee(employeeId: String) {
        if (activeEmployeeId.value != employeeId) {
            stopStreaming()
            runtime.value = DmRuntimeState()
            activeEmployeeId.value = employeeId
        }
    }

    fun sendMessage(promptText: String, uiLanguage: AppLanguage) {
        val cleanPrompt = promptText.trim()
        val empId = activeEmployeeId.value ?: return
        if (cleanPrompt.isEmpty()) return

        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            val emp = uiState.value.employee ?: organizationRepository.getEmployee(empId) ?: return@launch
            val priorMessages = uiState.value.messages.ifEmpty {
                collaborationDao.observeMessages(MessageScope.DM, emp.id).firstOrNull() ?: emptyList()
            }

            collaborationDao.insertMessage(
                MessageEntity(
                    id = UUID.randomUUID().toString(),
                    scope = MessageScope.DM,
                    scopeId = emp.id,
                    authorId = "chairman",
                    content = cleanPrompt,
                    createdAt = System.currentTimeMillis()
                )
            )

            if (routingSlashCommandHandler?.isRoutingSlashCommand(cleanPrompt) == true) {
                when (
                    val outcome = routingSlashCommandHandler.handleIfCommand(
                        rawInput = cleanPrompt,
                        context = SlashCommandContext.EMPLOYEE_DM,
                        activeEmployeeId = emp.id
                    )
                ) {
                    is SlashCommandOutcome.Handled -> {
                        collaborationDao.insertMessage(
                            MessageEntity(
                                id = UUID.randomUUID().toString(),
                                scope = MessageScope.DM,
                                scopeId = emp.id,
                                authorId = emp.id,
                                content = outcome.message,
                                createdAt = System.currentTimeMillis()
                            )
                        )
                        outcome.matchedRoute?.let { matched ->
                            runtime.value = runtime.value.copy(
                                activeModelId = matched.modelId,
                                errorMessage = null
                            )
                        }
                    }
                    is SlashCommandOutcome.Error -> {
                        runtime.value = runtime.value.copy(errorMessage = outcome.message)
                    }
                    SlashCommandOutcome.NotACommand -> Unit
                }
                return@launch
            }

            val dmDirective = """
                Mode: 1-on-1 Direct Message with the Chairman.
                Stay strictly in character as ${emp.name} (${emp.title}).
                Enforce your Section 5 Boundaries strictly: if the Chairman asks you to perform work outside your role or department, politely refuse the out-of-role request and name the right specialist/department to hand off to.
                Use your allowed tools when real research, file inspection, calculations, or workspace creation is needed.
                Reply in the language of the Chairman's message (${if (uiLanguage == AppLanguage.AR) "Arabic" else "English"} fallback).
            """.trimIndent()

            val historyMessages = priorMessages.takeLast(12).map { msg ->
                ChatMessage(
                    role = if (msg.authorId == "chairman") MessageRole.USER else MessageRole.ASSISTANT,
                    parts = listOf(Part.Text(msg.content))
                )
            }

            if (agentRuntime != null) {
                runWithAgentRuntime(
                    emp = emp,
                    cleanPrompt = cleanPrompt,
                    uiLanguage = uiLanguage,
                    historyMessages = historyMessages,
                    dmDirective = dmDirective
                )
            } else {
                runLegacyFallbackDm(emp, cleanPrompt, historyMessages, dmDirective)
            }
        }
    }

    fun resumeCheckpoint(checkpointId: String) {
        val rtEngine = agentRuntime ?: return
        val empId = activeEmployeeId.value ?: return
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            val emp = uiState.value.employee ?: organizationRepository.getEmployee(empId) ?: return@launch
            runtime.value = runtime.value.copy(
                streamingBuffer = "",
                isStreaming = true,
                errorMessage = null
            )
            collectRuntimeEvents(emp, rtEngine.resume(checkpointId, extraSteps = 20))
        }
    }

    private suspend fun runWithAgentRuntime(
        emp: EmployeeEntity,
        cleanPrompt: String,
        uiLanguage: AppLanguage,
        historyMessages: List<ChatMessage>,
        dmDirective: String
    ) {
        runtime.value = runtime.value.copy(
            streamingBuffer = "",
            isStreaming = true,
            fallbackActivated = false,
            errorMessage = null,
            toolSteps = emptyList(),
            activeTodos = emptyList()
        )
        val langHint = if (cleanPrompt.any { it in '\u0600'..'\u06FF' }) "ar" else if (uiLanguage == AppLanguage.AR) "ar" else "en"
        val spec = AgentRunSpec(
            mode = AgentRunMode.DM,
            employee = emp,
            goal = cleanPrompt,
            replyLanguage = langHint,
            historyMessages = historyMessages,
            requireExplicitTaskComplete = false,
            includeOutputTemplate = false,
            extraDirective = dmDirective
        )
        collectRuntimeEvents(emp, agentRuntime!!.executeStreaming(spec))
    }

    private suspend fun collectRuntimeEvents(
        emp: EmployeeEntity,
        events: kotlinx.coroutines.flow.Flow<AgentEvent>
    ) {
        val buffer = StringBuilder()
        var finalSavedText = ""
        var errorMsg: String? = null
        try {
            events.collect { ev ->
                when (ev) {
                    is AgentEvent.StepStarted -> {
                        if (ev.step > 1 && buffer.isNotEmpty()) {
                            buffer.clear()
                        }
                        runtime.value = runtime.value.copy(
                            activeModelId = ev.modelId,
                            fallbackActivated = ev.fallbackUsed,
                            streamingBuffer = ""
                        )
                    }
                    is AgentEvent.TextDelta -> {
                        buffer.append(ev.text)
                        runtime.value = runtime.value.copy(streamingBuffer = buffer.toString())
                    }
                    is AgentEvent.ToolCallStarted -> {
                        val next = runtime.value.toolSteps + AgentStepUi(
                            id = "${ev.step}_${ev.callId}",
                            step = ev.step,
                            toolName = ev.toolName,
                            argumentsPreview = ev.argumentsJson.take(220),
                            isRunning = true
                        )
                        runtime.value = runtime.value.copy(toolSteps = next)
                    }
                    is AgentEvent.ToolCallFinished -> {
                        val updated = runtime.value.toolSteps.map { card ->
                            if (card.id == "${ev.step}_${ev.callId}") {
                                card.copy(
                                    isRunning = false,
                                    success = ev.success,
                                    durationMs = ev.durationMs,
                                    outputPreview = ev.preview
                                )
                            } else card
                        }
                        runtime.value = runtime.value.copy(toolSteps = updated)
                    }
                    is AgentEvent.ChecklistUpdated -> {
                        runtime.value = runtime.value.copy(activeTodos = ev.todos)
                    }
                    is AgentEvent.UsageUpdated -> {
                        runtime.value = runtime.value.copy(
                            lastInTokens = ev.inTokens,
                            lastOutTokens = ev.outTokens,
                            lastCostUsd = ev.costUsd,
                            lastUsageEstimated = false
                        )
                    }
                    is AgentEvent.Completed -> {
                        when (val out = ev.outcome) {
                            is AgentRunOutcome.Success -> finalSavedText = out.rawOutput
                            is AgentRunOutcome.Failed -> errorMsg = out.reason
                            is AgentRunOutcome.Paused -> {
                                errorMsg = out.reason
                                finalSavedText = buffer.toString().trim()
                            }
                        }
                    }
                    else -> Unit
                }
            }
        } finally {
            val messageText = finalSavedText.ifBlank { buffer.toString().trim() }
            if (messageText.isNotEmpty()) {
                collaborationDao.insertMessage(
                    MessageEntity(
                        id = UUID.randomUUID().toString(),
                        scope = MessageScope.DM,
                        scopeId = emp.id,
                        authorId = emp.id,
                        content = messageText,
                        createdAt = System.currentTimeMillis()
                    )
                )
            }
            runtime.value = runtime.value.copy(
                streamingBuffer = "",
                isStreaming = false,
                errorMessage = errorMsg
            )
        }
    }

    private suspend fun runLegacyFallbackDm(
        emp: EmployeeEntity,
        cleanPrompt: String,
        historyMessages: List<ChatMessage>,
        dmDirective: String
    ) {
        runtime.value = runtime.value.copy(
            streamingBuffer = "",
            isStreaming = true,
            fallbackActivated = false,
            errorMessage = null
        )

        val routes = modelResolver.resolveForContext(
            employeeId = emp.id,
            departmentId = emp.departmentId
        )
        if (routes.primary == null && routes.fallback == null) {
            runtime.value = runtime.value.copy(
                isStreaming = false,
                errorMessage = "Configure and enable a provider/model in Settings or Employee Editor first."
            )
            return
        }

        val handbook = organizationRepository.getCompanyHandbook()
        val memories = organizationRepository.getRelevantMemories(emp.id, cleanPrompt, limit = 5)
        val allowedTools = parseAllowedTools(emp.allowedToolsJson).map { name ->
            ToolSpec(name = name, description = "Authorized role tool", jsonSchema = """{"type":"object"}""")
        }

        val buffer = StringBuilder()
        var usedProviderId = routes.primary?.providerId ?: routes.fallback?.providerId.orEmpty()
        var usedModelId = routes.primary?.modelId ?: routes.fallback?.modelId.orEmpty()
        var latestIn = 0
        var latestOut = 0
        var latestCost = 0.0
        var errorMsg: String? = null

        try {
            fallbackExecutor.execute(
                routes = routes,
                requestFactory = { route ->
                    val assembled = PromptAssembler.assemble(
                        PromptAssemblyRequest(
                            companyHandbook = handbook,
                            employee = emp,
                            relevantMemories = memories,
                            currentTaskAndCriteria = dmDirective,
                            allowedTools = allowedTools,
                            includeOutputTemplate = false,
                            historyMessages = historyMessages + ChatMessage(MessageRole.USER, listOf(Part.Text(cleanPrompt)))
                        )
                    )
                    LlmRequest(
                        model = route.modelId,
                        messages = listOf(ChatMessage(MessageRole.SYSTEM, listOf(Part.Text(assembled.systemPrompt)))) +
                            assembled.retainedHistory,
                        temperature = routes.temperature
                    )
                },
                onRouteActivated = { route, isFallback ->
                    usedProviderId = route.providerId
                    usedModelId = route.modelId
                    runtime.value = runtime.value.copy(
                        activeModelId = route.modelId,
                        fallbackActivated = isFallback
                    )
                },
                onFallbackTriggered = { _, fb, _ ->
                    runtime.value = runtime.value.copy(
                        activeModelId = fb.modelId,
                        fallbackActivated = true
                    )
                }
            ).collect { event ->
                when (event) {
                    is StreamEvent.TextDelta -> {
                        buffer.append(event.text)
                        runtime.value = runtime.value.copy(streamingBuffer = buffer.toString())
                    }
                    is StreamEvent.ToolCall -> {
                        buffer.append("\n[ToolCall: ${event.name}(${event.argumentsJson})]")
                        runtime.value = runtime.value.copy(streamingBuffer = buffer.toString())
                    }
                    is StreamEvent.Usage -> {
                        latestIn = event.inTokens
                        latestOut = event.outTokens
                        latestCost = event.costUsd
                        runtime.value = runtime.value.copy(
                            lastInTokens = event.inTokens,
                            lastOutTokens = event.outTokens,
                            lastCostUsd = event.costUsd,
                            lastUsageEstimated = event.estimated
                        )
                    }
                    is StreamEvent.Error -> errorMsg = event.message
                    is StreamEvent.Done -> Unit
                }
            }
        } finally {
            val finalContent = buffer.toString().trim()
            if (finalContent.isNotEmpty()) {
                collaborationDao.insertMessage(
                    MessageEntity(
                        id = UUID.randomUUID().toString(),
                        scope = MessageScope.DM,
                        scopeId = emp.id,
                        authorId = emp.id,
                        content = finalContent,
                        createdAt = System.currentTimeMillis()
                    )
                )
            }
            if ((latestIn > 0 || latestOut > 0) && usedProviderId.isNotBlank()) {
                providerRepository.recordUsage(
                    employeeId = emp.id,
                    projectId = null,
                    providerId = usedProviderId,
                    model = usedModelId,
                    inTokens = latestIn,
                    outTokens = latestOut,
                    costUsd = latestCost
                )
            }
            runtime.value = runtime.value.copy(
                streamingBuffer = "",
                isStreaming = false,
                errorMessage = errorMsg
            )
        }
    }

    fun stopStreaming() {
        activeJob?.cancel()
        activeJob = null
        runtime.value = runtime.value.copy(isStreaming = false)
    }

    fun clearHistory() {
        val empId = activeEmployeeId.value ?: return
        stopStreaming()
        viewModelScope.launch {
            collaborationDao.clearMessages(MessageScope.DM, empId)
            runtime.value = DmRuntimeState()
        }
    }

    private fun parseAllowedTools(rawJson: String): List<String> =
        runCatching { json.decodeFromString<List<String>>(rawJson) }.getOrDefault(emptyList())
}
