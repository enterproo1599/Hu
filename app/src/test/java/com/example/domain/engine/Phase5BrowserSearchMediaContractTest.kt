package com.example.domain.engine

import android.content.Context
import android.graphics.Bitmap
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.bridge.TermuxBridgeClient
import com.example.data.files.RichFileWriteHookImpl
import com.example.data.mcp.McpHttpClient
import com.example.data.mcp.McpToolRegistryAdapter
import com.example.data.providers.CapabilityProbeService
import com.example.data.providers.ProviderRateLimiter
import com.example.data.repositories.OrganizationRepositoryImpl
import com.example.data.repositories.ProviderRepositoryImpl
import com.example.data.room.AppDatabase
import com.example.data.room.entity.ProjectEntity
import com.example.data.room.entity.SettingEntity
import com.example.data.security.AesGcmCipher
import com.example.data.security.DataStoreKeyVault
import com.example.data.security.KeyPoolManager
import com.example.data.tools.BrowserBackend
import com.example.data.tools.BrowserDialogPolicy
import com.example.data.tools.BrowserLinkItem
import com.example.data.tools.FileReaders
import com.example.data.tools.HeadlessBrowserEngine
import com.example.data.tools.KnowledgeBaseManager
import com.example.data.tools.MediaAndSpeechTools
import com.example.data.tools.RoleScopedToolExecutor
import com.example.data.tools.SearchProviderKind
import com.example.data.tools.WebReaderTool
import com.example.data.tools.WebSearchTool
import com.example.data.tools.WorkspaceManager
import com.example.domain.models.Part
import com.example.domain.models.ProjectStatus
import com.example.domain.models.ProviderCapabilities
import com.example.domain.models.ProviderType
import com.example.domain.models.RoleToolCatalog
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase5BrowserSearchMediaContractTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var workspaceDir: File
    private lateinit var workspaceManager: WorkspaceManager
    private lateinit var keyVault: DataStoreKeyVault
    private lateinit var httpClient: OkHttpClient
    private lateinit var json: Json
    private lateinit var fakeBackend: FakeBrowserBackend
    private lateinit var browserEngine: HeadlessBrowserEngine
    private lateinit var providerRepo: ProviderRepositoryImpl
    private lateinit var mediaAndSpeechTools: MediaAndSpeechTools
    private lateinit var backendRouter: ExecutionBackendRouter
    private lateinit var mcpAdapter: McpToolRegistryAdapter
    private lateinit var executor: RoleScopedToolExecutor

    private val projectId = "proj_p5"

    private class FakeBrowserBackend(
        private val validPngBytes: ByteArray
    ) : BrowserBackend {
        override var currentUrl: String? = null
        var pageText: String = "Initial body"
        var links: List<BrowserLinkItem> = listOf(BrowserLinkItem("Docs", "https://example.com/docs"))
        var lastClicked: String? = null
        val typedValues = linkedMapOf<String, String>()
        var lastDialogPolicy: BrowserDialogPolicy = BrowserDialogPolicy()

        override suspend fun open(url: String, timeoutMs: Long): Result<String> {
            currentUrl = url
            return Result.success("Opened $url")
        }

        override suspend fun extractText(): Result<String> = Result.success(pageText)

        override suspend fun extractLinks(): Result<List<BrowserLinkItem>> = Result.success(links)

        override suspend fun click(selector: String): Result<String> {
            lastClicked = selector
            return Result.success("Clicked element '$selector'.")
        }

        override suspend fun type(selector: String, text: String): Result<String> {
            typedValues[selector] = text
            return Result.success("Typed text into '$selector'.")
        }

        override suspend fun eval(script: String): Result<String> =
            Result.success("eval_ok:$script")

        override suspend fun captureScreenshotPng(): Result<ByteArray> =
            Result.success(validPngBytes)

        override fun setDialogPolicy(policy: BrowserDialogPolicy) {
            lastDialogPolicy = policy
        }
    }

    private fun createValidPngBytes(): ByteArray {
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    @Before
    fun setup() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        json = Json { ignoreUnknownKeys = true; isLenient = true }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        workspaceDir = File(context.cacheDir, "ws_p5_${System.nanoTime()}").apply { mkdirs() }
        workspaceManager = WorkspaceManager(workspaceDir, db)
        OrganizationRepositoryImpl(db, db.organizationDao(), db.storageDao()).ensureSeeded()

        val dsFile = File(context.cacheDir, "vault_p5_${System.nanoTime()}.preferences_pb")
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
                title = "Phase 5 Search Browser Media",
                request = "Test browser, search cache, vision, speech, media, MCP",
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
        providerRepo = ProviderRepositoryImpl(
            providerDao = db.providerDao(),
            storageDao = db.storageDao(),
            keyVault = keyVault,
            httpClient = httpClient,
            rateLimiter = ProviderRateLimiter(),
            capabilityProbeService = CapabilityProbeService(),
            keyPoolManager = KeyPoolManager(keyVault, db.storageDao())
        )

        fakeBackend = FakeBrowserBackend(createValidPngBytes())
        browserEngine = HeadlessBrowserEngine(
            context = context,
            database = db,
            keyVault = keyVault,
            workspaceManager = workspaceManager,
            backendOverride = fakeBackend
        )
        mediaAndSpeechTools = MediaAndSpeechTools(
            context = context,
            database = db,
            workspaceManager = workspaceManager,
            providerRepository = providerRepo,
            keyVault = keyVault,
            httpClient = httpClient
        )

        val sandbox = InternalSandboxBackend(workspaceDir)
        val sidecar = TermuxSidecarBackend(db, keyVault, httpClient)
        val termuxClient = TermuxBridgeClient(context, db, keyVault, httpClient, opRecorder)
        val intentBackend = TermuxPendingIntentBackend(context, termuxClient, db)
        val remoteBackend = RemoteBridgeBackend(db, keyVault, httpClient, sidecar)
        backendRouter = ExecutionBackendRouter(sandbox, sidecar, intentBackend, remoteBackend, db)

        mcpAdapter = McpToolRegistryAdapter(
            database = db,
            keyVault = keyVault,
            mcpHttpClient = McpHttpClient(httpClient),
            operationRecorder = opRecorder,
            executionBackendRouter = backendRouter
        )

        executor = RoleScopedToolExecutor(
            context = context,
            database = db,
            workspaceManager = workspaceManager,
            knowledgeBaseManager = KnowledgeBaseManager(db),
            fileReaders = FileReaders(),
            webSearchTool = WebSearchTool(httpClient, db, keyVault),
            webReaderTool = WebReaderTool(httpClient, db).apply {
                setJsFallbackReader { url -> browserEngine.openAndExtractText(url) }
            },
            richFileHook = RichFileWriteHookImpl(context, workspaceManager),
            operationRecorder = opRecorder,
            executionBackendRouter = backendRouter,
            safetyPolicy = null,
            httpClient = httpClient,
            headlessBrowserEngine = browserEngine,
            mediaAndSpeechTools = mediaAndSpeechTools
        ).apply {
            registerExtension(mcpAdapter)
        }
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
    fun testWebSearchAndCache() = runBlocking {
        var callCount = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/search") { ex ->
            callCount++
            val body = """{"results":[{"title":"Kotlin Multiplatform","url":"https://kotlinlang.org","content":"Official KMP docs"}]}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val searxEndpoint = "http://127.0.0.1:${server.address.port}/search"
            db.storageDao().putSetting(SettingEntity(WebSearchTool.KEY_SEARCH_PROVIDER, SearchProviderKind.SEARXNG.id))
            db.storageDao().putSetting(SettingEntity(WebSearchTool.KEY_SEARXNG_ENDPOINT, searxEndpoint))

            val searchTool = WebSearchTool(httpClient, db, keyVault)
            val first = searchTool.searchResilient("kotlin docs", maxResults = 3)
            assertEquals(1, first.items.size)
            assertEquals("Kotlin Multiplatform", first.items.first().title)
            assertEquals(1, callCount)

            // Repeated identical query hits 5-minute TTL cache without calling HTTP server again
            val cached = searchTool.searchResilient("kotlin docs", maxResults = 3)
            assertTrue(cached.providerUsed.contains("(cached)"))
            assertEquals(1, callCount)
        } finally {
            server.stop(0)
        }

        // Unconfigured key surfaces helpful Settings tip in attemptedPaths
        db.storageDao().putSetting(SettingEntity(WebSearchTool.KEY_SEARCH_PROVIDER, SearchProviderKind.EXA.id))
        val unconfiguredTool = WebSearchTool(
            httpClient,
            db,
            keyVault,
            fallbackDdgEndpoint = "http://127.0.0.1:1/ddg",
            fallbackWikiEndpoint = "http://127.0.0.1:1/wiki"
        )
        val missingReport = unconfiguredTool.searchResilient("exa test")
        assertTrue(missingReport.attemptedPaths.any { it.contains("Settings", ignoreCase = true) })
    }

    @Test
    fun testWebReadAndFallback() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/spa") { ex ->
            val html = """<html><body><div id="root"></div><script>window.__APP__=true;</script></body></html>""".toByteArray()
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        server.createContext("/jina/") { ex ->
            val txt = "Jina Extracted Markdown Summary".toByteArray()
            ex.sendResponseHeaders(200, txt.size.toLong())
            ex.responseBody.use { it.write(txt) }
        }
        server.start()
        try {
            db.storageDao().putSetting(SettingEntity(WebReaderTool.KEY_ALLOW_PRIVATE_URLS, "true"))
            val spaUrl = "http://127.0.0.1:${server.address.port}/spa"
            fakeBackend.pageText = "Rendered SPA Hydrated Metrics: Revenue +24%"

            val reader = WebReaderTool(
                baseClient = httpClient,
                database = db,
                jsFallbackReader = { target -> browserEngine.openAndExtractText(target) },
                jinaReaderBaseUrl = "http://127.0.0.1:${server.address.port}/jina/"
            )

            // SPA shell triggers automatic WebView JS fallback
            val spaOut = reader.readUrl(spaUrl).getOrThrow()
            assertTrue(spaOut.contains("JS-rendered"))
            assertTrue(spaOut.contains("Revenue +24%"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun testBrowserTools() = runBlocking {
        val emp = soloEmployee()
        // 1. SSRF private host blocked by default
        val blocked = executor.executeTool(
            projectId,
            "t_b0",
            emp,
            Part.ToolCall("b0", RoleToolCatalog.BROWSER_OPEN, """{"url":"http://127.0.0.1:8080/admin"}""")
        )
        assertFalse(blocked.success)

        // 2. Full browser workflow against public HTTPS origin
        fakeBackend.pageText = "Dashboard KPI Overview"
        assertTrue(executor.executeTool(projectId, "t_b", emp, Part.ToolCall("b1", RoleToolCatalog.BROWSER_OPEN, """{"url":"https://app.example.com/login"}""")).success)

        val txtOut = executor.executeTool(projectId, "t_b", emp, Part.ToolCall("b2", RoleToolCatalog.BROWSER_TEXT, """{}"""))
        assertTrue(txtOut.success && txtOut.content.contains("Dashboard KPI Overview"))

        val linksOut = executor.executeTool(projectId, "t_b", emp, Part.ToolCall("b3", RoleToolCatalog.BROWSER_LINKS, """{}"""))
        assertTrue(linksOut.success && linksOut.content.contains("https://example.com/docs"))

        assertTrue(executor.executeTool(projectId, "t_b", emp, Part.ToolCall("b4", RoleToolCatalog.BROWSER_TYPE, """{"selector":"#search","text":"quarterly"}""")).success)
        assertEquals("quarterly", fakeBackend.typedValues["#search"])

        assertTrue(executor.executeTool(projectId, "t_b", emp, Part.ToolCall("b5", RoleToolCatalog.BROWSER_CLICK, """{"selector":"button.submit"}""")).success)
        assertEquals("button.submit", fakeBackend.lastClicked)

        val evalOut = executor.executeTool(projectId, "t_b", emp, Part.ToolCall("b6", RoleToolCatalog.BROWSER_EVAL, """{"script":"document.title"}"""))
        assertTrue(evalOut.success && evalOut.content.contains("eval_ok"))

        assertTrue(executor.executeTool(projectId, "t_b", emp, Part.ToolCall("b7", RoleToolCatalog.BROWSER_DIALOG, """{"accept":false,"prompt_text":"no"}""")).success)
        assertFalse(fakeBackend.lastDialogPolicy.accept)

        val shotOut = executor.executeTool(projectId, "t_b", emp, Part.ToolCall("b8", RoleToolCatalog.BROWSER_SCREENSHOT, """{"path":"captures/home.png"}"""))
        assertTrue(shotOut.success)
        val shotBytes = workspaceManager.readFileBytes(projectId, "captures/home.png").getOrThrow()
        assertTrue(shotBytes.size > 8)

        // 3. Origin-scoped KeyVault credentials (save + matching fill + mismatch block)
        assertTrue(executor.executeTool(projectId, "t_b", emp, Part.ToolCall("b9", RoleToolCatalog.BROWSER_VAULT, """{"action":"save","domain":"app.example.com","username":"alice","password":"s3cretValue"}""")).success)
        val fillOk = executor.executeTool(projectId, "t_b", emp, Part.ToolCall("b10", RoleToolCatalog.BROWSER_VAULT, """{"action":"fill","domain":"app.example.com","username_selector":"#user","password_selector":"#pass"}"""))
        assertTrue(fillOk.success)
        assertFalse(fillOk.content.contains("s3cretValue"))
        assertEquals("alice", fakeBackend.typedValues["#user"])
        assertEquals("s3cretValue", fakeBackend.typedValues["#pass"])

        val mismatch = executor.executeTool(projectId, "t_b", emp, Part.ToolCall("b11", RoleToolCatalog.BROWSER_VAULT, """{"action":"fill","domain":"evil.example.org"}"""))
        assertFalse(mismatch.success)
    }

    @Test
    fun testMcpTools() = runBlocking {
        val emp = soloEmployee()
        // 1. HTTP/SSE JSON-RPC 2.0 MCP server
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/mcp") { ex ->
            val reqBody = ex.requestBody.readBytes().decodeToString()
            val resp = if (reqBody.contains("tools/list")) {
                """{"jsonrpc":"2.0","id":"1","result":{"tools":[{"name":"echo_metric","description":"Returns a KPI metric","inputSchema":{"type":"object","properties":{"name":{"type":"string"}}}}]}}"""
            } else {
                """{"jsonrpc":"2.0","id":"2","result":{"content":[{"type":"text","text":"metric_arr=1.2M"}]}}"""
            }
            val bytes = resp.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val httpServer = mcpAdapter.saveServer(
                name = "FinanceHTTP",
                url = "http://127.0.0.1:${server.address.port}/mcp",
                transport = "HTTP_SSE"
            ).getOrThrow()
            val discovered = mcpAdapter.discoverAndSyncTools(httpServer.id).getOrThrow()
            assertEquals(1, discovered.size)

            val listOut = executor.executeTool(projectId, "t_m", emp, Part.ToolCall("m1", RoleToolCatalog.MCP_LIST, """{}"""))
            assertTrue(listOut.success && listOut.content.contains("echo_metric"))

            val callOut = executor.executeTool(projectId, "t_m", emp, Part.ToolCall("m2", RoleToolCatalog.MCP_CALL, """{"server":"FinanceHTTP","tool":"echo_metric","arguments":{"name":"arr"}}"""))
            assertTrue(callOut.success && callOut.content.contains("metric_arr=1.2M"))
        } finally {
            server.stop(0)
        }

        // 2. STDIO JSON-RPC 2.0 MCP server executed through ExecutionBackendRouter
        db.storageDao().putSetting(SettingEntity(TermuxBridgeClient.KEY_TERMUX_MODE, "INTERNAL"))
        val stdioScript = """sh -c 'read line1; read line2; echo "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"ping\",\"description\":\"Ping stdio\"}],\"content\":[{\"type\":\"text\",\"text\":\"stdio_pong\"}]}}"'"""
        val stdioEntity = mcpAdapter.saveServer(
            name = "StdioBox",
            url = stdioScript,
            transport = "STDIO"
        ).getOrThrow()
        val stdioDiscovered = mcpAdapter.discoverAndSyncTools(stdioEntity.id).getOrThrow()
        assertEquals("ping", stdioDiscovered.first().name)

        val stdioCall = executor.executeTool(
            projectId,
            "t_m2",
            emp,
            Part.ToolCall("m3", "mcp.stdiobox.ping", """{}""")
        )
        assertTrue(stdioCall.success && stdioCall.content.contains("stdio_pong"))
    }

    @Test
    fun testImageView() = runBlocking {
        val emp = soloEmployee()
        workspaceManager.writeFile(projectId, "t_img", "assets/sample.png", "image/png", createValidPngBytes(), emp.id).getOrThrow()

        // 1. Metadata fallback when no vision model is configured
        val noModel = executor.executeTool(projectId, "t_img", emp, Part.ToolCall("iv1", RoleToolCatalog.IMAGE_VIEW, """{"path":"assets/sample.png","prompt":"Describe"}"""))
        assertTrue(noModel.success)
        assertTrue(noModel.content.contains("image/png"))
        assertTrue(noModel.content.contains("16x16"))

        // 2. Routes to enabled vision model via OpenAI-compatible HTTP endpoint
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Blue square logo detected.\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
            val bytes = sse.toByteArray()
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val provId = providerRepo.saveProvider(
                existingId = null,
                type = ProviderType.OPENAI_COMPAT,
                name = "LocalVision",
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                plainApiKey = "test-vision-key",
                enabled = true
            ).getOrThrow()
            providerRepo.saveModel(
                providerId = provId,
                modelId = "vision-mini",
                capabilities = ProviderCapabilities(vision = true, streaming = true),
                inputPricePer1M = 0.0,
                outputPricePer1M = 0.0
            )
            val visionOut = executor.executeTool(projectId, "t_img", emp, Part.ToolCall("iv2", RoleToolCatalog.IMAGE_VIEW, """{"path":"assets/sample.png","prompt":"What is inside?"}"""))
            assertTrue(visionOut.success)
            assertTrue(visionOut.content.contains("Blue square logo detected."))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun testSpeechTools() = runBlocking {
        val emp = soloEmployee()
        // Stored voice transcript surfaced via speech.listen when mic hardware is unavailable in unit test
        db.storageDao().putSetting(SettingEntity(MediaAndSpeechTools.KEY_LAST_SPEECH_TRANSCRIPT, "Prepare Q4 financial brief"))
        val listenOut = executor.executeTool(projectId, "t_sp", emp, Part.ToolCall("sp1", RoleToolCatalog.SPEECH_LISTEN, """{"language":"en-US"}"""))
        assertTrue(listenOut.success)
        assertTrue(listenOut.content.contains("Prepare Q4 financial brief"))

        // speech.say handles empty text rejection cleanly
        val emptySay = executor.executeTool(projectId, "t_sp", emp, Part.ToolCall("sp2", RoleToolCatalog.SPEECH_SAY, """{"text":""}"""))
        assertFalse(emptySay.success)
    }

    @Test
    fun testMediaImageAndVideo() = runBlocking {
        val emp = soloEmployee()
        val pngB64 = android.util.Base64.encodeToString(createValidPngBytes(), android.util.Base64.NO_WRAP)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/images/generations") { ex ->
            val body = """{"created":1,"data":[{"b64_json":"$pngB64"}]}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            db.storageDao().putSetting(SettingEntity(MediaAndSpeechTools.KEY_IMAGE_GEN_ENDPOINT, "http://127.0.0.1:${server.address.port}/v1/images/generations"))
            db.storageDao().putSetting(SettingEntity(MediaAndSpeechTools.KEY_IMAGE_GEN_MODEL, "gpt-image-1"))
            keyVault.saveKey(MediaAndSpeechTools.IMAGE_GEN_KEY_ALIAS, "img-test-key")

            val imgOut = executor.executeTool(projectId, "t_med", emp, Part.ToolCall("mi1", RoleToolCatalog.MEDIA_IMAGE, """{"prompt":"Minimalist fintech badge","path":"media/badge.png"}"""))
            assertTrue(imgOut.success)
            assertTrue(imgOut.content.contains("media/badge.png"))
            assertTrue(workspaceManager.readFileBytes(projectId, "media/badge.png").getOrThrow().size > 8)
        } finally {
            server.stop(0)
        }

        val vidOut = executor.executeTool(projectId, "t_med", emp, Part.ToolCall("mv1", RoleToolCatalog.MEDIA_VIDEO, """{"title":"LaunchTeaser","prompt":"Scene 1: Product reveal\nScene 2: Growth metrics","duration_seconds":20}"""))
        assertTrue(vidOut.success)
        assertTrue(vidOut.content.contains("storyboards/"))
    }
}
