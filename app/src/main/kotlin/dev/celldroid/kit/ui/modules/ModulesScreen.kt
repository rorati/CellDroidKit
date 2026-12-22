package dev.celldroid.kit.ui.modules

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TonalToggleButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.api.ModuleManifest
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.service.ActiveTaskMetrics
import dev.celldroid.kit.ui.components.CellDroidAnimatedDialog
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.CellDroidHeaderIconButton
import dev.celldroid.kit.ui.components.CellDroidSectionHeader
import dev.celldroid.kit.ui.components.ConsoleSelectorChip
import dev.celldroid.kit.ui.components.SwipeDismissNotificationContainer
import dev.celldroid.kit.ui.components.TasksHeaderIconButton
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioExpressiveShapes
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.PkgStudioShapes
import dev.celldroid.kit.ui.theme.expressiveContentSize
import dev.celldroid.kit.ui.theme.expressiveItemModifier
import dev.celldroid.kit.ui.theme.expressivePressScale
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import dev.celldroid.runtime.CdkCatalogEntry
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.StateFlow

enum class ModuleCardStatus {
    INCLUDED,
    AVAILABLE,
    INSTALLED,
    UPDATE_AVAILABLE,
    DISABLED,
    CORRUPT,
}

data class ModuleHubItemUi(
    val id: String,
    val title: String,
    val description: String,
    val iconName: String,
    val installedVersion: String?,
    val catalogVersion: String?,
    val sizeBytes: Long?,
    val supportedExtensions: List<String>,
    val status: ModuleCardStatus,
    val isBusy: Boolean = false,
    val downloadProgress: Float? = null,
    val requiresHostUpdate: Boolean = false,
    val isDisabled: Boolean = false,
    val hasUpdateWhileDisabled: Boolean = false,
    val catalogVersionCode: Int? = null,
    val isCorrupt: Boolean = false,
    val canRepairCorrupt: Boolean = false,
    val corruptRawDirName: String? = null,
)

internal typealias ModuleHubItem = ModuleHubItemUi

internal fun moduleItemStableKey(item: ModuleHubItem): String =
    item.corruptRawDirName?.let { raw -> "C:${raw.length}:$raw" }
        ?: "I:${item.id.length}:${item.id}"

internal fun moduleRowStableKey(row: List<ModuleHubItem>): String =
    buildString {
        for (item in row) {
            val key = moduleItemStableKey(item)
            append(key.length)
            append(':')
            append(key)
            append(';')
        }
    }

sealed interface ModulesScreenError {
    val message: String

    data class CatalogFetchError(
        override val message: String,
    ) : ModulesScreenError

    data class OperationError(
        override val message: String,
    ) : ModulesScreenError
}

data class ModulesHubUiState(
    val items: List<ModuleHubItemUi> = emptyList(),
    val corruptModules: Map<String, Int?> = emptyMap(),
    val isRefreshingCatalog: Boolean = false,
    val catalogError: ModulesScreenError.CatalogFetchError? = null,
    val operationError: ModulesScreenError.OperationError? = null,
    val operationErrorSeq: Long = 0L,
    val errorMessage: String? = catalogError?.message ?: operationError?.message,
    val statusMessage: String? = null,
    val privateTokenConfigured: Boolean = false,
    val isOfflineCopy: Boolean = false,
    val highlightUpdateIds: Set<String> = emptySet(),
)

/** Constrói um [ModuleHubItemUi] a partir de uma entrada do catálogo `.cdk` e manifesto instalado opcional. */
fun CdkCatalogEntry.toModuleHubItemUi(
    resolvedTitle: String = displayNameKey,
    resolvedDescription: String = descriptionKey,
    installedManifest: ModuleManifest? = null,
    isBusy: Boolean = false,
    downloadProgress: Float? = null,
    isDisabled: Boolean = false,
    isCorrupt: Boolean = false,
    corruptHighestVerifiedVersionCode: Int? = null,
    corruptRawDirName: String? = if (isCorrupt) id else null,
): ModuleHubItemUi {
    val requiresHost = minApiVersion > dev.celldroid.api.CELLDROID_MODULE_API_VERSION
    val canRepair = isCorrupt &&
        corruptHighestVerifiedVersionCode != null &&
        versionCode >= corruptHighestVerifiedVersionCode &&
        !requiresHost
    val hasUpdate = !isCorrupt && installedManifest != null && versionCode > installedManifest.versionCode
    val cardStatus = when {
        isCorrupt -> ModuleCardStatus.CORRUPT
        installedManifest == null -> ModuleCardStatus.AVAILABLE
        isDisabled -> ModuleCardStatus.DISABLED
        hasUpdate -> ModuleCardStatus.UPDATE_AVAILABLE
        else -> ModuleCardStatus.INSTALLED
    }
    return ModuleHubItemUi(
        id = id,
        title = resolvedTitle,
        description = resolvedDescription,
        iconName = iconName,
        installedVersion = installedManifest?.version,
        catalogVersion = version,
        sizeBytes = sizeBytes,
        supportedExtensions = supportedExtensions,
        status = cardStatus,
        requiresHostUpdate = requiresHost,
        isBusy = isBusy,
        downloadProgress = downloadProgress,
        isDisabled = isDisabled && installedManifest != null && !isCorrupt,
        hasUpdateWhileDisabled = isDisabled && hasUpdate,
        catalogVersionCode = versionCode,
        isCorrupt = isCorrupt,
        canRepairCorrupt = canRepair,
        corruptRawDirName = corruptRawDirName,
    )
}

