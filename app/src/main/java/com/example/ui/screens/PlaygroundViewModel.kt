package com.example.ui.screens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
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
import com.example.domain.models.ChatMessage
import com.example.domain.models.EmployeeStatus
import com.example.domain.models.LlmRequest
import com.example.domain.models.MessageRole
import com.example.domain.models.MessageScope
import com.example.domain.models.Part
import com.example.domain.models.ProviderType
import com.example.domain.models.RoleCapabilityProfile
import com.example.domain.models.RoleToolCatalog
import com.example.domain.models.StreamEvent
import com.example.domain.repository.ProviderRepository
import com.example.domain.repository.ProviderWithDetails
import com.example.domain.usecases.RoutingSlashCommandHandler
import com.example.domain.usecases.SlashCommandContext
import com.example.domain.usecases.SlashCommandOutcome
import com.example.ui.components.AgentStepUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.util.UUID

data class AttachedImage(
    val uriString: String,
    val mimeType: String,
    val base64Data: String
)

data class PlaygroundUiState(
    val compatibleProviders: List<ProviderWithDetails> = emptyList(),
    val selectedProviderId: String? = null,
    val selectedModelId: String = "",
    val messages: List<MessageEntity> = emptyList(),
    val streamingBuffer: String = "",
    val isStreaming: Boolean = false,
    val lastInTokens: Int = 0,
    val lastOutTokens: Int = 0,
    val lastCostUsd: Double = 0.0,
    val lastUsageEstimated: Boolean = false,
    val attachedImage: AttachedImage? = null,
    val errorMessage: String? = null,
    val agentToolsEnabled: Boolean = false,
    val toolSteps: List<AgentStepUi> = emptyList(),
    val activeTodos: List<AgentTodoEntity> = emptyList(),
    val activeCheckpoint: RunCheckpointEntity? = null
)

private data class PlaygroundRuntimeState(
    val selectedProviderId: String? = null,
    val selectedModelId: String = "",
    val streamingBuffer: String = "",
    val isStreaming: Boolean = false,
    val lastInTokens: Int = 0,
    val lastOutTokens: Int = 0,
    val lastCostUsd: Double = 0.0,
    val lastUsageEstimated: Boolean = false,
    val attachedImage: AttachedImage? = null,
    val errorMessage: String? = null,
    val agentToolsEnabled: Boolean = true,
    val toolSteps: List<AgentStepUi> = emptyList(),
    val activeTodos: List<AgentTodoEntity> = emptyList()
)

