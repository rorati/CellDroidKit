package dev.celldroid.kit.ui.screens.performance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TonalToggleButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.core.service.PkgPerformancePolicy
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.R
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.model.maxNativeThreads
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.CellDroidHeaderIconButton
import dev.celldroid.kit.ui.components.CellDroidSectionHeader
import dev.celldroid.kit.ui.components.descriptionRes
import dev.celldroid.kit.ui.components.labelRes
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import kotlinx.coroutines.flow.StateFlow

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PerformanceScreen(
    preferences: AppPreferences,
    activeTaskFlow: StateFlow<PkgTaskUi?>,
    queuedCountFlow: StateFlow<Int>,
    engineLabel: String,
    onPerformancePolicyChange: (PkgPerformancePolicy) -> Unit,
    onNativeThreadsChange: (Int) -> Unit,
    onCancelActiveTask: () -> Unit,
    onOpenDebugBenchmark: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val activeTask by activeTaskFlow.collectAsStateWithLifecycle()
    val queuedCount by queuedCountFlow.collectAsStateWithLifecycle()
    val maxThreads = remember { maxNativeThreads() }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = scheme.background,
        contentColor = scheme.onBackground,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = scheme.background,
                    scrolledContainerColor = scheme.surfaceContainer,
                ),
                title = {
                    Text(
                        text = stringResource(R.string.perf_tab_title),
                        fontWeight = FontWeight.Bold,
                    )
                },
                navigationIcon = {
                    CellDroidHeaderIconButton(
                        onClick = onBack,
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        modifier = Modifier.padding(start = 8.dp, end = 4.dp),
                    )
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(
                start = MdSpacing.md,
                top = MdSpacing.xs,
                end = MdSpacing.md,
                bottom = MdSpacing.xl,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "perf_mode_header", contentType = "section_header") {
                CellDroidSectionHeader(
                    icon = Icons.Rounded.Speed,
                    title = stringResource(R.string.perf_engine_mode_title),
                )
            }

            item(key = "perf_mode_card", contentType = "policy_card") {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = CellDroidCardTokens.cardFill(),
                    contentColor = scheme.onSurface,
                    border = CellDroidCardTokens.cardBorder(accent = true),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.perf_engine_mode_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )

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
                                            onCheckedChange = { checked ->
                                                if (checked) {
                                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    onPerformancePolicyChange(policy)
                                                }
                                            },
                                            shapes = shapes,
                                            colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = MdSpacing.minTouchTarget),
                                        ) {
                                            Icon(
                                                imageVector = policy.icon(),
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Spacer(Modifier.width(6.dp))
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
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurface,
                        )

                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = scheme.primaryContainer.copy(alpha = 0.45f),
                            contentColor = scheme.onSurface,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(R.string.perf_pkg_studio_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
            }

            item(key = "perf_threads_card", contentType = "threads_card") {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = CellDroidCardTokens.cardFill(),
                    contentColor = scheme.onSurface,
                    border = CellDroidCardTokens.cardBorder(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.perf_threads_section),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = if (BuildConfig.DEBUG) {
                                    stringResource(R.string.settings_engine, engineLabel)
                                } else {
                                    stringResource(R.string.perf_threads_desc)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FilledTonalIconButton(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onNativeThreadsChange(preferences.nativeThreads - 1)
                                },
                                enabled = preferences.nativeThreads > 1,
                            ) {
                                Icon(Icons.Rounded.Remove, contentDescription = stringResource(R.string.settings_less))
                            }
                            Text(
                                text = "${preferences.nativeThreads}",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            FilledTonalIconButton(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onNativeThreadsChange(preferences.nativeThreads + 1)
                                },
                                enabled = preferences.nativeThreads < maxThreads,
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.settings_more))
                            }
                        }
                    }
                }
            }

            item(key = "perf_bg_header", contentType = "section_header") {
                CellDroidSectionHeader(
                    icon = Icons.Rounded.Memory,
                    title = stringResource(R.string.perf_bg_section_title),
                )
            }

            item(key = "perf_bg_card", contentType = "bg_card") {
                val running = activeTask
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = CellDroidCardTokens.cardFill(),
                    contentColor = scheme.onSurface,
                    border = CellDroidCardTokens.cardBorder(accent = running != null),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (running != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = running.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.weight(1f),
                                )
                                Surface(
                                    shape = CircleShape,
                                    color = scheme.primaryContainer,
                                    contentColor = scheme.onPrimaryContainer,
                                ) {
                                    Text(
                                        text = stringResource(R.string.perf_bg_active_badge),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    )
                                }
                            }
                            if (queuedCount > 0) {
                                Text(
                                    text = stringResource(R.string.tasks_queued, queuedCount),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                            ExpressiveWavyProgress(
                                progress = if (running.totalBytes > 0L) running.progressFraction else null,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedButton(
                                onClick = onCancelActiveTask,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(stringResource(R.string.action_cancel))
                            }
                        } else {
                            Text(
                                text = stringResource(R.string.perf_bg_idle_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = stringResource(R.string.perf_bg_idle_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            if (BuildConfig.DEBUG) {
                item(key = "perf_debug_bench", contentType = "debug_bench") {
                    FilledTonalButton(
                        onClick = onOpenDebugBenchmark,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.Science, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.perf_open_benchmark))
                    }
                }
            }
        }
    }
}

private fun PkgPerformancePolicy.icon(): ImageVector = when (this) {
    PkgPerformancePolicy.AUTO -> Icons.Rounded.Tune
    PkgPerformancePolicy.MAX_SPEED -> Icons.Rounded.Bolt
    PkgPerformancePolicy.BALANCED -> Icons.Rounded.Speed
    PkgPerformancePolicy.ECO -> Icons.Rounded.BatterySaver
}
