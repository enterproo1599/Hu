package com.example.domain.engine

import com.example.data.room.AppDatabase
import com.example.data.room.entity.AuditLogEntity
import com.example.data.room.entity.EmployeeEntity
import com.example.data.room.entity.ProjectEntity
import com.example.domain.models.CompanyLimitsConfig
import com.example.domain.models.EmployeeStatus
import com.example.domain.models.ExecutionMode
import com.example.domain.models.ProjectStatus
import com.example.domain.models.RolePromptBuilder
import com.example.domain.models.RoleToolCatalog
import com.example.domain.repository.OrganizationRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

enum class RunClassification {
    SOLO,
    PROJECT
}

data class RoutingDecision(
    val mode: RunClassification,
    val reason: String,
    val assignedEmployee: EmployeeEntity,
    val matchedDepartments: List<String> = emptyList()
)

sealed interface SoloRunStreamEvent {
    data class Started(
        val projectId: String,
        val runId: String,
        val employee: EmployeeEntity,
        val routingReason: String
    ) : SoloRunStreamEvent

    data class RuntimeEvent(val event: AgentEvent) : SoloRunStreamEvent
}

data class SoloExecutionResult(
    val projectId: String,
    val runId: String,
    val employeeId: String,
    val routingDecision: RoutingDecision,
    val outcome: AgentRunOutcome
)

/**
 * Classifies incoming requests into either a single-turn-loop [RunClassification.SOLO] run
 * or the multi-department [RunClassification.PROJECT] DAG pipeline (P2).
 * Simple/medium tasks (research, code, scripts, analysis, writing, file conversion, Q&A)
 * execute in 1 unified AgentRuntime run without CEO/COO/PMO ceremony.
 */
