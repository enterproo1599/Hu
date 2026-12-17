package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.data.room.entity.AgentTodoEntity
import com.example.data.room.entity.RunCheckpointEntity
import com.example.domain.models.AppLanguage
import com.example.ui.components.AgentChecklistCard
import com.example.ui.components.AgentCheckpointCard
import com.example.ui.components.AgentStepUi
import com.example.ui.components.AgentToolStepsSection
import com.example.ui.theme.LocalSemanticColors
import java.util.Locale

data class SoloRunUiState(
    val isRunning: Boolean = false,
    val runId: String? = null,
    val projectId: String? = null,
    val employeeName: String = "",
    val routingReason: String = "",
    val modelId: String = "",
    val fallbackUsed: Boolean = false,
    val streamingBuffer: String = "",
    val finalOutput: String = "",
    val toolSteps: List<AgentStepUi> = emptyList(),
    val todos: List<AgentTodoEntity> = emptyList(),
    val checkpoint: RunCheckpointEntity? = null,
    val inTokens: Int = 0,
    val outTokens: Int = 0,
    val costUsd: Double = 0.0,
    val contextUtilizationPct: Int = 0,
    val contextUsedTokens: Int = 0,
    val contextWindowTokens: Int = 0,
    val compactionCount: Int = 0,
    val errorMessage: String? = null
)

@Composable
fun SoloExecutionCard(
    soloState: SoloRunUiState,
    language: AppLanguage,
    onStopSolo: () -> Unit,
    onResumeCheckpoint: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val hasContent = soloState.isRunning ||
        soloState.streamingBuffer.isNotBlank() ||
        soloState.finalOutput.isNotBlank() ||
        soloState.toolSteps.isNotEmpty() ||
        soloState.todos.isNotEmpty() ||
        soloState.checkpoint != null ||
        soloState.errorMessage != null
    if (!hasContent) return

    val semantic = LocalSemanticColors.current
    val isAr = language == AppLanguage.AR

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = modifier
            .fillMaxWidth()
            .testTag("solo_execution_card")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Bolt,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Column {
                        Text(
                            text = if (isAr) {
                                "الوضع السريع (Solo): ${soloState.employeeName.ifBlank { "أطلس" }}"
                            } else {
                                "Solo Execution: ${soloState.employeeName.ifBlank { "Atlas Solo" }}"
                            },
                            style = MaterialTheme.typography.titleSmall
                        )
                        if (soloState.modelId.isNotBlank() || soloState.routingReason.isNotBlank()) {
                            Text(
                                text = listOfNotNull(
                                    soloState.modelId.takeIf { it.isNotBlank() },
                                    soloState.routingReason.takeIf { it.isNotBlank() }
                                ).joinToString(" • "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                if (soloState.isRunning) {
                    OutlinedButton(
                        onClick = onStopSolo,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = semantic.danger),
                        modifier = Modifier.testTag("solo_stop_btn")
                    ) {
                        Icon(Icons.Outlined.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (isAr) "إيقاف" else "Stop")
                    }
                } else {
                    Surface(
                        color = if (soloState.errorMessage != null) semantic.danger else semantic.healthy,
                        shape = MaterialTheme.shapes.small
                    ) {
                        Text(
                            text = if (soloState.errorMessage != null) {
                                if (isAr) "خطأ" else "ERROR"
                            } else if (soloState.checkpoint?.canResume == true) {
                                if (isAr) "متوقف" else "PAUSED"
                            } else {
                                if (isAr) "مكتمل" else "DONE"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            if (soloState.isRunning) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (soloState.inTokens > 0 || soloState.outTokens > 0 || soloState.costUsd > 0.0 || soloState.contextWindowTokens > 0) {
                val ctxSuffix = if (soloState.contextWindowTokens > 0) {
                    " • Ctx: ${soloState.contextUtilizationPct}% (${soloState.contextUsedTokens / 1000}k/${soloState.contextWindowTokens / 1000}k)"
                } else ""
                Text(
                    text = String.format(
                        Locale.US,
                        "Tokens: %d in / %d out • Cost: \$%.4f%s",
                        soloState.inTokens,
                        soloState.outTokens,
                        soloState.costUsd,
                        ctxSuffix
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("solo_usage_meter")
                )
            }

            if (soloState.todos.isNotEmpty()) {
                AgentChecklistCard(todos = soloState.todos)
            }

            if (soloState.toolSteps.isNotEmpty()) {
                AgentToolStepsSection(steps = soloState.toolSteps)
            }

            val bodyText = soloState.streamingBuffer.ifBlank { soloState.finalOutput }
            if (bodyText.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = bodyText,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier
                            .padding(12.dp)
                            .testTag("solo_output_text")
                    )
                }
            }

            soloState.errorMessage?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = semantic.danger,
                    modifier = Modifier.testTag("solo_error_text")
                )
            }

            AgentCheckpointCard(
                checkpoint = soloState.checkpoint,
                onResume = onResumeCheckpoint
            )
        }
    }
}
