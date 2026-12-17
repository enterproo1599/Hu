package com.example.domain.engine

import com.example.data.room.entity.AgentTodoEntity
import com.example.data.tools.WorkspaceManager
import com.example.domain.models.ChatMessage
import com.example.domain.models.MessageRole
import com.example.domain.models.Part
import java.util.UUID

data class ContextMetrics(
    val usedTokens: Int,
    val contextWindowTokens: Int,
    val reserveOutputTokens: Int,
    val availableInputTokens: Int,
    val utilizationRatio: Float,
    val compactionCount: Int,
    val offloadedToolOutputs: Int
)

data class OffloadResult(
    val contentForHistory: String,
    val wasOffloaded: Boolean,
    val offloadPath: String?,
    val originalTokens: Int
)

/**
 * Proactive context manager (P12, T30):
 * 1. Tracks real token utilization against the active model's context window (minus output reserve).
 * 2. Offloads large tool results (> 4,000 estimated tokens) to workspace `tool-output/` with an exact
 *    reference stub and `file.read(path, offset, limit)` guidance.
 * 3. Triggers structured state compaction only at >= 70% utilization (never compacting pinned rules,
 *    system prompt, role prompt, or persisted todos) and always keeps the last 6 messages verbatim.
 */
class ContextManager(
    val offloadTokenThreshold: Int = DEFAULT_OFFLOAD_TOKEN_THRESHOLD,
    val compactionThresholdRatio: Float = DEFAULT_COMPACTION_THRESHOLD_RATIO,
    val preservedTailMessages: Int = DEFAULT_PRESERVED_TAIL_MESSAGES
) {
    companion object {
        const val DEFAULT_OFFLOAD_TOKEN_THRESHOLD = 4_000
        const val DEFAULT_COMPACTION_THRESHOLD_RATIO = 0.70f
        const val DEFAULT_PRESERVED_TAIL_MESSAGES = 6
        private const val PREVIEW_HEAD_CHARS = 700
        private const val PREVIEW_TAIL_CHARS = 400
    }

    fun estimateMessageTokens(message: ChatMessage): Int =
        message.parts.sumOf { part ->
            when (part) {
                is Part.Text -> PromptAssembler.approxTokens(part.text)
                is Part.ToolCall -> PromptAssembler.approxTokens(part.name) + PromptAssembler.approxTokens(part.argumentsJson) + 8
                is Part.ToolResult -> PromptAssembler.approxTokens(part.name) + PromptAssembler.approxTokens(part.content) + 8
                is Part.File -> PromptAssembler.approxTokens(part.name) + PromptAssembler.approxTokens(part.contentOrUri)
                is Part.Image -> 256
            }
        }.coerceAtLeast(1)

    fun estimateMessagesTokens(messages: List<ChatMessage>): Int =
        messages.sumOf { estimateMessageTokens(it) }

    fun computeMetrics(
        systemPrompt: String,
        history: List<ChatMessage>,
        contextWindowTokens: Int,
        maxOutputTokens: Int = 16_384,
        compactionCount: Int = 0,
        offloadedToolOutputs: Int = 0
    ): ContextMetrics {
        val safeWindow = contextWindowTokens.coerceAtLeast(4_096)
        val reserve = maxOutputTokens.coerceIn(1_024, (safeWindow * 0.25).toInt())
        val availableInput = (safeWindow - reserve).coerceAtLeast(2_048)
        val used = PromptAssembler.approxTokens(systemPrompt) + estimateMessagesTokens(history)
        val ratio = (used.toFloat() / availableInput.toFloat()).coerceAtLeast(0f)
        return ContextMetrics(
            usedTokens = used,
            contextWindowTokens = safeWindow,
            reserveOutputTokens = reserve,
            availableInputTokens = availableInput,
            utilizationRatio = ratio,
            compactionCount = compactionCount,
            offloadedToolOutputs = offloadedToolOutputs
        )
    }

    suspend fun offloadLargeToolResultIfNeeded(
        workspaceManager: WorkspaceManager?,
        projectId: String,
        employeeId: String,
        toolName: String,
        callId: String,
        rawContent: String
    ): OffloadResult {
        val origTokens = PromptAssembler.approxTokens(rawContent)
        if (origTokens <= offloadTokenThreshold) {
            return OffloadResult(
                contentForHistory = rawContent,
                wasOffloaded = false,
                offloadPath = null,
                originalTokens = origTokens
            )
        }

        val safeTool = toolName.replace(Regex("[^A-Za-z0-9_.-]"), "_").ifBlank { "tool" }
        val safeCall = callId.replace(Regex("[^A-Za-z0-9_-]"), "").take(8).ifBlank { UUID.randomUUID().toString().take(8) }
        val relativePath = "tool-output/${safeTool}_$safeCall.txt"
        val persistedPath = if (workspaceManager != null) {
            val writeRes = workspaceManager.writeFile(
                projectId = projectId,
                taskId = null,
                relativePath = relativePath,
                mime = "text/plain",
                bytes = rawContent.toByteArray(Charsets.UTF_8),
                createdBy = employeeId,
                validateOutput = false
            )
            if (writeRes.isSuccess) relativePath else null
        } else null

        val linesCount = rawContent.lineSequence().count()
        val head = rawContent.take(PREVIEW_HEAD_CHARS)
        val tail = if (rawContent.length > PREVIEW_HEAD_CHARS + PREVIEW_TAIL_CHARS) {
            rawContent.takeLast(PREVIEW_TAIL_CHARS)
        } else {
            ""
        }
        val stub = buildString {
            appendLine("[TOOL RESULT OFFLOADED TO WORKSPACE]")
            appendLine("Tool: $toolName | Size: ${rawContent.length} chars (~$origTokens tokens, $linesCount lines)")
            if (persistedPath != null) {
                appendLine("Full output saved to: $persistedPath")
                appendLine("To inspect specific sections use: file.read(path=\"$persistedPath\", offset=0, limit=120)")
            } else {
                appendLine("Workspace persistence unavailable; showing bounded head+tail excerpt.")
            }
            appendLine("--- HEAD PREVIEW ---")
            appendLine(head)
            if (tail.isNotEmpty()) {
                appendLine("--- TAIL PREVIEW ---")
                appendLine(tail)
            }
        }.trim()

        return OffloadResult(
            contentForHistory = stub,
            wasOffloaded = true,
            offloadPath = persistedPath,
            originalTokens = origTokens
        )
    }

    suspend fun compactIfThresholdReached(
        systemPrompt: String,
        history: MutableList<ChatMessage>,
        contextWindowTokens: Int,
        maxOutputTokens: Int,
        goal: String,
        traceEntries: List<ToolCallTraceEntry>,
        currentTodos: List<AgentTodoEntity>,
        summarizer: (suspend (String) -> String?)? = null
    ): Boolean {
        val metrics = computeMetrics(
            systemPrompt = systemPrompt,
            history = history,
            contextWindowTokens = contextWindowTokens,
            maxOutputTokens = maxOutputTokens
        )
        if (metrics.utilizationRatio < compactionThresholdRatio || history.size <= preservedTailMessages) {
            return false
        }

        // Preserve at least the last `preservedTailMessages` verbatim, avoiding orphan TOOL responses.
        var splitIndex = (history.size - preservedTailMessages).coerceAtLeast(1)
        while (splitIndex > 1 && history[splitIndex].role == MessageRole.TOOL) {
            splitIndex--
        }
        if (history[splitIndex].role == MessageRole.TOOL) {
            while (splitIndex < history.size - 1 && history[splitIndex].role == MessageRole.TOOL) {
                splitIndex++
            }
        }
        if (splitIndex <= 0 || splitIndex >= history.size) return false

        val toCompact = history.subList(0, splitIndex).toList()
        val tail = history.subList(splitIndex, history.size).toList()

        val transcript = formatTranscriptForSummary(toCompact)
        val llmSummary = if (summarizer != null) {
            runCatching { summarizer(transcript) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        } else null

        val structuredSummary = if (llmSummary != null && looksStructured(llmSummary)) {
            llmSummary
        } else {
            buildDeterministicStructuredSummary(
                goal = goal,
                compactedMessages = toCompact,
                traceEntries = traceEntries,
                todos = currentTodos,
                optionalNarrative = llmSummary
            )
        }

        history.clear()
        history.add(
            ChatMessage(
                role = MessageRole.USER,
                parts = listOf(Part.Text("[CONTEXT SUMMARY — compacted ${toCompact.size} earlier messages]\n$structuredSummary"))
            )
        )
        history.addAll(tail)
        return true
    }

    private fun looksStructured(text: String): Boolean {
        val lower = text.lowercase()
        val markers = listOf("goal", "completed", "files", "errors", "decisions", "next")
        return markers.count { lower.contains(it) } >= 3
    }

    private fun formatTranscriptForSummary(messages: List<ChatMessage>): String =
        messages.joinToString("\n") { msg ->
            val body = msg.parts.joinToString(" ") { p ->
                when (p) {
                    is Part.Text -> p.text.take(500)
                    is Part.ToolCall -> "[ToolCall ${p.name}(${p.argumentsJson.take(180)})]"
                    is Part.ToolResult -> "[ToolResult ${p.name} error=${p.isError}: ${p.content.take(350)}]"
                    is Part.File -> "[File ${p.name}]"
                    is Part.Image -> "[Image ${p.mimeType}]"
                }
            }
            "${msg.role}: ${body.take(600)}"
        }

    internal fun buildDeterministicStructuredSummary(
        goal: String,
        compactedMessages: List<ChatMessage>,
        traceEntries: List<ToolCallTraceEntry>,
        todos: List<AgentTodoEntity>,
        optionalNarrative: String? = null
    ): String {
        val completedSteps = traceEntries.filter { it.success }.map { "${it.tool}: ${it.outputPreview.take(90).replace("\n", " ")}" }.distinct().takeLast(8)
        val errorsAndFixes = traceEntries.filter { !it.success }.map { "${it.tool}: ${it.outputPreview.take(120).replace("\n", " ")}" }.distinct().takeLast(5)
        val touchedFiles = extractTouchedFiles(compactedMessages, traceEntries)
        val decisions = compactedMessages
            .filter { it.role == MessageRole.ASSISTANT }
            .flatMap { it.parts.filterIsInstance<Part.Text>() }
            .mapNotNull { it.text.lineSequence().firstOrNull { line -> line.isNotBlank() }?.take(140) }
            .takeLast(4)
        val pendingTodos = todos.filter { !it.done }.map { "${it.position}. ${it.text}" }

        return buildString {
            appendLine("## Goal")
            appendLine(goal.trim().take(300))
            appendLine()
            appendLine("## Completed Steps")
            if (completedSteps.isEmpty()) appendLine("- Prior conversation turns: ${compactedMessages.size}")
            else completedSteps.forEach { appendLine("- $it") }
            appendLine()
            appendLine("## Modified Files")
            if (touchedFiles.isEmpty()) appendLine("- None recorded")
            else touchedFiles.forEach { appendLine("- $it") }
            appendLine()
            appendLine("## Key Errors/Fixes")
            if (errorsAndFixes.isEmpty()) appendLine("- None encountered in compacted span")
            else errorsAndFixes.forEach { appendLine("- $it") }
            appendLine()
            appendLine("## Decisions")
            if (decisions.isEmpty()) appendLine("- Proceeded autonomously toward criteria")
            else decisions.forEach { appendLine("- $it") }
            if (!optionalNarrative.isNullOrBlank()) {
                appendLine("- Summary note: ${optionalNarrative.take(300)}")
            }
            appendLine()
            appendLine("## Next Pending Steps")
            if (pendingTodos.isEmpty()) appendLine("- Continue from recent context tail and verify before calling task.complete")
            else pendingTodos.forEach { appendLine("- $it") }
        }.trim()
    }

    private fun extractTouchedFiles(messages: List<ChatMessage>, traceEntries: List<ToolCallTraceEntry>): List<String> {
        val pathRegex = Regex("""(?:path|file|notebook_path)"\s*:\s*"([^"]+)"""")
        val paths = linkedSetOf<String>()
        traceEntries.forEach { entry ->
            pathRegex.findAll(entry.argumentsJson).forEach { m -> paths.add(m.groupValues[1]) }
        }
        messages.forEach { msg ->
            msg.parts.filterIsInstance<Part.ToolCall>().forEach { tc ->
                pathRegex.findAll(tc.argumentsJson).forEach { m -> paths.add(m.groupValues[1]) }
            }
        }
        return paths.take(15)
    }
}
