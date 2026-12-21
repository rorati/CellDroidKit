package dev.celldroid.kit.ui.components

import android.content.Context
import android.os.Environment
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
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
import androidx.compose.material.icons.rounded.ExpandMore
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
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
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.expressivePressScale
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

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
                    contentDescription = stringResource(R.string.tasks_history_button_cd),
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
    val orderedHistory = remember(taskHistory) {
        taskHistory.sortedByDescending { it.startedAtMillis }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 580.dp),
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
                    val volumeText = when {
                        activeTask.totalBytes > 0L -> "${formatByteSize(activeTask.bytesProcessed.coerceAtLeast(0L))} / ${formatByteSize(activeTask.totalBytes)}"
                        activeTask.bytesProcessed > 0L -> formatByteSize(activeTask.bytesProcessed)
                        else -> null
                    }
                    val speedBytes = activeMetrics?.speedBytesPerSec?.takeIf { it > 0.0 }
                        ?: (activeTask.speedMbPerSec.toDouble() * 1024.0 * 1024.0).takeIf { activeTask.speedMbPerSec > 0.05f }
                    val speedText = speedBytes?.let(::formatSpeedMb)
                    val etaText = activeMetrics?.etaSeconds?.let { formatEta(it) }?.takeIf { it != "—" }
                    val cleanDetail = remember(activeTask.detail) { sanitizeHistoryText(activeTask.detail) }
                    val cleanSource = remember(activeTask.source) { sanitizeHistoryText(activeTask.source) }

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
                                        text = sanitizeHistoryText(activeTask.title),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = scheme.onSurface,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (cleanSource.isNotBlank()) {
                                        Text(
                                            text = cleanSource,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = scheme.primary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (cleanDetail.isNotBlank()) {
                                        Text(
                                            text = cleanDetail,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = scheme.onSurfaceVariant,
                                            maxLines = 2,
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
                                volumeText,
                                speedText,
                                etaText?.let { stringResource(R.string.tasks_eta_short, it) },
                                if (queuedCount > 0) stringResource(R.string.tasks_queued, queuedCount) else null,
                            ).joinToString(" · ")
                            Text(
                                text = metaLine,
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                                maxLines = 3,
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
                    if (orderedHistory.isNotEmpty()) {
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

            if (orderedHistory.isEmpty()) {
                item(key = "history_empty") {
                    Text(
                        text = stringResource(R.string.tasks_empty_history),
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
            } else {
                items(items = orderedHistory, key = { it.id }) { entry ->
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
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = if (reducedMotion) snap() else motionScheme.fastSpatialSpec(),
        label = "taskHistoryExpandChevron",
    )

    val (statusIcon, statusTint, statusLabelRes) = when (entry.state) {
        PkgTaskState.COMPLETED -> Triple(Icons.Rounded.CheckCircle, Color(0xFF16A34A), R.string.tasks_status_completed)
        PkgTaskState.CANCELLED -> Triple(Icons.Rounded.Cancel, scheme.onSurfaceVariant, R.string.tasks_status_cancelled)
        PkgTaskState.FAILED -> Triple(Icons.Rounded.ErrorOutline, scheme.error, R.string.tasks_status_failed)
        PkgTaskState.RUNNING -> Triple(Icons.Rounded.History, scheme.primary, R.string.tasks_active_section)
    }
    val statusLabel = stringResource(statusLabelRes)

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
    val processedVolumeLabel = remember(entry.totalBytes, entry.bytesProcessed) {
        when {
            entry.totalBytes > 0L && entry.bytesProcessed > 0L && entry.bytesProcessed != entry.totalBytes ->
                "${formatByteSize(entry.bytesProcessed)} / ${formatByteSize(entry.totalBytes)}"
            entry.bytesProcessed > 0L -> formatByteSize(entry.bytesProcessed)
            else -> null
        }
    }
    val compactDateTimeLabel = remember(entry.startedAtMillis) {
        if (entry.startedAtMillis > 0L) {
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(entry.startedAtMillis))
        } else {
            null
        }
    }
    val fullDateTimeLabel = remember(entry.startedAtMillis) {
        if (entry.startedAtMillis > 0L) {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(entry.startedAtMillis))
        } else {
            null
        }
    }
    val sourceLabel = remember(entry.source) {
        sanitizeHistoryText(entry.source).takeIf { it.isNotBlank() }
    }
    val displayTitle = remember(entry.title) {
        sanitizeHistoryText(entry.title).ifBlank { entry.title }
    }
    val displayDetail = remember(entry.detail, entry.state) {
        formatTaskDetailForDisplay(context, entry)
    }
    val readableOutputPath = remember(entry.outputPath) {
        formatReadableOutputPath(entry.outputPath)
    }
    val speedLabel = remember(entry.state, entry.speedMbPerSec) {
        if (entry.state == PkgTaskState.COMPLETED && entry.speedMbPerSec > 0.05f) {
            String.format(Locale.ROOT, "%.1f MB/s", entry.speedMbPerSec)
        } else {
            null
        }
    }
    val stageLabel = remember(entry.stage) {
        PkgTaskService.stageLabel(context, entry.stage)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = scheme.surfaceContainerLow,
        border = BorderStroke(
            width = 1.dp,
            color = if (expanded) scheme.primary.copy(alpha = 0.35f) else scheme.outlineVariant.copy(alpha = 0.25f),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable { expanded = !expanded },
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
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
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = displayTitle,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                        maxLines = if (expanded) 3 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (sourceLabel != null) {
                        Text(
                            text = sourceLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Surface(
                    shape = CircleShape,
                    color = statusTint.copy(alpha = 0.14f),
                ) {
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusTint,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = stringResource(
                        if (expanded) R.string.tasks_collapse_cd else R.string.tasks_expand_cd,
                    ),
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(20.dp)
                        .graphicsLayer { rotationZ = chevronRotation },
                )
            }

            if (!expanded && displayDetail.isNotBlank()) {
                Text(
                    text = displayDetail,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (entry.state == PkgTaskState.FAILED) scheme.error else scheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            val meta = listOfNotNull(compactDateTimeLabel, durationLabel, sizeLabel).joinToString(" · ")
            if (meta.isNotBlank() || (!expanded && hasOpenableOutput && entry.state == PkgTaskState.COMPLETED)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    if (meta.isNotBlank()) {
                        Text(
                            text = meta,
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (!expanded && hasOpenableOutput && entry.state == PkgTaskState.COMPLETED) {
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

            AnimatedVisibility(
                visible = expanded,
                enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.35f))

                    if (displayDetail.isNotBlank()) {
                        TaskDetailFieldRow(
                            label = stringResource(R.string.tasks_detail_details),
                            value = displayDetail,
                            valueColor = if (entry.state == PkgTaskState.FAILED) scheme.error else scheme.onSurface,
                        )
                    }
                    if (sourceLabel != null) {
                        TaskDetailFieldRow(
                            label = stringResource(R.string.tasks_detail_source),
                            value = sourceLabel,
                        )
                    }
                    TaskDetailFieldRow(
                        label = stringResource(R.string.tasks_detail_status),
                        value = statusLabel,
                        valueColor = statusTint,
                    )
                    if (entry.state != PkgTaskState.COMPLETED) {
                        TaskDetailFieldRow(
                            label = stringResource(R.string.tasks_detail_stage),
                            value = stageLabel,
                        )
                    }
                    if (fullDateTimeLabel != null) {
                        TaskDetailFieldRow(
                            label = stringResource(R.string.tasks_detail_started),
                            value = fullDateTimeLabel,
                        )
                    }
                    if (durationLabel != null) {
                        TaskDetailFieldRow(
                            label = stringResource(R.string.tasks_detail_duration),
                            value = durationLabel,
                        )
                    }
                    if (sizeLabel != null) {
                        TaskDetailFieldRow(
                            label = stringResource(R.string.tasks_detail_size),
                            value = sizeLabel,
                        )
                    }
                    if (processedVolumeLabel != null && processedVolumeLabel != sizeLabel) {
                        TaskDetailFieldRow(
                            label = stringResource(R.string.tasks_detail_processed),
                            value = processedVolumeLabel,
                        )
                    }
                    if (speedLabel != null) {
                        TaskDetailFieldRow(
                            label = stringResource(R.string.tasks_detail_speed),
                            value = speedLabel,
                        )
                    }
                    if (readableOutputPath != null) {
                        TaskDetailFieldRow(
                            label = stringResource(R.string.tasks_detail_output),
                            value = readableOutputPath,
                        )
                    }

                    if (hasOpenableOutput && entry.state == PkgTaskState.COMPLETED) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            OutlinedButton(
                                onClick = { onOpenOutputFolder(entry.outputPath) },
                                shapes = ButtonDefaults.shapes(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.FolderOpen,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.tasks_open_folder),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskDetailFieldRow(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = valueColor,
        )
    }
}

private val MODULE_VERSION_TOKEN_REGEX = Regex("""(?i)\bv\d+\.\d+(?:\.\d+)?(?:-[0-9A-Za-z.-]+)?\b""")
private val SENSITIVE_PARAM_REGEX = Regex("""(?i)(bearer\s+\S+|(?:token|password|passwd|pwd|secret|authorization|auth|apikey|api_key)\s*[:=]\s*\S+)""")
private val URL_CREDENTIAL_REGEX = Regex("""(?i)\bhttps?://[^\s/]+:[^\s/@]+@[^\s]+""")

internal fun sanitizeHistoryText(raw: String): String {
    if (raw.isBlank()) return ""
    var cleaned = raw.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    cleaned = URL_CREDENTIAL_REGEX.replace(cleaned, "")
    cleaned = SENSITIVE_PARAM_REGEX.replace(cleaned, "")
    cleaned = MODULE_VERSION_TOKEN_REGEX.replace(cleaned, "")
    cleaned = cleaned.replace("  ", " ").trim(' ', '·', '-', ':')
    return cleaned
}

private fun looksTechnicalOrSensitive(raw: String): Boolean {
    val lower = raw.lowercase(Locale.ROOT)
    val markers = listOf(
        "exception",
        "stacktrace",
        "java.",
        "javax.",
        "kotlin.",
        "android.",
        "dev.celldroid.",
        "at ",
        "bearer ",
        "token",
        "password",
        "passwd",
        "pwd=",
        "secret",
        "authorization",
        "http://",
        "https://",
        "http 4",
        "http 5",
        "errno",
        "caused by",
    )
    return markers.any { it in lower } || raw.contains('\n')
}

internal fun formatTaskDetailForDisplay(context: Context, entry: PkgTaskUi): String {
    val raw = entry.detail.trim()
    if (entry.state != PkgTaskState.FAILED) {
        return sanitizeHistoryText(raw)
    }
    val lower = raw.lowercase(Locale.ROOT)
    return when {
        listOf("espaço insuficiente", "no space", "enospc", "not enough space", "storage full").any { it in lower } ->
            context.getString(R.string.tasks_err_storage_full)
        listOf("permiss", "eacces", "access denied", "denied", "securityexception", "read-only", "somente leitura").any { it in lower } ->
            context.getString(R.string.tasks_err_permission)
        listOf("não encontrado", "not found", "enoent", "does not exist", "no such file").any { it in lower } ->
            context.getString(R.string.tasks_err_not_found)
        listOf("timeout", "timed out", "unknownhost", "connect", "socket", "network", "ftp", "http").any { it in lower } ->
            context.getString(R.string.tasks_err_network)
        listOf("corromp", "corrupt", "sha", "hash", "cmac", "assinatura", "signature", "ed25519", "inválid", "invalid", "magic").any { it in lower } ->
            context.getString(R.string.tasks_err_integrity)
        raw.isBlank() || looksTechnicalOrSensitive(raw) ->
            context.getString(R.string.tasks_err_generic)
        else ->
            sanitizeHistoryText(raw).ifBlank { context.getString(R.string.tasks_err_generic) }
    }
}

private fun formatReadableOutputPath(rawPath: String): String? {
    val clean = rawPath.trim()
    if (clean.isEmpty()) return null
    if (clean.contains("token", ignoreCase = true) || clean.contains("password", ignoreCase = true)) {
        return null
    }
    val root = runCatching { Environment.getExternalStorageDirectory().absolutePath }.getOrNull()
        ?: "/storage/emulated/0"
    return when {
        clean == root -> root
        clean.startsWith("$root/") -> clean.removePrefix("$root/")
        else -> clean
    }
}
