package com.example.domain.engine

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.providers.AnthropicProvider
import com.example.data.providers.OpenAiProvider
import com.example.data.providers.ProviderRateLimiter
import com.example.data.repositories.OrganizationRepositoryImpl
import com.example.data.repositories.ProviderRepositoryImpl
import com.example.data.room.AppDatabase
import com.example.data.room.entity.AgentTodoEntity
import com.example.data.room.entity.ProjectEntity
import com.example.data.room.entity.ProviderEntity
import com.example.data.security.KeyVault
import com.example.data.tools.WorkspaceManager
import com.example.domain.models.ChatMessage
import com.example.domain.models.LlmRequest
import com.example.domain.models.MessageRole
import com.example.domain.models.ModelOutputLimits
import com.example.domain.models.Part
import com.example.domain.models.ProjectStatus
import com.example.domain.models.ProviderCapabilities
import com.example.domain.models.ProviderType
import com.example.domain.models.RoleToolCatalog
import com.example.domain.usecases.EmployeeModelResolver
import com.example.domain.usecases.FallbackLlmExecutor
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase4ContextManagerTest {

    private class InMemoryVault : KeyVault {
        private val map = mutableMapOf<String, String>()
        override suspend fun saveKey(alias: String, plainKey: String) { map[alias] = plainKey }
        override suspend fun getKey(alias: String): String? = map[alias]
        override suspend fun deleteKey(alias: String) { map.remove(alias) }
        override suspend fun hasKey(alias: String): Boolean = map.containsKey(alias)
        override suspend fun getMaskedPreview(alias: String): String? = map[alias]?.let { "••••" }
    }

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var vault: InMemoryVault
    private lateinit var orgRepo: OrganizationRepositoryImpl
    private lateinit var workspaceDir: File
    private lateinit var workspaceManager: WorkspaceManager

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        vault = InMemoryVault()
        orgRepo = OrganizationRepositoryImpl(db, db.organizationDao(), db.storageDao())
        workspaceDir = File(context.cacheDir, "ws_phase4_${System.nanoTime()}").apply { mkdirs() }
        workspaceManager = WorkspaceManager(workspaceDir, db)
    }

    @After
    fun teardown() {
        db.close()
        workspaceDir.deleteRecursively()
    }

    @Test
    fun testContextCompactionAndOffload() = runBlocking {
        orgRepo.ensureSeeded()
        val projectId = "proj_ctx_test"
        db.projectDao().upsertProject(
            ProjectEntity(
                id = projectId,
                title = "Context Test",
                originalRequest = "Build module",
                language = "en",
                status = ProjectStatus.EXECUTING,
                createdAt = 1L,
                updatedAt = 1L
            )
        )

        val cm = ContextManager(
            offloadTokenThreshold = 4_000,
            compactionThresholdRatio = 0.70f,
            preservedTailMessages = 6
        )

        // 1. Small tool output (< 4k tokens) remains inline verbatim
        val smallOut = cm.offloadLargeToolResultIfNeeded(
            workspaceManager = workspaceManager,
            projectId = projectId,
            employeeId = "emp_swe",
            toolName = "file.read",
            callId = "call_small_1",
            rawContent = "line 1\nline 2"
        )
        assertFalse(smallOut.wasOffloaded)
        assertNull(smallOut.offloadPath)
        assertEquals("line 1\nline 2", smallOut.contentForHistory)

        // 2. Large tool output (> 4k tokens, ~20k chars) offloads cleanly to workspace tool-output/
        val bigPayload = (1..400).joinToString("\n") { idx ->
            "LINE_$idx: " + "x".repeat(45)
        }
        val bigOut = cm.offloadLargeToolResultIfNeeded(
            workspaceManager = workspaceManager,
            projectId = projectId,
            employeeId = "emp_swe",
            toolName = "shell.exec",
            callId = "call_big_99",
            rawContent = bigPayload
        )
        assertTrue(bigOut.wasOffloaded)
        assertNotNull(bigOut.offloadPath)
        assertTrue(bigOut.offloadPath!!.startsWith("tool-output/"))
        assertTrue(bigOut.contentForHistory.contains("file.read(path=\"${bigOut.offloadPath}\""))
        assertTrue(bigOut.contentForHistory.length < 2_000)

        val persistedText = workspaceManager.readFileText(projectId, bigOut.offloadPath!!).getOrThrow()
        assertEquals(bigPayload, persistedText)

        // 3. Compaction does NOT trigger below 70% utilization
        val history = mutableListOf<ChatMessage>()
        repeat(8) { idx ->
            history += ChatMessage(MessageRole.USER, listOf(Part.Text("Turn $idx: analyze module $idx")))
            history += ChatMessage(MessageRole.ASSISTANT, listOf(Part.Text("Turn $idx completed cleanly.")))
        }
        val todos = listOf(
            AgentTodoEntity("td1", "run_ctx", null, 1, "Write parser", done = true, updatedAt = 1L),
            AgentTodoEntity("td2", "run_ctx", null, 2, "Verify edge cases", done = false, updatedAt = 1L)
        )
        val systemPrompt = "COMPANY_RULES: Never fake outputs.\nPROJECT_RULES: Keep tests passing."

        val compactedBelow = cm.compactIfThresholdReached(
            systemPrompt = systemPrompt,
            history = history,
            contextWindowTokens = 100_000,
            maxOutputTokens = 16_384,
            goal = "Build reliable parser",
            traceEntries = emptyList(),
            currentTodos = todos
        )
        assertFalse("Compaction must NOT trigger below 70% utilization", compactedBelow)
        assertEquals(16, history.size)

        // 4. Push utilization >= 70% on an 8,000-token window and trigger structured compaction
        val heavyHistory = mutableListOf<ChatMessage>()
        repeat(10) { idx ->
            heavyHistory += ChatMessage(MessageRole.USER, listOf(Part.Text("Step $idx input: " + "a".repeat(2_000))))
            heavyHistory += ChatMessage(MessageRole.ASSISTANT, listOf(Part.ToolCall("tc_$idx", "file.edit", """{"path":"src/File$idx.kt"}""")))
            heavyHistory += ChatMessage(MessageRole.TOOL, listOf(Part.ToolResult("tc_$idx", "file.edit", "Edited src/File$idx.kt successfully.")))
        }
        val traceEntries = listOf(
            ToolCallTraceEntry(1, "file.edit", "workspace", """{"path":"src/File0.kt"}""", 15L, true, "Edited OK"),
            ToolCallTraceEntry(2, "shell.exec", "sandbox", """{"command":"pytest"}""", 40L, false, "AssertionError on test_edge")
        )

        val tailSnapshotBeforeCompact = heavyHistory.takeLast(6)
        val compactedAtThreshold = cm.compactIfThresholdReached(
            systemPrompt = systemPrompt,
            history = heavyHistory,
            contextWindowTokens = 12_000,
            maxOutputTokens = 2_000,
            goal = "Build reliable parser",
            traceEntries = traceEntries,
            currentTodos = todos,
            summarizer = { null } // exercises deterministic structured fallback summary
        )
        assertTrue("Compaction MUST trigger at >= 70% utilization", compactedAtThreshold)
        // 1 summary message + 6 verbatim tail messages (or aligned to keep tool call pair intact)
        assertTrue(heavyHistory.size in 7..9)
        val summaryText = (heavyHistory.first().parts.first() as Part.Text).text
        assertTrue(summaryText.contains("[CONTEXT SUMMARY"))
        assertTrue(summaryText.contains("## Goal"))
        assertTrue(summaryText.contains("Build reliable parser"))
        assertTrue(summaryText.contains("## Completed Steps"))
        assertTrue(summaryText.contains("## Modified Files"))
        assertTrue(summaryText.contains("src/File0.kt"))
        assertTrue(summaryText.contains("## Key Errors/Fixes"))
        assertTrue(summaryText.contains("## Next Pending Steps"))
        assertTrue(summaryText.contains("Verify edge cases"))
        // Last 6 messages preserved verbatim at tail
        assertEquals(tailSnapshotBeforeCompact, heavyHistory.takeLast(6))
    }

    @Test
    fun testDynamicPromptBudgetsAndModelOutputLimits() {
        val smallBudgets = PromptSectionBudgets.forContextWindow(8_192, 4_096)
        val mediumBudgets = PromptSectionBudgets.forContextWindow(128_000, 16_384)
        val largeBudgets = PromptSectionBudgets.forContextWindow(1_048_576, 65_536)

        assertTrue(mediumBudgets.rolePromptMaxTokens > smallBudgets.rolePromptMaxTokens)
        assertTrue(mediumBudgets.toolsMaxTokens > smallBudgets.toolsMaxTokens)
        assertTrue(largeBudgets.memoryMaxTokens >= mediumBudgets.memoryMaxTokens)
        assertTrue(largeBudgets.reserveOutputTokens > smallBudgets.reserveOutputTokens)

        // Check ModelOutputLimits caps safely per model
        assertEquals(4_096, ModelOutputLimits.safeMaxOutputTokens("gpt-3.5-turbo"))
        assertEquals(16_384, ModelOutputLimits.safeMaxOutputTokens("gpt-4o"))
        assertEquals(32_768, ModelOutputLimits.safeMaxOutputTokens("gpt-5"))
        assertEquals(65_536, ModelOutputLimits.safeMaxOutputTokens("gemini-2.5-pro"))
        assertTrue(ModelOutputLimits.isReasoningModel("gpt-5"))
        assertTrue(ModelOutputLimits.isReasoningModel("o3-mini"))

        // Verify OpenAiProvider uses max_completion_tokens and omits temperature for gpt-5
        val openAi = OpenAiProvider(
            provider = ProviderEntity("p_oai", ProviderType.OPENAI, "OpenAI", "https://api.openai.com/v1", "k", true),
            keyVault = InMemoryVault(),
            httpClient = OkHttpClient(),
            rateLimiter = ProviderRateLimiter()
        )
        val gpt5Payload = Json.parseToJsonElement(
            openAi.buildChatPayload(
                LlmRequest(
                    model = "gpt-5",
                    messages = listOf(ChatMessage(MessageRole.USER, listOf(Part.Text("hi")))),
                    maxTokens = 32_768
                ),
                stream = false
            )
        ).jsonObject
        assertNull(gpt5Payload["temperature"])
        assertEquals("32768", gpt5Payload["max_completion_tokens"]!!.jsonPrimitive.content)

        // Verify AnthropicProvider defaults >= 16,384
        val anthropic = AnthropicProvider(
            provider = ProviderEntity("p_ant", ProviderType.ANTHROPIC, "Anthropic", "https://api.anthropic.com/v1", "k", true),
            keyVault = InMemoryVault(),
            httpClient = OkHttpClient(),
            rateLimiter = ProviderRateLimiter()
        )
        assertTrue(anthropic.capabilities.maxOutputTokens >= 16_384)
    }

    @Test
    fun testCheckpointRewindAndRuntimeContextMetrics() = runBlocking {
        orgRepo.ensureSeeded()
        val stepsCalled = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val n = stepsCalled.incrementAndGet()
                val body = when (n) {
                    1 -> """{"choices":[{"message":{"role":"assistant","content":"","tool_calls":[{"id":"c1","type":"function","function":{"name":"todo.manage","arguments":"{\"operation\":\"add\",\"items\":[\"Task A\"]}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":20,"completion_tokens":10}}"""
                    else -> """{"choices":[{"message":{"role":"assistant","content":"","tool_calls":[{"id":"c2","type":"function","function":{"name":"task.complete","arguments":"{\"summary\":\"Rewound and finished\",\"evidence\":[\"todo.manage\"]}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":25,"completion_tokens":12}}"""
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody())
                    .build()
            }
            .build()

        val provRepo = ProviderRepositoryImpl(db.providerDao(), db.storageDao(), vault, client, ProviderRateLimiter())
        val provId = provRepo.saveProvider(null, ProviderType.OPENAI, "MockAI", "https://api.test.local/v1", "k", true, "gpt-4o").getOrThrow()
        provRepo.saveModel(provId, "gpt-4o", ProviderCapabilities(streaming = false, toolCalling = true, contextWindow = 16_384, maxOutputTokens = 16_384), 0.1, 0.1)
        provRepo.setDefaultModel(provId, "gpt-4o")

        val runtime = AgentRuntime(
            database = db,
            organizationRepository = orgRepo,
            providerRepository = provRepo,
            modelResolver = EmployeeModelResolver(db.organizationDao(), provRepo, db.projectDao()),
            fallbackExecutor = FallbackLlmExecutor(provRepo),
            workspaceManager = workspaceManager
        )
        val swe = orgRepo.getEmployee("emp_swe")!!
        // Hit step limit 1 -> saves checkpoint
        val firstEvents = runtime.executeStreaming(
            AgentRunSpec(
                runId = "run_cp_rewind",
                mode = AgentRunMode.SOLO,
                employee = swe,
                goal = "Verify checkpoint rewind",
                maxSteps = 1,
                requireExplicitTaskComplete = true
            )
        ).toList()

        assertTrue(firstEvents.any { it is AgentEvent.ContextUpdated })
        val paused = firstEvents.filterIsInstance<AgentEvent.Completed>().single().outcome as AgentRunOutcome.Paused
        val cpId = paused.checkpointId!!

        // Rewind to checkpoint and resume to completion
        val resumedEvents = runtime.rewindToCheckpoint(cpId, extraSteps = 3).toList()
        val resumedDone = resumedEvents.filterIsInstance<AgentEvent.Completed>().single().outcome
        assertTrue(resumedDone is AgentRunOutcome.Success)
        assertEquals("Rewound and finished", (resumedDone as AgentRunOutcome.Success).summary)
    }
}
