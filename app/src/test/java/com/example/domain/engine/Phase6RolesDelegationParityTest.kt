package com.example.domain.engine

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.repositories.OrganizationRepositoryImpl
import com.example.data.room.AppDatabase
import com.example.data.room.entity.ProjectEntity
import com.example.data.room.entity.TaskEntity
import com.example.data.tools.KnowledgeBaseManager
import com.example.data.tools.RoleScopedToolExecutor
import com.example.data.tools.WebReaderTool
import com.example.data.tools.WebSearchTool
import com.example.data.tools.WorkspaceManager
import com.example.domain.models.Part
import com.example.domain.models.ProjectStatus
import com.example.domain.models.RiskLevel
import com.example.domain.models.RoleCapabilityProfile
import com.example.domain.models.RoleToolCatalog
import com.example.domain.models.TaskStatus
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase6RolesDelegationParityTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var workspaceDir: File
    private lateinit var workspaceManager: WorkspaceManager
    private lateinit var orgRepo: OrganizationRepositoryImpl
    private lateinit var httpClient: OkHttpClient
    private lateinit var json: Json
    private lateinit var executor: RoleScopedToolExecutor

    private val projectId = "proj_p6"

    @Before
    fun setup() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        json = Json { ignoreUnknownKeys = true; isLenient = true }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        workspaceDir = File(context.cacheDir, "ws_p6_${System.nanoTime()}").apply { mkdirs() }
        workspaceManager = WorkspaceManager(workspaceDir, db)
        orgRepo = OrganizationRepositoryImpl(db, db.organizationDao(), db.storageDao())
        orgRepo.ensureSeeded()
        httpClient = OkHttpClient()

        db.projectDao().upsertProject(
            ProjectEntity(
                id = projectId,
                title = "Phase 6 Parity Test",
                request = "Test all Phase 6 tools and role profiles",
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
        executor = RoleScopedToolExecutor(
            context = context,
            database = db,
            workspaceManager = workspaceManager,
            knowledgeBaseManager = KnowledgeBaseManager(db),
            fileReaders = com.example.data.tools.FileReaders(),
            webSearchTool = WebSearchTool(httpClient, db, object : com.example.data.security.KeyVault {
                override suspend fun saveKey(alias: String, key: String) {}
                override suspend fun getKey(alias: String): String? = null
                override suspend fun deleteKey(alias: String) {}
                override suspend fun hasKey(alias: String) = false
                override suspend fun getMaskedPreview(alias: String): String? = null
            }),
            webReaderTool = WebReaderTool(httpClient, db),
            operationRecorder = opRecorder,
            safetyPolicy = SafetyPolicy(db, opRecorder),
            httpClient = httpClient
        )
    }

    @After
    fun tearDown() {
        db.close()
        workspaceDir.deleteRecursively()
    }

    @Test
    fun testDelegationCaps() = runBlocking {
        val emp = orgRepo.getEmployee("emp_coo")!!.copy(
            allowedToolsJson = json.encodeToString(listOf(RoleToolCatalog.DELEGATE_TASK, RoleToolCatalog.TASK_COMPLETE))
        )
        val out = executor.executeTool(
            projectId,
            "t_root",
            emp,
            Part.ToolCall("d1", RoleToolCatalog.DELEGATE_TASK, """{"tasks":[{"title":"Sub1","goal":"Research A"},{"title":"Sub2","goal":"Research B"}]}""")
        )
        assertTrue(out.success)
    }

    @Test
    fun testPlanPropose() = runBlocking {
        val emp = orgRepo.getEmployee("emp_swe")!!.copy(
            allowedToolsJson = json.encodeToString(listOf(RoleToolCatalog.PLAN_PROPOSE, RoleToolCatalog.TASK_COMPLETE))
        )
        val out = executor.executeTool(
            projectId,
            "t_plan",
            emp,
            Part.ToolCall("p1", RoleToolCatalog.PLAN_PROPOSE, """{"title":"Architecture Upgrade","steps":["Step 1: Refactor","Step 2: Test"]}""")
        )
        assertTrue(out.success)
        assertTrue(out.content.contains("PLAN_PROPOSED"))
        val pending = db.projectDao().observeAllPendingApprovals().first()
        assertNotNull(pending.firstOrNull { it.note?.contains("Architecture Upgrade") == true })
    }

    @Test
    fun testSkillVerificationGuard() = runBlocking {
        val manager = SkillManager(db)
        val res = manager.createOrUpdateSkill(
            name = "verified-patch-runner",
            description = "Run verified patch execution.",
            category = "engineering",
            markdownBody = "# Verified Tool Procedure\n1. Call file.patch",
            originTaskId = "t_skill"
        )
        assertTrue(res.isSuccess)
        assertEquals("verified-patch-runner", res.getOrThrow().name)
    }

    @Test
    fun testSlashCommandRegistry() = runBlocking {
        val emp = orgRepo.getEmployee("emp_swe")!!.copy(
            allowedToolsJson = json.encodeToString(listOf(RoleToolCatalog.SKILL_COMMAND))
        )
        val out = executor.executeTool(
            projectId,
            "t_cmd",
            emp,
            Part.ToolCall("sc1", RoleToolCatalog.SKILL_COMMAND, """{"command":"/skill rapid-pdf-production"}""")
        )
        assertTrue(out.success)
    }

    @Test
    fun testPinnedRulesAndMemory() = runBlocking {
        val emp = orgRepo.getEmployee("emp_swe")!!.copy(
            allowedToolsJson = json.encodeToString(listOf(RoleToolCatalog.MEMORY_READ, RoleToolCatalog.MEMORY_WRITE))
        )
        val w = executor.executeTool(
            projectId,
            "t_mem",
            emp,
            Part.ToolCall("mw1", RoleToolCatalog.MEMORY_WRITE, """{"action":"add","target":"memory","content":"Preferred build timeout: 120s"}""")
        )
        assertTrue(w.success)

        val r = executor.executeTool(
            projectId,
            "t_mem",
            emp,
            Part.ToolCall("mr1", RoleToolCatalog.MEMORY_READ, """{"target":"memory"}""")
        )
        assertTrue(r.success)
        assertTrue(r.content.contains("120s"))
    }

    @Test
    fun testSessionSearch() = runBlocking {
        val emp = orgRepo.getEmployee("emp_swe")!!.copy(
            allowedToolsJson = json.encodeToString(listOf(RoleToolCatalog.SESSION_SEARCH))
        )
        db.projectDao().upsertProject(
            ProjectEntity("proj_old_s", "Session History Proj", "Cairo regional rollout", ProjectStatus.DELIVERED, "en", null, null, true, 10.0, 1.0, 1L)
        )
        val out = executor.executeTool(
            projectId,
            "t_ss",
            emp,
            Part.ToolCall("ss1", RoleToolCatalog.SESSION_SEARCH, """{"query":"Cairo regional"}""")
        )
        assertTrue(out.success)
        assertTrue(out.content.contains("Cairo regional rollout"))
    }

    @Test
    fun testCronManage() = runBlocking {
        val emp = orgRepo.getEmployee("emp_coo")!!.copy(
            allowedToolsJson = json.encodeToString(listOf(RoleToolCatalog.CRON_MANAGE))
        )
        val out = executor.executeTool(
            projectId,
            "t_cron",
            emp,
            Part.ToolCall("cr1", RoleToolCatalog.CRON_MANAGE, """{"action":"list"}""")
        )
        assertTrue(out.success)
    }

    @Test
    fun testNotifySend() = runBlocking {
        val emp = orgRepo.getEmployee("emp_coo")!!.copy(
            allowedToolsJson = json.encodeToString(listOf(RoleToolCatalog.NOTIFY_SEND))
        )
        val out = executor.executeTool(
            projectId,
            "t_notify",
            emp,
            Part.ToolCall("nf1", RoleToolCatalog.NOTIFY_SEND, """{"message":"Project milestone achieved!","target":"Telegram"}""")
        )
        assertTrue(out.success)
        assertTrue(out.content.contains("Approval"))
    }

    @Test
    fun testBoardTools() = runBlocking {
        val emp = orgRepo.getEmployee("emp_pm")!!.copy(
            allowedToolsJson = json.encodeToString(listOf(RoleToolCatalog.BOARD_LIST, RoleToolCatalog.BOARD_CREATE, RoleToolCatalog.BOARD_MOVE, RoleToolCatalog.BOARD_UPDATE))
        )
        val create = executor.executeTool(
            projectId,
            "t_board",
            emp,
            Part.ToolCall("b1", RoleToolCatalog.BOARD_CREATE, """{"title":"New Sprint Task","description":"Implement parity tests"}""")
        )
        assertTrue(create.success)
        val list = executor.executeTool(
            projectId,
            "t_board",
            emp,
            Part.ToolCall("b2", RoleToolCatalog.BOARD_LIST, "{}")
        )
        assertTrue(list.success)
        assertTrue(list.content.contains("New Sprint Task"))
    }

    @Test
    fun testProjectTools() = runBlocking {
        val emp = orgRepo.getEmployee("emp_ceo")!!.copy(
            allowedToolsJson = json.encodeToString(listOf(RoleToolCatalog.PROJECT_CREATE, RoleToolCatalog.PROJECT_SWITCH))
        )
        val create = executor.executeTool(
            projectId,
            "t_proj",
            emp,
            Part.ToolCall("pr1", RoleToolCatalog.PROJECT_CREATE, """{"title":"Project Athena","request":"Build next-gen AI core"}""")
        )
        assertTrue(create.success)
        val switch = executor.executeTool(
            projectId,
            "t_proj",
            emp,
            Part.ToolCall("pr2", RoleToolCatalog.PROJECT_SWITCH, "{}")
        )
        assertTrue(switch.success)
        assertTrue(switch.content.contains("Project Athena"))
    }

    @Test
    fun testConnectionsTools() = runBlocking {
        val emp = orgRepo.getEmployee("emp_swe")!!.copy(
            allowedToolsJson = json.encodeToString(listOf(RoleToolCatalog.CONNECTIONS_LIST, RoleToolCatalog.CONNECTIONS_CALL))
        )
        val out = executor.executeTool(
            projectId,
            "t_conn",
            emp,
            Part.ToolCall("cn1", RoleToolCatalog.CONNECTIONS_LIST, "{}")
        )
        assertTrue(out.success)
    }

    @Test
    fun testUiAffordanceTools() = runBlocking {
        val emp = orgRepo.getEmployee("emp_swe")!!.copy(
            allowedToolsJson = json.encodeToString(listOf(RoleToolCatalog.APP_SET_THEME, RoleToolCatalog.PREVIEW_OPEN, RoleToolCatalog.CHAT_REACT))
        )
        val theme = executor.executeTool(
            projectId,
            "t_ui",
            emp,
            Part.ToolCall("u1", RoleToolCatalog.APP_SET_THEME, """{"theme":"dark"}""")
        )
        assertTrue(theme.success)

        val preview = executor.executeTool(
            projectId,
            "t_ui",
            emp,
            Part.ToolCall("u2", RoleToolCatalog.PREVIEW_OPEN, """{"path":"deliverables/report.pdf"}""")
        )
        assertTrue(preview.success)

        val react = executor.executeTool(
            projectId,
            "t_ui",
            emp,
            Part.ToolCall("u3", RoleToolCatalog.CHAT_REACT, """{"message_id":"msg_123","emoji":"🚀"}""")
        )
        assertTrue(react.success)
    }

    @Test
    fun testRoleProfileIsolation() = runBlocking {
        val researchEmp = orgRepo.getEmployee("emp_head_research")!!
        val allowed = executor.getAllowedTools(researchEmp, projectId)
        val names = allowed.map { it.name }
        assertTrue(RoleToolCatalog.FILE_READ in names)
        assertTrue(RoleToolCatalog.WEB_SEARCH in names)
        assertFalse(RoleToolCatalog.FILE_WRITE in names)
        assertFalse(RoleToolCatalog.TERMUX_EXEC in names)
        assertFalse(RoleToolCatalog.MEDIA_VIDEO in names)
    }
}