private enum class ModulesFilterTab(@StringRes val labelRes: Int) {
    ALL(R.string.modules_filter_all),
    INSTALLED(R.string.modules_filter_installed),
    AVAILABLE(R.string.modules_filter_available),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun ModulesScreen(
    state: ModulesHubUiState,
    onRefreshCatalog: () -> Unit,
    onImportLocalCdk: () -> Unit,
    onInstallOrUpdate: (String) -> Unit,
    onOpenModule: (String) -> Unit,
    onUninstallModule: (String) -> Unit,
    onRemoveCorruptModule: (String) -> Unit = onUninstallModule,
    onRepairCorruptModule: (String) -> Unit = onInstallOrUpdate,
    onDisableModule: (String) -> Unit = {},
    onEnableModule: (String) -> Unit = {},
    isWmanInstalled: Boolean = false,
    wmanShortcutEnabled: Boolean = false,
    onToggleWmanShortcut: () -> Unit = {},
    onLaunchWman: () -> Unit = {},
    onDismissError: () -> Unit = {},
    onDismissOperationError: () -> Unit = onDismissError,
    onDismissStatus: () -> Unit = {},
    activeConsole: ConsoleProfile? = null,
    consoleState: ConsoleConnectionState = ConsoleConnectionState.Disconnected,
    onOpenConsoleConnect: (() -> Unit)? = null,
    activeTaskFlow: StateFlow<PkgTaskUi?>? = null,
    activeMetricsFlow: StateFlow<ActiveTaskMetrics?>? = null,
    onOpenTasksPanel: () -> Unit = {},
    showTechnicalDetails: Boolean = BuildConfig.DEBUG,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val isWide = screenWidthDp >= 600
    val isCompactHeader = screenWidthDp < 380
    val activeTask = activeTaskFlow?.collectAsStateWithLifecycle()?.value
    val activeMetrics = activeMetricsFlow?.collectAsStateWithLifecycle()?.value
    var selectedFilter by rememberSaveable { mutableStateOf(ModulesFilterTab.ALL) }

    val effectiveCatalogError = remember(state.catalogError, state.operationError, state.errorMessage) {
        state.catalogError ?: state.errorMessage
            ?.takeIf { state.operationError == null && it.isNotBlank() }
            ?.let(ModulesScreenError::CatalogFetchError)
    }

    var retainedCatalogError by remember { mutableStateOf(effectiveCatalogError?.message) }
    if (!effectiveCatalogError?.message.isNullOrBlank()) {
        retainedCatalogError = effectiveCatalogError?.message
    }
    val catalogErrorTransition = remember { MutableTransitionState(false) }
    catalogErrorTransition.targetState = !effectiveCatalogError?.message.isNullOrBlank()

    var retainedOperationError by remember { mutableStateOf(state.operationError?.message) }
    if (!state.operationError?.message.isNullOrBlank()) {
        retainedOperationError = state.operationError?.message
    }
    val operationErrorTransition = remember { MutableTransitionState(false) }
    operationErrorTransition.targetState = !state.operationError?.message.isNullOrBlank()

    val listState = rememberLazyListState()
    LaunchedEffect(state.operationError, state.operationErrorSeq) {
        if (!state.operationError?.message.isNullOrBlank() &&
            (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0)
        ) {
            if (reducedMotion) {
                listState.scrollToItem(0)
            } else {
                listState.animateScrollToItem(0)
            }
        }
    }

    var retainedStatusMessage by remember { mutableStateOf(state.statusMessage) }
    if (!state.statusMessage.isNullOrBlank()) {
        retainedStatusMessage = state.statusMessage
    }
    val statusTransition = remember { MutableTransitionState(false) }
    statusTransition.targetState = !state.statusMessage.isNullOrBlank()

    val corruptRemovableDesc = stringResource(R.string.modules_corrupt_desc_removable)
    val corruptRepairableDesc = stringResource(R.string.modules_corrupt_desc_repairable)
    val effectiveItems = remember(state.items, state.corruptModules, corruptRemovableDesc, corruptRepairableDesc) {
        if (state.corruptModules.isEmpty()) {
            state.items
        } else {
            val presentIds = HashSet<String>(state.items.size + state.corruptModules.size)
            val mapped = state.items.map { item ->
                presentIds += item.id
                if (item.status == ModuleCardStatus.INCLUDED || item.id !in state.corruptModules) {
                    item
                } else {
                    val ceiling = state.corruptModules[item.id]
                    val canRepair = if (item.catalogVersionCode != null) {
                        ceiling != null && item.catalogVersionCode >= ceiling && !item.requiresHostUpdate
                    } else {
                        item.canRepairCorrupt && !item.requiresHostUpdate
                    }
                    item.copy(
                        status = ModuleCardStatus.CORRUPT,
                        isCorrupt = true,
                        isDisabled = false,
                        hasUpdateWhileDisabled = false,
                        canRepairCorrupt = canRepair,
                        corruptRawDirName = item.corruptRawDirName ?: item.id,
                        description = if (item.isCorrupt && item.description.isNotBlank()) {
                            item.description
                        } else if (canRepair) {
                            corruptRepairableDesc
                        } else {
                            corruptRemovableDesc
                        },
                    )
                }
            }
            val missingCorrupt = state.corruptModules.entries
                .filter { (rawKey, _) ->
                    rawKey.isNotEmpty() &&
                        rawKey !in presentIds &&
                        state.items.none { it.corruptRawDirName == rawKey }
                }
                .map { (rawKey, _) ->
                    ModuleHubItemUi(
                        id = rawKey,
                        title = rawKey.trim().ifEmpty { rawKey },
                        description = corruptRemovableDesc,
                        iconName = "extension",
                        installedVersion = null,
                        catalogVersion = null,
                        sizeBytes = null,
                        supportedExtensions = emptyList(),
                        status = ModuleCardStatus.CORRUPT,
                        isCorrupt = true,
                        canRepairCorrupt = false,
                        corruptRawDirName = rawKey,
                    )
                }
            mapped + missingCorrupt
        }
    }

    val hasCachedCatalog = remember(state.isOfflineCopy, effectiveItems) {
        state.isOfflineCopy || effectiveItems.any { it.status != ModuleCardStatus.INCLUDED }
    }

    val filteredItems = remember(effectiveItems, selectedFilter) {
        when (selectedFilter) {
            ModulesFilterTab.ALL -> effectiveItems
            ModulesFilterTab.INSTALLED -> effectiveItems.filter {
                it.status == ModuleCardStatus.INCLUDED ||
                    it.status == ModuleCardStatus.INSTALLED ||
                    it.status == ModuleCardStatus.UPDATE_AVAILABLE ||
                    it.status == ModuleCardStatus.DISABLED ||
                    it.status == ModuleCardStatus.CORRUPT ||
                    it.isDisabled ||
                    it.isCorrupt
            }
            ModulesFilterTab.AVAILABLE -> effectiveItems.filter {
                !it.isDisabled && !it.isCorrupt && it.status != ModuleCardStatus.CORRUPT && (
                    it.status == ModuleCardStatus.AVAILABLE ||
                        it.status == ModuleCardStatus.UPDATE_AVAILABLE
                    )
            }
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                title = {
                    Text(
                        text = stringResource(R.string.modules_title),
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                actions = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (isCompactHeader) 0.dp else 4.dp),
                        modifier = Modifier.padding(end = if (isCompactHeader) 4.dp else 8.dp),
                    ) {
                        if (onOpenConsoleConnect != null) {
                            ConsoleSelectorChip(
                                activeConsole = activeConsole,
                                connectionState = consoleState,
                                onClick = onOpenConsoleConnect,
                                compact = true,
                            )
                        }
                        TasksHeaderIconButton(
                            activeTask = activeTask,
                            activeMetrics = activeMetrics,
                            onClick = onOpenTasksPanel,
                        )
                        val importTooltipState = rememberTooltipState()
                        val importLabel = stringResource(R.string.modules_import_local_short)
                        TooltipBox(
                            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(
                                TooltipAnchorPosition.Below,
                            ),
                            tooltip = {
                                PlainTooltip {
                                    Text(text = importLabel)
                                }
                            },
                            state = importTooltipState,
                        ) {
                            CellDroidHeaderIconButton(
                                onClick = onImportLocalCdk,
                                icon = Icons.Rounded.FolderOpen,
                                contentDescription = importLabel,
                            )
                        }
                        CellDroidHeaderIconButton(
                            onClick = onRefreshCatalog,
                            icon = Icons.Rounded.Refresh,
                            contentDescription = stringResource(R.string.modules_refresh_catalog),
                            enabled = !state.isRefreshingCatalog,
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        PullToRefreshBox(
            isRefreshing = state.isRefreshingCatalog,
            onRefresh = onRefreshCatalog,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = MdSpacing.md,
                    top = MdSpacing.sm,
                    end = MdSpacing.md,
                    bottom = 112.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
            ) {
                if (catalogErrorTransition.currentState || catalogErrorTransition.targetState || !catalogErrorTransition.isIdle) {
                    item(key = "catalog_error_banner", contentType = "banner") {
                        AnimatedVisibility(
                            visibleState = catalogErrorTransition,
                            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                        ) {
                            val errorWithCacheText = stringResource(R.string.modules_catalog_error_with_cache)
                            val errorNoCacheText = stringResource(R.string.modules_catalog_error_no_cache)
                            val displayError = sanitizeModulesErrorMessage(
                                rawMessage = retainedCatalogError.orEmpty(),
                                hasCachedCatalog = hasCachedCatalog,
                                errorWithCacheText = errorWithCacheText,
                                errorNoCacheText = errorNoCacheText,
                            )
                            SwipeDismissNotificationContainer(
                                onDismiss = onDismissError,
                                dismissKey = displayError,
                                reducedMotion = reducedMotion,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Surface(
                                    shape = PkgStudioShapes.large,
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(MdSpacing.md),
                                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                        ) {
                                            Icon(Icons.Rounded.ErrorOutline, contentDescription = null)
                                            Text(
                                                text = displayError,
                                                style = MaterialTheme.typography.bodyMedium,
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End,
                                        ) {
                                            TextButton(
                                                onClick = onRefreshCatalog,
                                                enabled = !state.isRefreshingCatalog,
                                                shapes = ButtonDefaults.shapes(),
                                                colors = ButtonDefaults.textButtonColors(
                                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                                ),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Refresh,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                                Spacer(Modifier.width(4.dp))
                                                Text(text = stringResource(R.string.modules_retry_action))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (operationErrorTransition.currentState || operationErrorTransition.targetState || !operationErrorTransition.isIdle) {
                    item(key = "operation_error_banner", contentType = "banner") {
                        AnimatedVisibility(
                            visibleState = operationErrorTransition,
                            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                        ) {
                            val displayOpError = retainedOperationError.orEmpty()
                            SwipeDismissNotificationContainer(
                                onDismiss = onDismissOperationError,
                                dismissKey = displayOpError,
                                reducedMotion = reducedMotion,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Surface(
                                    shape = PkgStudioShapes.large,
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(MdSpacing.md),
                                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                        ) {
                                            Icon(Icons.Rounded.ErrorOutline, contentDescription = null)
                                            Text(
                                                text = displayOpError,
                                                style = MaterialTheme.typography.bodyMedium,
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End,
                                        ) {
                                            TextButton(
                                                onClick = onDismissOperationError,
                                                shapes = ButtonDefaults.shapes(),
                                                colors = ButtonDefaults.textButtonColors(
                                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                                ),
                                            ) {
                                                Text(text = stringResource(R.string.action_close))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (statusTransition.currentState || statusTransition.targetState || !statusTransition.isIdle) {
                    item(key = "status_banner", contentType = "banner") {
                        AnimatedVisibility(
                            visibleState = statusTransition,
                            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                        ) {
                            val displayStatus = retainedStatusMessage.orEmpty()
                            SwipeDismissNotificationContainer(
                                onDismiss = onDismissStatus,
                                dismissKey = displayStatus,
                                reducedMotion = reducedMotion,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Surface(
                                    shape = PkgStudioShapes.large,
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(MdSpacing.md),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    ) {
                                        Icon(Icons.Rounded.Info, contentDescription = null)
                                        Text(
                                            text = displayStatus,
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (state.isOfflineCopy && effectiveItems.isNotEmpty()) {
                    item(key = "offline_copy_indicator", contentType = "offline_indicator") {
                        Row(modifier = Modifier.fillMaxWidth()) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                border = BorderStroke(
                                    width = 1.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                ),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.WifiOff,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.modules_catalog_offline_copy),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }
                    }
                }

                if (showTechnicalDetails) {
                    item(key = "security_summary", contentType = "security_header") {
                        Surface(
                            shape = PkgStudioShapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = MdSpacing.md, vertical = MdSpacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.VerifiedUser,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                                val baseSecurityText = stringResource(R.string.modules_security_active)
                                Text(
                                    text = if (state.privateTokenConfigured) {
                                        stringResource(R.string.modules_security_with_token, baseSecurityText)
                                    } else {
                                        baseSecurityText
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }

                if (effectiveItems.isNotEmpty()) {
                    item(key = "filter_row", contentType = "filter") {
                        val tabs = ModulesFilterTab.entries
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                        ) {
                            tabs.forEachIndexed { index, tab ->
                                val shapes = when (index) {
                                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                    tabs.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                                }
                                TonalToggleButton(
                                    checked = selectedFilter == tab,
                                    onCheckedChange = { if (it) selectedFilter = tab },
                                    shapes = shapes,
                                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = stringResource(tab.labelRes),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                if (effectiveItems.isEmpty()) {
                    item(key = "empty_hub", contentType = "empty") {
                        ModulesEmptyStateCard(
                            isRefreshing = state.isRefreshingCatalog,
                            onRefreshCatalog = onRefreshCatalog,
                            onImportLocalCdk = onImportLocalCdk,
                            modifier = expressiveItemModifier(),
                        )
                    }
                } else if (filteredItems.isEmpty()) {
                    item(key = "empty_filtered", contentType = "empty_filtered") {
                        Card(
                            shape = PkgStudioShapes.large,
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            ),
                            modifier = expressiveItemModifier(Modifier.fillMaxWidth()),
                        ) {
                            Text(
                                text = stringResource(R.string.modules_empty_filtered),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(MdSpacing.lg),
                            )
                        }
                    }
                } else {
                    if (isWide && filteredItems.size > 1) {
                        val rows = filteredItems.chunked(2)
                        items(
                            items = rows,
                            key = { row -> moduleRowStableKey(row) },
                            contentType = { "module_card_row" },
                        ) { rowItems ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(IntrinsicSize.Max),
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.md),
                            ) {
                                rowItems.forEach { item ->
                                    ModuleHubItemCard(
                                        item = item,
                                        isHighlighted = item.id in state.highlightUpdateIds,
                                        showTechnicalDetails = showTechnicalDetails,
                                        onInstallOrUpdate = { onInstallOrUpdate(item.id) },
                                        onOpenModule = { onOpenModule(item.id) },
                                        onDisableModule = { onDisableModule(item.id) },
                                        onEnableModule = { onEnableModule(item.id) },
                                        onUninstallModule = { onUninstallModule(item.id) },
                                        onRemoveCorruptModule = { onRemoveCorruptModule(item.corruptRawDirName ?: item.id) },
                                        onRepairCorruptModule = { onRepairCorruptModule(item.id) },
                                        modifier = expressiveItemModifier(
                                            Modifier
                                                .weight(1f)
                                                .fillMaxHeight(),
                                        ),
                                    )
                                }
                                if (rowItems.size == 1) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    } else {
                        items(
                            items = filteredItems,
                            key = { item -> moduleItemStableKey(item) },
                            contentType = { "module_card" },
                        ) { item ->
                            ModuleHubItemCard(
                                item = item,
                                isHighlighted = item.id in state.highlightUpdateIds,
                                showTechnicalDetails = showTechnicalDetails,
                                onInstallOrUpdate = { onInstallOrUpdate(item.id) },
                                onOpenModule = { onOpenModule(item.id) },
                                onDisableModule = { onDisableModule(item.id) },
                                onEnableModule = { onEnableModule(item.id) },
                                onUninstallModule = { onUninstallModule(item.id) },
                                onRemoveCorruptModule = { onRemoveCorruptModule(item.corruptRawDirName ?: item.id) },
                                onRepairCorruptModule = { onRepairCorruptModule(item.id) },
                                modifier = expressiveItemModifier(),
                            )
                        }
                    }
                }

                if (isWmanInstalled && selectedFilter != ModulesFilterTab.AVAILABLE) {
                    item(key = "installed_apps_header", contentType = "section_header") {
                        CellDroidSectionHeader(
                            icon = Icons.AutoMirrored.Rounded.OpenInNew,
                            title = stringResource(R.string.wman_section_installed_apps),
                        )
                    }
                    item(key = "wman_shortcut_card", contentType = "wman_card") {
                        WmanInstalledAppCard(
                            shortcutEnabled = wmanShortcutEnabled,
                            onToggleShortcut = onToggleWmanShortcut,
                            onLaunchWman = onLaunchWman,
                            modifier = expressiveItemModifier(),
                        )
                    }
                }
            }
        }
    }
}

internal fun sanitizeModulesErrorMessage(
    rawMessage: String,
    hasCachedCatalog: Boolean,
    errorWithCacheText: String,
    errorNoCacheText: String,
): String {
    val trimmed = rawMessage.trim()
    if (trimmed.isEmpty()) {
        return if (hasCachedCatalog) errorWithCacheText else errorNoCacheText
    }
    val lower = trimmed.lowercase(Locale.ROOT)
    val hasUrl = "http://" in lower ||
        "https://" in lower ||
        "api.github.com" in lower ||
        "raw.githubusercontent.com" in lower
    val hasStackOrClass = "\n\tat " in rawMessage ||
        "exception" in lower ||
        "java." in lower ||
        "javax." in lower ||
        "kotlin." in lower ||
        "okhttp" in lower ||
        "unable to resolve host" in lower ||
        "failed to connect" in lower ||
        "timeout" in lower
    val hasHttpStatus = "http 4" in lower ||
        "http 5" in lower ||
        "status 4" in lower ||
        "status 5" in lower ||
        "(40" in lower ||
        "(429" in lower ||
        "(50" in lower ||
        " 401" in lower ||
        " 403" in lower ||
        " 404" in lower ||
        " 429" in lower ||
        " 500" in lower ||
        " 502" in lower ||
        " 503" in lower ||
        " 504" in lower
    return if (hasUrl || hasStackOrClass || hasHttpStatus) {
        if (hasCachedCatalog) errorWithCacheText else errorNoCacheText
    } else {
        trimmed
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ModulesEmptyStateCard(
    isRefreshing: Boolean,
    onRefreshCatalog: () -> Unit,
    onImportLocalCdk: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .expressiveContentSize(),
        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
        colors = CardDefaults.cardColors(
            containerColor = CellDroidCardTokens.cardFill(),
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = CellDroidCardTokens.cardBorder(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MdSpacing.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            ExpressiveIconContainer(
                icon = Icons.Rounded.Extension,
                shape = PkgStudioExpressiveShapes.cookie6Sided(),
                containerSize = 64.dp,
                iconSize = 32.dp,
            )
            Text(
                text = stringResource(R.string.modules_empty_title),
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
            )
            Text(
                text = stringResource(R.string.modules_empty_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                Button(
                    onClick = onRefreshCatalog,
                    enabled = !isRefreshing,
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(MdSpacing.xs))
                    Text(stringResource(R.string.modules_refresh_catalog))
                }
                FilledTonalButton(
                    onClick = onImportLocalCdk,
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(MdSpacing.xs))
                    Text(stringResource(R.string.modules_import_local_short))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ModuleHubItemCard(
    item: ModuleHubItemUi,
    isHighlighted: Boolean,
    showTechnicalDetails: Boolean,
    onInstallOrUpdate: () -> Unit,
    onOpenModule: () -> Unit,
    onDisableModule: () -> Unit,
    onEnableModule: () -> Unit,
    onUninstallModule: () -> Unit,
    onRemoveCorruptModule: () -> Unit = onUninstallModule,
    onRepairCorruptModule: () -> Unit = onInstallOrUpdate,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = CellDroidCardTokens.isDarkSurface()
    val effectiveStatus = when {
        item.isCorrupt || item.status == ModuleCardStatus.CORRUPT -> ModuleCardStatus.CORRUPT
        item.isDisabled &&
            item.status != ModuleCardStatus.INCLUDED &&
            item.status != ModuleCardStatus.AVAILABLE -> ModuleCardStatus.DISABLED
        else -> item.status
    }
    val effectiveCanRepairCorrupt = effectiveStatus == ModuleCardStatus.CORRUPT &&
        item.canRepairCorrupt &&
        !item.requiresHostUpdate
    val effectiveHasUpdateWhileDisabled = effectiveStatus == ModuleCardStatus.DISABLED && (
        item.hasUpdateWhileDisabled || item.status == ModuleCardStatus.UPDATE_AVAILABLE
        )

    val (badgeLabel, badgeContainer, badgeContent) = when (effectiveStatus) {
        ModuleCardStatus.INCLUDED -> Triple(
            stringResource(R.string.modules_status_included),
            scheme.primaryContainer,
            scheme.onPrimaryContainer,
        )
        ModuleCardStatus.INSTALLED -> Triple(
            stringResource(R.string.modules_status_installed),
            scheme.primaryContainer,
            scheme.onPrimaryContainer,
        )
        ModuleCardStatus.UPDATE_AVAILABLE -> Triple(
            stringResource(R.string.modules_status_update),
            scheme.tertiaryContainer,
            scheme.onTertiaryContainer,
        )
        ModuleCardStatus.AVAILABLE -> Triple(
            stringResource(R.string.modules_status_available),
            scheme.secondaryContainer,
            scheme.onSecondaryContainer,
        )
        ModuleCardStatus.DISABLED -> Triple(
            stringResource(R.string.modules_status_disabled),
            scheme.surfaceContainerHighest,
            scheme.onSurfaceVariant,
        )
        ModuleCardStatus.CORRUPT -> Triple(
            stringResource(R.string.modules_status_corrupt),
            scheme.errorContainer,
            scheme.onErrorContainer,
        )
    }

    val hasAccentBorder = isHighlighted ||
        effectiveStatus == ModuleCardStatus.UPDATE_AVAILABLE ||
        effectiveHasUpdateWhileDisabled
    val cardBorder = if (effectiveStatus == ModuleCardStatus.CORRUPT) {
        BorderStroke(1.dp, scheme.error.copy(alpha = 0.65f))
    } else {
        CellDroidCardTokens.cardBorder(accent = hasAccentBorder)
    }
    val cardContainerColor = if (isHighlighted) {
        scheme.primaryContainer.copy(alpha = if (isDark) 0.20f else 0.26f)
    } else {
        CellDroidCardTokens.cardFill()
    }

    val cleanInstalled = item.installedVersion?.trim()?.removePrefix("v")?.removePrefix("V")?.takeIf { it.isNotEmpty() }
    val cleanCatalog = item.catalogVersion?.trim()?.removePrefix("v")?.removePrefix("V")?.takeIf { it.isNotEmpty() }
    val versionText: String? = when (effectiveStatus) {
        ModuleCardStatus.INCLUDED -> null
        ModuleCardStatus.UPDATE_AVAILABLE -> when {
            cleanInstalled != null && cleanCatalog != null ->
                stringResource(R.string.modules_version_update_line, cleanInstalled, cleanCatalog)
            cleanCatalog != null -> stringResource(R.string.modules_version_single, cleanCatalog)
            cleanInstalled != null -> stringResource(R.string.modules_version_single, cleanInstalled)
            else -> null
        }
        ModuleCardStatus.DISABLED -> when {
            effectiveHasUpdateWhileDisabled && cleanInstalled != null && cleanCatalog != null ->
                stringResource(R.string.modules_version_update_line, cleanInstalled, cleanCatalog)
            cleanInstalled != null -> stringResource(R.string.modules_version_single, cleanInstalled)
            else -> null
        }
        ModuleCardStatus.INSTALLED -> cleanInstalled?.let {
            stringResource(R.string.modules_version_single, it)
        }
        ModuleCardStatus.AVAILABLE -> cleanCatalog?.let {
            stringResource(R.string.modules_version_single, it)
        }
        ModuleCardStatus.CORRUPT -> if (effectiveCanRepairCorrupt && cleanCatalog != null) {
            stringResource(R.string.modules_version_single, cleanCatalog)
        } else {
            null
        }
    }
    val sizeText = if (effectiveStatus == ModuleCardStatus.INCLUDED || (effectiveStatus == ModuleCardStatus.CORRUPT && !effectiveCanRepairCorrupt)) {
        null
    } else {
        item.sizeBytes?.takeIf { it > 0L }?.let { formatByteSize(it) }
    }
    val metaText = when {
        versionText != null && !sizeText.isNullOrBlank() -> "$versionText · $sizeText"
        versionText != null -> versionText
        !sizeText.isNullOrBlank() -> sizeText
        else -> ""
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .expressiveContentSize(),
        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
        colors = CardDefaults.cardColors(
            containerColor = cardContainerColor,
            contentColor = scheme.onSurface,
        ),
        border = cardBorder,
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                if (effectiveStatus == ModuleCardStatus.CORRUPT) {
                    ExpressiveIconContainer(
                        icon = resolveModuleIcon(item.iconName),
                        shape = PkgStudioExpressiveShapes.slanted(),
                        containerColor = scheme.errorContainer,
                        contentColor = scheme.onErrorContainer,
                        containerSize = 48.dp,
                        iconSize = 24.dp,
                    )
                } else if (effectiveStatus == ModuleCardStatus.DISABLED) {
                    ExpressiveIconContainer(
                        icon = resolveModuleIcon(item.iconName),
                        shape = PkgStudioExpressiveShapes.slanted(),
                        containerColor = scheme.surfaceContainerHighest,
                        contentColor = scheme.onSurfaceVariant,
                        containerSize = 48.dp,
                        iconSize = 24.dp,
                    )
                } else {
                    ExpressiveIconContainer(
                        icon = resolveModuleIcon(item.iconName),
                        shape = if (
                            effectiveStatus == ModuleCardStatus.INSTALLED ||
                            effectiveStatus == ModuleCardStatus.INCLUDED
                        ) {
                            PkgStudioExpressiveShapes.cookie6Sided()
                        } else {
                            PkgStudioExpressiveShapes.slanted()
                        },
                        containerSize = 48.dp,
                        iconSize = 24.dp,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (metaText.isNotBlank()) {
                        Text(
                            text = metaText,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
                Surface(
                    shape = PkgStudioShapes.small,
                    color = badgeContainer,
                    contentColor = badgeContent,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = MdSpacing.sm, vertical = MdSpacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (effectiveStatus == ModuleCardStatus.INSTALLED || effectiveStatus == ModuleCardStatus.INCLUDED) {
                            Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(14.dp))
                        } else if (effectiveStatus == ModuleCardStatus.CORRUPT) {
                            Icon(Icons.Rounded.ErrorOutline, contentDescription = null, modifier = Modifier.size(14.dp))
                        }
                        Text(
                            text = badgeLabel,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }

            val resolvedCardDesc = if (item.description.isNotBlank()) {
                item.description
            } else if (effectiveStatus == ModuleCardStatus.CORRUPT) {
                stringResource(
                    if (effectiveCanRepairCorrupt) {
                        R.string.modules_corrupt_desc_repairable
                    } else {
                        R.string.modules_corrupt_desc_removable
                    },
                )
            } else {
                ""
            }
            if (resolvedCardDesc.isNotBlank()) {
                Text(
                    text = resolvedCardDesc,
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            }

            if (showTechnicalDetails && item.supportedExtensions.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    item.supportedExtensions.forEach { ext ->
                        val cleanExt = if (ext.startsWith(".")) ext else ".$ext"
                        Surface(
                            shape = PkgStudioShapes.small,
                            color = scheme.surfaceContainerHighest,
                            contentColor = scheme.onSurface,
                            border = BorderStroke(1.dp, scheme.outlineVariant),
                        ) {
                            Text(
                                text = cleanExt.lowercase(Locale.ROOT),
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }

            if (item.isBusy) {
                Surface(
                    shape = PkgStudioShapes.medium,
                    color = scheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            ContainedLoadingIndicator(modifier = Modifier.size(20.dp))
                            val pctText = item.downloadProgress?.let {
                                val pct = (it.coerceIn(0f, 1f) * 100f).roundToInt().coerceIn(0, 100)
                                stringResource(R.string.modules_downloading_pct, pct)
                            } ?: stringResource(R.string.modules_verifying_installing)
                            Text(
                                text = pctText,
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        ExpressiveWavyProgress(
                            progress = item.downloadProgress,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (item.downloadProgress != null) {
                            OutlinedButton(
                                onClick = if (effectiveStatus == ModuleCardStatus.CORRUPT) onRepairCorruptModule else onInstallOrUpdate,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(stringResource(R.string.action_cancel))
                            }
                        }
                    }
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                when (effectiveStatus) {
                    ModuleCardStatus.INCLUDED -> {
                        val openInteraction = remember { MutableInteractionSource() }
                        Button(
                            onClick = onOpenModule,
                            enabled = !item.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            interactionSource = openInteraction,
                            modifier = Modifier.expressivePressScale(openInteraction, enabled = !item.isBusy),
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                            Text(stringResource(R.string.modules_action_open))
                        }
                    }

                    ModuleCardStatus.AVAILABLE -> {
                        val installInteraction = remember { MutableInteractionSource() }
                        Button(
                            onClick = onInstallOrUpdate,
                            enabled = !item.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            interactionSource = installInteraction,
                            modifier = Modifier.expressivePressScale(installInteraction, enabled = !item.isBusy),
                        ) {
                            Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                            Text(stringResource(if (item.requiresHostUpdate) R.string.app_update_title else R.string.modules_action_install))
                        }
                    }

                    ModuleCardStatus.INSTALLED -> {
                        val openInteraction = remember { MutableInteractionSource() }
                        Button(
                            onClick = onOpenModule,
                            enabled = !item.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            interactionSource = openInteraction,
                            modifier = Modifier.expressivePressScale(openInteraction, enabled = !item.isBusy),
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                            Text(stringResource(R.string.modules_action_open))
                        }
                        OutlinedButton(
                            onClick = onDisableModule,
                            enabled = !item.isBusy,
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(Icons.Rounded.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                            Text(stringResource(R.string.modules_action_disable))
                        }
                        OutlinedButton(
                            onClick = onUninstallModule,
                            enabled = !item.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
                        ) {
                            Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                            Text(stringResource(R.string.modules_action_uninstall))
                        }
                    }

                    ModuleCardStatus.UPDATE_AVAILABLE -> {
                        val openInteraction = remember { MutableInteractionSource() }
                        Button(
                            onClick = onOpenModule,
                            enabled = !item.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            interactionSource = openInteraction,
                            modifier = Modifier.expressivePressScale(openInteraction, enabled = !item.isBusy),
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                            Text(stringResource(R.string.modules_action_open))
                        }
                        FilledTonalButton(
                            onClick = onInstallOrUpdate,
                            enabled = !item.isBusy,
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(Icons.Rounded.SystemUpdateAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                            Text(stringResource(if (item.requiresHostUpdate) R.string.app_update_title else R.string.modules_action_update))
                        }
                        OutlinedButton(
                            onClick = onDisableModule,
                            enabled = !item.isBusy,
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(Icons.Rounded.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                            Text(stringResource(R.string.modules_action_disable))
                        }
                        OutlinedButton(
                            onClick = onUninstallModule,
                            enabled = !item.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
                        ) {
                            Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                            Text(stringResource(R.string.modules_action_uninstall))
                        }
                    }

                    ModuleCardStatus.DISABLED -> {
                        val enableInteraction = remember { MutableInteractionSource() }
                        Button(
                            onClick = onEnableModule,
                            enabled = !item.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            interactionSource = enableInteraction,
                            modifier = Modifier.expressivePressScale(enableInteraction, enabled = !item.isBusy),
                        ) {
                            Icon(Icons.Rounded.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                            Text(stringResource(R.string.modules_action_enable))
                        }
                        if (effectiveHasUpdateWhileDisabled) {
                            FilledTonalButton(
                                onClick = onInstallOrUpdate,
                                enabled = !item.isBusy,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(Icons.Rounded.SystemUpdateAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(MdSpacing.xs))
                                Text(stringResource(if (item.requiresHostUpdate) R.string.app_update_title else R.string.modules_action_update))
                            }
                        }
                        OutlinedButton(
                            onClick = onUninstallModule,
                            enabled = !item.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
                        ) {
                            Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                            Text(stringResource(R.string.modules_action_uninstall))
                        }
                    }

                    ModuleCardStatus.CORRUPT -> {
                        if (effectiveCanRepairCorrupt) {
                            val repairInteraction = remember { MutableInteractionSource() }
                            Button(
                                onClick = onRepairCorruptModule,
                                enabled = !item.isBusy,
                                shapes = ButtonDefaults.shapes(),
                                interactionSource = repairInteraction,
                                modifier = Modifier.expressivePressScale(repairInteraction, enabled = !item.isBusy),
                            ) {
                                Icon(Icons.Rounded.Build, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(MdSpacing.xs))
                                Text(stringResource(R.string.modules_action_repair))
                            }
                        }
                        OutlinedButton(
                            onClick = onRemoveCorruptModule,
                            enabled = !item.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
                        ) {
                            Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                            Text(stringResource(R.string.modules_action_remove_corrupt))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun WmanInstalledAppCard(
    shortcutEnabled: Boolean,
    onToggleShortcut: () -> Unit,
    onLaunchWman: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Card(
        modifier = modifier
            .fillMaxWidth()
            .expressiveContentSize(),
        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
        colors = CardDefaults.cardColors(
            containerColor = CellDroidCardTokens.cardFill(),
            contentColor = scheme.onSurface,
        ),
        border = CellDroidCardTokens.cardBorder(),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                val isDark = CellDroidCardTokens.isDarkSurface()
                Surface(
                    shape = PkgStudioExpressiveShapes.slanted(),
                    color = scheme.surfaceContainerHighest,
                    border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.55f)),
                    modifier = Modifier.size(48.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Image(
                            painter = painterResource(
                                if (isDark) R.drawable.ic_wmandroid_symbol_dark else R.drawable.ic_wmandroid_symbol_light,
                            ),
                            contentDescription = null,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.wman_shortcut_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = stringResource(R.string.wman_card_meta),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
                Surface(
                    shape = PkgStudioShapes.small,
                    color = if (shortcutEnabled) scheme.primaryContainer else scheme.secondaryContainer,
                    contentColor = if (shortcutEnabled) scheme.onPrimaryContainer else scheme.onSecondaryContainer,
                ) {
                    Text(
                        text = if (shortcutEnabled) {
                            stringResource(R.string.wman_badge_on_home)
                        } else {
                            stringResource(R.string.wman_badge_detected)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = MdSpacing.sm, vertical = MdSpacing.xs),
                    )
                }
            }
            Text(
                text = stringResource(R.string.wman_card_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                if (!shortcutEnabled) {
                    Button(
                        onClick = onToggleShortcut,
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(MdSpacing.xs))
                        Text(stringResource(R.string.wman_action_add_home))
                    }
                } else {
                    Button(
                        onClick = onLaunchWman,
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(MdSpacing.xs))
                        Text(stringResource(R.string.modules_action_open))
                    }
                    OutlinedButton(
                        onClick = onToggleShortcut,
                        shapes = ButtonDefaults.shapes(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
                    ) {
                        Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(MdSpacing.xs))
                        Text(stringResource(R.string.wman_action_remove_shortcut))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun PrivateCatalogTokenDialog(
    visible: Boolean,
    hasConfiguredToken: Boolean,
    onDismiss: () -> Unit,
    onSaveToken: (String) -> Unit,
) {
    var tokenText by rememberSaveable { mutableStateOf("") }
    var showRawToken by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(visible) {
        if (!visible) {
            tokenText = ""
            showRawToken = false
        }
    }

    CellDroidAnimatedDialog(
        visible = visible,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.modules_private_token)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                Text(
                    text = stringResource(R.string.modules_token_dialog_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (hasConfiguredToken) {
                    Text(
                        text = stringResource(R.string.modules_token_already_saved),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                OutlinedTextField(
                    value = tokenText,
                    onValueChange = { tokenText = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.modules_token_label)) },
                    visualTransformation = if (showRawToken) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { showRawToken = !showRawToken }) {
                            Icon(
                                imageVector = if (showRawToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (showRawToken) {
                                    stringResource(R.string.modules_token_hide)
                                } else {
                                    stringResource(R.string.modules_token_show)
                                },
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (hasConfiguredToken) {
                    Spacer(Modifier.height(2.dp))
                    OutlinedButton(
                        onClick = { onSaveToken("") },
                        shapes = ButtonDefaults.shapes(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Text(stringResource(R.string.modules_token_remove))
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSaveToken(tokenText.trim()) },
                enabled = tokenText.isNotBlank(),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}
