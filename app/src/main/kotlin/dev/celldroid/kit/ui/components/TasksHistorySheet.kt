package dev.celldroid.kit.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.History
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.service.ActiveTaskMetrics
import dev.celldroid.kit.service.PkgTaskService
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.expressivePressScale
import java.io.File
import java.text.DateFormat
import java.util.Date

@Composable
fun TasksHeaderIconButton(
    activeTask: PkgTaskUi?,
    activeMetrics: ActiveTaskMetrics?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val dark = CellDroidCardTokens.isDarkSurface()
    val interaction = remember { MutableInteractionSource() }
    val isRunning = activeTask != null
    val itemProgress = activeMetrics?.takeIf { activeTask != null && activeTask.totalBytes <= 0L && it.totalItems > 0 }
    val progress: Float? = when {
        activeTask == null -> null
        itemProgress != null -> (itemProgress.itemsProcessed.toFloat() / itemProgress.totalItems.toFloat()).coerceIn(0f, 1f)
        activeTask.totalBytes > 0L -> activeTask.progressFraction
        else -> null
    }
    val containerColor = if (isRunning) {
        scheme.primaryContainer.copy(alpha = if (dark) 0.78f else 0.90f)
    } else {
        scheme.onBackground.copy(alpha = if (dark) 0.09f else 0.06f)
    }
    val tint = if (isRunning) scheme.onPrimaryContainer else scheme.onSurface
    val border = if (isRunning) {
        BorderStroke(1.dp, scheme.primary.copy(alpha = if (dark) 0.35f else 0.25f))
    } else {
        BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = if (dark) 0.30f else 0.24f))
    }

    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = containerColor,
            contentColor = tint,
            border = border,
            modifier = Modifier
                .size(40.dp)
                .expressivePressScale(interactionSource = interaction, pressedScale = 0.92f),
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (isRunning) {
                    if (progress != null) {
                        CircularProgressIndicator(
                            progress = { progress },
                            strokeWidth = 2.5.dp,
                            strokeCap = StrokeCap.Round,
                            color = scheme.primary,
                            trackColor = scheme.primary.copy(alpha = 0.20f),
                            modifier = Modifier.size(34.dp),
                        )
                    } else {
                        CircularProgressIndicator(
                            strokeWidth = 2.5.dp,
                            strokeCap = StrokeCap.Round,
                            color = scheme.primary,
                            trackColor = scheme.primary.copy(alpha = 0.20f),
                            modifier = Modifier.size(34.dp),
                        )
                    }
                }
                Icon(
                    imageVector = Icons.Rounded.History,
                    contentDescription = stringResource(R.string.tasks_panel_title),
                    tint = tint,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TasksHistoryBottomSheet(
    activeTask: PkgTaskUi?,
    activeMetrics: ActiveTaskMetrics?,
    queuedCount: Int,
    taskHistory: List<PkgTaskUi>,
    onCancelActiveTask: () -> Unit,
    onClearHistory: () -> Unit,
    onOpenOutputFolder: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp),
            contentPadding = PaddingValues(
                start = MdSpacing.md,
                end = MdSpacing.md,
                bottom = MdSpacing.xl,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "header") {
                Text(
                    text = stringResource(R.string.tasks_panel_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onSurface,
                )
            }

            item(key = "active_section_label") {
                Text(
                    text = stringResource(R.string.tasks_active_section),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.primary,
                )
            }

            item(key = "active_task_card") {
                if (activeTask != null) {
                    val itemProgress = activeMetrics?.takeIf { activeTask.totalBytes <= 0L && it.totalItems > 0 }
                    val indeterminate = activeTask.totalBytes <= 0L && itemProgress == null
                    val fraction = when {
                        itemProgress != null -> (itemProgress.itemsProcessed.toFloat() / itemProgress.totalItems.toFloat()).coerceIn(0f, 1f)
                        activeTask.totalBytes > 0L -> activeTask.progressFraction
                        else -> null
                    }
                    val percentText = fraction?.let { "${(it * 100f).toInt().coerceIn(0, 100)}%" } ?: "…"
                    val stageText = PkgTaskService.stageLabel(context, activeTask.stage)
                    val stageWithCount = if (activeMetrics != null && activeMetrics.totalItems > 0) {
                        "$stageText ${activeMetrics.itemsProcessed}/${activeMetrics.totalItems}"
                    } else {
                        stageText
                    }
                    val speedBytes = activeMetrics?.speedBytesPerSec?.takeIf { it > 0.0 }
                        ?: (activeTask.speedMbPerSec.toDouble() * 1024.0 * 1024.0).takeIf { activeTask.speedMbPerSec > 0.05f }
                    val speedText = speedBytes?.let(::formatSpeedMb)
                    val etaText = activeMetrics?.etaSeconds?.let { formatEta(it) }?.takeIf { it != "—" }

                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = scheme.primaryContainer.copy(alpha = 0.35f),
                        border = BorderStroke(1.dp, scheme.primary.copy(alpha = 0.32f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = activeTask.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = scheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (activeTask.detail.isNotBlank()) {
                                        Text(
                                            text = activeTask.detail,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = scheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = percentText,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = scheme.primary,
                                )
                            }

                            ExpressiveWavyProgress(
                                progress = if (indeterminate) null else fraction,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            val metaLine = listOfNotNull(
                                stageWithCount,
                                speedText,
                                etaText?.let { stringResource(R.string.tasks_eta_short, it) },
                                if (queuedCount > 0) stringResource(R.string.tasks_queued, queuedCount) else null,
                            ).joinToString(" · ")
                            Text(
                                text = metaLine,
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                OutlinedButton(
                                    onClick = onCancelActiveTask,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.action_cancel))
                                }
                            }
                        }
                    }
                } else {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = scheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.tasks_empty_active),
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }
            }

            item(key = "divider") {
                HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.4f))
            }

            item(key = "history_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.tasks_history_section),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.primary,
                    )
                    if (taskHistory.isNotEmpty()) {
                        TextButton(
                            onClick = onClearHistory,
                            shapes = ButtonDefaults.shapes(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteOutline,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.tasks_clear_history))
                        }
                    }
                }
            }

            if (taskHistory.isEmpty()) {
                item(key = "history_empty") {
                    Text(
                        text = stringResource(R.string.tasks_empty_history),
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
            } else {
                items(items = taskHistory, key = { it.id }) { entry ->
                    TaskHistoryEntryRow(
                        entry = entry,
                        onOpenOutputFolder = onOpenOutputFolder,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TaskHistoryEntryRow(
    entry: PkgTaskUi,
    onOpenOutputFolder: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val (statusIcon, statusTint, statusLabelRes) = when (entry.state) {
        PkgTaskState.COMPLETED -> Triple(Icons.Rounded.CheckCircle, Color(0xFF16A34A), R.string.tasks_status_completed)
        PkgTaskState.CANCELLED -> Triple(Icons.Rounded.Cancel, scheme.onSurfaceVariant, R.string.tasks_status_cancelled)
        PkgTaskState.FAILED -> Triple(Icons.Rounded.ErrorOutline, scheme.error, R.string.tasks_status_failed)
        PkgTaskState.RUNNING -> Triple(Icons.Rounded.History, scheme.primary, R.string.tasks_active_section)
    }
    val hasOpenableOutput = remember(entry.outputPath) {
        entry.outputPath.isNotBlank() && File(entry.outputPath).let { it.exists() || it.parentFile?.isDirectory == true }
    }
    val durationLabel = remember(entry.durationMillis) {
        PkgTaskService.formatDurationCompact(entry.durationMillis)
    }
    val sizeLabel = remember(entry.totalBytes, entry.bytesProcessed) {
        val bytes = maxOf(entry.totalBytes, entry.bytesProcessed)
        if (bytes > 0L) formatByteSize(bytes) else null
    }
    val timeLabel = remember(entry.startedAtMillis) {
        if (entry.startedAtMillis > 0L) {
            DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(entry.startedAtMillis))
        } else {
            null
        }
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = scheme.surfaceContainerLow,
        border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.25f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = statusIcon,
                    contentDescription = null,
                    tint = statusTint,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = entry.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = CircleShape,
                    color = statusTint.copy(alpha = 0.14f),
                ) {
                    Text(
                        text = stringResource(statusLabelRes),
                        style = MaterialTheme.typography.labelSmall,
                        color = statusTint,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }
            if (entry.detail.isNotBlank()) {
                Text(
                    text = entry.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val meta = listOfNotNull(durationLabel, sizeLabel, timeLabel).joinToString(" · ")
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (hasOpenableOutput && entry.state == PkgTaskState.COMPLETED) {
                    TextButton(
                        onClick = { onOpenOutputFolder(entry.outputPath) },
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(30.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FolderOpen,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.tasks_open_folder),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }
}
