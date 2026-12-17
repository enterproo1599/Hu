package com.example.domain.engine

import android.content.Context
import android.content.Intent
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.bridge.TermuxBridgeClient
import com.example.data.bridge.TermuxRunResultReceiver
import com.example.data.files.RichFileWriteHookImpl
import com.example.data.repositories.OrganizationRepositoryImpl
import com.example.data.room.AppDatabase
import com.example.data.room.entity.ApprovalEntity
import com.example.data.room.entity.ProjectEntity
import com.example.data.room.entity.SettingEntity
import com.example.data.security.AesGcmCipher
import com.example.data.security.DataStoreKeyVault
import com.example.data.tools.DeviceFileTools
import com.example.data.tools.FileReaders
import com.example.data.tools.KnowledgeBaseManager
import com.example.data.tools.RoleScopedToolExecutor
import com.example.data.tools.WebReaderTool
import com.example.data.tools.WebSearchTool
import com.example.data.tools.WorkspaceManager
import com.example.domain.models.ApprovalKind
import com.example.domain.models.ApprovalStatus
import com.example.domain.models.Part
import com.example.domain.models.ProjectStatus
import com.example.domain.models.RoleToolCatalog
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase2ExecutionAndToolsContractTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var workspaceDir: File
    private lateinit var workspaceManager: WorkspaceManager
    private lateinit var orgRepo: OrganizationRepositoryImpl
    private lateinit var keyVault: DataStoreKeyVault
    private lateinit var httpClient: OkHttpClient
    private lateinit var json: Json

    private lateinit var sandboxBackend: InternalSandboxBackend
    private lateinit var sidecarBackend: TermuxSidecarBackend
    private lateinit var intentBackend: TermuxPendingIntentBackend
    private lateinit var remoteBackend: RemoteBridgeBackend
    private lateinit var backendRouter: ExecutionBackendRouter
    private lateinit var safetyPolicy: SafetyPolicy
    private lateinit var executor: RoleScopedToolExecutor

    private val projectId = "proj_p2"

    @Before
    fun setup() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        json = Json { ignoreUnknownKeys = true; isLenient = true }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        workspaceDir = File(context.cacheDir, "ws_p2_${System.nanoTime()}").apply { mkdirs() }
        workspaceManager = WorkspaceManager(workspaceDir, db)
        orgRepo = OrganizationRepositoryImpl(db, db.organizationDao(), db.storageDao())
        orgRepo.ensureSeeded()

        val dsFile = File(context.cacheDir, "vault_p2_${System.nanoTime()}.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create { dsFile }
        val passThroughCipher = object : AesGcmCipher {
            override fun encrypt(plainText: String): String =
                android.util.Base64.encodeToString(plainText.toByteArray(), android.util.Base64.NO_WRAP)
            override fun decrypt(cipherPayload: String): String =
                String(android.util.Base64.decode(cipherPayload, android.util.Base64.NO_WRAP))
        }
        keyVault = DataStoreKeyVault(dataStore, passThroughCipher)
        httpClient = OkHttpClient()

        db.projectDao().upsertProject(
            ProjectEntity(
                id = projectId,
                title = "Phase 2 Tools Test",
                request = "Test execution backends and tools",
                status = ProjectStatus.EXECUTING,
                language = "en",
                briefJson = null,
                planJson = null,
                planLocked = true,
                budgetCapUsd = 10.0,
                spentUsd = 0.0,
                createdAt = System.currentTimeMillis()
            )
        )

        val opRecorder = OperationEventRecorder(db)
        val termuxClient = TermuxBridgeClient(context, db, keyVault, httpClient, opRecorder)
        sandboxBackend = InternalSandboxBackend(workspaceDir)
        sidecarBackend = TermuxSidecarBackend(db, keyVault, httpClient)
        intentBackend = TermuxPendingIntentBackend(context, termuxClient, db)
        remoteBackend = RemoteBridgeBackend(db, keyVault, httpClient, sidecarBackend)
        backendRouter = ExecutionBackendRouter(sandboxBackend, sidecarBackend, intentBackend, remoteBackend, db)
        safetyPolicy = SafetyPolicy(db, opRecorder)

        executor = RoleScopedToolExecutor(
            context = context,
            database = db,
            workspaceManager = workspaceManager,
            knowledgeBaseManager = KnowledgeBaseManager(db),
            fileReaders = FileReaders(),
            webSearchTool = WebSearchTool(httpClient, db, keyVault),
            webReaderTool = WebReaderTool(httpClient, db),
            richFileHook = RichFileWriteHookImpl(context, workspaceManager),
            deviceFileTools = DeviceFileTools(context, db),
            operationRecorder = opRecorder,
            executionBackendRouter = backendRouter,
            safetyPolicy = safetyPolicy,
            httpClient = httpClient
        )
    }

    @After
    fun tearDown() {
        db.close()
        workspaceDir.deleteRecursively()
    }

    private suspend fun soloEmployee() = db.organizationDao().getEmployee("emp_swe")!!.let {
        it.copy(allowedToolsJson = json.encodeToString(RoleToolCatalog.allTools))
    }

    @Test
    fun testShellExec() = runBlocking {
        // 1. InternalSandboxBackend honest capability description & timeout enforcement
        assertTrue(sandboxBackend.describeCapabilities().contains("no root"))
        val okRes = sandboxBackend.exec("echo hello_out && echo err_out >&2", workspaceDir, timeoutMs = 5_000L)
        assertTrue(okRes.success)
        assertTrue(okRes.stdout.contains("hello_out"))
        assertTrue(okRes.stderr.contains("err_out"))

        val timeoutRes = sandboxBackend.exec("sleep 4", workspaceDir, timeoutMs = 1_000L)
        assertTrue(timeoutRes.timedOut)
        assertFalse(timeoutRes.success)

        // 2. TermuxRunResultReceiver correlates PendingIntent result extras
        val deferred = TermuxRunResultReceiver.registerPending("cid_42")
        val rxIntent = Intent(TermuxRunResultReceiver.ACTION_TERMUX_RESULT).apply {
            putExtra(TermuxRunResultReceiver.EXTRA_CORRELATION_ID, "cid_42")
            putExtra("stdout", "captured stdout\n")
            putExtra("stderr", "minor warning\n")
            putExtra("exitCode", 0)
        }
        TermuxRunResultReceiver().onReceive(context, rxIntent)
        val captured = deferred.await()
        assertEquals("captured stdout\n", captured.stdout)
        assertEquals(0, captured.exitCode)

        // 3. TermuxSidecarBackend against real local HTTP sidecar contract + R12 setup asset check
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/health") { ex ->
            val ok = """{"status":"ok","pid":123}""".toByteArray()
            ex.sendResponseHeaders(200, ok.size.toLong())
            ex.responseBody.use { it.write(ok) }
        }
        server.createContext("/exec") { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization")
            assertEquals("Bearer test-sidecar-token", auth)
            val body = """{"stdout":"sidecar_ok","stderr":"","exitCode":0,"timedOut":false,"durationMs":12}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            db.storageDao().putSetting(SettingEntity(TermuxSidecarBackend.KEY_SIDECAR_URL, baseUrl))
            db.storageDao().putSetting(SettingEntity(TermuxBridgeClient.KEY_TERMUX_MODE, "TERMUX_SIDECAR"))
            keyVault.saveKey(TermuxSidecarBackend.ALIAS_SIDECAR_TOKEN, "test-sidecar-token")

            assertTrue(sidecarBackend.isHealthy())
            val emp = soloEmployee()
            val out = executor.executeTool(
                projectId,
                "t1",
                emp,
                Part.ToolCall("s1", RoleToolCatalog.SHELL_EXEC, """{"command":"echo hi","backend":"TERMUX_SIDECAR"}""")
            )
            assertTrue(out.success)
            assertTrue(out.content.contains("sidecar_ok"))

            val script = TermuxBridgeClient(context, db, keyVault, httpClient).loadBundledSidecarScript()
            assertTrue(script.contains("TermuxAgentHandler"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun testBackgroundShellJobs() = runBlocking {
        db.storageDao().putSetting(SettingEntity(TermuxBridgeClient.KEY_TERMUX_MODE, "INTERNAL"))
        val emp = soloEmployee()

        val startOut = executor.executeTool(
            projectId,
            "t_bg",
            emp,
            Part.ToolCall("bg1", RoleToolCatalog.SHELL_START, """{"command":"echo bg_line && sleep 2"}""")
        )
        assertTrue(startOut.success)
        val jobId = Regex("""job '([^']+)'""").find(startOut.content)!!.groupValues[1]

        kotlinx.coroutines.delay(250)
        val readOut = executor.executeTool(
            projectId,
            "t_bg",
            emp,
            Part.ToolCall("bg2", "read_terminal", """{"job_id":"$jobId"}""")
        )
        assertTrue(readOut.success)
        assertTrue(readOut.content.contains("bg_line"))

        val killOut = executor.executeTool(
            projectId,
            "t_bg",
            emp,
            Part.ToolCall("bg3", "close_terminal", """{"job_id":"$jobId"}""")
        )
        assertTrue(killOut.success)
        assertTrue(killOut.content.contains("Terminated"))
    }

    @Test
    fun testCodeRun() = runBlocking {
        db.storageDao().putSetting(SettingEntity(TermuxBridgeClient.KEY_TERMUX_MODE, "INTERNAL"))
        val emp = soloEmployee()
        val out = executor.executeTool(
            projectId,
            "t_code",
            emp,
            Part.ToolCall("c1", RoleToolCatalog.CODE_RUN, """{"language":"sh","code":"echo $((6 * 7))"}""")
        )
        assertTrue(out.success)
        assertTrue(out.content.contains("42"))
    }

    @Test
    fun testFileReadOffsetLimit() = runBlocking {
        val emp = soloEmployee()
        val lines = (1..20).joinToString("\n") { "line_$it" }
        workspaceManager.writeFile(projectId, "t_read", "notes/big.txt", "text/plain", lines.toByteArray(), emp.id).getOrThrow()

        val sliced = executor.executeTool(
            projectId,
            "t_read",
            emp,
            Part.ToolCall("r1", RoleToolCatalog.FILE_READ, """{"path":"notes/big.txt","offset":5,"limit":3}""")
        )
        assertTrue(sliced.success)
        assertTrue(sliced.content.contains("L5: line_5"))
        assertTrue(sliced.content.contains("L7: line_7"))
        assertFalse(sliced.content.contains("L8: line_8"))

        // Verify 30,000-char head+tail cap & workspace tool-output/ offload (P9)
        val huge = "HEAD_MARKER_" + ("A".repeat(35_000)) + "_TAIL_MARKER"
        workspaceManager.writeFile(projectId, "t_read", "notes/huge.txt", "text/plain", huge.toByteArray(), emp.id).getOrThrow()
        val capped = executor.executeTool(
            projectId,
            "t_read",
            emp,
            Part.ToolCall("r2", RoleToolCatalog.FILE_READ, """{"path":"notes/huge.txt"}""")
        )
        assertTrue(capped.success)
        assertTrue(capped.content.contains("HEAD_MARKER_"))
        assertTrue(capped.content.contains("_TAIL_MARKER"))
        assertTrue(capped.content.contains("tool-output/"))
        assertTrue(capped.content.length <= 30_200)
    }

    @Test
    fun testFileWriteAppend() = runBlocking {
        val emp = soloEmployee()
        val w1 = executor.executeTool(
            projectId,
            "t_w",
            emp,
            Part.ToolCall("w1", RoleToolCatalog.FILE_WRITE, """{"path":"log.txt","content":"first\n"}""")
        )
        assertTrue(w1.success)

        val w2 = executor.executeTool(
            projectId,
            "t_w",
            emp,
            Part.ToolCall("w2", RoleToolCatalog.FILE_WRITE, """{"path":"log.txt","content":"second\n","append":true}""")
        )
        assertTrue(w2.success)
        val finalText = workspaceManager.readFileText(projectId, "log.txt").getOrThrow()
        assertEquals("first\nsecond\n", finalText)
    }

    @Test
    fun testFileEditAndMultiEdit() = runBlocking {
        val emp = soloEmployee()
        workspaceManager.writeFile(projectId, "t_e", "app/config.txt", "text/plain", "alpha=1\nbeta=2\nalpha=1\n".toByteArray(), emp.id).getOrThrow()

        // Duplicate match rejected without replace_all
        val ambiguous = executor.executeTool(
            projectId,
            "t_e",
            emp,
            Part.ToolCall("e1", RoleToolCatalog.FILE_EDIT, """{"path":"app/config.txt","old_text":"alpha=1","new_text":"alpha=9"}""")
        )
        assertFalse(ambiguous.success)

        // Unique match succeeds
        val uniqueOk = executor.executeTool(
            projectId,
            "t_e",
            emp,
            Part.ToolCall("e2", RoleToolCatalog.FILE_EDIT, """{"path":"app/config.txt","old_text":"beta=2","new_text":"beta=20"}""")
        )
        assertTrue(uniqueOk.success)

        // multi_edit atomic rollback on bad second edit
        val badMulti = executor.executeTool(
            projectId,
            "t_e",
            emp,
            Part.ToolCall("e3", RoleToolCatalog.FILE_MULTI_EDIT, """{"path":"app/config.txt","edits":[{"old_text":"beta=20","new_text":"beta=99"},{"old_text":"nonexistent","new_text":"x"}]}""")
        )
        assertFalse(badMulti.success)
        assertTrue(workspaceManager.readFileText(projectId, "app/config.txt").getOrThrow().contains("beta=20"))

        val goodMulti = executor.executeTool(
            projectId,
            "t_e",
            emp,
            Part.ToolCall("e4", RoleToolCatalog.FILE_MULTI_EDIT, """{"path":"app/config.txt","edits":[{"old_text":"beta=20","new_text":"beta=99"},{"old_text":"alpha=1","new_text":"alpha=5","replace_all":true}]}""")
        )
        assertTrue(goodMulti.success)
        val after = workspaceManager.readFileText(projectId, "app/config.txt").getOrThrow()
        assertTrue(after.contains("beta=99") && after.contains("alpha=5"))
    }

    @Test
    fun testFileGlob() = runBlocking {
        val emp = soloEmployee()
        workspaceManager.writeFile(projectId, "t_g", "docs/intro.md", "text/markdown", "# Hi".toByteArray(), emp.id).getOrThrow()
        workspaceManager.writeFile(projectId, "t_g", "reports/q1.csv", "text/csv", "a,b\n1,2".toByteArray(), emp.id).getOrThrow()

        val out = executor.executeTool(
            projectId,
            "t_g",
            emp,
            Part.ToolCall("g1", RoleToolCatalog.FILE_GLOB, """{"pattern":"**/*.md"}""")
        )
        assertTrue(out.success)
        assertTrue(out.content.contains("docs/intro.md"))
        assertFalse(out.content.contains("reports/q1.csv"))
    }

    @Test
    fun testFileGrep() = runBlocking {
        val emp = soloEmployee()
        workspaceManager.writeFile(projectId, "t_gr", "src/main.kt", "text/plain", "line1\nval targetMetric = 99\nline3\n".toByteArray(), emp.id).getOrThrow()

        val out = executor.executeTool(
            projectId,
            "t_gr",
            emp,
            Part.ToolCall("gr1", RoleToolCatalog.FILE_GREP, """{"pattern":"targetMetric","context_lines":1}""")
        )
        assertTrue(out.success)
        assertTrue(out.content.contains("line1"))
        assertTrue(out.content.contains("targetMetric = 99"))
        assertTrue(out.content.contains("line3"))
    }

    @Test
    fun testHttpRequestSsrf() = runBlocking {
        val emp = soloEmployee()
        val blockedFile = executor.executeTool(
            projectId,
            "t_http",
            emp,
            Part.ToolCall("h1", RoleToolCatalog.HTTP_REQUEST, """{"url":"file:///etc/passwd"}""")
        )
        assertFalse(blockedFile.success)

        val blockedLocal = executor.executeTool(
            projectId,
            "t_http",
            emp,
            Part.ToolCall("h2", RoleToolCatalog.HTTP_REQUEST, """{"url":"http://127.0.0.1:8080/secret"}""")
        )
        assertFalse(blockedLocal.success)
        assertTrue(blockedLocal.content.contains("SSRF"))

        val blockedCleartextPublic = executor.executeTool(
            projectId,
            "t_http",
            emp,
            Part.ToolCall("h3", RoleToolCatalog.HTTP_REQUEST, """{"url":"http://example.com/api"}""")
        )
        assertFalse(blockedCleartextPublic.success)
    }

    @Test
    fun testAskUser() = runBlocking {
        val emp = soloEmployee()
        val out = executor.executeTool(
            projectId,
            "t_ask",
            emp,
            Part.ToolCall("a1", RoleToolCatalog.ASK_USER, """{"question":"Which output format?","options":["PDF","DOCX"]}""")
        )
        assertTrue(out.success)
        assertTrue(out.content.contains("PENDING_USER_QUESTION"))
        val pending = db.projectDao().observeAllPendingApprovals().first()
            .firstOrNull { it.note?.contains("[ASK_USER]") == true }
        assertNotNull(pending)
        assertTrue(pending!!.note!!.contains("PDF"))
    }

    @Test
    fun testDocCreateAndCalc() = runBlocking {
        val emp = soloEmployee()
        val csvOut = executor.executeTool(
            projectId,
            "t_doc",
            emp,
            Part.ToolCall("d1", RoleToolCatalog.DOC_CREATE, """{"type":"csv","path":"reports/metrics.csv","content":"quarter,revenue\nQ1,120\nQ2,180"}""")
        )
        assertTrue(csvOut.success)
        val savedCsv = workspaceManager.readFileText(projectId, "reports/metrics.csv").getOrThrow()
        assertTrue(savedCsv.contains("Q2,180"))

        val calcOut = executor.executeTool(
            projectId,
            "t_doc",
            emp,
            Part.ToolCall("d2", RoleToolCatalog.CALC_EVAL, """{"expression":"(120 + 180) * 2"}""")
        )
        assertTrue(calcOut.success)
        assertTrue(calcOut.content.contains("600.0"))
    }

    @Test
    fun testNotebookEdit() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/health") { ex ->
            val ok = """{"status":"ok"}""".toByteArray()
            ex.sendResponseHeaders(200, ok.size.toLong())
            ex.responseBody.use { it.write(ok) }
        }
        server.createContext("/exec") { ex ->
            val body = """{"stdout":"__AI_COMP_CELL_START__\nnotebook_sum=15\n","stderr":"","exitCode":0,"timedOut":false,"durationMs":8}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            db.storageDao().putSetting(SettingEntity(TermuxSidecarBackend.KEY_SIDECAR_URL, baseUrl))
            db.storageDao().putSetting(SettingEntity(TermuxBridgeClient.KEY_TERMUX_MODE, "TERMUX_SIDECAR"))

            val emp = soloEmployee()
            val c = executor.executeTool(
                projectId,
                "t_nb",
                emp,
                Part.ToolCall("nb1", RoleToolCatalog.NOTEBOOK_EDIT, """{"path":"analysis/calc.ipynb","operation":"create","cell_type":"code","source":"print('notebook_sum=' + str(7+8))"}""")
            )
            assertTrue(c.success)

            val execOut = executor.executeTool(
                projectId,
                "t_nb",
                emp,
                Part.ToolCall("nb2", RoleToolCatalog.NOTEBOOK_EDIT, """{"path":"analysis/calc.ipynb","operation":"execute","cell_index":0}""")
            )
            assertTrue(execOut.success)
            assertTrue(execOut.content.contains("notebook_sum=15"))

            val rawNb = workspaceManager.readFileText(projectId, "analysis/calc.ipynb").getOrThrow()
            val nbObj = json.parseToJsonElement(rawNb).jsonObject
            assertEquals(4, nbObj["nbformat"]!!.jsonPrimitive.intOrNull)
            val firstCell = nbObj["cells"]!!.jsonArray[0].jsonObject
            assertEquals(1, firstCell["execution_count"]!!.jsonPrimitive.intOrNull)
            assertTrue(firstCell["outputs"]!!.jsonArray.toString().contains("notebook_sum=15"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun testSafetyPolicyAndRemoteBackends() = runBlocking {
        val emp = soloEmployee()

        // 1. Hard deny blocks destructive patterns in any mode
        safetyPolicy.setGlobalMode(SafetyMode.FULL_TRUST)
        val hardDenied = safetyPolicy.evaluate(projectId, "t_safe", emp.id, emp.name, RoleToolCatalog.SHELL_EXEC, "rm -rf /")
        assertTrue(hardDenied is SafetyDecision.Deny)

        // 2. Careful requires approval for workspace write; Auto allows workspace write but gates privileged installs
        safetyPolicy.setGlobalMode(SafetyMode.CAREFUL)
        val carefulWrite = safetyPolicy.evaluate(projectId, "t_safe", emp.id, emp.name, RoleToolCatalog.FILE_WRITE, "notes.md")
        assertTrue(carefulWrite is SafetyDecision.RequireApproval)

        safetyPolicy.setGlobalMode(SafetyMode.AUTO)
        val autoWrite = safetyPolicy.evaluate(projectId, "t_safe", emp.id, emp.name, RoleToolCatalog.FILE_WRITE, "notes.md")
        assertTrue(autoWrite is SafetyDecision.Allow)
        val autoInstall = safetyPolicy.evaluate(projectId, "t_safe", emp.id, emp.name, RoleToolCatalog.SHELL_EXEC, "pip install numpy")
        assertTrue(autoInstall is SafetyDecision.RequireApproval)

        // 3. RemoteBridgeBackend Modal/Daytona driver against local HttpServer (T39)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/health") { ex ->
            val ok = """{"status":"ok"}""".toByteArray()
            ex.sendResponseHeaders(200, ok.size.toLong())
            ex.responseBody.use { it.write(ok) }
        }
        server.createContext("/v1/sandboxes/exec") { ex ->
            val body = """{"stdout":"remote_modal_ok","stderr":"","exit_code":0}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            db.storageDao().putSetting(SettingEntity(RemoteBridgeBackend.KEY_REMOTE_DRIVER, RemoteBridgeDriver.MODAL_DAYTONA.name))
            db.storageDao().putSetting(SettingEntity(RemoteBridgeBackend.KEY_REMOTE_ENDPOINT, baseUrl))
            assertTrue(remoteBackend.isHealthy())
            val rRes = remoteBackend.exec("echo hi", null)
            assertTrue(rRes.success)
            assertEquals("remote_modal_ok", rRes.stdout)
        } finally {
            server.stop(0)
        }
    }
}
