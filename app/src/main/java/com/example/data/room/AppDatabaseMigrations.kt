package com.example.data.room

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

object AppDatabaseMigrations {
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE providers ADD COLUMN createdAt INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_audit_logs_createdAt` ON `audit_logs` (`createdAt`)")
        }
    }

    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `learning_telemetry_events` (
                    `id` TEXT NOT NULL,
                    `providerId` TEXT NOT NULL,
                    `modelId` TEXT NOT NULL,
                    `taskType` TEXT NOT NULL,
                    `roleClass` TEXT NOT NULL,
                    `latencyMs` INTEGER NOT NULL,
                    `success` INTEGER NOT NULL,
                    `reviewScore` REAL NOT NULL,
                    `costUsd` REAL NOT NULL,
                    `createdAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `learned_adaptation_rules` (
                    `id` TEXT NOT NULL,
                    `scopeKey` TEXT NOT NULL,
                    `ruleType` TEXT NOT NULL,
                    `ruleKey` TEXT NOT NULL,
                    `ruleValueJson` TEXT NOT NULL,
                    `observationCount` INTEGER NOT NULL,
                    `confidence` REAL NOT NULL,
                    `enabled` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
        }
    }

    val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `skills` (
                    `id` TEXT NOT NULL,
                    `name` TEXT NOT NULL,
                    `description` TEXT NOT NULL,
                    `category` TEXT NOT NULL,
                    `tagsJson` TEXT NOT NULL,
                    `version` TEXT NOT NULL,
                    `markdownBody` TEXT NOT NULL,
                    `originTaskId` TEXT,
                    `usageCount` INTEGER NOT NULL,
                    `successCount` INTEGER NOT NULL,
                    `enabled` INTEGER NOT NULL,
                    `trusted` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_skills_name` ON `skills` (`name`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_skills_category` ON `skills` (`category`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_skills_enabled` ON `skills` (`enabled`)")

            db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `session_messages_fts` USING FTS4(`content` TEXT NOT NULL, content=`messages`)")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_session_messages_fts_BEFORE_UPDATE BEFORE UPDATE ON `messages` BEGIN DELETE FROM `session_messages_fts` WHERE `docid`=OLD.`rowid`; END")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_session_messages_fts_BEFORE_DELETE BEFORE DELETE ON `messages` BEGIN DELETE FROM `session_messages_fts` WHERE `docid`=OLD.`rowid`; END")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_session_messages_fts_AFTER_UPDATE AFTER UPDATE ON `messages` BEGIN INSERT INTO `session_messages_fts`(`docid`, `content`) VALUES (NEW.`rowid`, NEW.`content`); END")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_session_messages_fts_AFTER_INSERT AFTER INSERT ON `messages` BEGIN INSERT INTO `session_messages_fts`(`docid`, `content`) VALUES (NEW.`rowid`, NEW.`content`); END")
            db.execSQL("INSERT INTO `session_messages_fts`(`session_messages_fts`) VALUES('rebuild')")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `automations` (
                    `id` TEXT NOT NULL,
                    `title` TEXT NOT NULL,
                    `prompt` TEXT NOT NULL,
                    `scheduleKind` TEXT NOT NULL,
                    `intervalHours` INTEGER NOT NULL,
                    `deliveryTarget` TEXT NOT NULL,
                    `targetEmployeeId` TEXT,
                    `modelPin` TEXT,
                    `budgetCapUsd` REAL NOT NULL,
                    `enabled` INTEGER NOT NULL,
                    `lastRunAt` INTEGER,
                    `nextRunAt` INTEGER NOT NULL,
                    `lastStatus` TEXT NOT NULL,
                    `lastResultPreview` TEXT,
                    `createdAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_automations_enabled_nextRunAt` ON `automations` (`enabled`, `nextRunAt`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `automation_runs` (
                    `id` TEXT NOT NULL,
                    `automationId` TEXT NOT NULL,
                    `status` TEXT NOT NULL,
                    `summary` TEXT NOT NULL,
                    `deliveryStatus` TEXT NOT NULL,
                    `costUsd` REAL NOT NULL,
                    `startedAt` INTEGER NOT NULL,
                    `finishedAt` INTEGER,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_automation_runs_automationId_startedAt` ON `automation_runs` (`automationId`, `startedAt`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `mcp_servers` (
                    `id` TEXT NOT NULL,
                    `name` TEXT NOT NULL,
                    `url` TEXT NOT NULL,
                    `transport` TEXT NOT NULL,
                    `authKeyAlias` TEXT,
                    `enabled` INTEGER NOT NULL,
                    `discoveredToolsJson` TEXT NOT NULL,
                    `lastStatus` TEXT NOT NULL,
                    `lastCheckedAt` INTEGER,
                    `createdAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_mcp_servers_enabled` ON `mcp_servers` (`enabled`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `mounted_folders` (
                    `id` TEXT NOT NULL,
                    `label` TEXT NOT NULL,
                    `treeUri` TEXT NOT NULL,
                    `readOnly` INTEGER NOT NULL,
                    `addedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `operation_events` (
                    `id` TEXT NOT NULL,
                    `category` TEXT NOT NULL,
                    `projectId` TEXT,
                    `taskId` TEXT,
                    `employeeId` TEXT,
                    `title` TEXT NOT NULL,
                    `detail` TEXT NOT NULL,
                    `status` TEXT NOT NULL,
                    `durationMs` INTEGER NOT NULL,
                    `createdAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_operation_events_createdAt` ON `operation_events` (`createdAt`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_operation_events_category` ON `operation_events` (`category`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_operation_events_projectId` ON `operation_events` (`projectId`)")
        }
    }

    val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `agent_todos` (
                    `id` TEXT NOT NULL,
                    `runId` TEXT NOT NULL,
                    `taskId` TEXT,
                    `position` INTEGER NOT NULL,
                    `text` TEXT NOT NULL,
                    `done` INTEGER NOT NULL,
                    `notDoneReason` TEXT,
                    `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_agent_todos_runId` ON `agent_todos` (`runId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_agent_todos_taskId` ON `agent_todos` (`taskId`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `run_checkpoints` (
                    `id` TEXT NOT NULL,
                    `runId` TEXT NOT NULL,
                    `mode` TEXT NOT NULL,
                    `projectId` TEXT,
                    `taskId` TEXT,
                    `employeeId` TEXT NOT NULL,
                    `goal` TEXT NOT NULL,
                    `stepReached` INTEGER NOT NULL,
                    `maxSteps` INTEGER NOT NULL,
                    `historyJson` TEXT NOT NULL,
                    `traceJson` TEXT NOT NULL,
                    `todosJson` TEXT NOT NULL,
                    `filesJson` TEXT NOT NULL,
                    `summary` TEXT NOT NULL,
                    `pauseReason` TEXT NOT NULL,
                    `totalInTokens` INTEGER NOT NULL,
                    `totalOutTokens` INTEGER NOT NULL,
                    `totalCostUsd` REAL NOT NULL,
                    `canResume` INTEGER NOT NULL,
                    `createdAt` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_run_checkpoints_runId` ON `run_checkpoints` (`runId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_run_checkpoints_projectId` ON `run_checkpoints` (`projectId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_run_checkpoints_employeeId` ON `run_checkpoints` (`employeeId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_run_checkpoints_updatedAt` ON `run_checkpoints` (`updatedAt`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `rule_violations` (
                    `id` TEXT NOT NULL,
                    `runId` TEXT NOT NULL,
                    `projectId` TEXT,
                    `employeeId` TEXT NOT NULL,
                    `ruleId` TEXT NOT NULL,
                    `hookPoint` TEXT NOT NULL,
                    `detail` TEXT NOT NULL,
                    `createdAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_rule_violations_employeeId` ON `rule_violations` (`employeeId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_rule_violations_runId` ON `rule_violations` (`runId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_rule_violations_createdAt` ON `rule_violations` (`createdAt`)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `self_test_runs` (
                    `id` TEXT NOT NULL,
                    `suiteMode` TEXT NOT NULL,
                    `providerId` TEXT NOT NULL,
                    `modelId` TEXT NOT NULL,
                    `totalTasks` INTEGER NOT NULL,
                    `passedTasks` INTEGER NOT NULL,
                    `totalSteps` INTEGER NOT NULL,
                    `totalTokens` INTEGER NOT NULL,
                    `totalCostUsd` REAL NOT NULL,
                    `durationMs` INTEGER NOT NULL,
                    `resultsJson` TEXT NOT NULL,
                    `createdAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_self_test_runs_createdAt` ON `self_test_runs` (`createdAt`)")
        }
    }
}