class RunRouter(
    private val database: AppDatabase,
    private val organizationRepository: OrganizationRepository,
    private val agentRuntime: AgentRuntime,
    private val operationRecorder: OperationEventRecorder? = null
) {
    companion object {
        const val SOLO_EXECUTOR_ID = "emp_solo"

        private val explicitProjectSignals = listOf(
            "full project",
            "company project",
            "multi-department",
            "multi department",
            "multi-team",
            "across departments",
            "cross-functional",
            "phased rollout",
            "launch across",
            "project plan",
            "dag plan",
            "مشروع متكامل",
            "مشروع متعدد الأقسام",
            "خطة مشروع",
            "تعاون الأقسام",
            "فريق عمل"
        )

        private val deptBuckets: Map<String, List<String>> = mapOf(
            "research" to listOf("market research", "competitor analysis", "industry report", "بحث سوق", "منافسين"),
            "engineering" to listOf("backend architecture", "mobile app", "ci/cd", "api server", "تطوير نظام", "هندسة برمجية"),
            "finance" to listOf("financial model", "p&l", "unit economics", "cashflow", "نموذج مالي", "دراسة جدوى"),
            "legal" to listOf("legal compliance", "privacy policy", "terms of service", "contract review", "مراجعة قانونية", "سياسة خصوصية"),
            "media" to listOf("marketing campaign", "brand kit", "storyboard", "video script", "حملة تسويقية", "هوية بصرية")
        )

        fun buildSoloExecutorEmployee(): EmployeeEntity {
            val tools = RoleToolCatalog.allTools
            val prompt = RolePromptBuilder.buildAppendixBPrompt(
                name = "Atlas Solo",
                title = "Principal Autonomous Executor",
                departmentName = "Autonomous Execution Desk",
                managerTitle = "Chairman",
                seniority = "Principal",
                expertiseWithStandards = listOf(
                    "Deep technical implementation, debugging, shell/Python/Node execution, and testing",
                    "Live web/browser research, multi-source citation, and fact verification",
                    "Structured data analysis, notebooks (.ipynb), and validated PDF/DOCX/XLSX/Chart deliverables"
                ),
                decideAlone = "Tool selection, workspace file structure, iterative verification, and deliverable synthesis",
                needsApproval = "Destructive commands, external device writes outside workspace, or explicit Chairman confirmations via ask_user",
                mustEscalate = "Missing external credentials or unresolvable permissions after 3 real attempts",
                allowedTools = tools,
                boundaries = "Execute directly and verify every output with real tools before calling task.complete.",
                commStyle = "Direct, evidence-backed, concise, in the Chairman's language."
            )
            return EmployeeEntity(
                id = SOLO_EXECUTOR_ID,
                departmentId = "dept_exec",
                managerId = "emp_ceo",
                name = "Atlas Solo",
                nameAr = "أطلس (التنفيذ الفردي)",
                avatarSeed = "atlas_solo",
                title = "Solo Executor",
                titleAr = "منفّذ مستقل",
                bio = "Full-capability autonomous specialist for single-run research, coding, files, browser automation, and deliverables.",
                experienceYears = 10,
                expertiseJson = Json.encodeToString(listOf("Code", "Research", "Files", "Browser", "Analytics")),
                personality = "Pragmatic, thorough, verification-driven",
                commStyle = "Direct & evidence-based",
                authority = "Full autonomous tool execution inside Chairman workspace",
                allowedToolsJson = Json.encodeToString(tools),
                rolePrompt = prompt,
                status = EmployeeStatus.ACTIVE,
                temperature = 0.3
            )
        }
    }

    fun classifyRequest(
        request: String,
        forceMode: ExecutionMode = ExecutionMode.AUTO,
        activeEmployees: List<EmployeeEntity> = emptyList()
    ): RoutingDecision {
        val clean = request.trim()
        val lower = clean.lowercase()

        val matchedBuckets = deptBuckets.entries
            .filter { (_, keywords) -> keywords.any { kw -> lower.contains(kw) } }
            .map { it.key }

        val soloCandidate = selectSoloEmployee(clean, activeEmployees)

        if (forceMode == ExecutionMode.SOLO) {
            return RoutingDecision(
                mode = RunClassification.SOLO,
                reason = "Chairman selected Solo Mode",
                assignedEmployee = soloCandidate,
                matchedDepartments = matchedBuckets
            )
        }

        if (forceMode == ExecutionMode.PROJECT) {
            return RoutingDecision(
                mode = RunClassification.PROJECT,
                reason = "Chairman selected Full Company Project Mode",
                assignedEmployee = soloCandidate,
                matchedDepartments = matchedBuckets
            )
        }

        val hasExplicitProjectPhrase = explicitProjectSignals.any { lower.contains(it) }
        val isMultiDepartmentBrief = matchedBuckets.size >= 3 ||
            (matchedBuckets.size >= 2 && clean.length >= 160)

        return if (hasExplicitProjectPhrase || isMultiDepartmentBrief) {
            RoutingDecision(
                mode = RunClassification.PROJECT,
                reason = if (hasExplicitProjectPhrase) {
                    "Request asks for full multi-team project orchestration"
                } else {
                    "Cross-department scope detected (${matchedBuckets.joinToString(", ")})"
                },
                assignedEmployee = soloCandidate,
                matchedDepartments = matchedBuckets
            )
        } else {
            RoutingDecision(
                mode = RunClassification.SOLO,
                reason = "Single-run autonomous execution (no CEO/COO/PMO overhead)",
                assignedEmployee = soloCandidate,
                matchedDepartments = matchedBuckets
            )
        }
    }

    private fun selectSoloEmployee(
        request: String,
        activeEmployees: List<EmployeeEntity>
    ): EmployeeEntity {
        val lower = request.lowercase()
        val needsFullToolset = lower.contains("pdf") || lower.contains("docx") || lower.contains("xlsx") ||
            lower.contains("chart") || lower.contains("notebook") || lower.contains(".ipynb") ||
            lower.contains("browser") || lower.contains("report") || lower.contains("تقرير") ||
            lower.contains("ملف") || lower.contains("جدول")
        if (!needsFullToolset) {
            val isPureCode = listOf("code", "python", "kotlin", "script", "bug", "debug", "test", "shell", "برمجة", "كود", "سكربت")
                .any { lower.contains(it) }
            if (isPureCode) {
                activeEmployees.firstOrNull { it.id == "emp_swe" && it.status == EmployeeStatus.ACTIVE }
                    ?.let { return it }
            }
        }
        return buildSoloExecutorEmployee()
    }

    fun runSoloStreaming(
        request: String,
        language: String,
        employeeOverride: EmployeeEntity? = null,
        maxSteps: Int? = null
    ): Flow<SoloRunStreamEvent> = channelFlow {
        val clean = request.trim()
        require(clean.isNotEmpty()) { "Request cannot be empty." }
        organizationRepository.ensureSeeded()
        val activeEmployees = organizationRepository.observeEmployees().first()
            .filter { it.status == EmployeeStatus.ACTIVE }
        val decision = classifyRequest(clean, ExecutionMode.SOLO, activeEmployees)
        val employee = employeeOverride ?: decision.assignedEmployee

        val now = System.currentTimeMillis()
        val projectId = "solo_${UUID.randomUUID().toString().take(8)}"
        val runId = "run_${UUID.randomUUID().toString().take(10)}"
        val defaultBudget = database.storageDao()
            .getSetting(CompanyLimitsConfig.KEY_PROJECT_BUDGET_USD)
            ?.toDoubleOrNull()?.coerceAtLeast(0.5)
            ?: CompanyLimitsConfig.DEFAULT_PROJECT_BUDGET_USD

        val soloProject = ProjectEntity(
            id = projectId,
            title = clean.lines().firstOrNull()?.take(48)?.ifBlank { "Solo Task" } ?: "Solo Task",
            request = clean,
            status = ProjectStatus.EXECUTING,
            language = language,
            briefJson = null,
            planJson = """{"mode":"SOLO","employeeId":"${employee.id}","tasks":[]}""",
            planLocked = false,
            budgetCapUsd = defaultBudget,
            spentUsd = 0.0,
            createdAt = now
        )
        database.projectDao().upsertProject(soloProject)
        database.storageDao().insertAuditLog(
            AuditLogEntity(
                id = UUID.randomUUID().toString(),
                actor = employee.id,
                action = "SOLO_RUN_STARTED",
                detail = "Started Solo run ($runId / $projectId): ${clean.take(120)}",
                createdAt = now
            )
        )

        send(SoloRunStreamEvent.Started(projectId, runId, employee, decision.reason))

        val spec = AgentRunSpec(
            runId = runId,
            mode = AgentRunMode.SOLO,
            employee = employee,
            goal = clean,
            project = soloProject,
            replyLanguage = language,
            maxSteps = maxSteps,
            requireExplicitTaskComplete = true,
            includeOutputTemplate = false
        )

        agentRuntime.executeStreaming(spec).collect { ev ->
            send(SoloRunStreamEvent.RuntimeEvent(ev))
            if (ev is AgentEvent.Completed) {
                finalizeSoloProject(soloProject, employee, ev.outcome)
            }
        }
    }

    suspend fun resumeSoloStreaming(
        checkpointId: String,
        extraSteps: Int = 20
    ): Flow<SoloRunStreamEvent> = channelFlow {
        val cp = database.agentV5Dao().getCheckpoint(checkpointId)
            ?: error("Checkpoint '$checkpointId' not found")
        val emp = organizationRepository.getEmployee(cp.employeeId) ?: buildSoloExecutorEmployee()
        val project = cp.projectId?.let { database.projectDao().getProject(it) }
        val pid = project?.id ?: cp.projectId ?: "solo_${cp.runId}"
        send(SoloRunStreamEvent.Started(pid, cp.runId, emp, "Resumed from checkpoint step ${cp.stepReached}"))

        agentRuntime.resume(checkpointId, extraSteps).collect { ev ->
            send(SoloRunStreamEvent.RuntimeEvent(ev))
            if (ev is AgentEvent.Completed && project != null) {
                finalizeSoloProject(project, emp, ev.outcome)
            }
        }
    }

    suspend fun executeSoloAndAwait(
        request: String,
        language: String,
        employeeOverride: EmployeeEntity? = null,
        maxSteps: Int? = null
    ): SoloExecutionResult {
        var capturedProjectId = ""
        var capturedRunId = ""
        var capturedEmployee: EmployeeEntity? = null
        var capturedOutcome: AgentRunOutcome = AgentRunOutcome.Failed("unknown", "No outcome emitted")
        val activeEmployees = runCatching {
            organizationRepository.ensureSeeded()
            organizationRepository.observeEmployees().first().filter { it.status == EmployeeStatus.ACTIVE }
        }.getOrDefault(emptyList())
        val decision = classifyRequest(request, ExecutionMode.SOLO, activeEmployees)

        runSoloStreaming(request, language, employeeOverride, maxSteps).collect { ev ->
            when (ev) {
                is SoloRunStreamEvent.Started -> {
                    capturedProjectId = ev.projectId
                    capturedRunId = ev.runId
                    capturedEmployee = ev.employee
                }
                is SoloRunStreamEvent.RuntimeEvent -> {
                    if (ev.event is AgentEvent.Completed) {
                        capturedOutcome = ev.event.outcome
                    }
                }
            }
        }

        return SoloExecutionResult(
            projectId = capturedProjectId,
            runId = capturedRunId,
            employeeId = capturedEmployee?.id ?: decision.assignedEmployee.id,
            routingDecision = decision,
            outcome = capturedOutcome
        )
    }

    private suspend fun finalizeSoloProject(
        soloProject: ProjectEntity,
        employee: EmployeeEntity,
        outcome: AgentRunOutcome
    ) {
        val latest = database.projectDao().getProject(soloProject.id) ?: soloProject
        val newStatus = when (outcome) {
            is AgentRunOutcome.Success -> ProjectStatus.DELIVERED
            is AgentRunOutcome.Paused -> ProjectStatus.PAUSED
            is AgentRunOutcome.Failed -> ProjectStatus.FAILED
        }
        database.projectDao().upsertProject(latest.copy(status = newStatus))
        val detail = when (outcome) {
            is AgentRunOutcome.Success -> "Solo run delivered in ${outcome.stepsTaken} step(s): ${outcome.summary.take(140)}"
            is AgentRunOutcome.Paused -> "Solo run paused: ${outcome.reason}"
            is AgentRunOutcome.Failed -> "Solo run failed: ${outcome.reason}"
        }
        database.storageDao().insertAuditLog(
            AuditLogEntity(
                id = UUID.randomUUID().toString(),
                actor = employee.id,
                action = if (outcome is AgentRunOutcome.Success) "SOLO_RUN_DELIVERED" else "SOLO_RUN_${newStatus.name}",
                detail = detail,
                createdAt = System.currentTimeMillis()
            )
        )
        operationRecorder?.recordInstant(
            category = "SOLO",
            projectId = soloProject.id,
            employeeId = employee.id,
            title = "Solo Run ${newStatus.name}",
            detail = detail,
            status = if (outcome is AgentRunOutcome.Success) "SUCCESS" else "WARNING",
            mirrorToAudit = false
        )
    }
}
