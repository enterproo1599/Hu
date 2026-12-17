package com.example.data.room.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "agent_todos",
    indices = [
        Index(value = ["runId"]),
        Index(value = ["taskId"])
    ]
)
data class AgentTodoEntity(
    @PrimaryKey val id: String,
    val runId: String,
    val taskId: String? = null,
    val position: Int,
    val text: String,
    val done: Boolean = false,
    val notDoneReason: String? = null,
    val updatedAt: Long
)

@Entity(
    tableName = "run_checkpoints",
    indices = [
        Index(value = ["runId"]),
        Index(value = ["projectId"]),
        Index(value = ["employeeId"]),
        Index(value = ["updatedAt"])
    ]
)
data class RunCheckpointEntity(
    @PrimaryKey val id: String,
    val runId: String,
    val mode: String, // SOLO, DM, PROJECT_TASK
    val projectId: String? = null,
    val taskId: String? = null,
    val employeeId: String,
    val goal: String,
    val stepReached: Int,
    val maxSteps: Int,
    val historyJson: String,
    val traceJson: String,
    val todosJson: String,
    val filesJson: String,
    val summary: String,
    val pauseReason: String,
    val totalInTokens: Int = 0,
    val totalOutTokens: Int = 0,
    val totalCostUsd: Double = 0.0,
    val canResume: Boolean = true,
    val createdAt: Long,
    val updatedAt: Long
)

@Entity(
    tableName = "rule_violations",
    indices = [
        Index(value = ["employeeId"]),
        Index(value = ["runId"]),
        Index(value = ["createdAt"])
    ]
)
data class RuleViolationEntity(
    @PrimaryKey val id: String,
    val runId: String,
    val projectId: String? = null,
    val employeeId: String,
    val ruleId: String,
    val hookPoint: String, // PRE_TOOL_USE, POST_TOOL_USE, STOP
    val detail: String,
    val createdAt: Long
)

@Entity(
    tableName = "self_test_runs",
    indices = [Index(value = ["createdAt"])]
)
data class SelfTestRunEntity(
    @PrimaryKey val id: String,
    val suiteMode: String, // LIVE_BYOK, DETERMINISTIC_CI
    val providerId: String,
    val modelId: String,
    val totalTasks: Int,
    val passedTasks: Int,
    val totalSteps: Int,
    val totalTokens: Int,
    val totalCostUsd: Double,
    val durationMs: Long,
    val resultsJson: String,
    val createdAt: Long
)
