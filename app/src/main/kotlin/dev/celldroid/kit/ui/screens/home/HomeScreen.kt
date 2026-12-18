package dev.celldroid.kit.ui.screens.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CompareArrows
import androidx.compose.material.icons.automirrored.rounded.MergeType
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.FolderCopy
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SettingsEthernet
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.kit.R
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.service.ActiveTaskMetrics
import dev.celldroid.kit.ui.components.formatEta
import dev.celldroid.kit.ui.components.formatSpeedMb
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioExpressiveShapes
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.expressiveItemModifier
import dev.celldroid.kit.ui.theme.expressivePressScale
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HomeScreen(
    engineLabel: String,
    hasAllFilesAccess: Boolean,
    safTreeUri: String?,
    defaultOutputDir: String,
    recentPackagePaths: List<String>,
    activeTaskFlow: StateFlow<PkgTaskUi?>,
    activeMetricsFlow: StateFlow<ActiveTaskMetrics?>,
    onRequestAllFilesAccess: () -> Unit,
    onPickSafFolder: () -> Unit,
    onOpenPkgPicker: () -> Unit,
    onOpenRecentPkg: (String) -> Unit,
    onOpenPacker: () -> Unit,
    onOpenSfoEditor: () -> Unit,
    onOpenFat32Tools: () -> Unit,
    onOpenSdkTools: (initialTabIndex: Int) -> Unit,
    onOpenMediaAndIsoStudio: () -> Unit = {},
    onOpenLibraryHub: (initialTabIndex: Int) -> Unit = {},
    onCompare: () -> Unit,
    onBatch: () -> Unit,
    onMergePackages: () -> Unit = {},
    onCancelTask: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val quickColumns = if (LocalConfiguration.current.screenWidthDp >= 600) 3 else 2
    val quickActions = listOf(
        HomeQuickActionSpec("open_pkg", stringResource(R.string.action_open_pkg), stringResource(R.string.home_inspect), Icons.Rounded.Search, onOpenPkgPicker),
        HomeQuickActionSpec("pack_pkg", stringResource(R.string.action_pack_pkg), stringResource(R.string.home_pack), Icons.Rounded.Build, onOpenPacker),
        HomeQuickActionSpec("edit_sfo", stringResource(R.string.action_edit_sfo), stringResource(R.string.home_edit), Icons.Rounded.EditNote, onOpenSfoEditor),
        HomeQuickActionSpec("fat32", stringResource(R.string.action_fat32_tools), stringResource(R.string.home_parts), Icons.Rounded.ContentCut, onOpenFat32Tools),
        HomeQuickActionSpec("compare", stringResource(R.string.home_compare), stringResource(R.string.home_compare_details), Icons.AutoMirrored.Rounded.CompareArrows, onCompare),
        HomeQuickActionSpec("batch", stringResource(R.string.batch_title), stringResource(R.string.home_batch), Icons.Rounded.FolderCopy, onBatch),
        HomeQuickActionSpec("sdk_fself", stringResource(R.string.action_sdk_fself), stringResource(R.string.home_elf), Icons.Rounded.Terminal) { onOpenSdkTools(0) },
        HomeQuickActionSpec("sdk_lan", stringResource(R.string.action_sdk_lan), stringResource(R.string.home_send), Icons.Rounded.SettingsEthernet) { onOpenSdkTools(2) },
        HomeQuickActionSpec("media_iso", stringResource(R.string.action_media_iso_studio), stringResource(R.string.home_media), Icons.Rounded.Album, onOpenMediaAndIsoStudio),
        HomeQuickActionSpec("library_lan", stringResource(R.string.action_library_lan), stringResource(R.string.home_scan), Icons.Rounded.Dns) { onOpenLibraryHub(0) },
        HomeQuickActionSpec("zip", stringResource(R.string.home_zip), stringResource(R.string.home_zip_details), Icons.Rounded.Archive) { onOpenLibraryHub(2) },
        HomeQuickActionSpec("usb", stringResource(R.string.home_usb), stringResource(R.string.home_usb_details), Icons.Rounded.Usb) { onOpenLibraryHub(3) },
        HomeQuickActionSpec("merge_pkg", stringResource(R.string.action_merge_pkg), stringResource(R.string.home_merge), Icons.AutoMirrored.Rounded.MergeType, onMergePackages),
    )
    val storageReady = hasAllFilesAccess || safTreeUri != null
    val chipLabel = compactEngineChipLabel(engineLabel)
    val bannerContainerColor by animateColorAsState(
        targetValue = if (storageReady) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.primaryContainer
        },
        animationSpec = if (reducedMotion) snap() else motionScheme.defaultEffectsSpec(),
        label = "homeBannerContainerColor",
    )
    val recentSubtitles by produceState<Map<String, String>>(emptyMap(), recentPackagePaths) {
        value = withContext(Dispatchers.IO) {
            recentPackagePaths.associateWith { path ->
                val file = File(path)
                val attrs = runCatching {
                    Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
                }.getOrNull()
                when {
                    attrs != null && !attrs.isDirectory ->
                        "${formatByteSize(attrs.size())} • ${file.parent ?: path}"
                    attrs == null && file.isFile ->
                        "${formatByteSize(file.length())} • ${file.parent ?: path}"
                    else -> path
                }
            }
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.app_name),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(R.string.app_subtitle),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                actions = {
                    AssistChip(
                        onClick = {},
                        leadingIcon = { Icon(Icons.Rounded.Memory, contentDescription = null) },
                        label = { Text(chipLabel, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier
                            .padding(end = MdSpacing.sm)
                            .widthIn(max = 176.dp),
                    )
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            item(key = "home_banner_and_active_task", contentType = "home_banner") {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = bannerContainerColor,
                        ),
                    ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        val bannerScheme = MaterialTheme.colorScheme
                        val bannerOnColor = if (storageReady) {
                            bannerScheme.onSecondaryContainer
                        } else {
                            bannerScheme.onPrimaryContainer
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            ExpressiveIconContainer(
                                icon = if (storageReady) Icons.Rounded.CheckCircle else Icons.Rounded.Storage,
                                containerColor = bannerOnColor.copy(alpha = 0.14f),
                                contentColor = bannerOnColor,
                                shape = PkgStudioExpressiveShapes.slanted(),
                                animated = true,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (hasAllFilesAccess) {
                                        stringResource(R.string.permission_granted)
                                    } else if (safTreeUri != null) {
                                        stringResource(R.string.home_saf_ready)
                                    } else {
                                        stringResource(R.string.permission_banner_title)
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    text = if (hasAllFilesAccess) {
                                        stringResource(R.string.home_default_output, defaultOutputDir)
                                    } else {
                                        stringResource(R.string.permission_banner_body)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        AnimatedVisibility(
                            visible = !hasAllFilesAccess,
                            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                                FilledTonalButton(
                                    onClick = onRequestAllFilesAccess,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.permission_grant))
                                }
                                OutlinedButton(
                                    onClick = onPickSafFolder,
                                    shapes = ButtonDefaults.shapes(),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = bannerOnColor),
                                    border = BorderStroke(1.dp, bannerOnColor.copy(alpha = 0.45f)),
                                ) {
                                    Text(stringResource(R.string.permission_saf))
                                }
                            }
                        }
                    }
                    }

                    HomeActiveTaskBanner(
                        activeTaskFlow = activeTaskFlow,
                        activeMetricsFlow = activeMetricsFlow,
                        reducedMotion = reducedMotion,
                        onCancelTask = onCancelTask,
                    )
                }
            }

            item(key = "quick_actions_header", contentType = "section_header") {
                Text(
                    text = stringResource(R.string.home_quick_actions),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            items(
                items = quickActions.chunked(quickColumns),
                key = { row -> "quick_${row.first().key}_${row.size}" },
                contentType = { "quick_action_row" },
            ) { rowActions ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Max),
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    rowActions.forEach { spec ->
                        QuickActionCard(
                            title = spec.title,
                            subtitle = spec.subtitle,
                            icon = spec.icon,
                            onClick = spec.onClick,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        )
                    }
                    repeat(quickColumns - rowActions.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }

            item(key = "recents_header", contentType = "section_header") {
                Text(
                    text = stringResource(R.string.home_recent),
                    style = MaterialTheme.typography.titleMedium,
                )
            }

            if (recentPackagePaths.isEmpty()) {
                item(key = "recents_empty", contentType = "empty_recents") {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        ),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(MdSpacing.md),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ExpressiveIconContainer(
                                icon = Icons.Rounded.FolderOpen,
                                shape = PkgStudioExpressiveShapes.cookie6Sided(),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.home_empty), style = MaterialTheme.typography.titleSmall)
                                Text(
                                    text = stringResource(R.string.home_empty_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            } else {
                items(
                    items = recentPackagePaths,
                    key = { it },
                    contentType = { "recent_pkg" },
                ) { path ->
                    val fileName = remember(path) { path.substringAfterLast('/').ifBlank { path } }
                    val subtitle = recentSubtitles[path] ?: path
                    val recentInteraction = remember { MutableInteractionSource() }
                    Card(
                        onClick = { onOpenRecentPkg(path) },
                        interactionSource = recentInteraction,
                        modifier = expressiveItemModifier(Modifier.expressivePressScale(recentInteraction)),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        ),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(MdSpacing.md),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ExpressiveIconContainer(
                                icon = Icons.Rounded.Archive,
                                shape = PkgStudioExpressiveShapes.cookie6Sided(),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = fileName,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            AssistChip(
                                onClick = { onOpenRecentPkg(path) },
                                label = { Text(stringResource(R.string.action_open)) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HomeActiveTaskBanner(
    activeTaskFlow: StateFlow<PkgTaskUi?>,
    activeMetricsFlow: StateFlow<ActiveTaskMetrics?>,
    reducedMotion: Boolean,
    onCancelTask: () -> Unit,
) {
    val activeTask by activeTaskFlow.collectAsStateWithLifecycle()
    val activeMetrics by activeMetricsFlow.collectAsStateWithLifecycle()
    var retainedTask by remember { mutableStateOf(activeTask) }
    var retainedMetrics by remember { mutableStateOf(activeMetrics) }
    if (activeTask != null) {
        retainedTask = activeTask
        retainedMetrics = activeMetrics
    }
    val motionScheme = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = activeTask != null,
        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
    ) {
        val task = retainedTask
        if (task != null) {
            val metrics = retainedMetrics
            Column(modifier = Modifier.fillMaxWidth()) {
                Spacer(Modifier.height(MdSpacing.md))
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Text(
                            text = task.title,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                        val subtitle = metrics?.currentItem?.takeIf { it.isNotBlank() } ?: task.detail
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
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
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(
                                onClick = onCancelTask,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(stringResource(R.string.action_cancel), maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun compactEngineChipLabel(raw: String): String {
    val head = raw.substringBefore(" · ").trim()
    val tail = raw.substringAfterLast("·", "").trim()
    val threads = tail.takeIf { it.contains("thread", ignoreCase = true) }
        ?.filter(Char::isDigit)
        ?.takeIf { it.isNotEmpty() }
    val compactHead = when {
        head.startsWith("Nativo", ignoreCase = true) && head.contains("HW", ignoreCase = true) -> stringResource(R.string.engine_native_hw)
        head.startsWith("Nativo", ignoreCase = true) -> stringResource(R.string.engine_native)
        head.startsWith("Portátil", ignoreCase = true) -> stringResource(R.string.engine_portable)
        else -> head
    }
    return if (threads != null) "$compactHead · ${threads}t" else compactHead
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun QuickActionCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Card(
        onClick = onClick,
        interactionSource = interactionSource,
        modifier = modifier.expressivePressScale(interactionSource),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            ExpressiveIconContainer(
                icon = icon,
                containerSize = 40.dp,
                iconSize = 20.dp,
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private data class HomeQuickActionSpec(
    val key: String,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val onClick: () -> Unit,
)
