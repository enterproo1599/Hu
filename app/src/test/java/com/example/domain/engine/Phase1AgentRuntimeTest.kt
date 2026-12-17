package com.example.domain.engine

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.providers.ProviderRateLimiter
import com.example.data.repositories.OrganizationRepositoryImpl
import com.example.data.repositories.ProviderRepositoryImpl
import com.example.data.room.AppDatabase
import com.example.data.room.entity.EmployeeEntity
import com.example.data.room.entity.ProjectEntity
import com.example.data.security.KeyVault
import com.example.data.tools.WorkspaceManager
import com.example.domain.models.Part
import com.example.domain.models.ProjectStatus
import com.example.domain.models.ProviderCapabilities
import com.example.domain.models.ProviderType
import com.example.domain.models.RoleToolCatalog
import com.example.domain.models.ToolSpec
import com.example.domain.usecases.EmployeeModelResolver
import com.example.domain.usecases.FallbackLlmExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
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
class Phase1AgentRuntimeTest {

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
    private lateinit var rulesManager: CompanyRulesManager
    private lateinit var hookEngine: HookEngine

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        vault = InMemoryVault()
        orgRepo = OrganizationRepositoryImpl(db, db.organizationDao(), db.storageDao())
        workspaceDir = File(context.cacheDir, "ws_phase1_${System.nanoTime()}").apply { mkdirs() }
        workspaceManager = WorkspaceManager(workspaceDir, db)
        rulesManager = CompanyRulesManager(db)
        hookEngine = HookEngine(db, workspaceManager)
    }

    @After
    fun teardown() {
        db.close()
        workspaceDir.deleteRecursively()
    }

    private suspend fun seedProvider(client: OkHttpClient, toolCalling: Boolean = true): ProviderRepositoryImpl {
        orgRepo.ensureSeeded()
        val provRepo = ProviderRepositoryImpl(db.providerDao(), db.storageDao(), vault, client, ProviderRateLimiter())
        val provId = provRepo.saveProvider(null, ProviderType.OPENAI, "MockAI", "https://api.test.local/v1", "k", true, "gpt-4o").getOrThrow()
        provRepo.saveModel(provId, "gpt-4o", ProviderCapabilities(streaming = false, toolCalling = toolCalling, maxOutputTokens = 16_384), 0.5, 0.5)
        provRepo.setDefaultModel(provId, "gpt-4o")
        return provRepo
    }

    private fun openAiResp(req: okhttp3.Request, bodyJson: String, code: Int = 200): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Error")
            .body(bodyJson.toResponseBody())
            .build()

    @Test
    fun unifiedRuntime_executesSoloDmAndParallelReadOnlyTools() = runBlocking {
        val callCount = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val step = callCount.incrementAndGet()
                val json = if (step == 1) {
                    """{"choices":[{"message":{"role":"assistant","tool_calls":[
                        {"id":"r1","type":"function","function":{"name":"file.read","arguments":"{\"path\":\"a.txt\"}"}},
                        {"id":"r2","type":"function","function":{"name":"file.read","arguments":"{\"path\":\"b.txt\"}"}},
                        {"id":"r3","type":"function","function":{"name":"file.read","arguments":"{\"path\":\"c.txt\"}"}}
                    ]}}],"usage":{"prompt_tokens":20,"completion_tokens":15}}"""
                } else {
                    """{"choices":[{"message":{"role":"assistant","tool_calls":[
                        {"id":"done_1","type":"function","function":{"name":"task.complete","arguments":"{\"summary\":\"Read all 3 files\",\"evidence\":[]}"}}
                    ]}}],"usage":{"prompt_tokens":25,"completion_tokens":15}}"""
                }
                openAiResp(chain.request(), json)
            }
            .build()

        val provRepo = seedProvider(client)
        val slowReadToolExec = object : AgentToolExecutor {
            override suspend fun getAllowedTools(employee: EmployeeEntity, projectId: String) = listOf(
                ToolSpec(RoleToolCatalog.FILE_READ, "Read", "{}"),
                ToolSpec(RoleToolCatalog.TASK_COMPLETE, "Complete", "{}")
            )

            override suspend fun executeTool(projectId: String, taskId: String, employee: EmployeeEntity, call: Part.ToolCall): ToolExecutionOutcome {
                delay(220)
                return ToolExecutionOutcome("file", "content of ${call.argumentsJson}", true)
            }
        }

        val runtime = AgentRuntime(
            database = db,
            organizationRepository = orgRepo,
            providerRepository = provRepo,
            modelResolver = EmployeeModelResolver(db.organizationDao(), provRepo),
            fallbackExecutor = FallbackLlmExecutor(provRepo),
            toolExecutor = slowReadToolExec,
            rulesManager = rulesManager,
            hookEngine = hookEngine,
            workspaceManager = workspaceManager
        )
        val emp = orgRepo.getEmployee("emp_swe")!!
        val start = System.currentTimeMillis()
        val events = runtime.executeStreaming(
            AgentRunSpec(
                mode = AgentRunMode.SOLO,
                employee = emp,
                goal = "Read a.txt, b.txt, c.txt",
                replyLanguage = "en"
            )
        ).toList()
        val elapsed = System.currentTimeMillis() - start

        val completed = events.filterIsInstance<AgentEvent.Completed>().first().outcome
        assertTrue("Expected Success, got $completed", completed is AgentRunOutcome.Success)
        val success = completed as AgentRunOutcome.Success
        assertEquals("Read all 3 files", success.summary)
        // 3 concurrent read-only calls @ 220ms should run well under sequential 660ms
        assertTrue("Expected parallel read speedup (<550ms), took ${elapsed}ms", elapsed < 550L)
        assertTrue(events.any { it is AgentEvent.ToolCallFinished && it.toolName == RoleToolCatalog.FILE_READ })
    }

    @Test
    fun persistedTodos_checkpointOnStepLimit_andResumeToCompletion() = runBlocking {
        val step = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val n = step.incrementAndGet()
                val reply = when (n) {
                    1 -> """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"t1","type":"function","function":{"name":"todo.manage","arguments":"{\"operation\":\"add\",\"item\":\"Write spec.md\"}"}}]}}]}"""
                    2 -> """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"t2","type":"function","function":{"name":"file.write","arguments":"{\"path\":\"spec.md\",\"content\":\"# Spec\"}"}}]}}]}"""
                    3 -> """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"t3","type":"function","function":{"name":"todo.manage","arguments":"{\"operation\":\"complete\",\"item\":\"Write spec.md\",\"done\":true}"}}]}}]}"""
                    else -> """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"t4","type":"function","function":{"name":"task.complete","arguments":"{\"summary\":\"Spec complete\",\"evidence\":[\"spec.md\"]}"}}]}}]}"""
                }
                openAiResp(chain.request(), reply)
            }
            .build()

        val provRepo = seedProvider(client)
        val projId = "proj_cp_test"
        db.projectDao().upsertProject(
            ProjectEntity(projId, "Checkpoint Proj", "Write spec.md", ProjectStatus.EXECUTING, "en", null, null, false, 10.0, 0.0, 1L)
        )
        val toolExec = object : AgentToolExecutor {
            override suspend fun getAllowedTools(employee: EmployeeEntity, projectId: String) = listOf(
                ToolSpec(RoleToolCatalog.TODO_MANAGE, "Todos", "{}"),
                ToolSpec(RoleToolCatalog.FILE_WRITE, "Write", "{}"),
                ToolSpec(RoleToolCatalog.TASK_COMPLETE, "Complete", "{}")
            )

            override suspend fun executeTool(projectId: String, taskId: String, employee: EmployeeEntity, call: Part.ToolCall): ToolExecutionOutcome {
                workspaceManager.writeFile(projectId, taskId, "spec.md", "text/markdown", "# Spec".toByteArray(), employee.id).getOrThrow()
                return ToolExecutionOutcome("workspace", "Wrote spec.md", true)
            }
        }

        val runtime = AgentRuntime(
            database = db,
            organizationRepository = orgRepo,
            providerRepository = provRepo,
            modelResolver = EmployeeModelResolver(db.organizationDao(), provRepo),
            fallbackExecutor = FallbackLlmExecutor(provRepo),
            toolExecutor = toolExec,
            rulesManager = rulesManager,
            hookEngine = hookEngine,
            workspaceManager = workspaceManager
        )
        val emp = orgRepo.getEmployee("emp_swe")!!
        val proj = db.projectDao().getProject(projId)!!

        // Run with maxSteps = 2 -> pauses & saves checkpoint
        val firstOutcome = runtime.executeAndAwait(
            AgentRunSpec(
                runId = "run_cp_1",
                mode = AgentRunMode.SOLO,
                employee = emp,
                goal = "Create spec.md",
                project = proj,
                maxSteps = 2
            )
        )
        assertTrue("Expected Paused at step limit", firstOutcome is AgentRunOutcome.Paused)
        val paused = firstOutcome as AgentRunOutcome.Paused
        assertNotNull(paused.checkpointId)
        val persistedTodos = db.agentV5Dao().getTodosForRun("run_cp_1")
        assertEquals(1, persistedTodos.size)
        assertFalse(persistedTodos.first().done)

        // Resume from checkpoint -> completes step 3 (todo done) and step 4 (task.complete verified on disk)
        val resumedEvents = runtime.resume(paused.checkpointId!!, extraSteps = 5).toList()
        val resumedOutcome = resumedEvents.filterIsInstance<AgentEvent.Completed>().first().outcome
        assertTrue("Expected Success on resume, got $resumedOutcome", resumedOutcome is AgentRunOutcome.Success)
        assertTrue(db.agentV5Dao().getTodosForRun("run_cp_1").first().done)
        assertFalse(db.agentV5Dao().getCheckpoint(paused.checkpointId!!)!!.canResume)
    }

    @Test
    fun testStopHookCompletionGate() = runBlocking {
        orgRepo.ensureSeeded()
        val compiled = rulesManager.getCompiledRules(null)
        val stopRejected = hookEngine.onStop(
            runId = "run_t23_gate",
            projectId = "proj_t23",
            employeeId = "emp_swe",
            replyLanguage = "en",
            goal = "Verify completion gate",
            answerText = "Done without evidence",
            taskCompleteCall = Part.ToolCall("tc_t23", RoleToolCatalog.TASK_COMPLETE, """{"summary":"Done"}"""),
            allowedToolNames = setOf(RoleToolCatalog.TASK_COMPLETE, RoleToolCatalog.FILE_WRITE),
            traceEntries = emptyList(),
            requireExplicitTaskComplete = true,
            compiledRules = compiled
        )
        assertTrue(stopRejected is StopHookResult.Reject)
    }

    @Test
    fun hookEngine_completionGateAndCompanyRules_blockFakeFilesAndRecordViolations() = runBlocking {
        orgRepo.ensureSeeded()
        rulesManager.saveCompanyRulesMarkdown(
            """
            # COMPANY_RULES.md
            - [forbid_tool: shell.exec] Shell disabled for safety policy
            """.trimIndent()
        )
        val compiled = rulesManager.getCompiledRules(null)
        val preBlocked = hookEngine.onPreToolUse(
            runId = "run_rule_1",
            projectId = null,
            employeeId = "emp_swe",
            toolName = RoleToolCatalog.SHELL_EXEC,
            argumentsJson = """{"command":"ls"}""",
            compiledRules = compiled
        )
        assertTrue(preBlocked is PreToolHookResult.Block)

        // Fake completion citing missing file in task.complete
        val stopRejected = hookEngine.onStop(
            runId = "run_rule_1",
            projectId = "proj_missing",
            employeeId = "emp_swe",
            replyLanguage = "en",
            goal = "Create summary.md",
            answerText = "Done",
            taskCompleteCall = Part.ToolCall("tc_1", RoleToolCatalog.TASK_COMPLETE, """{"summary":"All done","evidence":["missing_file.md"]}"""),
            allowedToolNames = setOf(RoleToolCatalog.TASK_COMPLETE, RoleToolCatalog.FILE_WRITE),
            traceEntries = emptyList(),
            requireExplicitTaskComplete = true,
            compiledRules = compiled
        )
        assertTrue(stopRejected is StopHookResult.Reject)
        assertEquals(2, db.agentV5Dao().countViolationsForEmployee("emp_swe"))
    }

    @Test
    fun defaultLimits_promptPins_andConservativeToolDowngrade_matchSpec() = runBlocking {
        assertEquals(40, AgentRuntime.DEFAULT_MAX_STEPS)

        val step = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val n = step.incrementAndGet()
                // Generic 400 with word "tool" in validation details MUST NOT downgrade toolCalling
                if (n == 1) {
                    openAiResp(chain.request(), """{"error":{"message":"Bad tool schema rate glitch (transient)"}}""", code = 400)
                } else {
                    openAiResp(chain.request(), """{"choices":[{"message":{"role":"assistant","content":"Done"}}]}""")
                }
            }
            .build()
        val provRepo = seedProvider(client, toolCalling = true)
        val runtime = AgentRuntime(
            database = db,
            organizationRepository = orgRepo,
            providerRepository = provRepo,
            modelResolver = EmployeeModelResolver(db.organizationDao(), provRepo),
            fallbackExecutor = FallbackLlmExecutor(provRepo),
            rulesManager = rulesManager,
            hookEngine = hookEngine
        )
        val emp = orgRepo.getEmployee("emp_swe")!!
        val outcome = runtime.executeAndAwait(
            AgentRunSpec(
                mode = AgentRunMode.DM,
                employee = emp,
                goal = "Explain architecture"
            )
        )
        // Must fail explicitly instead of silently downgrading toolCalling on non-unsupported-tool 400
        assertTrue(outcome is AgentRunOutcome.Failed)
        val model = provRepo.observeProviders().first().first().models.first()
        assertTrue("Generic 400 must not downgrade toolCalling", model.capabilities.toolCalling)
        assertNull(model.capabilities.toolDowngradeExpiresAt)
        assertTrue(runtime.isNativeToolUnsupportedError("Model does not support tool calling parameter 'tools'"))
        assertFalse(runtime.isNativeToolUnsupportedError("HTTP 400: tool argument validation rate limit"))

        // Pinned rules and todos survive compaction in PromptAssembler
        val longHistory = (1..25).map { idx ->
            com.example.domain.models.ChatMessage(
                com.example.domain.models.MessageRole.USER,
                listOf(Part.Text("Historical turn $idx " + "x".repeat(400)))
            )
        }
        val assembled = PromptAssembler.assemble(
            PromptAssemblyRequest(
                companyHandbook = "Company Handbook Baseline",
                employee = emp,
                currentTaskAndCriteria = "Deliver audit",
                contextWindowTokens = 6_000,
                historyMessages = longHistory,
                companyRulesMarkdown = "PINNED_COMPANY_RULE_NEVER_DROP",
                persistedTodosText = "1. [ ] PINNED_TODO_ITEM"
            )
        )
        assertTrue(assembled.systemPrompt.contains("PINNED_COMPANY_RULE_NEVER_DROP"))
        assertTrue(assembled.systemPrompt.contains("PINNED_TODO_ITEM"))
        assertTrue(assembled.systemPrompt.contains("autonomous agent working for the Chairman"))
    }
}
