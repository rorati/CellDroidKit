package dev.celldroid.kit.ui.screens.tasks

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TonalToggleButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.core.bench.BenchmarkCaseResult
import dev.celldroid.core.bench.BenchmarkSuiteMode
import dev.celldroid.core.service.PkgExecutionProfile
import dev.celldroid.core.service.PkgPerformancePolicy
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.R
import dev.celldroid.kit.bench.BENCHMARK_TITLE
import dev.celldroid.kit.bench.BenchmarkUiState
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.model.ThemeMode
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.model.maxNativeThreads
import dev.celldroid.kit.service.ActiveTaskMetrics
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.ui.components.descriptionRes
import dev.celldroid.kit.ui.components.formatEta
import dev.celldroid.kit.ui.components.formatSpeedMb
import dev.celldroid.kit.ui.components.labelRes
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TasksAndSettingsScreen(
    benchmark: BenchmarkUiState,
    onStartBenchmark: (BenchmarkSuiteMode) -> Unit,
    onCancelBenchmark: () -> Unit,
    activeTaskFlow: StateFlow<PkgTaskUi?>,
    activeMetricsFlow: StateFlow<ActiveTaskMetrics?>,
    queuedCountFlow: StateFlow<Int>,
    taskHistory: List<PkgTaskUi>,
    preferences: AppPreferences,
    engineLabel: String,
    hardwareSummary: String,
    activeExecutionProfile: PkgExecutionProfile?,
    telemetrySamples: Long,
    onResetTelemetry: () -> Unit,
    onCancelActiveTask: () -> Unit,
    onClearHistory: () -> Unit,
    onShareOutput: (String) -> Unit,
    onThemeModeChange: (ThemeMode) -> Unit,
    onDynamicColorChange: (Boolean) -> Unit,
    onPerformancePolicyChange: (PkgPerformancePolicy) -> Unit,
    onNativeThreadsChange: (Int) -> Unit,
    onBackupSfoChange: (Boolean) -> Unit,
    onSaveManifestChange: (Boolean) -> Unit,
    onPickDefaultOutputDir: () -> Unit,
    onDefaultOutputDirChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val shareablePaths by produceState<Set<String>>(emptySet(), taskHistory) {
        value = withContext(Dispatchers.IO) {
            taskHistory.asSequence()
                .filter {
                    it.state == PkgTaskState.COMPLETED &&
                        it.outputPath.isNotBlank() &&
                        (StorageAccessManager.isPkgName(it.outputPath) || StorageAccessManager.isSplitPartName(it.outputPath))
                }
                .map { it.outputPath }
                .filter { File(it).isFile }
                .toSet()
        }
    }
    var dirDraft by rememberSaveable(preferences.defaultOutputDir) { mutableStateOf(preferences.defaultOutputDir) }
    LaunchedEffect(dirDraft) {
        if (dirDraft != preferences.defaultOutputDir) {
            delay(400L)
            if (dirDraft != preferences.defaultOutputDir) {
                onDefaultOutputDirChange(dirDraft)
            }
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(title = { Text(stringResource(R.string.tasks_title)) })
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            item(key = "queue_header", contentType = "section_header") {
                TasksQueueHeader(
                    queuedCountFlow = queuedCountFlow,
                    reducedMotion = reducedMotion,
                )
            }

            item(key = "active_and_benchmark", contentType = "active_and_benchmark") {
                Column(modifier = Modifier.fillMaxWidth()) {
                    TasksActiveQueueCard(
                        activeTaskFlow = activeTaskFlow,
                        activeMetricsFlow = activeMetricsFlow,
                        benchmarkRunning = benchmark.isRunning,
                        activeExecutionProfile = activeExecutionProfile,
                        reducedMotion = reducedMotion,
                        onCancelActiveTask = onCancelActiveTask,
                    )
                    BenchmarkCard(benchmark, onStartBenchmark, onCancelBenchmark, reducedMotion)
                }
            }

            if (taskHistory.isNotEmpty()) {
                item(key = "history_header", contentType = "section_header") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.tasks_recent), style = MaterialTheme.typography.titleSmall)
                        TextButton(onClick = onClearHistory) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(stringResource(R.string.action_clear))
                        }
                    }
                }
                items(
                    items = taskHistory,
                    key = { it.id },
                    contentType = { "task_history" },
                ) { item ->
                    val canSharePkg = item.outputPath in shareablePaths
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(MdSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f),
                                )
                                AssistChip(onClick = {}, label = { Text(stringResource(item.state.labelRes)) })
                            }
                            Text(
                                text = "${formatByteSize(item.totalBytes)} • ${item.detail}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (canSharePkg) {
                                OutlinedButton(
                                    onClick = { onShareOutput(item.outputPath) },
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Text(stringResource(R.string.tasks_send))
                                }
                            }
                        }
                    }
                }
            }

            item {
                HorizontalDivider()
                Text(stringResource(R.string.settings_title), style = MaterialTheme.typography.titleMedium)
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                    ) {
                        Text(stringResource(R.string.settings_theme), style = MaterialTheme.typography.titleSmall)
                        val themes = ThemeMode.entries
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            themes.forEachIndexed { index, mode ->
                                val shapes = when (index) {
                                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                    themes.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                                }
                                TonalToggleButton(
                                    checked = preferences.themeMode == mode,
                                    onCheckedChange = { if (it) onThemeModeChange(mode) },
                                    shapes = shapes,
                                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(stringResource(mode.labelRes), maxLines = 1)
                                }
                            }
                        }

                        ToggleRow(
                            title = stringResource(R.string.settings_dynamic),
                            subtitle = stringResource(R.string.settings_dynamic_hint),
                            checked = preferences.dynamicColor,
                            onCheckedChange = onDynamicColorChange,
                        )

                        Text(stringResource(R.string.settings_hardware), style = MaterialTheme.typography.titleSmall)
                        val policies = PkgPerformancePolicy.entries
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            policies.chunked(2).forEach { pair ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                                ) {
                                    pair.forEachIndexed { colIndex, policy ->
                                        val shapes = if (colIndex == 0) {
                                            ButtonGroupDefaults.connectedLeadingButtonShapes()
                                        } else {
                                            ButtonGroupDefaults.connectedTrailingButtonShapes()
                                        }
                                        TonalToggleButton(
                                            checked = preferences.performancePolicy == policy,
                                            onCheckedChange = { if (it) onPerformancePolicyChange(policy) },
                                            shapes = shapes,
                                            colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = MdSpacing.minTouchTarget),
                                        ) {
                                            Text(
                                                text = stringResource(policy.labelRes),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Text(
                            text = stringResource(preferences.performancePolicy.descriptionRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(R.string.settings_specs, hardwareSummary),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(R.string.settings_version, BuildConfig.VERSION_NAME, if (android.os.Process.is64Bit()) 64 else 32),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = activeExecutionProfile?.let { stringResource(R.string.settings_last, it.shortSummary()) }
                                ?: stringResource(R.string.settings_idle),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )

                        Text(
                            stringResource(R.string.settings_samples, telemetrySamples),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        ResetTelemetryButton(
                            telemetrySamples = telemetrySamples,
                            activeTaskFlow = activeTaskFlow,
                            onResetTelemetry = onResetTelemetry,
                        )

                        val isBusy = false
                        val maxThreads = remember { maxNativeThreads() }
                        if (!isBusy) Unit // keep layout clean
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.settings_threads), style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = stringResource(R.string.settings_engine, engineLabel),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                FilledTonalIconButton(
                                    onClick = { onNativeThreadsChange(preferences.nativeThreads - 1) },
                                    enabled = preferences.nativeThreads > 1,
                                ) {
                                    Icon(Icons.Rounded.Remove, contentDescription = stringResource(R.string.settings_less))
                                }
                                Text("${preferences.nativeThreads}", style = MaterialTheme.typography.titleSmall)
                                FilledTonalIconButton(
                                    onClick = { onNativeThreadsChange(preferences.nativeThreads + 1) },
                                    enabled = preferences.nativeThreads < maxThreads,
                                ) {
                                    Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.settings_more))
                                }
                            }
                        }

                        ToggleRow(
                            title = stringResource(R.string.settings_backup),
                            subtitle = stringResource(R.string.settings_backup_hint),
                            checked = preferences.backupSfoOnSave,
                            onCheckedChange = onBackupSfoChange,
                        )

                        ToggleRow(
                            title = stringResource(R.string.settings_manifest),
                            subtitle = stringResource(R.string.settings_manifest_hint),
                            checked = preferences.saveRepackManifest,
                            onCheckedChange = onSaveManifestChange,
                        )

                        OutlinedTextField(
                            value = dirDraft,
                            onValueChange = { dirDraft = it },
                            label = { Text(stringResource(R.string.settings_output)) },
                            trailingIcon = {
                                IconButton(onClick = onPickDefaultOutputDir) {
                                    Icon(Icons.Rounded.FolderOpen, contentDescription = stringResource(R.string.settings_pick))
                                }
                            },
                            singleLine = false,
                            maxLines = 2,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TasksQueueHeader(
    queuedCountFlow: StateFlow<Int>,
    reducedMotion: Boolean,
) {
    val queuedCount by queuedCountFlow.collectAsStateWithLifecycle()
    val motionScheme = MaterialTheme.motionScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.tasks_queue), style = MaterialTheme.typography.titleMedium)
        AnimatedVisibility(
            visible = queuedCount > 0,
            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
        ) {
            AssistChip(onClick = {}, label = { Text(stringResource(R.string.tasks_queued, queuedCount)) })
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TasksActiveQueueCard(
    activeTaskFlow: StateFlow<PkgTaskUi?>,
    activeMetricsFlow: StateFlow<ActiveTaskMetrics?>,
    benchmarkRunning: Boolean,
    activeExecutionProfile: PkgExecutionProfile?,
    reducedMotion: Boolean,
    onCancelActiveTask: () -> Unit,
) {
    val activeTask by activeTaskFlow.collectAsStateWithLifecycle()
    val activeMetrics by activeMetricsFlow.collectAsStateWithLifecycle()
    val motionScheme = MaterialTheme.motionScheme
    val showActiveTask = activeTask != null && activeTask?.title != BENCHMARK_TITLE
    var retainedActiveTask by remember { mutableStateOf(activeTask) }
    var retainedMetrics by remember { mutableStateOf(activeMetrics) }
    if (showActiveTask) {
        retainedActiveTask = activeTask
        retainedMetrics = activeMetrics
    }
    val activeDisplayMode = when {
        showActiveTask -> 1
        activeTask == null && !benchmarkRunning -> 0
        else -> -1
    }
    var retainedDisplayMode by remember { mutableIntStateOf(if (activeDisplayMode >= 0) activeDisplayMode else 0) }
    if (activeDisplayMode >= 0) {
        retainedDisplayMode = activeDisplayMode
    }
    AnimatedVisibility(
        visible = activeDisplayMode >= 0,
        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            AnimatedContent(
                targetState = retainedDisplayMode,
                transitionSpec = {
                    PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme)
                },
                label = "tasksActiveSection",
            ) { mode ->
                when (mode) {
                    1 -> {
                        val task = retainedActiveTask ?: return@AnimatedContent
                        val metrics = retainedMetrics
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                            ),
                        ) {
                            Column(
                                modifier = Modifier.padding(MdSpacing.md),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = task.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        modifier = Modifier.weight(1f),
                                    )
                                    AssistChip(onClick = {}, label = { Text(stringResource(task.state.labelRes)) })
                                }
                                val detailText = metrics?.currentItem?.takeIf { it.isNotBlank() } ?: task.detail
                                Text(
                                    text = detailText,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (activeExecutionProfile != null) {
                                    Text(
                                        text = stringResource(R.string.tasks_profile, activeExecutionProfile.shortSummary()),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                }
                                ExpressiveWavyProgress(
                                    progress = if (task.totalBytes > 0L) task.progressFraction else null,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val speedStr = formatSpeedMb(metrics?.speedBytesPerSec ?: 0.0)
                                    val etaStr = formatEta(metrics?.etaSeconds)
                                    Text(
                                        text = stringResource(R.string.task_progress, (task.progressFraction * 100).toInt(), speedStr, etaStr),
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    OutlinedButton(
                                        onClick = onCancelActiveTask,
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Text(stringResource(R.string.action_cancel), maxLines = 1)
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            ),
                        ) {
                            Text(
                                text = stringResource(R.string.tasks_none),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(MdSpacing.md),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(MdSpacing.md))
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BenchmarkCard(
    state: BenchmarkUiState,
    onStart: (BenchmarkSuiteMode) -> Unit,
    onCancel: () -> Unit,
    reducedMotion: Boolean,
) {
    val motionScheme = MaterialTheme.motionScheme
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Text(stringResource(R.string.benchmark_title), style = MaterialTheme.typography.titleMedium)
            AnimatedContent(
                targetState = state.isRunning,
                transitionSpec = {
                    PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme)
                },
                label = "benchmarkCardBody",
            ) { running ->
                Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                    if (running) {
                        Text(
                            stringResource(R.string.benchmark_progress, state.suite?.let { stringResource(it.labelRes) }.orEmpty(), state.completedCases, state.totalCases),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        ExpressiveWavyProgress(
                            progress = state.completedCases.toFloat() / state.totalCases.coerceAtLeast(1),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(state.currentCaseName, style = MaterialTheme.typography.bodyMedium)
                        OutlinedButton(onClick = onCancel, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.action_cancel)) }
                        state.latestResults.asReversed().forEach { BenchmarkMetrics(it) }
                    } else {
                        Text(
                            stringResource(R.string.benchmark_hint),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                            BenchmarkSuiteMode.entries.forEach { suite ->
                                FilledTonalButton(onClick = { onStart(suite) }, shapes = ButtonDefaults.shapes()) {
                                    Text(stringResource(suite.labelRes))
                                }
                            }
                        }
                        state.errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        state.lastReport?.let { report ->
                            HorizontalDivider()
                            val successful = remember(report) { report.results.filter { it.error == null } }
                            Text(
                                stringResource(R.string.benchmark_success, state.suite?.let { stringResource(it.labelRes) }.orEmpty(), successful.size, report.results.size),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            val highlights = remember(report) {
                                successful.groupBy { it.operation }.values.map { group -> group.maxBy { it.throughputMbPerSec } }
                            }
                            highlights.forEach { BenchmarkMetrics(it) }
                            state.reportFilePath?.let { path ->
                                Text(stringResource(R.string.benchmark_report), style = MaterialTheme.typography.labelLarge)
                                SelectionContainer { Text(path, style = MaterialTheme.typography.bodySmall) }
                            }
                            if (report.recommendations.isNotEmpty()) {
                                Text(stringResource(R.string.benchmark_tips), style = MaterialTheme.typography.titleSmall)
                                report.recommendations.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BenchmarkMetrics(row: BenchmarkCaseResult) {
    val before = row.batteryTempBeforeC
    val after = row.batteryTempAfterC
    val delta = if (before != null && after != null) {
        stringResource(R.string.benchmark_delta, after - before)
    } else stringResource(R.string.benchmark_temperature_missing)
    val cpu = if (row.cpuTimeMs > 0) {
        stringResource(R.string.benchmark_cpu, row.cpuEfficiencyMbPerCpuSec, row.avgActiveCores)
    } else stringResource(R.string.benchmark_cpu_missing)
    val summary = stringResource(R.string.benchmark_summary, row.throughputMbPerSec, cpu, delta)
    Column {
        Text(row.name, style = MaterialTheme.typography.labelMedium)
        Text(row.error ?: summary, style = MaterialTheme.typography.bodySmall,
            color = if (row.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ResetTelemetryButton(
    telemetrySamples: Long,
    activeTaskFlow: StateFlow<PkgTaskUi?>,
    onResetTelemetry: () -> Unit,
) {
    val isTaskIdle by remember(activeTaskFlow) {
        activeTaskFlow.map { it == null }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = activeTaskFlow.value == null)
    OutlinedButton(
        onClick = onResetTelemetry,
        enabled = telemetrySamples > 0L && isTaskIdle,
        shapes = ButtonDefaults.shapes(),
    ) { Text(stringResource(R.string.benchmark_reset)) }
}
