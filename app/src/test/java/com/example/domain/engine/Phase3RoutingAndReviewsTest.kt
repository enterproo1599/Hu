package com.example.domain.engine

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.files.DefaultFileValidator
import com.example.data.files.DocxGenerator
import com.example.data.files.MarkdownGenerator
import com.example.data.providers.ProviderRateLimiter
import com.example.data.repositories.OrganizationRepositoryImpl
import com.example.data.repositories.ProviderRepositoryImpl
import com.example.data.room.AppDatabase
import com.example.data.room.entity.ProjectEntity
import com.example.data.room.entity.SettingEntity
import com.example.data.room.entity.TaskEntity
import com.example.data.security.KeyVault
import com.example.data.tools.WorkspaceManager
import com.example.domain.models.CompanyLimitsConfig
import com.example.domain.models.ExecutionMode
import com.example.domain.models.Part
import com.example.domain.models.ProjectStatus
import com.example.domain.models.ProviderCapabilities
import com.example.domain.models.ProviderType
import com.example.domain.models.ReviewStrictness
import com.example.domain.models.RiskLevel
import com.example.domain.models.TaskStatus
import com.example.domain.models.ToolSpec
import com.example.domain.usecases.EmployeeModelResolver
import com.example.domain.usecases.FallbackLlmExecutor
import com.example.domain.usecases.FinalDeliveryCoordinator
import com.example.domain.usecases.RiskBasedReviewEngine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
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
class Phase3RoutingAndReviewsTest {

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
    private lateinit var fileValidator: DefaultFileValidator
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        vault = InMemoryVault()
        orgRepo = OrganizationRepositoryImpl(db, db.organizationDao(), db.storageDao())
        workspaceDir = File(context.cacheDir, "ws_phase3_${System.nanoTime()}").apply { mkdirs() }
        workspaceManager = WorkspaceManager(workspaceDir, db)
        fileValidator = DefaultFileValidator(context)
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

    private fun openAiOk(req: okhttp3.Request, bodyJson: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(bodyJson.toResponseBody())
            .build()

    @Test
    fun runRouter_classifiesSoloVsProject_andExecutesSoloInOneRun() = runBlocking {
        val llmCalls = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val step = llmCalls.incrementAndGet()
                val resp = if (step == 1) {
                    """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_w1","type":"function","function":{"name":"file.write","arguments":"{\"path\":\"notes.md\",\"content\":\"Solo deliverable content\"}"}},{"id":"call_done","type":"function","function":{"name":"task.complete","arguments":"{\"summary\":\"Wrote notes.md cleanly\",\"evidence\":[\"notes.md\"]}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":40,"completion_tokens":20}}"""
                } else {
                    """{"choices":[{"message":{"role":"assistant","content":"Delivered notes.md cleanly."},"finish_reason":"stop"}],"usage":{"prompt_tokens":20,"completion_tokens":10}}"""
                }
                openAiOk(req, resp)
            }
            .build()

        val provRepo = seedProvider(client, toolCalling = true)
        val resolver = EmployeeModelResolver(db.organizationDao(), provRepo)
        val exec = FallbackLlmExecutor(provRepo)

        val simpleExecutor = object : AgentToolExecutor {
            override suspend fun getAllowedTools(employee: com.example.data.room.entity.EmployeeEntity, projectId: String?): List<ToolSpec> =
                listOf(
                    ToolSpec("file.write", "Write file"),
                    ToolSpec("task.complete", "Complete task")
                )

            override suspend fun executeTool(call: Part.ToolCall, context: ExecutionContext): ToolExecutionOutcome {
                val args = json.parseToJsonElement(call.argumentsJson).jsonObject
                return if (call.name == "file.write") {
                    val path = args["path"]!!.jsonPrimitive.content
                    val content = args["content"]!!.jsonPrimitive.content
                    workspaceManager.writeFile(
                        projectId = context.projectId ?: "solo_fallback",
                        taskId = context.taskId,
                        relativePath = path,
                        mime = "text/markdown",
                        bytes = content.toByteArray(),
                        createdBy = context.employee.id
                    ).getOrThrow()
                    ToolExecutionOutcome(source = "workspace", content = "Saved $path")
                } else {
                    ToolExecutionOutcome(source = "runtime", content = "Acknowledged")
                }
            }
        }

        val runtime = AgentRuntime(
            database = db,
            organizationRepository = orgRepo,
            providerRepository = provRepo,
            modelResolver = resolver,
            fallbackExecutor = exec,
            toolExecutor = simpleExecutor,
            workspaceManager = workspaceManager
        )
        val router = RunRouter(db, orgRepo, runtime)

        // Classification checks
        val soloDecision = router.classifyRequest("Write a Python script and PDF summary for quarterly costs")
        assertEquals(RunClassification.SOLO, soloDecision.mode)
        assertEquals(RunRouter.SOLO_EXECUTOR_ID, soloDecision.assignedEmployee.id)

        val projDecision = router.classifyRequest("Launch a full multi-department company project across research, engineering, and finance")
        assertEquals(RunClassification.PROJECT, projDecision.mode)

        val forcedProject = router.classifyRequest("Summarize README.md", forceMode = ExecutionMode.PROJECT)
        assertEquals(RunClassification.PROJECT, forcedProject.mode)

        // Execute Solo run in 1 unified AgentRuntime run (0 CEO/COO/PMO ceremony)
        val result = router.executeSoloAndAwait("Write notes.md with summary", "en")
        assertTrue(result.outcome is AgentRunOutcome.Success)
        assertEquals(1, llmCalls.get())

        val soloProj = db.projectDao().getProject(result.projectId)!!
        assertEquals(ProjectStatus.DELIVERED, soloProj.status)
        val files = workspaceManager.listFiles(result.projectId)
        assertTrue(files.any { it.path == "notes.md" })
    }

