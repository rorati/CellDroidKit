package dev.celldroid.kit.ui.navigation

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.createGraph
import androidx.navigation.navArgument
import dev.celldroid.api.CELLDROID_MODULE_API_VERSION
import dev.celldroid.api.ModuleScreenController
import dev.celldroid.core.crypto.UserKeyVaultStatus
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.di.AppContainer
import dev.celldroid.kit.model.AppLanguage
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.ModuleOrderRules
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.module.InstalledModuleRecord
import dev.celldroid.kit.service.CompactNotificationManager
import dev.celldroid.kit.service.PkgTaskService
import dev.celldroid.kit.service.SystemNotificationCategory
import dev.celldroid.kit.storage.CellDroidWorkspaceDirs
import dev.celldroid.kit.ui.components.CellDroidFloatingPillBar
import dev.celldroid.kit.ui.components.CellDroidModalOverlayHost
import dev.celldroid.kit.ui.components.CellDroidModalOverlayLayer
import dev.celldroid.kit.ui.components.CompactPushBannerQueue
import dev.celldroid.kit.ui.components.CompactPushBannerStack
import dev.celldroid.kit.ui.components.CompactPushState
import dev.celldroid.kit.ui.components.ConsoleBalloonAnchorScope
import dev.celldroid.kit.ui.components.ConsoleConfirmationBalloonOverlay
import dev.celldroid.kit.ui.components.ConsoleStatusBottomSheet
import dev.celldroid.kit.ui.components.ConsoleSwitcherSheet
import dev.celldroid.kit.ui.components.FloatingPillTabItem
import dev.celldroid.kit.ui.components.LocalConsoleBalloonAnchorScope
import dev.celldroid.kit.ui.components.LocalConsoleSelectorVisualState
import dev.celldroid.kit.ui.components.LocalModalOverlayHost
import dev.celldroid.kit.ui.components.StorageBrowserSheet
import dev.celldroid.kit.ui.components.StoragePickerMode
import dev.celldroid.kit.ui.components.SwipeDismissNotificationContainer
import dev.celldroid.kit.ui.components.TasksHistoryBottomSheet
import dev.celldroid.kit.ui.components.rememberConsoleSelectorVisualState
import dev.celldroid.kit.ui.components.sanitizeSelectedFileLabel
import dev.celldroid.kit.ui.i18n.CellDroidLocale
import dev.celldroid.kit.ui.modules.ModuleCardStatus
import dev.celldroid.kit.ui.modules.ModuleHostScreen
import dev.celldroid.kit.ui.modules.ModuleHubItemUi
import dev.celldroid.kit.ui.modules.ModulesHubUiState
import dev.celldroid.kit.ui.modules.ModulesScreen
import dev.celldroid.kit.ui.modules.ModulesScreenError
import dev.celldroid.kit.ui.modules.PrivateCatalogTokenDialog
import dev.celldroid.kit.ui.modules.resolveModuleIcon
import dev.celldroid.kit.ui.screens.connect.ConnectConsoleScreen
import dev.celldroid.kit.ui.screens.hub.HubEmbeddedApp
import dev.celldroid.kit.ui.screens.hub.HubHomeScreen
import dev.celldroid.kit.ui.screens.isotools.IsoToolsEvent
import dev.celldroid.kit.ui.screens.isotools.IsoToolsHostScreen
import dev.celldroid.kit.ui.screens.isotools.IsoToolsTab
import dev.celldroid.kit.ui.screens.onboarding.OnboardingScreen
import dev.celldroid.kit.ui.screens.performance.PerformanceScreen
import dev.celldroid.kit.ui.screens.pkgstudio.PkgPerformanceScreen
import dev.celldroid.kit.ui.screens.pkgstudio.PkgStudioEvent
import dev.celldroid.kit.ui.screens.pkgstudio.PkgStudioHostScreen
import dev.celldroid.kit.ui.screens.pkgstudio.PkgStudioTab
import dev.celldroid.kit.ui.screens.savetools.ROUTE_SAVE_TOOLS
import dev.celldroid.kit.ui.screens.settings.AboutScreen
import dev.celldroid.kit.ui.screens.settings.AppUpdateCheckStatus
import dev.celldroid.kit.ui.screens.settings.AppUpdateScreen
import dev.celldroid.kit.ui.screens.settings.AppUpdateUiState
import dev.celldroid.kit.ui.screens.settings.AppearanceSettingsScreen
import dev.celldroid.kit.ui.screens.settings.KeysSettingsScreen
import dev.celldroid.kit.ui.screens.settings.ModuleOrderEntry
import dev.celldroid.kit.ui.screens.settings.ModuleOrderSettingsScreen
import dev.celldroid.kit.ui.screens.settings.NotificationSettingsScreen
import dev.celldroid.kit.ui.screens.settings.SettingsScreen
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import dev.celldroid.kit.update.AppReleaseInfo
import dev.celldroid.kit.update.AppUpdateClient
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ROUTE_MAIN_TABS = "main_tabs"
private const val ROUTE_PKG_STUDIO = "pkg_studio"
private const val ROUTE_ISO_TOOLS = "iso_tools"
private const val ROUTE_MODULE_HOST = "module_host/{moduleId}?nonce={nonce}&uri={uri}"
private const val ROUTE_SETTINGS_APPEARANCE = "settings_appearance"
private const val ROUTE_SETTINGS_NOTIFICATIONS = "settings_notifications"
private const val ROUTE_SETTINGS_MODULE_ORDER = "settings_module_order"
private const val ROUTE_SETTINGS_PERFORMANCE = "settings_performance"
private const val ROUTE_SETTINGS_KEYS = "settings_keys"
private const val ROUTE_SETTINGS_ABOUT = "settings_about"
private const val ROUTE_APP_UPDATE = "app_update"
private const val PKG_STUDIO_BUILTIN_ID = ModuleOrderRules.BUILTIN_PKG_STUDIO_ID
private const val ISO_TOOLS_BUILTIN_ID = ModuleOrderRules.BUILTIN_ISO_TOOLS_ID
private const val ROUTE_DEBUG_PERFORMANCE = "debug_performance"

private sealed interface ConnectTarget {
    data object New : ConnectTarget
    data class Edit(val profile: ConsoleProfile) : ConnectTarget
}

private enum class TopTab(
    val id: String,
    @StringRes val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
) {
    TOOLS("tools", R.string.nav_tools, Icons.Rounded.Build, Icons.Outlined.Build),
    MODULES("modules", R.string.nav_modules, Icons.Rounded.Extension, Icons.Outlined.Extension),
    SETTINGS("settings", R.string.nav_settings, Icons.Rounded.Settings, Icons.Outlined.Settings),
}