class PlaygroundViewModel(
    private val providerRepository: ProviderRepository,
    private val collaborationDao: CollaborationDao,
    private val routingSlashCommandHandler: RoutingSlashCommandHandler? = null,
    private val agentRuntime: AgentRuntime? = null,
    private val agentV5Dao: AgentV5Dao? = null
) : ViewModel() {

    private val json = Json { ignoreUnknownKeys = true }
    private val runtime = MutableStateFlow(PlaygroundRuntimeState(agentToolsEnabled = agentRuntime != null))
    private var activeJob: Job? = null

    val uiState: StateFlow<PlaygroundUiState> = combine(
        providerRepository.observeProviders(),
        providerRepository.observeDefaultModel(),
        collaborationDao.observeMessages(MessageScope.CHANNEL, PLAYGROUND_SCOPE_ID),
        runtime,
        agentV5Dao?.observeLatestResumableForEmployee("emp_playground") ?: flowOf(null)
    ) { providers, defaultModel, messages, rt, cp ->
        val compat = providers.filter {
            it.provider.enabled && it.provider.type != ProviderType.VIDEO_ENDPOINT
        }
        val resolvedProvider = compat.firstOrNull { it.provider.id == rt.selectedProviderId }
            ?: compat.firstOrNull { it.provider.id == defaultModel.providerId }
            ?: compat.firstOrNull()

        val resolvedModel = rt.selectedModelId.ifBlank {
            if (resolvedProvider?.provider?.id == defaultModel.providerId && !defaultModel.modelId.isNullOrBlank()) {
                defaultModel.modelId
            } else {
                resolvedProvider?.models?.firstOrNull()?.entity?.modelId.orEmpty()
            }
        }

        PlaygroundUiState(
            compatibleProviders = compat,
            selectedProviderId = resolvedProvider?.provider?.id,
            selectedModelId = resolvedModel,
            messages = messages,
            streamingBuffer = rt.streamingBuffer,
            isStreaming = rt.isStreaming,
            lastInTokens = rt.lastInTokens,
            lastOutTokens = rt.lastOutTokens,
            lastCostUsd = rt.lastCostUsd,
            lastUsageEstimated = rt.lastUsageEstimated,
            attachedImage = rt.attachedImage,
            errorMessage = rt.errorMessage,
            agentToolsEnabled = rt.agentToolsEnabled && agentRuntime != null,
            toolSteps = rt.toolSteps,
            activeTodos = rt.activeTodos,
            activeCheckpoint = cp
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = PlaygroundUiState()
    )

    fun selectProvider(providerId: String) {
        val currentCompat = uiState.value.compatibleProviders.firstOrNull { it.provider.id == providerId }
        val firstModel = currentCompat?.models?.firstOrNull()?.entity?.modelId.orEmpty()
        runtime.value = runtime.value.copy(
            selectedProviderId = providerId,
            selectedModelId = firstModel,
            errorMessage = null
        )
    }

    fun selectModel(modelId: String) {
        runtime.value = runtime.value.copy(selectedModelId = modelId, errorMessage = null)
    }

    fun toggleAgentTools(enabled: Boolean) {
        runtime.value = runtime.value.copy(agentToolsEnabled = enabled)
    }

    fun attachImage(context: Context, uri: Uri) {
        viewModelScope.launch {
            val encoded = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        val original = BitmapFactory.decodeStream(stream) ?: return@use null
                        val maxDim = 1024
                        val scale = minOf(
                            1f,
                            maxDim.toFloat() / maxOf(original.width, original.height).coerceAtLeast(1)
                        )
                        val resized = if (scale < 1f) {
                            Bitmap.createScaledBitmap(
                                original,
                                (original.width * scale).toInt().coerceAtLeast(1),
                                (original.height * scale).toInt().coerceAtLeast(1),
                                true
                            )
                        } else {
                            original
                        }
                        val out = ByteArrayOutputStream()
                        resized.compress(Bitmap.CompressFormat.JPEG, 82, out)
                        if (resized !== original) resized.recycle()
                        original.recycle()
                        Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                    }
                }.getOrNull()
            }
            if (encoded != null) {
                runtime.value = runtime.value.copy(
                    attachedImage = AttachedImage(
                        uriString = uri.toString(),
                        mimeType = "image/jpeg",
                        base64Data = encoded
                    ),
                    errorMessage = null
                )
            } else {
                runtime.value = runtime.value.copy(errorMessage = "Could not read selected image")
            }
        }
    }

    fun clearAttachment() {
        runtime.value = runtime.value.copy(attachedImage = null)
    }

    fun clearHistory() {
        stopStreaming()
        viewModelScope.launch {
            collaborationDao.clearMessages(MessageScope.CHANNEL, PLAYGROUND_SCOPE_ID)
            runtime.value = runtime.value.copy(
                streamingBuffer = "",
                lastInTokens = 0,
                lastOutTokens = 0,
                lastCostUsd = 0.0,
                errorMessage = null,
                toolSteps = emptyList(),
                activeTodos = emptyList()
            )
        }
    }

    fun resumeCheckpoint(checkpointId: String) {
        val rtEngine = agentRuntime ?: return
        val modelId = uiState.value.selectedModelId.ifBlank { "playground" }
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            runtime.value = runtime.value.copy(streamingBuffer = "", isStreaming = true, errorMessage = null)
            collectAgentRuntimeEvents(modelId, rtEngine.resume(checkpointId, extraSteps = 20))
        }
    }

    fun sendMessage(promptText: String) {
        val cleanPrompt = promptText.trim()
        val snapshot = uiState.value

        if (cleanPrompt.isEmpty() && snapshot.attachedImage == null) return

        if (routingSlashCommandHandler?.isRoutingSlashCommand(cleanPrompt) == true && snapshot.attachedImage == null) {
            activeJob?.cancel()
            activeJob = viewModelScope.launch {
                collaborationDao.insertMessage(
                    MessageEntity(
                        id = UUID.randomUUID().toString(),
                        scope = MessageScope.CHANNEL,
                        scopeId = PLAYGROUND_SCOPE_ID,
                        authorId = "chairman",
                        content = cleanPrompt,
                        createdAt = System.currentTimeMillis()
                    )
                )
                when (
                    val outcome = routingSlashCommandHandler.handleIfCommand(
                        rawInput = cleanPrompt,
                        context = SlashCommandContext.PLAYGROUND,
                        onPlaygroundRouteSelected = { pid, mid ->
                            runtime.value = runtime.value.copy(
                                selectedProviderId = pid,
                                selectedModelId = mid,
                                errorMessage = null
                            )
                        }
                    )
                ) {
                    is SlashCommandOutcome.Handled -> {
                        collaborationDao.insertMessage(
                            MessageEntity(
                                id = UUID.randomUUID().toString(),
                                scope = MessageScope.CHANNEL,
                                scopeId = PLAYGROUND_SCOPE_ID,
                                authorId = "router",
                                content = outcome.message,
                                createdAt = System.currentTimeMillis()
                            )
                        )
                        runtime.value = runtime.value.copy(errorMessage = null)
                    }
                    is SlashCommandOutcome.Error -> {
                        runtime.value = runtime.value.copy(errorMessage = outcome.message)
                    }
                    SlashCommandOutcome.NotACommand -> Unit
                }
            }
            return
        }

        val providerId = snapshot.selectedProviderId
        val modelId = snapshot.selectedModelId.trim()

        if (providerId.isNullOrBlank()) {
            runtime.value = runtime.value.copy(errorMessage = "Select or configure an enabled LLM provider first")
            return
        }
        if (modelId.isEmpty()) {
            runtime.value = runtime.value.copy(errorMessage = "Enter or select a model ID first")
            return
        }

        val attached = snapshot.attachedImage
        val userDisplayText = if (attached != null) {
            if (cleanPrompt.isEmpty()) "[Image attached]" else "$cleanPrompt\n[Image attached]"
        } else {
            cleanPrompt
        }

        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            collaborationDao.insertMessage(
                MessageEntity(
                    id = UUID.randomUUID().toString(),
                    scope = MessageScope.CHANNEL,
                    scopeId = PLAYGROUND_SCOPE_ID,
                    authorId = "chairman",
                    content = userDisplayText,
                    createdAt = System.currentTimeMillis()
                )
            )

            runtime.value = runtime.value.copy(
                attachedImage = null,
                streamingBuffer = "",
                isStreaming = true,
                errorMessage = null,
                toolSteps = emptyList(),
                activeTodos = emptyList()
            )

            val historyMessages = snapshot.messages.takeLast(12).map { msg ->
                ChatMessage(
                    role = if (msg.authorId == "chairman") MessageRole.USER else MessageRole.ASSISTANT,
                    parts = listOf(Part.Text(msg.content))
                )
            }

            if (snapshot.agentToolsEnabled && agentRuntime != null && attached == null) {
                val sandboxEmployee = EmployeeEntity(
                    id = "emp_playground",
                    departmentId = "dept_exec",
                    name = "Playground Agent",
                    nameAr = "وكيل المختبر",
                    avatarSeed = "playground",
                    title = "Sandbox Executor",
                    titleAr = "منفذ المختبر",
                    bio = "Autonomous sandbox runner for testing models with full tools",
                    experienceYears = 10,
                    expertiseJson = "[\"Research\",\"Engineering\",\"Analysis\"]",
                    personality = "Direct, methodical, evidence-driven",
                    commStyle = "Concise",
                    authority = "Playground sandbox",
                    allowedToolsJson = json.encodeToString(RoleToolCatalog.toolsForProfile(RoleCapabilityProfile.SOLO_EXECUTOR).toList()),
                    rolePrompt = "You are executing directly for the Chairman inside the Model Playground sandbox. Use tools when needed to deliver real verified answers.",
                    providerId = providerId,
                    modelId = modelId,
                    status = EmployeeStatus.ACTIVE
                )
                val langHint = if (cleanPrompt.any { it in '\u0600'..'\u06FF' }) "ar" else "en"
                val spec = AgentRunSpec(
                    mode = AgentRunMode.DM,
                    employee = sandboxEmployee,
                    goal = cleanPrompt,
                    replyLanguage = langHint,
                    historyMessages = historyMessages,
                    requireExplicitTaskComplete = false,
                    includeOutputTemplate = false
                )
                collectAgentRuntimeEvents(modelId, agentRuntime.executeStreaming(spec))
                return@launch
            }

            val adapter = providerRepository.getProviderAdapter(providerId, modelId)
            if (adapter == null) {
                runtime.value = runtime.value.copy(
                    isStreaming = false,
                    errorMessage = "Provider adapter unavailable"
                )
                return@launch
            }

            val currentParts = buildList {
                if (cleanPrompt.isNotEmpty()) add(Part.Text(cleanPrompt))
                if (attached != null) {
                    add(Part.Image(attached.mimeType, attached.base64Data, attached.uriString))
                }
            }
            val request = LlmRequest(
                model = modelId,
                messages = historyMessages + ChatMessage(MessageRole.USER, currentParts),
                temperature = 0.4
            )

            val buffer = StringBuilder()
            var latestIn = 0
            var latestOut = 0
            var latestCost = 0.0
            var latestEstimated = false
            var errorMsg: String? = null

            try {
                adapter.chat(request).collect { event ->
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
                            latestEstimated = event.estimated
                            runtime.value = runtime.value.copy(
                                lastInTokens = latestIn,
                                lastOutTokens = latestOut,
                                lastCostUsd = latestCost,
                                lastUsageEstimated = latestEstimated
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
                            scope = MessageScope.CHANNEL,
                            scopeId = PLAYGROUND_SCOPE_ID,
                            authorId = modelId,
                            content = finalContent,
                            createdAt = System.currentTimeMillis()
                        )
                    )
                }
                if (latestIn > 0 || latestOut > 0) {
                    providerRepository.recordUsage(
                        employeeId = null,
                        projectId = null,
                        providerId = providerId,
                        model = modelId,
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
    }

    private suspend fun collectAgentRuntimeEvents(
        fallbackModelId: String,
        events: kotlinx.coroutines.flow.Flow<AgentEvent>
    ) {
        val buffer = StringBuilder()
        var finalSavedText = ""
        var activeModel = fallbackModelId
        var errorMsg: String? = null
        try {
            events.collect { ev ->
                when (ev) {
                    is AgentEvent.StepStarted -> {
                        activeModel = ev.modelId
                        if (ev.step > 1 && buffer.isNotEmpty()) buffer.clear()
                        runtime.value = runtime.value.copy(streamingBuffer = "")
                    }
                    is AgentEvent.TextDelta -> {
                        buffer.append(ev.text)
                        runtime.value = runtime.value.copy(streamingBuffer = buffer.toString())
                    }
                    is AgentEvent.ToolCallStarted -> {
                        runtime.value = runtime.value.copy(
                            toolSteps = runtime.value.toolSteps + AgentStepUi(
                                id = "${ev.step}_${ev.callId}",
                                step = ev.step,
                                toolName = ev.toolName,
                                argumentsPreview = ev.argumentsJson.take(220),
                                isRunning = true
                            )
                        )
                    }
                    is AgentEvent.ToolCallFinished -> {
                        runtime.value = runtime.value.copy(
                            toolSteps = runtime.value.toolSteps.map { card ->
                                if (card.id == "${ev.step}_${ev.callId}") {
                                    card.copy(
                                        isRunning = false,
                                        success = ev.success,
                                        durationMs = ev.durationMs,
                                        outputPreview = ev.preview
                                    )
                                } else card
                            }
                        )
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
            val finalContent = finalSavedText.ifBlank { buffer.toString().trim() }
            if (finalContent.isNotEmpty()) {
                collaborationDao.insertMessage(
                    MessageEntity(
                        id = UUID.randomUUID().toString(),
                        scope = MessageScope.CHANNEL,
                        scopeId = PLAYGROUND_SCOPE_ID,
                        authorId = activeModel,
                        content = finalContent,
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

    fun stopStreaming() {
        activeJob?.cancel()
        activeJob = null
        runtime.value = runtime.value.copy(isStreaming = false)
    }

    companion object {
        const val PLAYGROUND_SCOPE_ID = "playground"
    }
}