    @Test
    fun leanReviewEngine_skipsLlmOnLowMediumPass_andRunsLlmOnHighOrCheckFailure() = runBlocking {
        val llmReviewCalls = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                val body = buf.readUtf8()
                if (body.contains("## Review Rules (Appendix A)") || body.contains("## Final QA Office Role")) {
                    llmReviewCalls.incrementAndGet()
                }
                val content = """{"accuracy":9,"completeness":9,"usability":9,"professionalism":9,"fixes":[],"verifiedClaims":["Verified OK"],"unverifiedClaims":[]}"""
                val escaped = json.encodeToString(content)
                openAiOk(req, """{"choices":[{"message":{"role":"assistant","content":$escaped}}],"usage":{"prompt_tokens":30,"completion_tokens":15}}""")
            }
            .build()

        val provRepo = seedProvider(client, toolCalling = false)
        val resolver = EmployeeModelResolver(db.organizationDao(), provRepo)
        val exec = FallbackLlmExecutor(provRepo)
        val escalation = EscalationManager(db)
        val coordinator = FinalDeliveryCoordinator(
            db, orgRepo, provRepo, resolver, exec,
            workspaceManager, fileValidator, MarkdownGenerator(), DocxGenerator()
        )
        val reviewEngine = RiskBasedReviewEngine(
            db, orgRepo, provRepo, resolver, exec, escalation,
            workspaceManager, fileValidator, coordinator
        )

        // Default strictness = SMART
        db.projectDao().upsertProject(
            ProjectEntity(
                id = "proj_lean",
                title = "Lean Review Project",
                request = "Test lean reviews",
                status = ProjectStatus.EXECUTING,
                language = "en",
                briefJson = null,
                planJson = "{\"tasks\":[],\"totalEstimatedCostUsd\":0.10,\"summary\":\"Test\"}",
                planLocked = true,
                budgetCapUsd = 10.0,
                spentUsd = 0.0,
                createdAt = 100L
            )
        )

        // 1. MEDIUM risk task with valid file & clean trace -> 0 LLM review calls under SMART
        val medTask = TaskEntity(
            id = "t_lean_med",
            projectId = "proj_lean",
            title = "Clean Medium Task",
            description = "Produce clean summary",
            ownerId = "emp_swe",
            reviewerId = "emp_cqo",
            riskLevel = RiskLevel.MEDIUM,
            acceptanceCriteria = "Clean output",
            status = TaskStatus.InReview,
            resultJson = """{"summary":"Clean summary","rawOutput":"Verified technical delivery completed with passing checks.","modelUsed":"gpt-4o","usedFallback":false,"stepsTaken":1,"totalInTokens":10,"totalOutTokens":10,"totalCostUsd":0.0}""",
            createdAt = 1L,
            updatedAt = 1L
        )
        // Anchor a second Done-blocker task so Final QA doesn't fire prematurely until the end
        val anchorTask = TaskEntity(
            id = "t_anchor",
            projectId = "proj_lean",
            title = "High Risk Pending Task",
            description = "Wait",
            ownerId = "emp_swe",
            reviewerId = "emp_cqo",
            riskLevel = RiskLevel.HIGH,
            acceptanceCriteria = "Valid",
            status = TaskStatus.Backlog,
            createdAt = 2L,
            updatedAt = 2L
        )
        db.projectDao().upsertTasks(listOf(medTask, anchorTask))