private enum class HubPickerTarget {
    LOCAL_CDK,
    DEFAULT_OUTPUT_DIR,
    BROWSE_OUTPUT_DIR,
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Stable
private class NavGraphLiveState(
    initialPreferences: AppPreferences,
    initialConsoleState: ConsoleConnectionState,
    initialKeyVaultStatus: UserKeyVaultStatus,
    initialModulesHubState: ModulesHubUiState,
    initialAppUpdateState: AppUpdateUiState,
    initialMotionScheme: MotionScheme,
    val pagerState: PagerState,
    val hasSubScreenState: State<Boolean>,
) {
    var preferences by mutableStateOf(initialPreferences)
    var installedModules by mutableStateOf<List<InstalledModuleRecord>>(emptyList())
    var localeTag by mutableStateOf("pt-BR")
    var consoleState by mutableStateOf(initialConsoleState)
    var keyVaultStatus by mutableStateOf(initialKeyVaultStatus)
    var isWideScreen by mutableStateOf(false)
    var hubBeyondViewportCount by mutableIntStateOf(0)
    var overlaysClear by mutableStateOf(true)
    var hubInstalledModules by mutableStateOf<List<ModuleHubItemUi>>(emptyList())
    var orderedModuleEntries by mutableStateOf<List<ModuleOrderEntry>>(emptyList())
    var isWmanInstalled by mutableStateOf(false)
    var availableAppUpdateVersion by mutableStateOf<String?>(null)
    var engineLabel by mutableStateOf("")
    var modulesHubState by mutableStateOf(initialModulesHubState)
    var hasAllFilesAccess by mutableStateOf(false)
    var privateTokenConfigured by mutableStateOf(false)
    var hardwareSummary by mutableStateOf("")
    var appUpdateState by mutableStateOf(initialAppUpdateState)
    var reducedMotion by mutableStateOf(false)
    var motionScheme by mutableStateOf(initialMotionScheme)

    var onSelectTab: (TopTab) -> Unit = {}
    var onNavigateSingleTop: (String) -> Unit = {}
    var onHandleConsoleChipClick: () -> Unit = {}
    var onOpenModuleHost: (String) -> Unit = {}
    var onOpenTasksPanel: () -> Unit = {}
    var onLaunchWmanApp: () -> Unit = {}
    var onRefreshModulesCatalog: (Boolean) -> Unit = {}
    var onStartFilePicker: (HubPickerTarget) -> Unit = {}
    var onStartSystemCdkPicker: () -> Unit = {}
    var onInstallOrUpdateCatalogModule: (String) -> Unit = {}
    var onUninstallModule: (String) -> Unit = {}
    var onRemoveCorruptModule: (String) -> Unit = {}
    var onRepairCorruptModule: (String) -> Unit = {}
    var onDisableModule: (String) -> Unit = {}
    var onEnableModule: (String) -> Unit = {}
    var onDismissCatalogError: () -> Unit = {}
    var onDismissOperationError: () -> Unit = {}
    var onDismissCatalogStatus: () -> Unit = {}
    var onShowSnackbar: (String) -> Unit = {}
    var onRequestDirectStorageAccess: () -> Unit = {}
    var onUpdateOutputRootDir: (String) -> Unit = {}
    var onShowDebugTokenDialog: () -> Unit = {}
    var onLanguageChange: (AppLanguage) -> Unit = {}
    var onEnsureNotificationPermissionIfNeeded: () -> Unit = {}
    var onShowCompactPush: (String, String, Boolean) -> Unit = { _, _, _ -> }
    var onReplayOnboarding: () -> Unit = {}
    var onCheckForAppUpdates: (Boolean) -> Unit = {}
    var onCancelAppUpdate: () -> Unit = {}
    var onDownloadAppUpdate: (AppReleaseInfo) -> Unit = {}
    var onInstallDownloadedApk: (File) -> Unit = {}
    var onShareOutputFile: (String) -> Unit = {}
    var onResolveModuleDisplayStrings: (InstalledModuleRecord) -> Pair<String, String> = { it.manifest.id to "" }
    var onSafePopBackStack: () -> Unit = {}
}

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalMaterial3WindowSizeClassApi::class,
)
@Composable
fun PkgStudioNavGraph(
    container: AppContainer,
    pendingExternalUri: StateFlow<Uri?>,
    onConsumeExternalUri: () -> Unit,
    onRequestLegacyStorage: (Array<String>) -> Unit,
    isLaunchSplashVisible: Boolean = false,
) {
    val context = LocalContext.current
    val activity = context as? ComponentActivity
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    val isWideScreen = activity != null &&
        calculateWindowSizeClass(activity).widthSizeClass != WindowWidthSizeClass.Compact

    val preferences by container.preferencesStore.preferences.collectAsStateWithLifecycle()
    val installedModules by container.cdkModuleRegistry.installedModules.collectAsStateWithLifecycle()
    val corruptModules by container.cdkModuleRegistry.corruptModules.collectAsStateWithLifecycle()
    val registryDisabledIds by container.cdkModuleRegistry.disabledModuleIds.collectAsStateWithLifecycle()
    val isDisabledStateReady by container.cdkModuleRegistry.isDisabledStateReady.collectAsStateWithLifecycle()
    val catalogState by container.modulesCatalogStateHolder.state.collectAsStateWithLifecycle()
    val localeTag by container.localeTag.collectAsStateWithLifecycle()
    val consoleState by container.consoleConnectionManager.state.collectAsStateWithLifecycle()
    val keyVaultStatus by container.userKeyVault.statusFlow.collectAsStateWithLifecycle()

    var onboardingCompleted by rememberSaveable { mutableStateOf(container.initialOnboardingCompleted) }
    var replayOnboarding by rememberSaveable { mutableStateOf(false) }
    val showOnboarding = !onboardingCompleted || replayOnboarding
    var isNavHostMounted by remember { mutableStateOf(false) }
    var hasAllFilesAccess by remember { mutableStateOf(container.storageAccessManager.hasAllFilesAccess()) }
    var connectTargetKey by rememberSaveable { mutableStateOf<String?>(null) }
    var lastConnectTargetKey by rememberSaveable { mutableStateOf<String?>(null) }
    if (connectTargetKey != null) {
        lastConnectTargetKey = connectTargetKey
    }
    fun resolveConnectTarget(key: String?): ConnectTarget? = when {
        key == "NEW" -> ConnectTarget.New
        key?.startsWith("EDIT:") == true -> {
            val id = key.removePrefix("EDIT:")
            preferences.consoles.firstOrNull { it.id == id }?.let { ConnectTarget.Edit(it) }
        }
        else -> null
    }
    val isConnectOpen = resolveConnectTarget(connectTargetKey) != null
    val lastConnectTarget = resolveConnectTarget(lastConnectTargetKey)
    var showConsoleSwitcher by rememberSaveable { mutableStateOf(false) }
    var showConsoleStatusSheet by rememberSaveable { mutableStateOf(false) }
    var showTasksSheet by rememberSaveable { mutableStateOf(false) }
    container.isTasksPanelOpen = showTasksSheet
    LaunchedEffect(container) {
        if (container.consumePendingOpenTasksPanel()) {
            showTasksSheet = true
        }
        container.openTasksPanelRequests.collect {
            container.consumePendingOpenTasksPanel()
            showTasksSheet = true
        }
    }
    var retainedConnectedSnapshot by remember { mutableStateOf<ConsoleConnectionState.Connected?>(null) }
    if (consoleState is ConsoleConnectionState.Connected) {
        retainedConnectedSnapshot = consoleState as ConsoleConnectionState.Connected
    } else if (!showConsoleStatusSheet) {
        retainedConnectedSnapshot = null
    }
    DisposableEffect(showConsoleStatusSheet) {
        container.consoleConnectionManager.setStatusSheetOpen(showConsoleStatusSheet)
        onDispose {
            container.consoleConnectionManager.setStatusSheetOpen(false)
        }
    }

    fun handleConsoleChipClick() {
        when {
            consoleState is ConsoleConnectionState.Connected -> showConsoleStatusSheet = true
            preferences.consoles.isEmpty() -> connectTargetKey = "NEW"
            else -> showConsoleSwitcher = true
        }
    }

    LaunchedEffect(preferences.onboardingCompleted) {
        if (preferences.onboardingCompleted) {
            onboardingCompleted = true
            container.syncOnboardingFromPreferences(true)
        }
    }

    val navController = rememberNavController()
    val currentRouteState = remember(navController) {
        mutableStateOf(navController.currentDestination?.route)
    }
    container.activeRoute = currentRouteState.value
    val hasSubScreenState = remember(navController) {
        val route = navController.currentDestination?.route
        mutableStateOf(route != null && route != ROUTE_MAIN_TABS)
    }
    val isNavReady = !showOnboarding && isNavHostMounted && currentRouteState.value != null
    fun canNavigate(): Boolean =
        !showOnboarding && isNavHostMounted && currentRouteState.value != null &&
            runCatching { navController.graph }.isSuccess
    DisposableEffect(navController, container) {
        val listener = NavController.OnDestinationChangedListener { _, destination, arguments ->
            currentRouteState.value = destination.route
            container.activeRoute = destination.route
            container.activeModuleId = if (destination.route == ROUTE_MODULE_HOST) {
                arguments?.getString("moduleId")
            } else {
                null
            }
            val isSub = destination.route != null && destination.route != ROUTE_MAIN_TABS
            if (hasSubScreenState.value != isSub) {
                hasSubScreenState.value = isSub
            }
        }
        navController.addOnDestinationChangedListener(listener)
        onDispose {
            navController.removeOnDestinationChangedListener(listener)
            container.activeRoute = null
            container.activeModuleId = null
            container.isTasksPanelOpen = false
        }
    }
    val modalOverlayHost = remember { CellDroidModalOverlayHost() }

    val pagerState = rememberPagerState(
        initialPage = TopTab.TOOLS.ordinal,
        pageCount = { TopTab.entries.size },
    )
    var hubBeyondViewportCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        withFrameNanos {}
        withFrameNanos {}
        hubBeyondViewportCount = 2
    }
    val activeTabIndex by remember {
        derivedStateOf { pagerState.targetPage.coerceIn(0, TopTab.entries.lastIndex) }
    }
    var moduleLaunchNonce by rememberSaveable { mutableIntStateOf(0) }

    var isWmanInstalled by remember { mutableStateOf(container.webmanBridge.isWmanInstalled()) }

    var pushBanners by remember { mutableStateOf<List<CompactPushState>>(emptyList()) }
    val pushQueue = remember {
        CompactPushBannerQueue { updated -> pushBanners = updated }
    }
    var pushBannerPaused by remember { mutableStateOf(false) }

    val catalogDocument = catalogState.catalogDocument
    val isRefreshingCatalog = catalogState.isRefreshingCatalog
    val isCatalogOfflineCopy = catalogState.isCatalogOfflineCopy
    val hasLoadedInitialModules = catalogState.hasLoadedInitialModules
    val highlightUpdateIds = catalogState.highlightUpdateIds
    val effectiveDisabledIds = if (isDisabledStateReady) registryDisabledIds else preferences.disabledModuleIds
    var privateTokenConfigured by remember { mutableStateOf(!container.readCatalogToken().isNullOrBlank()) }
    var showDebugTokenDialog by rememberSaveable { mutableStateOf(false) }

    val cancelModules = remember { mutableMapOf<String, java.util.concurrent.atomic.AtomicBoolean>() }
    val cancelApk = remember { java.util.concurrent.atomic.AtomicBoolean() }
    var moduleDownloadProgress by remember { mutableStateOf<Map<String, Float>>(emptyMap()) }
    var busyModuleIds by remember { mutableStateOf(setOf<String>()) }

    var appUpdateState by remember { mutableStateOf(AppUpdateUiState()) }
    var hasAutoCheckedAppUpdate by rememberSaveable { mutableStateOf(false) }

    var activePickerTarget by remember { mutableStateOf<HubPickerTarget?>(null) }
    var storageBrowserMode by remember { mutableStateOf<StoragePickerMode?>(null) }
    var storageBrowserInitialDir by remember { mutableStateOf<File?>(null) }
    var resumeEpoch by remember { mutableIntStateOf(0) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    fun showSnackbar(message: String) {
        coroutineScope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                message = message,
                duration = SnackbarDuration.Short,
            )
        }
    }

    fun ensureNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                runCatching { notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
            }
        }
    }

    fun showCompactPush(
        title: String,
        body: String,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
        notifySystem: Boolean = false,
        category: SystemNotificationCategory = SystemNotificationCategory.GENERAL,
        dedupKey: String? = null,
    ) {
        pushQueue.enqueue(
            CompactPushState(
                title = title,
                body = body,
                actionLabel = actionLabel,
                onAction = onAction,
                dedupKey = dedupKey,
            ),
        )
        if (notifySystem) {
            container.compactNotificationManager.notifySystem(
                title = title,
                body = body,
                category = category,
                silent = preferences.silentCompletionNotifications,
                enabled = preferences.completionNotificationsEnabled,
            )
        }
    }

    val frontPushId = pushBanners.firstOrNull()?.id
    LaunchedEffect(frontPushId) {
        pushBannerPaused = false
    }

    val hasActivePushBanners = pushBanners.isNotEmpty()
    LaunchedEffect(hasActivePushBanners) {
        if (!hasActivePushBanners) return@LaunchedEffect
        val tickMs = 80L
        var lastMark = SystemClock.elapsedRealtime()
        while (pushQueue.items.isNotEmpty()) {
            delay(tickMs)
            val now = SystemClock.elapsedRealtime()
            val dt = (now - lastMark).coerceIn(1L, 250L)
            lastMark = now
            pushQueue.tick(elapsedMs = dt, frontPaused = pushBannerPaused)
        }
    }

    var lastObservedRoute by remember { mutableStateOf(currentRouteState.value) }
    LaunchedEffect(currentRouteState.value) {
        val route = currentRouteState.value
        if (route != lastObservedRoute) {
            lastObservedRoute = route
            pushQueue.clearAll()
        }
    }

    var skipInitialFinishedTask by remember { mutableStateOf(true) }
    var lastNotifiedTaskId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        container.taskCoordinator.lastFinishedTask.collect { finished ->
            if (skipInitialFinishedTask) {
                skipInitialFinishedTask = false
                lastNotifiedTaskId = finished?.id
                return@collect
            }
            if (finished == null || finished.id == lastNotifiedTaskId) return@collect
            lastNotifiedTaskId = finished.id
            if (container.pkgStudioController.isTaskHandledByController(finished.id)) return@collect
            if (container.isoToolsController.isTaskHandledByController(finished.id)) return@collect
            when (finished.state) {
                PkgTaskState.COMPLETED,
                PkgTaskState.FAILED,
                PkgTaskState.CANCELLED,
                -> {
                    val cleanBody = when (finished.state) {
                        PkgTaskState.FAILED -> PkgTaskService.sanitizeTaskNotificationText(finished.detail)
                        else -> PkgTaskService.sanitizeLeafItemName(finished.detail)
                    }.ifBlank { finished.state.label }
                    showCompactPush(
                        title = finished.title,
                        body = cleanBody,
                        notifySystem = false,
                        category = SystemNotificationCategory.GENERAL,
                        dedupKey = "task_finished_${finished.id}",
                    )
                }
                else -> Unit
            }
        }
    }

    fun navigateSingleTop(route: String) {
        if (!canNavigate()) return
        navController.navigate(route) {
            launchSingleTop = true
        }
    }

    LaunchedEffect(container.pkgStudioController) {
        container.pkgStudioController.events.collect { event ->
            when (event) {
                is PkgStudioEvent.ShowSnackbar -> showSnackbar(event.message)
                is PkgStudioEvent.ShowPush -> showCompactPush(
                    title = event.title,
                    body = event.body,
                    actionLabel = if (event.inspectFile != null) {
                        context.getString(R.string.packer_inspect_result)
                    } else {
                        null
                    },
                    onAction = event.inspectFile?.let { file ->
                        {
                            container.pkgStudioController.openLocalPackage(file)
                            navigateSingleTop(ROUTE_PKG_STUDIO)
                        }
                    },
                    notifySystem = false,
                    category = SystemNotificationCategory.GENERAL,
                )
                is PkgStudioEvent.StartIntent -> {
                    runCatching { context.startActivity(event.intent) }.onFailure { err ->
                        val fallback = context.getString(R.string.error_share)
                        showSnackbar(if (BuildConfig.DEBUG) err.message?.takeIf { it.isNotBlank() } ?: fallback else fallback)
                    }
                }
            }
        }
    }

    LaunchedEffect(container.isoToolsController) {
        container.isoToolsController.events.collect { event ->
            when (event) {
                is IsoToolsEvent.ShowSnackbar -> showSnackbar(event.message)
                is IsoToolsEvent.ShowPush -> showCompactPush(
                    title = event.title,
                    body = event.body,
                    actionLabel = if (event.inspectFile != null) {
                        context.getString(R.string.packer_inspect_result)
                    } else {
                        null
                    },
                    onAction = event.inspectFile?.let { file ->
                        {
                            container.isoToolsController.openLocalIso(file)
                            navigateSingleTop(ROUTE_ISO_TOOLS)
                        }
                    },
                    notifySystem = false,
                    category = SystemNotificationCategory.GENERAL,
                )
                is IsoToolsEvent.StartIntent -> {
                    runCatching { context.startActivity(event.intent) }.onFailure { err ->
                        val fallback = context.getString(R.string.error_share)
                        showSnackbar(if (BuildConfig.DEBUG) err.message?.takeIf { it.isNotBlank() } ?: fallback else fallback)
                    }
                }
            }
        }
    }

    fun selectTab(tab: TopTab) {
        if (canNavigate() && navController.currentBackStackEntry?.destination?.route != ROUTE_MAIN_TABS) {
            navController.popBackStack(ROUTE_MAIN_TABS, inclusive = false)
        }
        coroutineScope.launch {
            if (reducedMotion) {
                pagerState.scrollToPage(tab.ordinal)
            } else {
                pagerState.animateScrollToPage(
                    page = tab.ordinal,
                    animationSpec = PkgStudioMotion.pagerSnapSpec(),
                )
            }
        }
    }

    val hasVisibleModalDialog = modalOverlayHost.entries.any { it.visible }
    val backgroundHiddenForA11y = isConnectOpen || hasVisibleModalDialog
    val overlaysClear = storageBrowserMode == null &&
        !showDebugTokenDialog &&
        !isConnectOpen &&
        !showConsoleSwitcher &&
        !showConsoleStatusSheet &&
        !showTasksSheet &&
        modalOverlayHost.entries.isEmpty()

    fun isModulesTabCurrentlyForeground(): Boolean {
        return AppContainer.isViewingModulesTabInForeground(
            isAppInForeground = container.isAppInForeground,
            activeRoute = currentRouteState.value,
            hasSubScreen = hasSubScreenState.value,
            currentTabOrdinal = pagerState.settledPage,
            modulesTabOrdinal = TopTab.MODULES.ordinal,
            isOnboardingVisible = showOnboarding,
            isConnectOverlayOpen = isConnectOpen,
            hasBlockingOverlay = !overlaysClear,
        )
    }

    fun emitPreferencesSaveFailureBanner(
        @StringRes resId: Int = R.string.preferences_save_failed,
        errorTitle: String? = null,
    ) {
        if (isModulesTabCurrentlyForeground()) {
            container.modulesCatalogStateHolder.setOperationErrorResource(resId)
        } else {
            val localizedCtx = CellDroidLocale.wrapContext(context)
            showCompactPush(
                title = errorTitle ?: localizedCtx.getString(R.string.app_name),
                body = localizedCtx.getString(resId),
                notifySystem = false,
                category = SystemNotificationCategory.GENERAL,
                dedupKey = "preferences_save_failed",
            )
        }
    }

    suspend fun persistPreferences(
        errorTitle: String? = null,
        block: suspend () -> Unit,
    ): Boolean {
        return runCatching {
            block()
        }.onFailure { err ->
            if (err is CancellationException) throw err
            emitPreferencesSaveFailureBanner(errorTitle = errorTitle)
        }.isSuccess
    }

    LaunchedEffect(container) {
        container.preferenceSaveErrorEvents.collect { resId ->
            emitPreferencesSaveFailureBanner(resId = resId)
        }
    }

    fun updateOutputRootDir(rawDir: String) {
        val clean = rawDir.trim().ifEmpty { CellDroidWorkspaceDirs.defaultRootDir().absolutePath }
        coroutineScope.launch {
            val saved = persistPreferences {
                container.preferencesStore.updatePreferences { it.copy(defaultOutputDir = clean) }
            }
            if (saved && container.storageAccessManager.hasAllFilesAccess()) {
                withContext(Dispatchers.IO) {
                    CellDroidWorkspaceDirs.ensureWorkspaceStructure(File(clean))
                }
            }
        }
    }

    fun resolveModuleDisplayStrings(record: InstalledModuleRecord): Pair<String, String> {
        val activeLocaleTag = container.localeTag.value
        val localized = container.cdkModuleRegistry.readModuleStrings(record.manifest.id, activeLocaleTag)
        val title = localized[record.manifest.displayNameKey]?.takeIf { it.isNotBlank() }
            ?: record.manifest.displayNameKey.takeIf { it.isNotBlank() && !it.contains('.') }
            ?: record.manifest.id
        val description = localized[record.manifest.descriptionKey]?.takeIf { it.isNotBlank() }
            ?: record.manifest.descriptionKey
        return title to description
    }

    fun isModuleDisabledLive(moduleId: String): Boolean {
        val liveDisabledIds = if (container.cdkModuleRegistry.isDisabledStateReady.value) {
            container.cdkModuleRegistry.disabledModuleIds.value
        } else {
            container.preferencesStore.preferences.value.disabledModuleIds
        }
        return moduleId in liveDisabledIds || container.cdkModuleRegistry.isDisabled(moduleId)
    }

    fun navigateToModuleHost(moduleId: String, launchUri: String?) {
        val isCorruptLive = container.cdkModuleRegistry.corruptModules.value.any { it.moduleId == moduleId }
        if (isCorruptLive) {
            val label = catalogDocument?.modules?.firstOrNull { it.id == moduleId }
                ?.labelsFor(container.localeTag.value)?.get("title")
                ?: moduleId
            if (isModulesTabCurrentlyForeground()) {
                container.modulesCatalogStateHolder.setOperationErrorResource(R.string.modules_corrupt_desc_removable)
            } else {
                showCompactPush(
                    title = label,
                    body = context.getString(R.string.modules_corrupt_desc_removable),
                    notifySystem = false,
                    dedupKey = "module_state_$moduleId",
                )
            }
            return
        }
        if (moduleId in container.cdkModuleRegistry.disabledModuleIds.value || isModuleDisabledLive(moduleId)) {
            val label = container.cdkModuleRegistry.installedModules.value
                .firstOrNull { it.manifest.id == moduleId }
                ?.let { resolveModuleDisplayStrings(it).first }
                ?: moduleId
            showCompactPush(
                title = label,
                body = context.getString(R.string.modules_disabled_msg, label),
                notifySystem = false,
                dedupKey = "module_state_$moduleId",
            )
            return
        }
        if (!canNavigate()) return
        val replacingExisting = navController.currentBackStackEntry?.destination?.route == ROUTE_MODULE_HOST
        val nonce = moduleLaunchNonce++
        val targetRoute = "module_host/${Uri.encode(moduleId)}?nonce=$nonce&uri=${Uri.encode(launchUri.orEmpty())}"
        navController.navigate(targetRoute) {
            launchSingleTop = true
            if (replacingExisting) {
                popUpTo(ROUTE_MODULE_HOST) { inclusive = true }
            }
        }
    }

    fun openModuleHost(moduleId: String, launchUri: String? = null) {
        if (moduleId == PKG_STUDIO_BUILTIN_ID) {
            container.pkgStudioController.selectTab(PkgStudioTab.OPEN)
            navigateSingleTop(ROUTE_PKG_STUDIO)
            return
        }
        if (moduleId == ISO_TOOLS_BUILTIN_ID) {
            container.isoToolsController.selectTab(IsoToolsTab.OPEN)
            navigateSingleTop(ROUTE_ISO_TOOLS)
            return
        }
        if (container.saveToolsFeature.isIncluded && moduleId == container.saveToolsFeature.builtInModuleId) {
            container.saveToolsFeature.resetToOpenTab()
            navigateSingleTop(container.saveToolsFeature.route)
            return
        }
        if (!container.cdkModuleRegistry.isDisabledStateReady.value) {
            coroutineScope.launch {
                if (!container.awaitDisabledStateReadyOrLoadError()) {
                    emitPreferencesSaveFailureBanner()
                    return@launch
                }
                navigateToModuleHost(moduleId, launchUri)
            }
            return
        }
        navigateToModuleHost(moduleId, launchUri)
    }

    fun handleBannerOpenModule(moduleId: String) {
        AppContainer.dispatchModuleBannerOpenAction(
            moduleId = moduleId,
            isDisabledStateReadyLive = { container.cdkModuleRegistry.isDisabledStateReady.value },
            liveRegistryDisabledIds = { container.cdkModuleRegistry.disabledModuleIds.value },
            liveFallbackPrefsDisabledIds = { container.preferencesStore.preferences.value.disabledModuleIds },
            liveCorruptModuleIds = { container.cdkModuleRegistry.corruptModules.value.map { it.moduleId }.toSet() },
            onOpenModuleHost = { id -> openModuleHost(id) },
            onBlockedModule = { id -> navigateToModuleHost(id, null) },
        )
    }

    fun refreshModulesCatalog(force: Boolean) {
        container.modulesCatalogStateHolder.refreshCatalog(force)
    }

    fun onModuleInstalled(record: InstalledModuleRecord) {
        val (title, _) = resolveModuleDisplayStrings(record)
        val msg = context.getString(R.string.cdk_imported, title)
        container.modulesCatalogStateHolder.setOperationError(null)
        pushQueue.items
            .filter {
                it.dedupKey == "module_err_${record.manifest.id}" ||
                    it.dedupKey == "module_import_err"
            }
            .forEach { pushQueue.dismiss(it.id) }
        val remainDisabled = isModuleDisabledLive(record.manifest.id)
        if (remainDisabled) {
            container.cdkModuleRegistry.disableModule(record.manifest.id)
        }
        container.modulesCatalogStateHolder.pruneInMemoryNotifiedForModule(
            moduleId = record.manifest.id,
            maxVersionCode = record.manifest.versionCode,
        )
        coroutineScope.launch {
            persistPreferences(errorTitle = title) {
                container.preferencesStore.updatePreferences { prefs ->
                    val prunedNotified = prefs.notifiedModuleUpdates.filterNot { marker ->
                        val markerId = marker.substringBeforeLast(':')
                        val markerVer = marker.substringAfterLast(':').toIntOrNull()
                        markerId == record.manifest.id &&
                            (markerVer == null || markerVer <= record.manifest.versionCode)
                    }.toSet()
                    prefs.copy(
                        moduleOrder = ModuleOrderRules.appendIfCustomized(prefs.moduleOrder, record.manifest.id),
                        notifiedModuleUpdates = prunedNotified,
                    )
                }
            }
        }
        showCompactPush(
            title = title,
            body = msg,
            actionLabel = if (remainDisabled) null else context.getString(R.string.push_open_action),
            onAction = if (remainDisabled) {
                null
            } else {
                { handleBannerOpenModule(record.manifest.id) }
            },
            notifySystem = false,
            dedupKey = "module_state_${record.manifest.id}",
        )
    }

    fun installOrUpdateCatalogModule(moduleId: String) {
        cancelModules[moduleId]?.let { it.set(true); return }
        val entry = catalogDocument?.modules?.firstOrNull { it.id == moduleId } ?: return
        if (entry.minApiVersion > dev.celldroid.api.CELLDROID_MODULE_API_VERSION) {
            navigateSingleTop(ROUTE_APP_UPDATE)
            return
        }
        val initialTitle = container.cdkModuleRegistry.installedModules.value
            .firstOrNull { it.manifest.id == entry.id }
            ?.let { resolveModuleDisplayStrings(it).first }
            ?: entry.labelsFor(container.localeTag.value)["title"]
            ?: entry.id
        val liveCorruptInitial = container.cdkModuleRegistry.corruptModules.value
            .firstOrNull { it.moduleId == entry.id }
        if (liveCorruptInitial != null) {
            val ceiling = liveCorruptInitial.highestVerifiedVersionCode
            if (ceiling == null || entry.versionCode < ceiling) {
                container.modulesCatalogStateHolder.setOperationErrorResource(
                    R.string.modules_corrupt_repair_blocked,
                    initialTitle,
                )
                if (!isModulesTabCurrentlyForeground()) {
                    showCompactPush(
                        title = initialTitle,
                        body = context.getString(R.string.modules_corrupt_repair_blocked, initialTitle),
                        notifySystem = false,
                        category = SystemNotificationCategory.GENERAL,
                        dedupKey = "module_err_${entry.id}",
                    )
                }
                return
            }
        }
        if (moduleId in busyModuleIds) return
        coroutineScope.launch {
            busyModuleIds = busyModuleIds + moduleId
            val cancelled = java.util.concurrent.atomic.AtomicBoolean()
            cancelModules[moduleId] = cancelled
            moduleDownloadProgress = moduleDownloadProgress + (moduleId to 0f)
            container.modulesCatalogStateHolder.setOperationError(null)
            val outcome = withContext(Dispatchers.IO) {
                val stagingDir = File(context.cacheDir, "cdk_downloads").apply { mkdirs() }
                val tempArchive = File(stagingDir, "${entry.id}-${entry.versionCode}.cdk")
                try {
                    var lastPercent = -1
                    runCatching {
                        container.cdkCatalogClient.downloadModule(
                            entry = entry,
                            bearerToken = container.readCatalogToken(),
                            targetFile = tempArchive,
                        ) { received, total ->
                            if (cancelled.get()) throw CancellationException()
                            val percent = if (total > 0L) ((received * 100L) / total).toInt().coerceIn(0, 100) else -1
                            if (percent != lastPercent && percent >= 0) {
                                lastPercent = percent
                                coroutineScope.launch {
                                    if (cancelModules[moduleId] === cancelled) {
                                        moduleDownloadProgress = moduleDownloadProgress + (moduleId to (percent / 100f))
                                    }
                                }
                            }
                        }
                        if (cancelled.get()) throw CancellationException()
                        withContext(Dispatchers.Main.immediate) {
                            if (cancelled.get()) throw CancellationException()
                            cancelModules.remove(moduleId)
                            moduleDownloadProgress = moduleDownloadProgress - moduleId
                        }
                        if (!container.awaitDisabledStateReadyOrLoadError()) {
                            throw container.preferencesStore.loadError.value
                                ?: java.io.IOException("Preferences load error")
                        }
                        val liveCorruptNow = container.cdkModuleRegistry.corruptModules.value
                            .firstOrNull { it.moduleId == entry.id && it.rawDirName == entry.id }
                        val allowRepair = liveCorruptNow != null &&
                            liveCorruptNow.highestVerifiedVersionCode != null &&
                            entry.versionCode >= liveCorruptNow.highestVerifiedVersionCode
                        if (liveCorruptNow != null && !allowRepair) {
                            error("Corrupt repair blocked for ${entry.id}")
                        }
                        container.cdkModuleRegistry.install(
                            cdkFile = tempArchive,
                            expectedModuleId = entry.id,
                            expectedVersionCode = entry.versionCode,
                            allowRepairCorruptInstall = allowRepair,
                        )
                    }
                } finally {
                    if (tempArchive.exists()) tempArchive.delete()
                }
            }
            busyModuleIds = busyModuleIds - moduleId
            moduleDownloadProgress = moduleDownloadProgress - moduleId
            cancelModules.remove(moduleId)
            outcome.onSuccess(::onModuleInstalled).onFailure { err ->
                if (err is CancellationException) throw err
                val resolvedTitle = container.cdkModuleRegistry.installedModules.value
                    .firstOrNull { it.manifest.id == entry.id }
                    ?.let { resolveModuleDisplayStrings(it).first }
                    ?: entry.labelsFor(container.localeTag.value)["title"]
                    ?: entry.id
                val shouldShowBanner = container.modulesCatalogStateHolder.reportModuleInstallOrUpdateFailure(
                    moduleTitle = resolvedTitle,
                    isViewingModulesTabInForeground = isModulesTabCurrentlyForeground(),
                )
                if (shouldShowBanner) {
                    val msg = context.getString(R.string.cdk_download_failed, resolvedTitle)
                    showCompactPush(
                        title = resolvedTitle,
                        body = msg,
                        notifySystem = false,
                        category = SystemNotificationCategory.GENERAL,
                        dedupKey = "module_err_${entry.id}",
                    )
                } else {
                    AppContainer.dismissDuplicateModuleOperationBanners(pushQueue)
                }
            }
        }
    }

    fun importLocalCdkFile(file: File) {
        coroutineScope.launch {
            container.modulesCatalogStateHolder.setOperationError(null)
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    if (!container.awaitDisabledStateReadyOrLoadError()) {
                        throw container.preferencesStore.loadError.value
                            ?: java.io.IOException("Preferences load error")
                    }
                    container.cdkModuleRegistry.installFromFile(file)
                }
            }
            outcome.onSuccess(::onModuleInstalled).onFailure { err ->
                if (err is CancellationException) throw err
                val shouldShowBanner = container.modulesCatalogStateHolder.reportModuleImportFailure(
                    isViewingModulesTabInForeground = isModulesTabCurrentlyForeground(),
                )
                if (shouldShowBanner) {
                    val msg = context.getString(R.string.cdk_import_failed)
                    showCompactPush(
                        title = sanitizeSelectedFileLabel(file.name, "module.cdk"),
                        body = msg,
                        notifySystem = false,
                        category = SystemNotificationCategory.GENERAL,
                        dedupKey = "module_import_err",
                    )
                } else {
                    AppContainer.dismissDuplicateModuleOperationBanners(pushQueue)
                }
            }
        }
    }

    fun importCdkFromUri(uri: Uri, displayName: String) {
        coroutineScope.launch {
            container.modulesCatalogStateHolder.setOperationError(null)
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    if (!container.awaitDisabledStateReadyOrLoadError()) {
                        throw container.preferencesStore.loadError.value
                            ?: java.io.IOException("Preferences load error")
                    }
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        container.cdkModuleRegistry.installFromStream(stream, displayName)
                    } ?: error(context.getString(R.string.cdk_import_failed))
                }
            }
            outcome.onSuccess(::onModuleInstalled).onFailure { err ->
                if (err is CancellationException) throw err
                val shouldShowBanner = container.modulesCatalogStateHolder.reportModuleImportFailure(
                    isViewingModulesTabInForeground = isModulesTabCurrentlyForeground(),
                )
                if (shouldShowBanner) {
                    val msg = context.getString(R.string.cdk_import_failed)
                    showCompactPush(
                        title = sanitizeSelectedFileLabel(displayName, "module.cdk"),
                        body = msg,
                        notifySystem = false,
                        category = SystemNotificationCategory.GENERAL,
                        dedupKey = "module_import_err",
                    )
                } else {
                    AppContainer.dismissDuplicateModuleOperationBanners(pushQueue)
                }
            }
        }
    }

    fun removeModuleFromDisk(moduleId: String) {
        if (moduleId in busyModuleIds) return
        val label = installedModules.firstOrNull { it.manifest.id == moduleId }
            ?.let { resolveModuleDisplayStrings(it).first }
            ?: catalogDocument?.modules?.firstOrNull { it.id == moduleId }
                ?.labelsFor(container.localeTag.value)?.get("title")
            ?: moduleId
        coroutineScope.launch {
            busyModuleIds = busyModuleIds + moduleId
            val outcome = try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        if (!container.cdkModuleRegistry.uninstall(moduleId)) {
                            error("Failed to uninstall module $moduleId")
                        }
                    }
                }
            } finally {
                busyModuleIds = busyModuleIds - moduleId
            }
            outcome.onSuccess {
                val removedMsg = context.getString(R.string.cdk_removed, label)
                container.modulesCatalogStateHolder.setOperationError(null)
                container.modulesCatalogStateHolder.pruneInMemoryNotifiedForModule(moduleId)
                pushQueue.items
                    .filter { it.dedupKey == "module_err_$moduleId" }
                    .forEach { pushQueue.dismiss(it.id) }
                val saved = persistPreferences(errorTitle = label) {
                    container.preferencesStore.updatePreferences { prefs ->
                        prefs.copy(
                            moduleOrder = ModuleOrderRules.removeModuleId(prefs.moduleOrder, moduleId),
                            disabledModuleIds = prefs.disabledModuleIds - moduleId,
                            notifiedModuleUpdates = prefs.notifiedModuleUpdates.filterNot {
                                it.substringBeforeLast(':') == moduleId
                            }.toSet(),
                        )
                    }
                }
                if (saved) {
                    showCompactPush(
                        title = label,
                        body = removedMsg,
                        notifySystem = false,
                        category = SystemNotificationCategory.GENERAL,
                        dedupKey = "module_state_$moduleId",
                    )
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                container.modulesCatalogStateHolder.setOperationErrorResource(R.string.modules_uninstall_failed)
                if (!isModulesTabCurrentlyForeground()) {
                    showCompactPush(
                        title = label,
                        body = context.getString(R.string.modules_uninstall_failed),
                        notifySystem = false,
                        category = SystemNotificationCategory.GENERAL,
                        dedupKey = "module_err_$moduleId",
                    )
                } else {
                    AppContainer.dismissDuplicateModuleOperationBanners(pushQueue)
                }
            }
        }
    }

    fun uninstallModule(moduleId: String) {
        removeModuleFromDisk(moduleId)
    }

    fun removeCorruptModule(rawDirName: String) {
        if (rawDirName.isEmpty() || rawDirName in busyModuleIds) return
        val isExactValidId = rawDirName == rawDirName.trim() && dev.celldroid.runtime.ID_REGEX.matches(rawDirName)
        val label = if (isExactValidId) {
            installedModules.firstOrNull { it.manifest.id == rawDirName }
                ?.let { resolveModuleDisplayStrings(it).first }
                ?: catalogDocument?.modules?.firstOrNull { it.id == rawDirName }
                    ?.labelsFor(container.localeTag.value)?.get("title")
                ?: rawDirName
        } else {
            rawDirName.trim().ifEmpty { rawDirName }
        }
        coroutineScope.launch {
            busyModuleIds = busyModuleIds + rawDirName
            val outcome = try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        if (!container.cdkModuleRegistry.removeCorruptEntryExact(rawDirName)) {
                            error("Failed to remove corrupt entry $rawDirName")
                        }
                    }
                }
            } finally {
                busyModuleIds = busyModuleIds - rawDirName
            }
            outcome.onSuccess {
                val removedMsg = context.getString(R.string.cdk_removed, label)
                container.modulesCatalogStateHolder.setOperationError(null)
                if (isExactValidId) {
                    container.modulesCatalogStateHolder.pruneInMemoryNotifiedForModule(rawDirName)
                }
                pushQueue.items
                    .filter { it.dedupKey == "module_err_$rawDirName" }
                    .forEach { pushQueue.dismiss(it.id) }
                val saved = if (isExactValidId) {
                    persistPreferences(errorTitle = label) {
                        container.preferencesStore.updatePreferences { prefs ->
                            prefs.copy(
                                moduleOrder = ModuleOrderRules.removeModuleId(prefs.moduleOrder, rawDirName),
                                disabledModuleIds = prefs.disabledModuleIds - rawDirName,
                                notifiedModuleUpdates = prefs.notifiedModuleUpdates.filterNot {
                                    it.substringBeforeLast(':') == rawDirName
                                }.toSet(),
                            )
                        }
                    }
                } else {
                    true
                }
                if (saved) {
                    showCompactPush(
                        title = label,
                        body = removedMsg,
                        notifySystem = false,
                        category = SystemNotificationCategory.GENERAL,
                        dedupKey = "module_state_$rawDirName",
                    )
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                container.modulesCatalogStateHolder.setOperationErrorResource(R.string.modules_uninstall_failed)
                if (!isModulesTabCurrentlyForeground()) {
                    showCompactPush(
                        title = label,
                        body = context.getString(R.string.modules_uninstall_failed),
                        notifySystem = false,
                        category = SystemNotificationCategory.GENERAL,
                        dedupKey = "module_err_$rawDirName",
                    )
                } else {
                    AppContainer.dismissDuplicateModuleOperationBanners(pushQueue)
                }
            }
        }
    }

    fun isModuleRunningActiveTask(moduleId: String): Boolean {
        val activeTask = container.taskCoordinator.activeTask.value ?: return false
        val record = installedModules.firstOrNull { it.manifest.id == moduleId }
        val candidates = buildSet {
            add(moduleId)
            if (record != null) {
                add(resolveModuleDisplayStrings(record).first)
                for (tag in listOf("pt-BR", "en-US", "es")) {
                    container.cdkModuleRegistry.readModuleStrings(moduleId, tag)[record.manifest.displayNameKey]
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let(::add)
                }
            }
        }
        return candidates.any { candidate ->
            candidate.isNotBlank() && activeTask.source.contains(candidate, ignoreCase = true)
        }
    }

    fun disableModule(moduleId: String) {
        if (moduleId in busyModuleIds) return
        val label = installedModules.firstOrNull { it.manifest.id == moduleId }
            ?.let { resolveModuleDisplayStrings(it).first }
            ?: moduleId
        if (isModuleRunningActiveTask(moduleId)) {
            val blockedMsg = context.getString(R.string.modules_disable_blocked_active_task)
            showCompactPush(
                title = label,
                body = blockedMsg,
                notifySystem = false,
                category = SystemNotificationCategory.GENERAL,
                dedupKey = "module_disable_blocked_$moduleId",
            )
            return
        }
        if (container.activeModuleId == moduleId) {
            navController.safePopBackStack()
        }
        // Fail-closed: trava imediatamente em memória e só confirma após persistência bem-sucedida.
        container.cdkModuleRegistry.markPendingLocalDisable(moduleId)
        coroutineScope.launch {
            busyModuleIds = busyModuleIds + moduleId
            try {
                val saved = persistPreferences(errorTitle = label) {
                    container.preferencesStore.updatePreferences { prefs ->
                        prefs.copy(disabledModuleIds = prefs.disabledModuleIds + moduleId)
                    }
                }
                if (saved) {
                    val confirmedSeq = container.preferencesStore.disabledModulesSnapshot.value.sequence
                    container.cdkModuleRegistry.confirmPendingLocalDisablePersisted(moduleId, confirmedSeq)
                    val msg = context.getString(R.string.modules_disabled_msg, label)
                    showCompactPush(
                        title = label,
                        body = msg,
                        notifySystem = false,
                        category = SystemNotificationCategory.GENERAL,
                        dedupKey = "module_state_$moduleId",
                    )
                }
            } finally {
                busyModuleIds = busyModuleIds - moduleId
            }
        }
    }

    fun enableModule(moduleId: String) {
        val fallbackLabel = installedModules.firstOrNull { it.manifest.id == moduleId }
            ?.let { resolveModuleDisplayStrings(it).first }
            ?: moduleId
        if (moduleId in busyModuleIds) return
        coroutineScope.launch {
            busyModuleIds = busyModuleIds + moduleId
            try {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { container.cdkModuleRegistry.prepareEnableModuleStatic(moduleId) }
                }
                val record = outcome.getOrElse { err ->
                    if (err is CancellationException) throw err
                    val failMsg = context.getString(R.string.modules_enable_failed, fallbackLabel)
                    container.modulesCatalogStateHolder.setOperationError(failMsg)
                    if (!isModulesTabCurrentlyForeground()) {
                        showCompactPush(
                            title = fallbackLabel,
                            body = failMsg,
                            notifySystem = false,
                            category = SystemNotificationCategory.GENERAL,
                            dedupKey = "module_err_$moduleId",
                        )
                    } else {
                        AppContainer.dismissDuplicateModuleOperationBanners(pushQueue)
                    }
                    return@launch
                }
                val resolvedLabel = resolveModuleDisplayStrings(record).first
                val saved = try {
                    persistPreferences(errorTitle = resolvedLabel) {
                        container.preferencesStore.updatePreferences { prefs ->
                            prefs.copy(disabledModuleIds = prefs.disabledModuleIds - moduleId)
                        }
                    }
                } catch (ce: CancellationException) {
                    container.cdkModuleRegistry.markPendingLocalDisable(moduleId)
                    throw ce
                }
                if (!saved) {
                    // Fail-closed: mantém o bloqueio de módulo desativado se a gravação no DataStore falhar.
                    container.cdkModuleRegistry.markPendingLocalDisable(moduleId)
                    return@launch
                }
                val confirmedSeq = container.preferencesStore.disabledModulesSnapshot.value.sequence
                val committed = runCatching {
                    container.cdkModuleRegistry.commitEnableModuleAfterPersist(moduleId, record, confirmedSeq)
                }.onFailure { err ->
                    if (err is CancellationException) {
                        container.cdkModuleRegistry.markPendingLocalDisable(moduleId)
                        throw err
                    }
                    container.cdkModuleRegistry.markPendingLocalDisable(moduleId)
                    val failMsg = context.getString(R.string.modules_enable_failed, resolvedLabel)
                    container.modulesCatalogStateHolder.setOperationError(failMsg)
                    if (!isModulesTabCurrentlyForeground()) {
                        showCompactPush(
                            title = resolvedLabel,
                            body = failMsg,
                            notifySystem = false,
                            category = SystemNotificationCategory.GENERAL,
                            dedupKey = "module_err_$moduleId",
                        )
                    } else {
                        AppContainer.dismissDuplicateModuleOperationBanners(pushQueue)
                    }
                }.isSuccess
                if (!committed) return@launch
                container.modulesCatalogStateHolder.setOperationError(null)
                pushQueue.items
                    .filter { it.dedupKey == "module_err_$moduleId" }
                    .forEach { pushQueue.dismiss(it.id) }
                val msg = context.getString(R.string.modules_enabled_msg, resolvedLabel)
                showCompactPush(
                    title = resolvedLabel,
                    body = msg,
                    actionLabel = context.getString(R.string.push_open_action),
                    onAction = { handleBannerOpenModule(moduleId) },
                    notifySystem = false,
                    category = SystemNotificationCategory.GENERAL,
                    dedupKey = "module_state_$moduleId",
                )
            } finally {
                busyModuleIds = busyModuleIds - moduleId
            }
        }
    }

    fun launchWmanApp() {
        val intent = container.webmanBridge.buildLaunchWmanIntent()
        if (intent == null) {
            isWmanInstalled = false
            showSnackbar(context.getString(R.string.wman_not_installed))
            return
        }
        runCatching { context.startActivity(intent) }.onFailure {
            showSnackbar(context.getString(R.string.wman_launch_failed))
        }
    }

    fun checkForAppUpdates(silentErrors: Boolean) {
        if (appUpdateState.isChecking || appUpdateState.isDownloading) return
        coroutineScope.launch {
            appUpdateState = appUpdateState.copy(isChecking = true, errorMessage = null)
            val hasInternet = withContext(Dispatchers.IO) {
                AppUpdateClient.hasValidatedInternetAccess(context)
            }
            if (!hasInternet) {
                appUpdateState = appUpdateState.copy(
                    isChecking = false,
                    checkStatus = if (silentErrors) AppUpdateCheckStatus.IDLE else AppUpdateCheckStatus.NO_INTERNET,
                    result = if (silentErrors) appUpdateState.result else null,
                    downloadedApkFile = if (silentErrors) appUpdateState.downloadedApkFile else null,
                    errorMessage = null,
                )
                return@launch
            }
            val preferredAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    container.appUpdateClient.checkForUpdate(
                        currentVersion = BuildConfig.VERSION_NAME,
                        preferredAbi = preferredAbi,
                        bearerToken = container.readCatalogToken(),
                    )
                }
            }
            outcome.onSuccess { checkResult ->
                val latest = checkResult.latestRelease
                val hasValidPublishedVersion = latest != null &&
                    AppUpdateClient.isValidPublishedVersion(latest.versionName) &&
                    AppUpdateClient.isValidPublishedVersion(BuildConfig.VERSION_NAME)
                if (!hasValidPublishedVersion) {
                    appUpdateState = appUpdateState.copy(
                        isChecking = false,
                        checkStatus = if (silentErrors) AppUpdateCheckStatus.IDLE else AppUpdateCheckStatus.SERVER_ERROR,
                        result = if (silentErrors) appUpdateState.result else null,
                        downloadedApkFile = if (silentErrors) appUpdateState.downloadedApkFile else null,
                        errorMessage = null,
                    )
                    return@onSuccess
                }
                val nextStatus = if (checkResult.hasUpdate) {
                    AppUpdateCheckStatus.UPDATE_AVAILABLE
                } else {
                    AppUpdateCheckStatus.UP_TO_DATE
                }
                appUpdateState = appUpdateState.copy(
                    isChecking = false,
                    checkStatus = nextStatus,
                    downloadedApkFile = appUpdateState.downloadedApkFile?.takeIf {
                        checkResult.hasUpdate && appUpdateState.result?.latestRelease?.tagName ==
                            latest.tagName
                    },
                    result = checkResult,
                    errorMessage = null,
                )
                if (checkResult.hasUpdate) {
                    container.awaitInitialLoadOrError()
                    val viewingAppUpdate = AppContainer.isViewingAppUpdateInForeground(
                        isAppInForeground = container.isAppInForeground,
                        activeRoute = currentRouteState.value,
                        isConnectOverlayOpen = isConnectOpen,
                    )
                    if (!viewingAppUpdate) {
                        showCompactPush(
                            title = context.getString(R.string.hub_app_update_banner_title),
                            body = context.getString(R.string.hub_app_update_banner_body, latest.versionName),
                            actionLabel = context.getString(R.string.push_open_action),
                            onAction = { navigateSingleTop(ROUTE_APP_UPDATE) },
                            notifySystem = false,
                            category = SystemNotificationCategory.UPDATE,
                            dedupKey = "app_update_available",
                        )
                    }
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                val stillHasInternet = withContext(Dispatchers.IO) {
                    AppUpdateClient.hasValidatedInternetAccess(context)
                }
                val failStatus = when {
                    silentErrors -> AppUpdateCheckStatus.IDLE
                    !stillHasInternet -> AppUpdateCheckStatus.NO_INTERNET
                    else -> AppUpdateCheckStatus.SERVER_ERROR
                }
                appUpdateState = appUpdateState.copy(
                    isChecking = false,
                    checkStatus = failStatus,
                    result = if (silentErrors) appUpdateState.result else null,
                    downloadedApkFile = if (silentErrors) appUpdateState.downloadedApkFile else null,
                    errorMessage = null,
                )
            }
        }
    }

    fun downloadAppUpdate(release: AppReleaseInfo) {
        if (appUpdateState.isDownloading || appUpdateState.isChecking) return
        cancelApk.set(false)
        coroutineScope.launch {
            appUpdateState = appUpdateState.copy(
                isDownloading = true,
                downloadProgress = 0f,
                errorMessage = null,
            )
            val outcome = withContext(Dispatchers.IO) {
                var lastPercent = -1
                runCatching {
                    container.appUpdateClient.downloadApk(
                        release = release,
                        bearerToken = container.readCatalogToken(),
                    ) { downloaded, total ->
                        if (cancelApk.get()) throw CancellationException()
                        val percent = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else -1
                        if (percent != lastPercent && percent >= 0) {
                            lastPercent = percent
                            coroutineScope.launch {
                                if (appUpdateState.isDownloading) {
                                    appUpdateState = appUpdateState.copy(downloadProgress = percent / 100f)
                                }
                            }
                        }
                    }
                }
            }
            if (cancelApk.get()) {
                appUpdateState = appUpdateState.copy(isDownloading = false, downloadProgress = null)
                return@launch
            }
            outcome.onSuccess { apkFile ->
                appUpdateState = appUpdateState.copy(
                    isDownloading = false,
                    downloadProgress = 1f,
                    downloadedApkFile = apkFile,
                    errorMessage = null,
                )
                val viewingAppUpdate = AppContainer.isViewingAppUpdateInForeground(
                    isAppInForeground = container.isAppInForeground,
                    activeRoute = currentRouteState.value,
                    isConnectOverlayOpen = isConnectOpen,
                )
                if (!viewingAppUpdate) {
                    showCompactPush(
                        title = context.getString(R.string.app_update_ready_title, release.versionName),
                        body = context.getString(R.string.app_update_ready_body),
                        actionLabel = context.getString(R.string.push_open_action),
                        onAction = { navigateSingleTop(ROUTE_APP_UPDATE) },
                        notifySystem = false,
                        category = SystemNotificationCategory.UPDATE,
                        dedupKey = "app_update_ready",
                    )
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                appUpdateState = appUpdateState.copy(
                    isDownloading = false,
                    downloadProgress = null,
                    errorMessage = context.getString(R.string.app_update_download_failed_simple),
                )
            }
        }
    }

    fun installDownloadedApk(apkFile: File) {
        val version = appUpdateState.result?.latestRelease?.versionName ?: return
        coroutineScope.launch {
            val verification = withContext(Dispatchers.IO) {
                val result = try {
                    dev.celldroid.kit.update.UpdatePackageVerifier.verify(context, apkFile, version)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    dev.celldroid.kit.update.UpdateVerificationResult.Rejected(
                        dev.celldroid.kit.update.UpdateVerificationFailure.UNREADABLE_ARCHIVE,
                    )
                }
                if (result is dev.celldroid.kit.update.UpdateVerificationResult.Rejected &&
                    result.reason != dev.celldroid.kit.update.UpdateVerificationFailure.INVALID_PATH
                ) {
                    dev.celldroid.kit.update.UpdatePackageVerifier.deleteSafeUpdateArchive(
                        apkFile,
                        context.cacheDir,
                    )
                }
                result
            }
            when (verification) {
                is dev.celldroid.kit.update.UpdateVerificationResult.Rejected -> {
                    appUpdateState = appUpdateState.copy(
                        downloadedApkFile = null,
                        errorMessage = context.getString(R.string.app_update_invalid_archive),
                    )
                    return@launch
                }
                dev.celldroid.kit.update.UpdateVerificationResult.Accepted -> {
                    appUpdateState = appUpdateState.copy(
                        downloadedApkFile = apkFile,
                        errorMessage = null,
                    )
                    runCatching {
                        if (AppUpdateClient.needsUnknownSourcesPermission(context)) {
                            showSnackbar(context.getString(R.string.app_update_permission_needed))
                            context.startActivity(AppUpdateClient.buildUnknownSourcesSettingsIntent(context))
                        } else {
                            context.startActivity(AppUpdateClient.buildInstallApkIntent(context, apkFile))
                        }
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        showSnackbar(context.getString(R.string.app_update_install_launch_failed))
                    }
                }
            }
        }
    }

    fun shareOutputFile(path: String) {
        val file = File(path)
        if (!file.isFile) {
            showSnackbar(context.getString(R.string.error_share))
            return
        }
        runCatching {
            val intent = container.realRepository.buildShareOrInstallIntent(
                pkgFile = file,
                contentId = "",
                titleId = "",
                isFat32Split = false,
                partsCount = 1,
            )
            context.startActivity(intent)
        }.onFailure { err ->
            val fallback = context.getString(R.string.error_share)
            showSnackbar(if (BuildConfig.DEBUG) err.message?.takeIf { it.isNotBlank() } ?: fallback else fallback)
        }
    }

    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val target = activePickerTarget
        activePickerTarget = null
        if (uri == null || target == null) return@rememberLauncherForActivityResult
        container.storageAccessManager.tryPersistDocumentReadPermission(uri)
        val displayName = queryDisplayName(context.contentResolver, uri) ?: "module.cdk"
        val resolvedFile = container.storageAccessManager.resolveFileFromUriOrNull(uri)
        when (target) {
            HubPickerTarget.LOCAL_CDK -> {
                if (resolvedFile != null && resolvedFile.isFile) {
                    importLocalCdkFile(resolvedFile)
                } else {
                    importCdkFromUri(uri, displayName)
                }
            }
            HubPickerTarget.DEFAULT_OUTPUT_DIR, HubPickerTarget.BROWSE_OUTPUT_DIR -> Unit
        }
    }

    val openTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        val target = activePickerTarget
        activePickerTarget = null
        if (uri == null || target != HubPickerTarget.DEFAULT_OUTPUT_DIR) return@rememberLauncherForActivityResult
        container.storageAccessManager.persistTreePermission(uri)
        val resolvedDir = container.storageAccessManager.resolveFileFromUriOrNull(uri)
        coroutineScope.launch {
            val safSaved = persistPreferences {
                container.preferencesStore.setSafTreeUri(uri.toString())
            }
            if (safSaved && resolvedDir != null) {
                val clean = resolvedDir.absolutePath.trim().ifEmpty {
                    CellDroidWorkspaceDirs.defaultRootDir().absolutePath
                }
                val dirSaved = persistPreferences {
                    container.preferencesStore.updatePreferences { it.copy(defaultOutputDir = clean) }
                }
                if (dirSaved && container.storageAccessManager.hasAllFilesAccess()) {
                    withContext(Dispatchers.IO) {
                        CellDroidWorkspaceDirs.ensureWorkspaceStructure(File(clean))
                    }
                }
            }
        }
    }

    fun startSystemPicker(target: HubPickerTarget) {
        activePickerTarget = target
        when (target) {
            HubPickerTarget.LOCAL_CDK -> openDocumentLauncher.launch(arrayOf("*/*"))
            HubPickerTarget.DEFAULT_OUTPUT_DIR, HubPickerTarget.BROWSE_OUTPUT_DIR -> openTreeLauncher.launch(null)
        }
    }

    fun startFilePicker(target: HubPickerTarget) {
        val hasFilesAccess = container.storageAccessManager.hasAllFilesAccess()
        if (!hasFilesAccess && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val missing = container.storageAccessManager.requiredLegacyStoragePermissions()
            if (missing.isNotEmpty()) {
                onRequestLegacyStorage(missing)
            }
        }
        if (hasFilesAccess) {
            activePickerTarget = target
            storageBrowserInitialDir = when (target) {
                HubPickerTarget.DEFAULT_OUTPUT_DIR, HubPickerTarget.BROWSE_OUTPUT_DIR -> File(preferences.defaultOutputDir)
                HubPickerTarget.LOCAL_CDK -> runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
            }
            storageBrowserMode = when (target) {
                HubPickerTarget.LOCAL_CDK -> StoragePickerMode.PICK_CDK
                HubPickerTarget.DEFAULT_OUTPUT_DIR, HubPickerTarget.BROWSE_OUTPUT_DIR -> StoragePickerMode.PICK_OUTPUT_FOLDER
            }
        } else {
            startSystemPicker(target)
        }
    }

    fun openTaskOutputFolder(rawPath: String) {
        val target = File(rawPath)
        val dir = when {
            target.isDirectory -> target
            target.parentFile?.isDirectory == true -> target.parentFile
            else -> null
        }
        showTasksSheet = false
        if (dir != null && container.storageAccessManager.hasAllFilesAccess()) {
            activePickerTarget = HubPickerTarget.BROWSE_OUTPUT_DIR
            storageBrowserInitialDir = dir
            storageBrowserMode = StoragePickerMode.PICK_OUTPUT_FOLDER
        } else if (dir != null) {
            showSnackbar(sanitizeSelectedFileLabel(dir.absolutePath, dir.name))
        }
    }

    LaunchedEffect(Unit) {
        container.modulesCatalogStateHolder.ensureInitialLoaded {
            cleanupOldSafImports(context.cacheDir)
        }
    }

    val isEffectivelyViewingModulesTab = AppContainer.isViewingModulesTabInForeground(
        isAppInForeground = container.isAppInForeground,
        activeRoute = currentRouteState.value,
        hasSubScreen = hasSubScreenState.value,
        currentTabOrdinal = pagerState.settledPage,
        modulesTabOrdinal = TopTab.MODULES.ordinal,
        isOnboardingVisible = showOnboarding,
        isConnectOverlayOpen = isConnectOpen,
        hasBlockingOverlay = !overlaysClear,
    )

    LaunchedEffect(
        isEffectivelyViewingModulesTab,
        resumeEpoch,
        catalogState.operationError,
        catalogState.operationErrorSeq,
    ) {
        if (isModulesTabCurrentlyForeground() &&
            container.modulesCatalogStateHolder.state.value.operationError != null
        ) {
            AppContainer.dismissDuplicateModuleOperationBanners(pushQueue)
        }
    }

    var lastSettledTabOrdinal by rememberSaveable { mutableIntStateOf(TopTab.TOOLS.ordinal) }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { page ->
            val previous = lastSettledTabOrdinal
            lastSettledTabOrdinal = page
            if (page == TopTab.MODULES.ordinal) {
                if (previous != TopTab.MODULES.ordinal &&
                    container.modulesCatalogStateHolder.shouldAutoRefresh(SystemClock.elapsedRealtime())
                ) {
                    refreshModulesCatalog(force = false)
                }
            }
        }
    }

    LaunchedEffect(
        hasLoadedInitialModules,
        catalogDocument,
        installedModules,
        corruptModules,
        effectiveDisabledIds,
        preferences.notifiedModuleUpdates,
        preferences.completionNotificationsEnabled,
        preferences.silentCompletionNotifications,
        isEffectivelyViewingModulesTab,
        localeTag,
        resumeEpoch,
    ) {
        val catalog = catalogDocument ?: return@LaunchedEffect
        if (!hasLoadedInitialModules) return@LaunchedEffect
        if (!container.awaitInitialLoadOrError() || !container.awaitDisabledStateReadyOrLoadError()) {
            return@LaunchedEffect
        }
        val currentPrefs = container.preferencesStore.preferences.value
        val disabledIds = container.cdkModuleRegistry.disabledModuleIds.value
        val installedById = installedModules.associateBy { it.manifest.id }
        val installedVersions = installedModules.associate { it.manifest.id to it.manifest.versionCode }
        val updatableActiveItems = catalog.modules.mapNotNull { entry ->
            val inst = installedById[entry.id] ?: return@mapNotNull null
            if (entry.id in disabledIds ||
                entry.versionCode <= inst.manifest.versionCode ||
                entry.minApiVersion > CELLDROID_MODULE_API_VERSION
            ) {
                return@mapNotNull null
            }
            CompactNotificationManager.PendingModuleUpdateItem(
                id = entry.id,
                versionCode = entry.versionCode,
                title = resolveModuleDisplayStrings(inst).first,
            )
        }
        val latestCatalogState = container.modulesCatalogStateHolder.state.value
        val reconcile = CompactNotificationManager.reconcileModuleUpdatesOnResume(
            updatableActive = updatableActiveItems,
            installedVersions = installedVersions,
            persistedNotified = currentPrefs.notifiedModuleUpdates + latestCatalogState.inMemoryNotifiedModuleMarkers,
            publishedShadeMarkers = latestCatalogState.publishedModuleShadeMarkers,
            pendingSilentRebuildMarkers = latestCatalogState.pendingModuleSilentRebuildMarkers,
            isViewingModulesTabInForeground = isModulesTabCurrentlyForeground(),
            hasActiveShadeNotification = container.compactNotificationManager.isModuleUpdatesNotificationActive(),
            silent = currentPrefs.silentCompletionNotifications,
            enabled = currentPrefs.completionNotificationsEnabled,
            postFn = container.compactNotificationManager::notifyModuleUpdatesAvailable,
            cancelFn = container.compactNotificationManager::cancelModuleUpdatesNotification,
        )
        container.modulesCatalogStateHolder.updateModuleNotificationTracking(
            publishedShadeMarkers = reconcile.publishedShadeMarkers,
            pendingSilentRebuildMarkers = reconcile.pendingSilentRebuildMarkers,
            inMemoryNotifiedModuleMarkers = reconcile.persistedNotified,
        )
        if (reconcile.persistedNotified != currentPrefs.notifiedModuleUpdates) {
            persistPreferences {
                container.preferencesStore.updatePreferences {
                    it.copy(notifiedModuleUpdates = reconcile.persistedNotified)
                }
            }
        }
    }

    LaunchedEffect(
        appUpdateState.result,
        preferences.lastNotifiedAppVersion,
        preferences.completionNotificationsEnabled,
        preferences.silentCompletionNotifications,
        resumeEpoch,
    ) {
        val checkResult = appUpdateState.result?.takeIf { it.hasUpdate } ?: return@LaunchedEffect
        val latest = checkResult.latestRelease ?: return@LaunchedEffect
        if (!container.awaitInitialLoadOrError()) return@LaunchedEffect
        val viewingAppUpdate = AppContainer.isViewingAppUpdateInForeground(
            isAppInForeground = container.isAppInForeground,
            activeRoute = currentRouteState.value,
            isConnectOverlayOpen = isConnectOpen,
        )
        val currentPrefs = container.preferencesStore.preferences.value
        val effectiveLastNotified = container.modulesCatalogStateHolder.resolveEffectiveLastNotifiedAppVersion(
            latestVersion = latest.versionName,
            persistedLastNotified = currentPrefs.lastNotifiedAppVersion,
        )
        val nextNotifiedVersion = CompactNotificationManager.reconcileAppUpdateNotification(
            latestVersion = latest.versionName,
            lastNotifiedVersion = effectiveLastNotified,
            isViewingAppUpdateInForeground = viewingAppUpdate,
            silent = currentPrefs.silentCompletionNotifications,
            enabled = currentPrefs.completionNotificationsEnabled,
            postFn = container.compactNotificationManager::notifyAppUpdateAvailable,
        )
        container.modulesCatalogStateHolder.updateInMemoryLastNotifiedAppVersion(nextNotifiedVersion)
        if (nextNotifiedVersion != null && nextNotifiedVersion != currentPrefs.lastNotifiedAppVersion) {
            persistPreferences {
                container.preferencesStore.updatePreferences {
                    it.copy(lastNotifiedAppVersion = nextNotifiedVersion)
                }
            }
        }
    }

    LaunchedEffect(preferences.autoCheckAppUpdates) {
        if (!container.awaitInitialLoadOrError()) return@LaunchedEffect
        if (container.preferencesStore.preferences.value.autoCheckAppUpdates && !hasAutoCheckedAppUpdate) {
            hasAutoCheckedAppUpdate = true
            checkForAppUpdates(silentErrors = true)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isWmanInstalled = container.webmanBridge.isWmanInstalled()
                hasAllFilesAccess = container.storageAccessManager.hasAllFilesAccess()
                container.syncLocaleTag()
                resumeEpoch++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val incomingUri by pendingExternalUri.collectAsStateWithLifecycle()
    val preferencesLoadError by container.preferencesStore.loadError.collectAsStateWithLifecycle()
    LaunchedEffect(incomingUri, installedModules, isNavReady, preferencesLoadError, isDisabledStateReady) {
        if (!isNavReady) return@LaunchedEffect
        val uri = incomingUri ?: return@LaunchedEffect
        container.cdkModuleRegistry.startBootstrapAsync(container.appScope)
        container.cdkModuleRegistry.awaitBootstrapReady()
        if (!canNavigate()) return@LaunchedEffect
        val displayName = queryDisplayName(context.contentResolver, uri) ?: uri.lastPathSegment.orEmpty()
        val ext = displayName.substringAfterLast('.', "").lowercase()
        if (container.isoToolsController.canHandleExternalExtension(ext, displayName)) {
            onConsumeExternalUri()
            container.storageAccessManager.tryPersistDocumentReadPermission(uri)
            val resolvedFile = container.storageAccessManager.resolveFileFromUriOrNull(uri)
            container.isoToolsController.openExternalUri(uri, displayName, resolvedFile)
            navigateSingleTop(ROUTE_ISO_TOOLS)
        } else if (container.pkgStudioController.canHandleExternalExtension(ext, displayName)) {
            onConsumeExternalUri()
            container.storageAccessManager.tryPersistDocumentReadPermission(uri)
            val resolvedFile = container.storageAccessManager.resolveFileFromUriOrNull(uri)
            container.pkgStudioController.openExternalUri(uri, displayName, resolvedFile)
            navigateSingleTop(ROUTE_PKG_STUDIO)
        } else if (container.saveToolsFeature.isIncluded && container.saveToolsFeature.canHandleExternalExtension(ext, displayName)) {
            onConsumeExternalUri()
            container.storageAccessManager.tryPersistDocumentReadPermission(uri)
            val resolvedFile = container.storageAccessManager.resolveFileFromUriOrNull(uri)
            container.saveToolsFeature.openExternalUri(uri, displayName, resolvedFile)
            navigateSingleTop(container.saveToolsFeature.route)
        } else {
            if (container.preferencesStore.loadError.value != null || !container.awaitDisabledStateReadyOrLoadError()) {
                val effectiveErr = container.preferencesStore.loadError.value
                if (shouldConsumeExternalUriOnLoadError(effectiveErr)) {
                    onConsumeExternalUri()
                    emitPreferencesSaveFailureBanner()
                } else if (effectiveErr != null) {
                    emitPreferencesSaveFailureBanner()
                }
                return@LaunchedEffect
            }
            if (!canNavigate()) return@LaunchedEffect
            onConsumeExternalUri()
            if (ext == "cdk") {
                container.storageAccessManager.tryPersistDocumentReadPermission(uri)
                val file = container.storageAccessManager.resolveFileFromUriOrNull(uri)
                if (file != null && file.isFile) {
                    importLocalCdkFile(file)
                } else {
                    importCdkFromUri(uri, displayName.ifBlank { "module.cdk" })
                }
            } else {
                val moduleForExt = if (ext.isNotEmpty()) {
                    container.cdkModuleRegistry.findInstalledForExtension(ext)
                } else {
                    null
                }
                if (moduleForExt != null) {
                    val file = container.storageAccessManager.resolveFileFromUriOrNull(uri)
                    openModuleHost(
                        moduleId = moduleForExt.manifest.id,
                        launchUri = file?.absolutePath ?: uri.toString(),
                    )
                } else {
                    showSnackbar(context.getString(R.string.hub_external_pkg_unavailable))
                }
            }
        }
    }

    val saveToolsTitle = if (container.saveToolsFeature.isIncluded) container.saveToolsFeature.hubCardTitle() else ""
    val saveToolsModuleDesc = if (container.saveToolsFeature.isIncluded) container.saveToolsFeature.moduleDescription() else ""

    val modulesItems = remember(
        catalogDocument,
        installedModules,
        corruptModules,
        localeTag,
        busyModuleIds,
        moduleDownloadProgress,
        saveToolsTitle,
        saveToolsModuleDesc,
        preferences.moduleOrder,
        effectiveDisabledIds,
    ) {
        val installedById = installedModules.associateBy { it.manifest.id }
        val corruptById = corruptModules
            .filter { it.rawDirName == it.moduleId }
            .associateBy { it.moduleId }
        val disabledIds = effectiveDisabledIds
        val catalogEntries = catalogDocument?.modules.orEmpty()
        val catalogIds = HashSet<String>(catalogEntries.size)

        val merged = buildList {
            add(
                ModuleHubItemUi(
                    id = PKG_STUDIO_BUILTIN_ID,
                    title = context.getString(R.string.pkg_studio_title),
                    description = context.getString(R.string.pkg_studio_module_desc),
                    iconName = "inventory_2",
                    installedVersion = null,
                    catalogVersion = null,
                    sizeBytes = null,
                    supportedExtensions = listOf("pkg"),
                    status = ModuleCardStatus.INCLUDED,
                    isBusy = false,
                    downloadProgress = null,
                ),
            )
            add(
                ModuleHubItemUi(
                    id = ISO_TOOLS_BUILTIN_ID,
                    title = context.getString(R.string.hub_iso_tools_title),
                    description = context.getString(R.string.hub_iso_tools_module_desc),
                    iconName = "album",
                    installedVersion = null,
                    catalogVersion = null,
                    sizeBytes = null,
                    supportedExtensions = listOf("iso", "ird", "cue"),
                    status = ModuleCardStatus.INCLUDED,
                    isBusy = false,
                    downloadProgress = null,
                ),
            )
            if (container.saveToolsFeature.isIncluded) {
                add(
                    ModuleHubItemUi(
                        id = container.saveToolsFeature.builtInModuleId,
                        title = saveToolsTitle,
                        description = saveToolsModuleDesc,
                        iconName = "save",
                        installedVersion = null,
                        catalogVersion = null,
                        sizeBytes = null,
                        supportedExtensions = container.saveToolsFeature.supportedExtensions,
                        status = ModuleCardStatus.INCLUDED,
                        isBusy = false,
                        downloadProgress = null,
                    ),
                )
            }
            for (entry in catalogEntries) {
                catalogIds += entry.id
                val installed = installedById[entry.id]
                val corrupt = corruptById[entry.id]
                val isCorrupt = corrupt != null
                val isModDisabled = !isCorrupt && installed != null && entry.id in disabledIds
                val requiresHostUpdate = entry.minApiVersion > CELLDROID_MODULE_API_VERSION
                val canRepairCorrupt = isCorrupt &&
                    corrupt?.highestVerifiedVersionCode != null &&
                    entry.versionCode >= corrupt.highestVerifiedVersionCode &&
                    !requiresHostUpdate
                val hasNewerCatalogVersion = !isCorrupt && installed != null && entry.versionCode > installed.manifest.versionCode
                val hasCompatibleUpdate = hasNewerCatalogVersion && !requiresHostUpdate
                val labels = entry.labelsFor(localeTag)
                val (resolvedTitle, resolvedDescription) = if (installed != null) {
                    resolveModuleDisplayStrings(installed)
                } else {
                    (labels["title"] ?: entry.displayNameKey) to (labels["description"] ?: entry.descriptionKey)
                }
                val cardStatus = when {
                    isCorrupt -> ModuleCardStatus.CORRUPT
                    installed == null -> ModuleCardStatus.AVAILABLE
                    isModDisabled -> ModuleCardStatus.DISABLED
                    hasNewerCatalogVersion -> ModuleCardStatus.UPDATE_AVAILABLE
                    else -> ModuleCardStatus.INSTALLED
                }
                add(
                    ModuleHubItemUi(
                        id = entry.id,
                        title = resolvedTitle,
                        description = when {
                            isCorrupt -> context.getString(
                                if (canRepairCorrupt) {
                                    R.string.modules_corrupt_desc_repairable
                                } else {
                                    R.string.modules_corrupt_desc_removable
                                },
                            )
                            requiresHostUpdate ->
                                context.getString(R.string.cdk_update_host_required)
                            hasNewerCatalogVersion ->
                                labels["notes"]?.takeIf { it.isNotBlank() } ?: labels["description"] ?: resolvedDescription
                            else -> resolvedDescription
                        },
                        iconName = entry.iconName,
                        installedVersion = installed?.manifest?.version,
                        catalogVersion = entry.version,
                        sizeBytes = entry.sizeBytes,
                        supportedExtensions = entry.supportedExtensions,
                        status = cardStatus,
                        isBusy = entry.id in busyModuleIds,
                        downloadProgress = moduleDownloadProgress[entry.id],
                        requiresHostUpdate = requiresHostUpdate,
                        isDisabled = isModDisabled,
                        hasUpdateWhileDisabled = isModDisabled && hasCompatibleUpdate,
                        catalogVersionCode = entry.versionCode,
                        isCorrupt = isCorrupt,
                        canRepairCorrupt = canRepairCorrupt,
                        corruptRawDirName = corrupt?.rawDirName,
                    ),
                )
            }
            for (record in installedModules) {
                if (record.manifest.id in catalogIds || record.manifest.id in corruptById) continue
                val isModDisabled = record.manifest.id in disabledIds
                val (title, description) = resolveModuleDisplayStrings(record)
                val dexBytes = runCatching { File(record.dexJarPath).length() }.getOrDefault(0L)
                add(
                    ModuleHubItemUi(
                        id = record.manifest.id,
                        title = title,
                        description = description,
                        iconName = record.manifest.iconName,
                        installedVersion = record.manifest.version,
                        catalogVersion = null,
                        sizeBytes = dexBytes,
                        supportedExtensions = record.manifest.supportedExtensions,
                        status = if (isModDisabled) ModuleCardStatus.DISABLED else ModuleCardStatus.INSTALLED,
                        isBusy = record.manifest.id in busyModuleIds,
                        downloadProgress = moduleDownloadProgress[record.manifest.id],
                        isDisabled = isModDisabled,
                        hasUpdateWhileDisabled = false,
                    ),
                )
            }
            for (corrupt in corruptModules) {
                if (corrupt.rawDirName == corrupt.moduleId && corrupt.moduleId in catalogIds) continue
                add(
                    ModuleHubItemUi(
                        id = corrupt.rawDirName,
                        title = corrupt.rawDirName.trim().ifEmpty { corrupt.rawDirName },
                        description = context.getString(R.string.modules_corrupt_desc_removable),
                        iconName = "extension",
                        installedVersion = null,
                        catalogVersion = null,
                        sizeBytes = null,
                        supportedExtensions = emptyList(),
                        status = ModuleCardStatus.CORRUPT,
                        isBusy = corrupt.rawDirName in busyModuleIds,
                        downloadProgress = moduleDownloadProgress[corrupt.rawDirName],
                        isCorrupt = true,
                        canRepairCorrupt = false,
                        corruptRawDirName = corrupt.rawDirName,
                    ),
                )
            }
        }
        val savedOrder = preferences.moduleOrder
        if (savedOrder.isEmpty()) {
            merged
        } else {
            val installedSection = merged.filter {
                it.status == ModuleCardStatus.INCLUDED ||
                    it.status == ModuleCardStatus.INSTALLED ||
                    it.status == ModuleCardStatus.UPDATE_AVAILABLE ||
                    it.status == ModuleCardStatus.DISABLED ||
                    it.status == ModuleCardStatus.CORRUPT
            }
            val availableSection = merged.filter { it.status == ModuleCardStatus.AVAILABLE }
            ModuleOrderRules.sortBySavedOrder(installedSection, savedOrder) { it.id } + availableSection
        }
    }

    LaunchedEffect(modulesItems, catalogDocument) {
        if (highlightUpdateIds.isNotEmpty() && catalogDocument != null) {
            val stillUpdatable = modulesItems
                .filter { it.status == ModuleCardStatus.UPDATE_AVAILABLE || it.hasUpdateWhileDisabled }
                .map { it.id }
                .toSet()
            container.modulesCatalogStateHolder.retainHighlightUpdateIds(stillUpdatable)
        }
    }

    LaunchedEffect(container, isNavReady) {
        if (!isNavReady) return@LaunchedEffect
        container.pendingNotificationDestination.collect { request ->
            if (!canNavigate()) return@collect
            if (!container.markNotificationDestinationHandled(request.requestId)) return@collect
            when (request.destination) {
                CompactNotificationManager.DEST_APP_UPDATE -> {
                    navigateSingleTop(ROUTE_APP_UPDATE)
                    if (appUpdateState.result == null && !appUpdateState.isChecking && !appUpdateState.isDownloading) {
                        checkForAppUpdates(silentErrors = false)
                    }
                }
                CompactNotificationManager.DEST_MODULES -> {
                    val fallbackUpdatableIds = modulesItems
                        .filter { it.status == ModuleCardStatus.UPDATE_AVAILABLE || it.hasUpdateWhileDisabled }
                        .map { it.id }
                        .toSet()
                    container.modulesCatalogStateHolder.setHighlightUpdateIds(
                        request.highlightModuleIds.ifEmpty { fallbackUpdatableIds },
                    )
                    selectTab(TopTab.MODULES)
                }
                CompactNotificationManager.DEST_CONSOLE_CONNECT -> {
                    handleConsoleChipClick()
                }
            }
        }
    }

    val hubInstalledModules = remember(modulesItems) {
        modulesItems.filter {
            !it.isDisabled &&
                (it.status == ModuleCardStatus.INSTALLED || it.status == ModuleCardStatus.UPDATE_AVAILABLE)
        }
    }

    val orderedModuleEntries = remember(modulesItems) {
        modulesItems
            .filter {
                it.status == ModuleCardStatus.INCLUDED ||
                    it.status == ModuleCardStatus.INSTALLED ||
                    it.status == ModuleCardStatus.UPDATE_AVAILABLE ||
                    it.status == ModuleCardStatus.DISABLED
            }
            .map { item ->
                val icon = when (item.id) {
                    PKG_STUDIO_BUILTIN_ID -> Icons.Rounded.Inventory2
                    ISO_TOOLS_BUILTIN_ID -> Icons.Rounded.Album
                    container.saveToolsFeature.builtInModuleId -> Icons.Rounded.SaveAlt
                    else -> resolveModuleIcon(item.iconName)
                }
                ModuleOrderEntry(
                    id = item.id,
                    title = item.title,
                    icon = icon,
                )
            }
    }

    val nativePrefixLocalized = stringResource(R.string.engine_native)
    val rawEngineLabel = remember(preferences.nativeThreads) {
        container.cryptoProvider.activeEngineLabel(preferences.nativeThreads)
    }
    val engineLabel = remember(rawEngineLabel, nativePrefixLocalized) {
        if (rawEngineLabel.startsWith("Nativo")) {
            nativePrefixLocalized + rawEngineLabel.removePrefix("Nativo")
        } else {
            rawEngineLabel
        }
    }
    val hardwareSummary = remember(localeTag) {
        container.realRepository.hardwareSummary(BuildConfig.DEBUG)
    }

    val availableAppUpdateVersion = appUpdateState.result
        ?.takeIf { it.hasUpdate }
        ?.latestRelease
        ?.versionName

    val currentConfiguration = LocalConfiguration.current
    val modulesHubState = remember(
        modulesItems,
        corruptModules,
        isRefreshingCatalog,
        isCatalogOfflineCopy,
        highlightUpdateIds,
        catalogState.catalogError,
        catalogState.operationError,
        catalogState.operationErrorSeq,
        catalogState.statusMessage,
        localeTag,
        currentConfiguration,
        privateTokenConfigured,
    ) {
        val localizedCtx = CellDroidLocale.wrapContext(context)
        val resolvedCatalogError = catalogState.catalogError
            ?.resolve(localizedCtx)
            ?.takeIf { it.isNotBlank() }
            ?.let(ModulesScreenError::CatalogFetchError)
        val resolvedOperationError = catalogState.operationError
            ?.resolve(localizedCtx)
            ?.takeIf { it.isNotBlank() }
            ?.let(ModulesScreenError::OperationError)
        val resolvedStatus = catalogState.statusMessage
            ?.resolve(localizedCtx)
            ?.takeIf { it.isNotBlank() }
        ModulesHubUiState(
            items = modulesItems,
            corruptModules = corruptModules.associate { it.rawDirName to it.highestVerifiedVersionCode },
            isRefreshingCatalog = isRefreshingCatalog,
            isOfflineCopy = isCatalogOfflineCopy,
            highlightUpdateIds = highlightUpdateIds,
            catalogError = resolvedCatalogError,
            operationError = resolvedOperationError,
            operationErrorSeq = catalogState.operationErrorSeq,
            statusMessage = resolvedStatus,
            privateTokenConfigured = privateTokenConfigured,
        )
    }

    val toolsLabel = stringResource(TopTab.TOOLS.labelRes)
    val modulesLabel = stringResource(TopTab.MODULES.labelRes)
    val settingsLabel = stringResource(TopTab.SETTINGS.labelRes)
    val pillTabs = remember(toolsLabel, modulesLabel, settingsLabel) {
        listOf(
            FloatingPillTabItem(
                id = TopTab.TOOLS.id,
                label = toolsLabel,
                selectedIcon = TopTab.TOOLS.selectedIcon,
                unselectedIcon = TopTab.TOOLS.unselectedIcon,
            ),
            FloatingPillTabItem(
                id = TopTab.MODULES.id,
                label = modulesLabel,
                selectedIcon = TopTab.MODULES.selectedIcon,
                unselectedIcon = TopTab.MODULES.unselectedIcon,
            ),
            FloatingPillTabItem(
                id = TopTab.SETTINGS.id,
                label = settingsLabel,
                selectedIcon = TopTab.SETTINGS.selectedIcon,
                unselectedIcon = TopTab.SETTINGS.unselectedIcon,
            ),
        )
    }

    fun applyAppLanguage(language: AppLanguage) {
        coroutineScope.launch {
            val saved = persistPreferences {
                container.preferencesStore.updatePreferences {
                    it.copy(appLanguage = language)
                }
            }
            if (saved) {
                val tag = CellDroidLocale.applyLanguage(context, language)
                container.syncLocaleTag(tag)
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    activity?.recreate()
                }
            }
        }
    }

    fun requestDirectStorageAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val missing = container.storageAccessManager.requiredLegacyStoragePermissions()
            if (missing.isNotEmpty()) {
                onRequestLegacyStorage(missing)
                return
            }
        }
        runCatching {
            context.startActivity(container.storageAccessManager.buildManageAllFilesIntent())
        }.onFailure { err ->
            val fallback = context.getString(R.string.tasks_err_permission)
            showSnackbar(if (BuildConfig.DEBUG) err.message?.takeIf { it.isNotBlank() } ?: fallback else fallback)
        }
    }

    val liveState = remember(navController, pagerState, hasSubScreenState) {
        NavGraphLiveState(
            initialPreferences = preferences,
            initialConsoleState = consoleState,
            initialKeyVaultStatus = keyVaultStatus,
            initialModulesHubState = modulesHubState,
            initialAppUpdateState = appUpdateState,
            initialMotionScheme = motionScheme,
            pagerState = pagerState,
            hasSubScreenState = hasSubScreenState,
        )
    }
    liveState.preferences = preferences
    liveState.installedModules = installedModules
    liveState.localeTag = localeTag
    liveState.consoleState = consoleState
    liveState.keyVaultStatus = keyVaultStatus
    liveState.isWideScreen = isWideScreen
    liveState.hubBeyondViewportCount = hubBeyondViewportCount
    liveState.overlaysClear = overlaysClear
    liveState.hubInstalledModules = hubInstalledModules
    liveState.orderedModuleEntries = orderedModuleEntries
    liveState.isWmanInstalled = isWmanInstalled
    liveState.availableAppUpdateVersion = availableAppUpdateVersion
    liveState.engineLabel = engineLabel
    liveState.modulesHubState = modulesHubState
    liveState.hasAllFilesAccess = hasAllFilesAccess
    liveState.privateTokenConfigured = privateTokenConfigured
    liveState.hardwareSummary = hardwareSummary
    liveState.appUpdateState = appUpdateState
    liveState.reducedMotion = reducedMotion
    liveState.motionScheme = motionScheme
    liveState.onSelectTab = ::selectTab
    liveState.onNavigateSingleTop = ::navigateSingleTop
    liveState.onHandleConsoleChipClick = ::handleConsoleChipClick
    liveState.onOpenModuleHost = { id -> openModuleHost(id) }
    liveState.onOpenTasksPanel = { showTasksSheet = true }
    liveState.onLaunchWmanApp = ::launchWmanApp
    liveState.onRefreshModulesCatalog = ::refreshModulesCatalog
    liveState.onStartFilePicker = ::startFilePicker
    liveState.onStartSystemCdkPicker = { startSystemPicker(HubPickerTarget.LOCAL_CDK) }
    liveState.onInstallOrUpdateCatalogModule = ::installOrUpdateCatalogModule
    liveState.onUninstallModule = ::uninstallModule
    liveState.onRemoveCorruptModule = ::removeCorruptModule
    liveState.onRepairCorruptModule = ::installOrUpdateCatalogModule
    liveState.onDisableModule = ::disableModule
    liveState.onEnableModule = ::enableModule
    liveState.onDismissCatalogError = { container.modulesCatalogStateHolder.dismissCatalogError() }
    liveState.onDismissOperationError = { container.modulesCatalogStateHolder.dismissOperationError() }
    liveState.onDismissCatalogStatus = { container.modulesCatalogStateHolder.dismissStatusMessage() }
    liveState.onShowSnackbar = ::showSnackbar
    liveState.onRequestDirectStorageAccess = { requestDirectStorageAccess() }
    liveState.onUpdateOutputRootDir = ::updateOutputRootDir
    liveState.onShowDebugTokenDialog = { showDebugTokenDialog = true }
    liveState.onLanguageChange = ::applyAppLanguage
    liveState.onEnsureNotificationPermissionIfNeeded = ::ensureNotificationPermissionIfNeeded
    liveState.onShowCompactPush = { title, body, notifySystem ->
        showCompactPush(title = title, body = body, notifySystem = notifySystem)
    }
    liveState.onReplayOnboarding = { replayOnboarding = true }
    liveState.onCheckForAppUpdates = ::checkForAppUpdates
    liveState.onDownloadAppUpdate = ::downloadAppUpdate
    liveState.onCancelAppUpdate = { cancelApk.set(true) }
    liveState.onInstallDownloadedApk = ::installDownloadedApk
    liveState.onShareOutputFile = ::shareOutputFile
    liveState.onResolveModuleDisplayStrings = ::resolveModuleDisplayStrings
    liveState.onSafePopBackStack = { navController.safePopBackStack() }

    val navGraph = remember(navController) {
        navController.createGraph(startDestination = ROUTE_MAIN_TABS) {
            // Transparent zero-cost sentinel: MainTabs stays permanently mounted behind NavHost so
            // Shared Axis Z pop transitions animate at 60fps without recomposing the 3-tab pager.
            composable(route = ROUTE_MAIN_TABS) {
                Box(modifier = Modifier.fillMaxSize())
            }

            composable(route = ROUTE_SETTINGS_PERFORMANCE) {
                val activeExecutionProfile by container.realRepository.activeExecutionProfile.collectAsStateWithLifecycle()
                val taskHistory by container.preferencesStore.taskHistory.collectAsStateWithLifecycle()
                PerformanceScreen(
                    preferences = liveState.preferences,
                    activeTaskFlow = container.realRepository.activeTask,
                    queuedCountFlow = container.taskCoordinator.queuedCount,
                    engineLabel = liveState.engineLabel,
                    onPerformancePolicyChange = { policy ->
                        coroutineScope.launch {
                            persistPreferences {
                                container.preferencesStore.updatePreferences { it.copy(performancePolicy = policy) }
                            }
                        }
                    },
                    onNativeThreadsChange = { count ->
                        coroutineScope.launch {
                            persistPreferences {
                                container.preferencesStore.updatePreferences { it.copy(nativeThreads = count) }
                            }
                        }
                    },
                    onCancelActiveTask = { container.realRepository.cancelActiveTask() },
                    onOpenDebugBenchmark = {
                        if (BuildConfig.DEBUG) {
                            liveState.onNavigateSingleTop(ROUTE_DEBUG_PERFORMANCE)
                        }
                    },
                    onBack = { liveState.onSafePopBackStack() },
                    activeExecutionProfile = activeExecutionProfile,
                    activeMetricsFlow = container.realRepository.activeTaskMetrics,
                    taskHistory = taskHistory,
                )
            }

            composable(route = ROUTE_SETTINGS_APPEARANCE) {
                AppearanceSettingsScreen(
                    preferences = liveState.preferences,
                    onBack = { liveState.onSafePopBackStack() },
                    onThemeModeChange = { mode ->
                        coroutineScope.launch {
                            persistPreferences {
                                container.preferencesStore.updatePreferences { it.copy(themeMode = mode) }
                            }
                        }
                    },
                    onDynamicColorChange = { enabled ->
                        coroutineScope.launch {
                            persistPreferences {
                                container.preferencesStore.updatePreferences { it.copy(dynamicColor = enabled) }
                            }
                        }
                    },
                    onPureBlackChange = { enabled ->
                        coroutineScope.launch {
                            persistPreferences {
                                container.preferencesStore.updatePreferences { it.copy(pureBlack = enabled) }
                            }
                        }
                    },
                    onColorPaletteChange = { preset ->
                        coroutineScope.launch {
                            persistPreferences {
                                container.preferencesStore.updatePreferences { it.copy(colorPalette = preset) }
                            }
                        }
                    },
                )
            }

            composable(route = ROUTE_SETTINGS_NOTIFICATIONS) {
                NotificationSettingsScreen(
                    preferences = liveState.preferences,
                    onBack = { liveState.onSafePopBackStack() },
                    onCompletionNotificationsChange = { enabled ->
                        if (enabled) liveState.onEnsureNotificationPermissionIfNeeded()
                        coroutineScope.launch {
                            persistPreferences {
                                container.preferencesStore.updatePreferences {
                                    it.copy(completionNotificationsEnabled = enabled)
                                }
                            }
                        }
                    },
                    onSilentNotificationsChange = { silent ->
                        coroutineScope.launch {
                            persistPreferences {
                                container.preferencesStore.updatePreferences {
                                    it.copy(silentCompletionNotifications = silent)
                                }
                            }
                        }
                    },
                    onOpenSystemNotificationSettings = {
                        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        } else {
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        }
                        runCatching { context.startActivity(intent) }.onFailure {
                            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            runCatching { context.startActivity(fallback) }
                        }
                    },
                    onTestCompactNotification = {
                        if (liveState.preferences.completionNotificationsEnabled) {
                            liveState.onEnsureNotificationPermissionIfNeeded()
                        }
                        liveState.onShowCompactPush(
                            context.getString(R.string.notif_test_title),
                            context.getString(R.string.notif_test_body),
                            true,
                        )
                    },
                )
            }

            composable(route = ROUTE_SETTINGS_MODULE_ORDER) {
                ModuleOrderSettingsScreen(
                    entries = liveState.orderedModuleEntries,
                    isCustomized = liveState.preferences.moduleOrder.isNotEmpty(),
                    onSaveOrder = { orderedIds ->
                        coroutineScope.launch {
                            persistPreferences {
                                container.preferencesStore.updatePreferences {
                                    it.copy(moduleOrder = orderedIds)
                                }
                            }
                        }
                    },
                    onRestoreDefault = {
                        coroutineScope.launch {
                            val saved = persistPreferences {
                                container.preferencesStore.updatePreferences {
                                    it.copy(moduleOrder = emptyList())
                                }
                            }
                            if (saved) {
                                liveState.onShowSnackbar(context.getString(R.string.module_order_restored))
                            }
                        }
                    },
                    onBack = { liveState.onSafePopBackStack() },
                )
            }

            composable(route = ROUTE_SETTINGS_KEYS) {
                KeysSettingsScreen(
                    status = liveState.keyVaultStatus,
                    onImportKeysText = { rawText, curvesText ->
                        runCatching { container.userKeyVault.saveRawPayload(rawText, curvesText) }
                    },
                    onImportKeySet = { keySet ->
                        runCatching { container.userKeyVault.saveKeySet(keySet) }
                    },
                    onClearKeys = { container.userKeyVault.clear() },
                    onBack = { liveState.onSafePopBackStack() },
                    onShowMessage = { liveState.onShowSnackbar(it) },
                    onImportUnifiedSaveBundle = { bundle ->
                        withContext(Dispatchers.IO) {
                            container.saveToolsFeature.importUnifiedSaveBundle(bundle)
                        }
                    },
                    extraSection = if (container.saveToolsFeature.isIncluded) {
                        {
                            container.saveToolsFeature.KeysSettingsSection(
                                activeConsole = liveState.preferences.activeConsole,
                                consoleState = liveState.consoleState,
                                onOpenConsoleConnect = { liveState.onHandleConsoleChipClick() },
                                onShowMessage = { liveState.onShowSnackbar(it) },
                            )
                        }
                    } else {
                        null
                    },
                    storageAccessManager = container.storageAccessManager,
                    defaultOutputDir = liveState.preferences.defaultOutputDir,
                )
            }

            composable(route = ROUTE_SETTINGS_ABOUT) {
                AboutScreen(
                    releaseChangelog = liveState.appUpdateState.result?.latestRelease?.changelog,
                    engineLabel = liveState.engineLabel,
                    onBack = { liveState.onSafePopBackStack() },
                    onReplayOnboarding = { liveState.onReplayOnboarding() },
                    onOpenUrl = { url ->
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                            .onFailure { err ->
                                val base = context.getString(R.string.app_update_open_page_failed)
                                val msg = if (BuildConfig.DEBUG && !err.message.isNullOrBlank()) {
                                    "$base (${err.javaClass.simpleName})"
                                } else {
                                    base
                                }
                                liveState.onShowSnackbar(msg)
                            }
                    },
                    onDiagnosticsCopied = {
                        liveState.onShowCompactPush(
                            context.getString(R.string.about_diag_copied_title),
                            context.getString(R.string.about_diag_copied_body),
                            false,
                        )
                    },
                )
            }

            composable(route = ROUTE_APP_UPDATE) {
                AppUpdateScreen(
                    currentVersion = BuildConfig.VERSION_NAME,
                    state = liveState.appUpdateState,
                    autoCheckEnabled = liveState.preferences.autoCheckAppUpdates,
                    onBack = { liveState.onSafePopBackStack() },
                    onCheckNow = { liveState.onCheckForAppUpdates(false) },
                    onDownloadUpdate = { release -> liveState.onDownloadAppUpdate(release) },
                    onCancelDownload = { liveState.onCancelAppUpdate() },
                    onInstallApk = { apk -> liveState.onInstallDownloadedApk(apk) },
                    onOpenReleasePage = { url ->
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                            .onFailure { err ->
                                val base = context.getString(R.string.app_update_open_page_failed)
                                val msg = if (BuildConfig.DEBUG && !err.message.isNullOrBlank()) {
                                    "$base (${err.javaClass.simpleName})"
                                } else {
                                    base
                                }
                                liveState.onShowSnackbar(msg)
                            }
                    },
                    onAutoCheckChange = { enabled ->
                        coroutineScope.launch {
                            persistPreferences {
                                container.preferencesStore.updatePreferences { it.copy(autoCheckAppUpdates = enabled) }
                            }
                        }
                    },
                )
            }

            composable(route = ROUTE_DEBUG_PERFORMANCE) {
                val benchmarkState by container.benchmarkCoordinator.state.collectAsStateWithLifecycle()
                val taskHistory by container.preferencesStore.taskHistory.collectAsStateWithLifecycle()
                val activeProfile by container.realRepository.activeExecutionProfile.collectAsStateWithLifecycle()
                val telemetrySamples by container.realRepository.telemetrySamples.collectAsStateWithLifecycle()

                PkgPerformanceScreen(
                    benchmark = benchmarkState,
                    onStartBenchmark = { mode ->
                        container.benchmarkCoordinator.start(mode, liveState.preferences.defaultOutputDir)
                    },
                    onCancelBenchmark = { container.benchmarkCoordinator.cancel() },
                    activeTaskFlow = container.realRepository.activeTask,
                    activeMetricsFlow = container.realRepository.activeTaskMetrics,
                    queuedCountFlow = container.taskCoordinator.queuedCount,
                    taskHistory = taskHistory,
                    preferences = liveState.preferences,
                    engineLabel = liveState.engineLabel,
                    hardwareSummary = liveState.hardwareSummary,
                    activeExecutionProfile = activeProfile,
                    telemetrySamples = telemetrySamples,
                    onResetTelemetry = {
                        coroutineScope.launch { container.realRepository.resetTelemetry() }
                    },
                    onCancelActiveTask = { container.realRepository.cancelActiveTask() },
                    onClearHistory = {
                        coroutineScope.launch {
                            persistPreferences { container.preferencesStore.clearTaskHistory() }
                        }
                    },
                    onShareOutput = { path -> liveState.onShareOutputFile(path) },
                    onPerformancePolicyChange = { policy ->
                        coroutineScope.launch {
                            persistPreferences {
                                container.preferencesStore.updatePreferences { it.copy(performancePolicy = policy) }
                            }
                        }
                    },
                    onNativeThreadsChange = { count ->
                        coroutineScope.launch {
                            persistPreferences {
                                container.preferencesStore.updatePreferences { it.copy(nativeThreads = count) }
                            }
                        }
                    },
                    onBack = { liveState.onSafePopBackStack() },
                )
            }

            composable(route = ROUTE_PKG_STUDIO) {
                PkgStudioHostScreen(
                    controller = container.pkgStudioController,
                    storageAccessManager = container.storageAccessManager,
                    preferences = liveState.preferences,
                    activeConsole = liveState.preferences.activeConsole,
                    consoleState = liveState.consoleState,
                    wmanInstalled = liveState.isWmanInstalled,
                    isWideScreen = liveState.isWideScreen,
                    onOpenConsoleConnect = { liveState.onHandleConsoleChipClick() },
                    onOpenPerformance = { liveState.onNavigateSingleTop(ROUTE_SETTINGS_PERFORMANCE) },
                    onOpenKeysSettings = { liveState.onNavigateSingleTop(ROUTE_SETTINGS_KEYS) },
                    onOpenTasksPanel = { liveState.onOpenTasksPanel() },
                    keyVaultStatus = liveState.keyVaultStatus,
                    onRequestDirectStorage = { liveState.onRequestDirectStorageAccess() },
                    onBack = { liveState.onSafePopBackStack() },
                    onShowSnackbar = { liveState.onShowSnackbar(it) },
                    onLaunchIntent = { intent ->
                        runCatching { context.startActivity(intent) }.onFailure { err ->
                            val fallback = context.getString(R.string.error_share)
                            liveState.onShowSnackbar(if (BuildConfig.DEBUG) err.message?.takeIf { it.isNotBlank() } ?: fallback else fallback)
                        }
                    },
                )
            }

            composable(route = ROUTE_ISO_TOOLS) {
                IsoToolsHostScreen(
                    controller = container.isoToolsController,
                    storageAccessManager = container.storageAccessManager,
                    preferences = liveState.preferences,
                    activeConsole = liveState.preferences.activeConsole,
                    consoleState = liveState.consoleState,
                    wmanInstalled = liveState.isWmanInstalled,
                    isWideScreen = liveState.isWideScreen,
                    onOpenConsoleConnect = { liveState.onHandleConsoleChipClick() },
                    onOpenPerformance = { liveState.onNavigateSingleTop(ROUTE_SETTINGS_PERFORMANCE) },
                    onOpenKeysSettings = { liveState.onNavigateSingleTop(ROUTE_SETTINGS_KEYS) },
                    onOpenTasksPanel = { liveState.onOpenTasksPanel() },
                    keyVaultStatus = liveState.keyVaultStatus,
                    onRequestDirectStorage = { liveState.onRequestDirectStorageAccess() },
                    onBack = { liveState.onSafePopBackStack() },
                    onShowSnackbar = { liveState.onShowSnackbar(it) },
                    onLaunchIntent = { intent ->
                        runCatching { context.startActivity(intent) }.onFailure { err ->
                            val fallback = context.getString(R.string.error_share)
                            liveState.onShowSnackbar(if (BuildConfig.DEBUG) err.message?.takeIf { it.isNotBlank() } ?: fallback else fallback)
                        }
                    },
                )
            }

            composable(route = ROUTE_SAVE_TOOLS) {
                container.saveToolsFeature.HostScreen(
                    storageAccessManager = container.storageAccessManager,
                    preferences = liveState.preferences,
                    activeConsole = liveState.preferences.activeConsole,
                    consoleState = liveState.consoleState,
                    wmanInstalled = liveState.isWmanInstalled,
                    isWideScreen = liveState.isWideScreen,
                    onOpenConsoleConnect = { liveState.onHandleConsoleChipClick() },
                    onOpenPerformance = { liveState.onNavigateSingleTop(ROUTE_SETTINGS_PERFORMANCE) },
                    onOpenKeysSettings = { liveState.onNavigateSingleTop(ROUTE_SETTINGS_KEYS) },
                    onOpenTasksPanel = { liveState.onOpenTasksPanel() },
                    onRequestDirectStorage = { liveState.onRequestDirectStorageAccess() },
                    onBack = { liveState.onSafePopBackStack() },
                    onShowSnackbar = { liveState.onShowSnackbar(it) },
                    onLaunchIntent = { intent ->
                        runCatching { context.startActivity(intent) }.onFailure { err ->
                            val fallback = context.getString(R.string.error_share)
                            liveState.onShowSnackbar(if (BuildConfig.DEBUG) err.message?.takeIf { it.isNotBlank() } ?: fallback else fallback)
                        }
                    },
                )
            }

            composable(
                route = ROUTE_MODULE_HOST,
                arguments = listOf(
                    navArgument("moduleId") { type = NavType.StringType },
                    navArgument("nonce") {
                        type = NavType.IntType
                        defaultValue = 0
                    },
                    navArgument("uri") {
                        type = NavType.StringType
                        defaultValue = ""
                    },
                ),
            ) { entry ->
                val moduleId = entry.arguments?.getString("moduleId").orEmpty()
                val launchUri = entry.arguments?.getString("uri")?.takeIf { it.isNotBlank() }
                val mods = liveState.installedModules
                val currentLocale = liveState.localeTag
                val record = remember(mods, moduleId) {
                    mods.firstOrNull { it.manifest.id == moduleId }
                }
                val moduleTitle = remember(record, currentLocale, moduleId) {
                    record?.let { liveState.onResolveModuleDisplayStrings(it).first }
                        ?: if (BuildConfig.DEBUG) moduleId else context.getString(R.string.modules_title)
                }

                val picker = dev.celldroid.kit.ui.modules.rememberModulePicker()
                var controller by remember(moduleId, launchUri) {
                    mutableStateOf<ModuleScreenController?>(null)
                }
                var loadError by remember(moduleId, launchUri) {
                    mutableStateOf<String?>(null)
                }

                LaunchedEffect(moduleId, launchUri) {
                    controller = null
                    loadError = null
                    val outcome = withContext(Dispatchers.IO) {
                        runCatching {
                            if (!container.awaitDisabledStateReadyOrLoadError()) {
                                throw container.preferencesStore.loadError.value
                                    ?: java.io.IOException("Preferences load error")
                            }
                            container.cdkModuleRegistry.startBootstrapAsync(container.appScope)
                            container.cdkModuleRegistry.awaitBootstrapReady()
                            val module = container.cdkModuleRegistry.loadModule(moduleId)
                            val host = container.createModuleHostServices(
                                moduleId = moduleId,
                                pick = picker::pick,
                                pickMultiple = picker::pickMultiple,
                                inspect = { file ->
                                    coroutineScope.launch {
                                        container.pkgStudioController.openLocalPackage(file)
                                        liveState.onNavigateSingleTop(ROUTE_PKG_STUDIO)
                                    }
                                },
                                moduleDisplayName = moduleTitle,
                            )
                            module.createScreen(host, launchUri)
                        }
                    }
                    outcome.onSuccess { created ->
                        controller = created
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        val friendly = context.getString(R.string.modules_open_failed_friendly)
                        loadError = if (BuildConfig.DEBUG && !err.message.isNullOrBlank()) {
                            "$friendly\n${err.message}"
                        } else {
                            friendly
                        }
                    }
                }

                val activeController = controller
                if (activeController != null) {
                    ModuleHostScreen(
                        title = moduleTitle,
                        controller = activeController,
                        onBack = { liveState.onSafePopBackStack() },
                        activeConsole = liveState.preferences.activeConsole,
                        consoleState = liveState.consoleState,
                        onOpenConsoleConnect = { liveState.onHandleConsoleChipClick() },
                        activeTaskFlow = container.realRepository.activeTask,
                        activeMetricsFlow = container.realRepository.activeTaskMetrics,
                        onOpenTasksPanel = { liveState.onOpenTasksPanel() },
                    )
                } else {
                    Scaffold(
                        modifier = Modifier.fillMaxSize(),
                        containerColor = MaterialTheme.colorScheme.background,
                        contentColor = MaterialTheme.colorScheme.onBackground,
                        topBar = {
                            TopAppBar(
                                colors = TopAppBarDefaults.topAppBarColors(
                                    containerColor = Color.Transparent,
                                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                                ),
                                title = { Text(moduleTitle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            )
                        },
                    ) { innerPadding ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding)
                                .padding(MdSpacing.lg),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (loadError != null) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(40.dp),
                                    )
                                    Text(
                                        text = loadError.orEmpty(),
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Button(
                                        onClick = { liveState.onSafePopBackStack() },
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Text(stringResource(R.string.action_back))
                                    }
                                }
                            } else {
                                ContainedLoadingIndicator(modifier = Modifier.size(48.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    val consoleVisualState = rememberConsoleSelectorVisualState(
        connectionState = consoleState,
        isHeaderObscured = isLaunchSplashVisible || isConnectOpen,
        isBalloonSuppressed = showOnboarding,
    )
    var pagerContainerLeftInRoot by remember { mutableFloatStateOf(0f) }
    val subScreenAnchorScope = remember { ConsoleBalloonAnchorScope(key = "subscreen") }
    CompositionLocalProvider(
        LocalModalOverlayHost provides modalOverlayHost,
        LocalConsoleSelectorVisualState provides consoleVisualState,
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                AnimatedContent(
                    targetState = showOnboarding,
                    transitionSpec = {
                        PkgStudioMotion.sharedAxisZEnter(reducedMotion, motionScheme) togetherWith
                            PkgStudioMotion.sharedAxisZExit(reducedMotion, motionScheme)
                    },
                    label = "onboardingGate",
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics {
                            if (backgroundHiddenForA11y) {
                                hideFromAccessibility()
                            }
                        },
                ) { isOnboarding ->
                    if (isOnboarding) {
                        OnboardingScreen(
                            consoleState = consoleState,
                            hasAllFilesAccess = hasAllFilesAccess,
                            onOpenConnectDialog = { connectTargetKey = "NEW" },
                            onRequestAllFilesAccess = { requestDirectStorageAccess() },
                            selectedLanguage = preferences.appLanguage,
                            onSelectLanguage = ::applyAppLanguage,
                            isReplay = replayOnboarding,
                            onDismissReplay = { replayOnboarding = false },
                            onFinish = {
                                val firstLaunch = !onboardingCompleted
                                coroutineScope.launch {
                                    val saved = container.persistOnboardingCompleted()
                                    if (saved) {
                                        onboardingCompleted = true
                                        replayOnboarding = false
                                        if (firstLaunch && preferences.completionNotificationsEnabled) {
                                            ensureNotificationPermissionIfNeeded()
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Row(modifier = Modifier.fillMaxSize()) {
                            WideNavigationRail(
                                isWideScreen = isWideScreen,
                                hasSubScreenState = hasSubScreenState,
                                activeTabIndex = activeTabIndex,
                                reducedMotion = reducedMotion,
                                onSelectTab = ::selectTab,
                            )

                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxSize(),
                            ) {
                                val mainTabsScale by animateFloatAsState(
                                    targetValue = if (!reducedMotion && hasSubScreenState.value) 1.06f else 1f,
                                    animationSpec = if (reducedMotion) snap() else PkgStudioMotion.sharedAxisZScaleSpec(),
                                    label = "mainTabsZScale",
                                )
                                MainTabsBackHandler(
                                    hasSubScreenState = hasSubScreenState,
                                    pagerState = pagerState,
                                    overlaysClear = overlaysClear,
                                    onBackToTools = { selectTab(TopTab.TOOLS) },
                                )
                                Surface(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            scaleX = mainTabsScale
                                            scaleY = mainTabsScale
                                        }
                                        .semantics {
                                            if (hasSubScreenState.value) {
                                                hideFromAccessibility()
                                            }
                                        },
                                    color = MaterialTheme.colorScheme.background,
                                    contentColor = MaterialTheme.colorScheme.onBackground,
                                ) {
                                    Box(modifier = Modifier.fillMaxSize()) {
                                        HorizontalPager(
                                            state = pagerState,
                                            key = { TopTab.entries[it].id },
                                            beyondViewportPageCount = hubBeyondViewportCount,
                                            pageSize = PageSize.Fill,
                                            flingBehavior = PagerDefaults.flingBehavior(
                                                state = pagerState,
                                                snapAnimationSpec = PkgStudioMotion.pagerSnapSpec(),
                                            ),
                                            contentPadding = PaddingValues(0.dp),
                                            pageSpacing = 0.dp,
                                            userScrollEnabled = overlaysClear && !hasSubScreenState.value,
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .onGloballyPositioned { coords ->
                                                    pagerContainerLeftInRoot = coords.positionInRoot().x
                                                },
                                        ) { page ->
                                            var pageLeftInRoot by remember(page) { mutableFloatStateOf(0f) }
                                            val pageAnchorScope = remember(page) {
                                                ConsoleBalloonAnchorScope(
                                                    key = "tab_$page",
                                                    pageOffsetXInContainer = { pageLeftInRoot - pagerContainerLeftInRoot },
                                                )
                                            }
                                            CompositionLocalProvider(
                                                LocalConsoleBalloonAnchorScope provides pageAnchorScope,
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxSize()
                                                        .onGloballyPositioned { coords ->
                                                            pageLeftInRoot = coords.positionInRoot().x
                                                        },
                                                ) {
                                            val prefs = liveState.preferences
                                            when (TopTab.entries[page]) {
                                                TopTab.TOOLS -> HubHomeScreen(
                                                    embeddedApps = buildList {
                                                        add(
                                                            HubEmbeddedApp(
                                                                id = PKG_STUDIO_BUILTIN_ID,
                                                                title = stringResource(R.string.pkg_studio_title),
                                                                subtitle = stringResource(R.string.hub_pkg_studio_subtitle),
                                                                icon = Icons.Rounded.Inventory2,
                                                                onOpen = {
                                                                    container.pkgStudioController.selectTab(PkgStudioTab.OPEN)
                                                                    liveState.onNavigateSingleTop(ROUTE_PKG_STUDIO)
                                                                },
                                                            ),
                                                        )
                                                        add(
                                                            HubEmbeddedApp(
                                                                id = ISO_TOOLS_BUILTIN_ID,
                                                                title = stringResource(R.string.hub_iso_tools_title),
                                                                subtitle = stringResource(R.string.hub_iso_tools_subtitle),
                                                                icon = Icons.Rounded.Album,
                                                                onOpen = {
                                                                    container.isoToolsController.selectTab(IsoToolsTab.OPEN)
                                                                    liveState.onNavigateSingleTop(ROUTE_ISO_TOOLS)
                                                                },
                                                            ),
                                                        )
                                                        if (container.saveToolsFeature.isIncluded) {
                                                            add(
                                                                HubEmbeddedApp(
                                                                    id = container.saveToolsFeature.builtInModuleId,
                                                                    title = container.saveToolsFeature.hubCardTitle(),
                                                                    subtitle = container.saveToolsFeature.hubCardSubtitle(),
                                                                    icon = Icons.Rounded.SaveAlt,
                                                                    onOpen = {
                                                                        container.saveToolsFeature.resetToOpenTab()
                                                                        liveState.onNavigateSingleTop(container.saveToolsFeature.route)
                                                                    },
                                                                ),
                                                            )
                                                        }
                                                    },
                                                    installedModules = liveState.hubInstalledModules,
                                                    isWmanInstalled = liveState.isWmanInstalled,
                                                    wmanShortcutEnabled = prefs.showWmanShortcut,
                                                    activeConsole = prefs.activeConsole,
                                                    consoleState = liveState.consoleState,
                                                    availableAppUpdateVersion = liveState.availableAppUpdateVersion,
                                                    activeTaskFlow = container.realRepository.activeTask,
                                                    activeMetricsFlow = container.realRepository.activeTaskMetrics,
                                                    debugEngineLabel = if (BuildConfig.DEBUG) liveState.engineLabel else "",
                                                    onOpenWmanShortcut = { liveState.onLaunchWmanApp() },
                                                    onOpenConsoleConnect = { liveState.onHandleConsoleChipClick() },
                                                    onOpenModule = { moduleId -> liveState.onOpenModuleHost(moduleId) },
                                                    onOpenMoreModules = { liveState.onSelectTab(TopTab.MODULES) },
                                                    onOpenAppUpdate = { liveState.onNavigateSingleTop(ROUTE_APP_UPDATE) },
                                                    onOpenTaskProgress = { liveState.onOpenTasksPanel() },
                                                    moduleOrder = prefs.moduleOrder,
                                                    onOpenTasksPanel = { liveState.onOpenTasksPanel() },
                                                )

                                                TopTab.MODULES -> ModulesScreen(
                                                    state = liveState.modulesHubState,
                                                    onRefreshCatalog = { liveState.onRefreshModulesCatalog(true) },
                                                    onImportLocalCdk = { liveState.onStartSystemCdkPicker() },
                                                    onInstallOrUpdate = { moduleId -> liveState.onInstallOrUpdateCatalogModule(moduleId) },
                                                    onOpenModule = { moduleId -> liveState.onOpenModuleHost(moduleId) },
                                                    onUninstallModule = { moduleId -> liveState.onUninstallModule(moduleId) },
                                                    onRemoveCorruptModule = { moduleId -> liveState.onRemoveCorruptModule(moduleId) },
                                                    onRepairCorruptModule = { moduleId -> liveState.onRepairCorruptModule(moduleId) },
                                                    onDisableModule = { moduleId -> liveState.onDisableModule(moduleId) },
                                                    onEnableModule = { moduleId -> liveState.onEnableModule(moduleId) },
                                                    activeConsole = prefs.activeConsole,
                                                    consoleState = liveState.consoleState,
                                                    onOpenConsoleConnect = { liveState.onHandleConsoleChipClick() },
                                                    isWmanInstalled = liveState.isWmanInstalled,
                                                    wmanShortcutEnabled = prefs.showWmanShortcut,
                                                    onToggleWmanShortcut = {
                                                        val next = !liveState.preferences.showWmanShortcut
                                                        coroutineScope.launch {
                                                            val saved = persistPreferences {
                                                                container.preferencesStore.updatePreferences { it.copy(showWmanShortcut = next) }
                                                            }
                                                            if (saved) {
                                                                liveState.onShowSnackbar(
                                                                    context.getString(
                                                                        if (next) R.string.wman_shortcut_added else R.string.wman_shortcut_removed,
                                                                    ),
                                                                )
                                                            }
                                                        }
                                                    },
                                                    onLaunchWman = { liveState.onLaunchWmanApp() },
                                                    onDismissError = { liveState.onDismissCatalogError() },
                                                    onDismissOperationError = { liveState.onDismissOperationError() },
                                                    onDismissStatus = { liveState.onDismissCatalogStatus() },
                                                    activeTaskFlow = container.realRepository.activeTask,
                                                    activeMetricsFlow = container.realRepository.activeTaskMetrics,
                                                    onOpenTasksPanel = { liveState.onOpenTasksPanel() },
                                                    showTechnicalDetails = BuildConfig.DEBUG,
                                                )

                                                TopTab.SETTINGS -> SettingsScreen(
                                                    preferences = prefs,
                                                    activeConsole = prefs.activeConsole,
                                                    consoleState = liveState.consoleState,
                                                    onOpenConsoleConnect = { liveState.onHandleConsoleChipClick() },
                                                    isWmanInstalled = liveState.isWmanInstalled,
                                                    hasAllFilesAccess = liveState.hasAllFilesAccess,
                                                    availableAppUpdateVersion = liveState.availableAppUpdateVersion,
                                                    showTechnicalDetails = BuildConfig.DEBUG,
                                                    privateTokenConfigured = liveState.privateTokenConfigured,
                                                    hardwareSummary = liveState.hardwareSummary,
                                                    engineLabel = liveState.engineLabel,
                                                    onOpenAppearance = { liveState.onNavigateSingleTop(ROUTE_SETTINGS_APPEARANCE) },
                                                    onOpenNotifications = { liveState.onNavigateSingleTop(ROUTE_SETTINGS_NOTIFICATIONS) },
                                                    onOpenModuleOrder = { liveState.onNavigateSingleTop(ROUTE_SETTINGS_MODULE_ORDER) },
                                                    onOpenPerformance = { liveState.onNavigateSingleTop(ROUTE_SETTINGS_PERFORMANCE) },
                                                    onOpenKeys = { liveState.onNavigateSingleTop(ROUTE_SETTINGS_KEYS) },
                                                    keyVaultStatus = liveState.keyVaultStatus,
                                                    saveKeysSummary = if (container.saveToolsFeature.isIncluded) {
                                                        container.saveToolsFeature.settingsKeysSubtitleAddon()
                                                    } else {
                                                        null
                                                    },
                                                    onOpenAppUpdate = { liveState.onNavigateSingleTop(ROUTE_APP_UPDATE) },
                                                    onPickDefaultOutputDir = { liveState.onStartFilePicker(HubPickerTarget.DEFAULT_OUTPUT_DIR) },
                                                    onDefaultOutputDirChange = { dir -> liveState.onUpdateOutputRootDir(dir) },
                                                    onRestoreDefaultOutputDir = {
                                                        liveState.onUpdateOutputRootDir(CellDroidWorkspaceDirs.defaultRootDir().absolutePath)
                                                    },
                                                    onRequestAllFilesAccess = { liveState.onRequestDirectStorageAccess() },
                                                    onLanguageChange = { language -> liveState.onLanguageChange(language) },
                                                    onWmanShortcutChange = { enabled ->
                                                        coroutineScope.launch {
                                                            persistPreferences {
                                                                container.preferencesStore.updatePreferences { it.copy(showWmanShortcut = enabled) }
                                                            }
                                                        }
                                                    },
                                                    onBackupSfoChange = { enabled ->
                                                        coroutineScope.launch {
                                                            persistPreferences {
                                                                container.preferencesStore.updatePreferences { it.copy(backupSfoOnSave = enabled) }
                                                            }
                                                        }
                                                    },
                                                    onSaveManifestChange = { enabled ->
                                                        coroutineScope.launch {
                                                            persistPreferences {
                                                                container.preferencesStore.updatePreferences { it.copy(saveRepackManifest = enabled) }
                                                            }
                                                        }
                                                    },
                                                    onOpenAbout = { liveState.onNavigateSingleTop(ROUTE_SETTINGS_ABOUT) },
                                                    onOpenPrivateTokenDialog = { liveState.onShowDebugTokenDialog() },
                                                    activeTaskFlow = container.realRepository.activeTask,
                                                    activeMetricsFlow = container.realRepository.activeTaskMetrics,
                                                    onOpenTasksPanel = { liveState.onOpenTasksPanel() },
                                                )
                                            }
                                                }
                                            }
                                        }

                                        if (!isWideScreen) {
                                            CellDroidFloatingPillBar(
                                                tabs = pillTabs,
                                                selectedIndex = activeTabIndex,
                                                pageOffsetProvider = {
                                                    (pagerState.currentPage + pagerState.currentPageOffsetFraction)
                                                        .coerceIn(0f, TopTab.entries.lastIndex.toFloat())
                                                },
                                                reducedMotion = reducedMotion,
                                                onSelectIndex = { idx ->
                                                    TopTab.entries.getOrNull(idx)?.let { selectTab(it) }
                                                },
                                                modifier = Modifier.align(Alignment.BottomCenter),
                                            )
                                        }
                                    }
                                }

                                CompositionLocalProvider(
                                    LocalConsoleBalloonAnchorScope provides subScreenAnchorScope,
                                ) {
                                    NavHost(
                                        navController = navController,
                                        graph = navGraph,
                                        enterTransition = {
                                            PkgStudioMotion.sharedAxisZEnter(liveState.reducedMotion, liveState.motionScheme)
                                        },
                                        exitTransition = {
                                            PkgStudioMotion.sharedAxisZExit(liveState.reducedMotion, liveState.motionScheme)
                                        },
                                        popEnterTransition = {
                                            PkgStudioMotion.sharedAxisZPopEnter(liveState.reducedMotion, liveState.motionScheme)
                                        },
                                        popExitTransition = {
                                            PkgStudioMotion.sharedAxisZPopExit(liveState.reducedMotion, liveState.motionScheme)
                                        },
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                                DisposableEffect(navController, navGraph) {
                                    isNavHostMounted = true
                                    onDispose {
                                        isNavHostMounted = false
                                    }
                                }

                                AdaptiveSnackbarHost(
                                    isWideScreen = isWideScreen,
                                    hasSubScreenState = hasSubScreenState,
                                    currentRouteState = currentRouteState,
                                    snackbarHostState = snackbarHostState,
                                    reducedMotion = reducedMotion,
                                    modifier = Modifier.align(Alignment.BottomCenter),
                                )
                            }
                        }
                    }
                }

                ConsoleConfirmationBalloonOverlay(
                    visualState = consoleVisualState,
                    activeAnchorResolver = {
                        if (hasSubScreenState.value) {
                            consoleVisualState.latestAnchorForScope("subscreen")
                        } else {
                            val exactPos = (pagerState.currentPage + pagerState.currentPageOffsetFraction)
                                .coerceIn(0f, TopTab.entries.lastIndex.toFloat())
                            val lowerIdx = exactPos.toInt().coerceIn(0, TopTab.entries.lastIndex)
                            val upperIdx = (lowerIdx + 1).coerceAtMost(TopTab.entries.lastIndex)
                            val frac = (exactPos - lowerIdx.toFloat()).coerceIn(0f, 1f)
                            val a = consoleVisualState.latestAnchorForScope("tab_$lowerIdx")
                            val b = consoleVisualState.latestAnchorForScope("tab_$upperIdx")
                            when {
                                a != null && b != null -> Offset(
                                    x = a.x + (b.x - a.x) * frac,
                                    y = a.y + (b.y - a.y) * frac,
                                )
                                a != null -> a
                                b != null -> b
                                else -> consoleVisualState.anyTabAnchor()
                            }
                        }
                    },
                    hiddenByModal = showOnboarding ||
                        isConnectOpen ||
                        isLaunchSplashVisible ||
                        showConsoleStatusSheet ||
                        showConsoleSwitcher ||
                        hasVisibleModalDialog,
                    modifier = Modifier.fillMaxSize(),
                )

                val connectTransitionState = remember { MutableTransitionState(false) }
                connectTransitionState.targetState = isConnectOpen
                if (isConnectOpen || connectTransitionState.currentState || !connectTransitionState.isIdle) {
                    lastConnectTarget?.let { target ->
                        val editing = (target as? ConnectTarget.Edit)?.profile
                        val connectTransition = rememberTransition(connectTransitionState, label = "connectConsoleOverlay")
                        val blockerInteraction = remember { MutableInteractionSource() }
                        BackHandler(enabled = isConnectOpen) { connectTargetKey = null }
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable(
                                    interactionSource = blockerInteraction,
                                    indication = null,
                                ) {}
                                .semantics {
                                    if (hasVisibleModalDialog) {
                                        hideFromAccessibility()
                                    }
                                },
                        ) {
                            connectTransition.AnimatedVisibility(
                                visible = { it },
                                enter = PkgStudioMotion.sharedAxisZEnter(reducedMotion, motionScheme),
                                exit = PkgStudioMotion.sharedAxisZPopExit(reducedMotion, motionScheme),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                ConnectConsoleScreen(
                                    editingProfile = editing,
                                    connectionManager = container.consoleConnectionManager,
                                    preferencesStore = container.preferencesStore,
                                    onConnected = { connectTargetKey = null },
                                    onCancel = { connectTargetKey = null },
                                )
                            }
                        }
                    }
                }

                CellDroidModalOverlayLayer(
                    host = modalOverlayHost,
                    modifier = Modifier.fillMaxSize(),
                )

                CompactPushBannerStack(
                    banners = pushBanners,
                    reducedMotion = reducedMotion,
                    onDismiss = { id -> pushQueue.dismiss(id) },
                    onInteractionChange = { pushBannerPaused = it },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 4.dp),
                )
            }
        }

        val connectedSnapshot = (consoleState as? ConsoleConnectionState.Connected) ?: retainedConnectedSnapshot
        if (showConsoleStatusSheet && connectedSnapshot != null) {
            val activeProfile = preferences.consoles.firstOrNull { it.id == connectedSnapshot.profileId }
                ?: preferences.activeConsole
                ?: ConsoleProfile(
                    id = connectedSnapshot.profileId,
                    name = connectedSnapshot.name,
                    host = connectedSnapshot.host,
                    port = connectedSnapshot.port,
                    isActive = true,
                )
            ConsoleStatusBottomSheet(
                connected = connectedSnapshot,
                wmanInstalled = isWmanInstalled,
                onRefresh = { container.consoleConnectionManager.refreshStatusOnce(activeProfile) },
                onDisconnect = {
                    showConsoleStatusSheet = false
                    retainedConnectedSnapshot = null
                    container.consoleConnectionManager.disconnectManually()
                },
                onSwitchConsole = {
                    showConsoleStatusSheet = false
                    retainedConnectedSnapshot = null
                    if (preferences.consoles.isEmpty()) {
                        connectTargetKey = "NEW"
                    } else {
                        showConsoleSwitcher = true
                    }
                },
                onOpenInWman = {
                    showConsoleStatusSheet = false
                    retainedConnectedSnapshot = null
                    launchWmanApp()
                },
                onDismiss = {
                    showConsoleStatusSheet = false
                    if (consoleState !is ConsoleConnectionState.Connected) {
                        retainedConnectedSnapshot = null
                    }
                },
            )
        }

        if (showTasksSheet) {
            val activeTask by container.realRepository.activeTask.collectAsStateWithLifecycle()
            val activeMetrics by container.realRepository.activeTaskMetrics.collectAsStateWithLifecycle()
            val queuedCount by container.taskCoordinator.queuedCount.collectAsStateWithLifecycle()
            val taskHistory by container.preferencesStore.taskHistory.collectAsStateWithLifecycle()
            TasksHistoryBottomSheet(
                activeTask = activeTask,
                activeMetrics = activeMetrics,
                queuedCount = queuedCount,
                taskHistory = taskHistory,
                onCancelActiveTask = { container.realRepository.cancelActiveTask() },
                onClearHistory = {
                    coroutineScope.launch {
                        persistPreferences { container.preferencesStore.clearTaskHistory() }
                    }
                },
                onOpenOutputFolder = ::openTaskOutputFolder,
                onDismiss = { showTasksSheet = false },
            )
        }

        if (showConsoleSwitcher) {
            ConsoleSwitcherSheet(
                consoles = preferences.consoles,
                activeConsoleId = preferences.activeConsoleId,
                onSelect = { profile ->
                    coroutineScope.launch {
                        val saved = persistPreferences {
                            container.preferencesStore.setActiveConsole(profile.id)
                        }
                        if (saved) {
                            retainedConnectedSnapshot = null
                            container.consoleConnectionManager.selectProfile(profile)
                            showConsoleSwitcher = false
                        }
                    }
                },
                onAddNew = {
                    showConsoleSwitcher = false
                    connectTargetKey = "NEW"
                },
                onEdit = { profile ->
                    showConsoleSwitcher = false
                    connectTargetKey = "EDIT:${profile.id}"
                },
                onDelete = { profile ->
                    coroutineScope.launch {
                        if (persistPreferences { container.preferencesStore.removeConsole(profile.id) }) {
                            if (retainedConnectedSnapshot?.profileId == profile.id) {
                                retainedConnectedSnapshot = null
                            }
                            val remaining = container.preferencesStore.preferences.value.activeConsole
                            container.consoleConnectionManager.onConsoleRemoved(remaining)
                        }
                    }
                },
                onDismiss = { showConsoleSwitcher = false },
            )
        }

        PrivateCatalogTokenDialog(
            visible = BuildConfig.DEBUG && showDebugTokenDialog,
            hasConfiguredToken = privateTokenConfigured,
            onDismiss = { showDebugTokenDialog = false },
            onSaveToken = { token ->
                container.saveCatalogToken(token)
                privateTokenConfigured = !container.readCatalogToken().isNullOrBlank()
                showDebugTokenDialog = false
                refreshModulesCatalog(force = true)
            },
        )

        val pickerMode = storageBrowserMode
        val pickerTarget = activePickerTarget
        if (pickerMode != null && pickerTarget != null) {
            StorageBrowserSheet(
                mode = pickerMode,
                storageAccessManager = container.storageAccessManager,
                defaultOutputDir = preferences.defaultOutputDir,
                initialDirectory = storageBrowserInitialDir,
                onSelectFile = { selected ->
                    storageBrowserMode = null
                    activePickerTarget = null
                    if (pickerTarget == HubPickerTarget.LOCAL_CDK) {
                        importLocalCdkFile(selected)
                    }
                },
                onSelectFolder = { folder ->
                    storageBrowserMode = null
                    activePickerTarget = null
                    if (pickerTarget == HubPickerTarget.DEFAULT_OUTPUT_DIR) {
                        updateOutputRootDir(folder.absolutePath)
                    }
                },
                onUseSystemPicker = {
                    storageBrowserMode = null
                    startSystemPicker(pickerTarget)
                },
                onDismiss = {
                    storageBrowserMode = null
                    activePickerTarget = null
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun WideNavigationRail(
    isWideScreen: Boolean,
    hasSubScreenState: State<Boolean>,
    activeTabIndex: Int,
    reducedMotion: Boolean,
    onSelectTab: (TopTab) -> Unit,
) {
    val motionScheme = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = isWideScreen && !hasSubScreenState.value,
        enter = PkgStudioMotion.railEnter(reducedMotion, motionScheme),
        exit = PkgStudioMotion.railExit(reducedMotion, motionScheme),
    ) {
        NavigationRail(modifier = Modifier.fillMaxHeight()) {
            Spacer(Modifier.height(MdSpacing.md))
            TopTab.entries.forEach { tab ->
                val selected = activeTabIndex == tab.ordinal
                val label = stringResource(tab.labelRes)
                NavigationRailItem(
                    selected = selected,
                    onClick = { onSelectTab(tab) },
                    icon = {
                        Icon(
                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                            contentDescription = null,
                        )
                    },
                    label = {
                        Text(
                            text = label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun MainTabsBackHandler(
    hasSubScreenState: State<Boolean>,
    pagerState: PagerState,
    overlaysClear: Boolean,
    onBackToTools: () -> Unit,
) {
    BackHandler(
        enabled = !hasSubScreenState.value &&
            pagerState.currentPage != TopTab.TOOLS.ordinal &&
            overlaysClear,
        onBack = onBackToTools,
    )
}

@Composable
private fun AdaptiveSnackbarHost(
    isWideScreen: Boolean,
    hasSubScreenState: State<Boolean>,
    currentRouteState: State<String?>,
    snackbarHostState: SnackbarHostState,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier,
) {
    var paused by remember { mutableStateOf(false) }
    val currentData = snackbarHostState.currentSnackbarData
    LaunchedEffect(currentData) {
        paused = false
        val data = currentData ?: return@LaunchedEffect
        var remainingMs = if (data.visuals.actionLabel != null) 4_000L else 2_800L
        val tickMs = 100L
        while (remainingMs > 0L) {
            delay(tickMs)
            if (!paused && snackbarHostState.currentSnackbarData == data) {
                remainingMs -= tickMs
            }
        }
        if (snackbarHostState.currentSnackbarData == data) {
            data.dismiss()
        }
    }

    val currentRoute = currentRouteState.value
    val bottomPadding = if (
        !isWideScreen &&
        (!hasSubScreenState.value || currentRoute == ROUTE_PKG_STUDIO || currentRoute == ROUTE_ISO_TOOLS || currentRoute == ROUTE_SAVE_TOOLS)
    ) {
        88.dp
    } else {
        MdSpacing.md
    }

    SnackbarHost(
        hostState = snackbarHostState,
        modifier = modifier
            .navigationBarsPadding()
            .padding(bottom = bottomPadding),
    ) { data ->
        SwipeDismissNotificationContainer(
            onDismiss = { data.dismiss() },
            dismissKey = data,
            reducedMotion = reducedMotion,
            onInteractionChange = { paused = it },
        ) {
            Snackbar(snackbarData = data)
        }
    }
}

private fun NavController.safePopBackStack(): Boolean {
    val current = currentBackStackEntry ?: return false
    if (!current.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return false
    if (previousBackStackEntry == null) return false
    return popBackStack()
}

private fun cleanupOldSafImports(cacheDir: File) {
    val safDir = File(cacheDir, "saf_imports")
    if (!safDir.isDirectory) return
    val cutoff = System.currentTimeMillis() - 6L * 60L * 60L * 1000L
    safDir.listFiles()?.forEach { child ->
        if (child.isFile && child.lastModified() < cutoff) {
            runCatching { child.delete() }
        }
    }
}

private fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? = runCatching {
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
        } else {
            null
        }
    }
}.getOrNull()

internal fun shouldConsumeExternalUriOnLoadError(error: Throwable?): Boolean =
    error is dev.celldroid.kit.data.PreferencesCorruptionException
