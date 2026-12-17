package com.example.data.room.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.example.data.room.entity.AgentTodoEntity
import com.example.data.room.entity.RuleViolationEntity
import com.example.data.room.entity.RunCheckpointEntity
import com.example.data.room.entity.SelfTestRunEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface AgentV5Dao {
    // Persisted Agent Todos (P6, T14)
    @Query("SELECT * FROM agent_todos WHERE runId = :runId ORDER BY position ASC")
    fun observeTodosForRun(runId: String): Flow<List<AgentTodoEntity>>

    @Query("SELECT * FROM agent_todos WHERE runId = :runId ORDER BY position ASC")
    suspend fun getTodosForRun(runId: String): List<AgentTodoEntity>

    @Query("SELECT * FROM agent_todos WHERE taskId = :taskId ORDER BY position ASC")
    suspend fun getTodosForTask(taskId: String): List<AgentTodoEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTodo(todo: AgentTodoEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTodos(todos: List<AgentTodoEntity>)

    @Query("DELETE FROM agent_todos WHERE runId = :runId")
    suspend fun clearTodosForRun(runId: String)

    // Run Checkpoints & Resume (P4, T31)
    @Query("SELECT * FROM run_checkpoints WHERE id = :id LIMIT 1")
    suspend fun getCheckpoint(id: String): RunCheckpointEntity?

    @Query("SELECT * FROM run_checkpoints WHERE runId = :runId ORDER BY updatedAt DESC LIMIT 1")
    suspend fun getLatestCheckpointForRun(runId: String): RunCheckpointEntity?

    @Query("SELECT * FROM run_checkpoints WHERE taskId = :taskId ORDER BY updatedAt DESC LIMIT 1")
    suspend fun getLatestCheckpointForTask(taskId: String): RunCheckpointEntity?

    @Query("SELECT * FROM run_checkpoints WHERE employeeId = :employeeId AND canResume = 1 ORDER BY updatedAt DESC LIMIT 1")
    fun observeLatestResumableForEmployee(employeeId: String): Flow<RunCheckpointEntity?>

    @Query("SELECT * FROM run_checkpoints ORDER BY updatedAt DESC LIMIT :limit")
    fun observeRecentCheckpoints(limit: Int = 50): Flow<List<RunCheckpointEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCheckpoint(checkpoint: RunCheckpointEntity)

    @Query("DELETE FROM run_checkpoints WHERE id = :id")
    suspend fun deleteCheckpoint(id: String)

    // Rule Violations (Section 3C)
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertViolation(violation: RuleViolationEntity)

    @Query("SELECT COUNT(*) FROM rule_violations WHERE employeeId = :employeeId")
    suspend fun countViolationsForEmployee(employeeId: String): Int

    @Query("SELECT COUNT(*) FROM rule_violations WHERE employeeId = :employeeId")
    fun observeViolationCountForEmployee(employeeId: String): Flow<Int>

    @Query("SELECT * FROM rule_violations WHERE employeeId = :employeeId ORDER BY createdAt DESC LIMIT :limit")
    fun observeViolationsForEmployee(employeeId: String, limit: Int = 50): Flow<List<RuleViolationEntity>>

    @Query("SELECT * FROM rule_violations WHERE runId = :runId ORDER BY createdAt ASC")
    suspend fun getViolationsForRun(runId: String): List<RuleViolationEntity>

    // Self-Test Harness Runs (P20)
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSelfTestRun(run: SelfTestRunEntity)

    @Query("SELECT * FROM self_test_runs ORDER BY createdAt DESC LIMIT :limit")
    fun observeSelfTestRuns(limit: Int = 30): Flow<List<SelfTestRunEntity>>

    @Query("SELECT * FROM self_test_runs ORDER BY createdAt DESC LIMIT 1")
    suspend fun getLatestSelfTestRun(): SelfTestRunEntity?
}