        reviewEngine.onTaskEnteredReview("proj_lean", "t_lean_med")
        assertEquals(0, llmReviewCalls.get())
        assertEquals(TaskStatus.Done, db.projectDao().getTask("t_lean_med")!!.status)

        // 2. LOW risk task with secret leak -> deterministic check fails -> runs LLM review
        val leakTask = TaskEntity(
            id = "t_lean_leak",
            projectId = "proj_lean",
            title = "Secret Leak Task",
            description = "Check secret leak",
            ownerId = "emp_swe",
            reviewerId = "emp_cqo",
            riskLevel = RiskLevel.LOW,
            acceptanceCriteria = "No secrets",
            status = TaskStatus.InReview,
            resultJson = """{"summary":"Oops","rawOutput":"Using key sk-1234567890abcdefghijklmnop in output","modelUsed":"gpt-4o","usedFallback":false,"stepsTaken":1,"totalInTokens":10,"totalOutTokens":10,"totalCostUsd":0.0}""",
            createdAt = 3L,
            updatedAt = 3L
        )
        db.projectDao().upsertTask(leakTask)

        reviewEngine.onTaskEnteredReview("proj_lean", "t_lean_leak")
        assertEquals(1, llmReviewCalls.get())

        // 3. HIGH risk task -> always runs PEER + HEAD + QA (3 LLM calls) + Final QA (1 LLM call) = 4 more calls (total 5)
        db.projectDao().upsertTask(
            anchorTask.copy(
                status = TaskStatus.InReview,
                resultJson = """{"summary":"High risk done","rawOutput":"Completed high risk review artifact cleanly.","modelUsed":"gpt-4o","usedFallback":false,"stepsTaken":1,"totalInTokens":10,"totalOutTokens":10,"totalCostUsd":0.0}"""
            )
        )
        reviewEngine.onTaskEnteredReview("proj_lean", "t_anchor")
        assertEquals(5, llmReviewCalls.get())
        assertEquals(TaskStatus.Done, db.projectDao().getTask("t_anchor")!!.status)

        // 4. OFF strictness -> 0 LLM calls on task review AND 0 LLM calls on Final QA
        val beforeOff = llmReviewCalls.get()
        db.storageDao().putSetting(SettingEntity(CompanyLimitsConfig.KEY_REVIEW_STRICTNESS, ReviewStrictness.OFF.name))
        db.projectDao().upsertProject(
            ProjectEntity(
                id = "proj_off",
                title = "Off Mode Project",
                request = "Fast mode",
                status = ProjectStatus.EXECUTING,
                language = "en",
                briefJson = null,
                planJson = null,
                planLocked = true,
                budgetCapUsd = 5.0,
                spentUsd = 0.0,
                createdAt = 200L
            )
        )
        db.projectDao().upsertTask(
            TaskEntity(
                id = "t_off_1",
                projectId = "proj_off",
                title = "Quick Task",
                description = "Quick output",
                ownerId = "emp_swe",
                reviewerId = "emp_cqo",
                riskLevel = RiskLevel.HIGH,
                acceptanceCriteria = "Done",
                status = TaskStatus.InReview,
                resultJson = """{"summary":"Quick","rawOutput":"Completed clean quick delivery.","modelUsed":"gpt-4o","usedFallback":false,"stepsTaken":1,"totalInTokens":10,"totalOutTokens":10,"totalCostUsd":0.0}""",
                createdAt = 1L,
                updatedAt = 1L
            )
        )
        reviewEngine.onTaskEnteredReview("proj_off", "t_off_1")
        assertEquals(beforeOff, llmReviewCalls.get())
        assertEquals(ProjectStatus.DELIVERED, db.projectDao().getProject("proj_off")!!.status)
    }
}
