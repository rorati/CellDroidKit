package dev.celldroid.kit.ui.navigation

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.celldroid.api.ModuleScreenController
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.R
import dev.celldroid.kit.di.AppContainer
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.module.CdkCatalogFetchResult
import dev.celldroid.kit.module.InstalledModuleRecord
import dev.celldroid.kit.service.SystemNotificationCategory
import dev.celldroid.kit.storage.CellDroidWorkspaceDirs
import dev.celldroid.kit.ui.components.CellDroidFloatingPillBar
import dev.celldroid.kit.ui.components.CompactPushBanner
import dev.celldroid.kit.ui.components.CompactPushState
import dev.celldroid.kit.ui.components.ConsoleSwitcherSheet
import dev.celldroid.kit.ui.components.FloatingPillTabItem
import dev.celldroid.kit.ui.components.StorageBrowserSheet
import dev.celldroid.kit.ui.components.StoragePickerMode
import dev.celldroid.kit.ui.i18n.CellDroidLocale
import dev.celldroid.kit.ui.modules.ModuleCardStatus
import dev.celldroid.kit.ui.modules.ModuleHostScreen
import dev.celldroid.kit.ui.modules.ModuleHubItemUi
import dev.celldroid.kit.ui.modules.ModulesHubUiState
import dev.celldroid.kit.ui.modules.ModulesScreen
import dev.celldroid.kit.ui.modules.PrivateCatalogTokenDialog
import dev.celldroid.kit.ui.modules.toModuleHubItemUi
import dev.celldroid.kit.ui.screens.connect.ConnectConsoleScreen
import dev.celldroid.kit.ui.screens.hub.HubHomeScreen
import dev.celldroid.kit.ui.screens.onboarding.OnboardingScreen
import dev.celldroid.kit.ui.screens.performance.PerformanceScreen
import dev.celldroid.kit.ui.screens.pkgstudio.PkgPerformanceScreen
import dev.celldroid.kit.ui.screens.settings.AboutScreen
import dev.celldroid.kit.ui.screens.settings.AppUpdateScreen
import dev.celldroid.kit.ui.screens.settings.AppUpdateUiState
import dev.celldroid.kit.ui.screens.settings.AppearanceSettingsScreen
import dev.celldroid.kit.ui.screens.settings.NotificationSettingsScreen
import dev.celldroid.kit.ui.screens.settings.SettingsScreen
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import dev.celldroid.kit.update.AppReleaseInfo
import dev.celldroid.kit.update.AppUpdateClient
import dev.celldroid.runtime.CdkCatalogDocument
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ROUTE_MAIN_TABS = "main_tabs"
private const val ROUTE_MODULE_HOST = "module_host/{moduleId}?nonce={nonce}&uri={uri}"
private const val ROUTE_SETTINGS_APPEARANCE = "settings_appearance"
private const val ROUTE_SETTINGS_NOTIFICATIONS = "settings_notifications"
private const val ROUTE_SETTINGS_PERFORMANCE = "settings_performance"
private const val ROUTE_SETTINGS_ABOUT = "settings_about"
private const val ROUTE_APP_UPDATE = "app_update"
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
    val localeTag by container.localeTag.collectAsStateWithLifecycle()
    val consoleState by container.consoleConnectionManager.state.collectAsStateWithLifecycle()

    var onboardingCompleted by rememberSaveable { mutableStateOf(container.initialOnboardingCompleted) }
    var replayOnboarding by rememberSaveable { mutableStateOf(false) }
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

    LaunchedEffect(preferences.onboardingCompleted) {
        if (preferences.onboardingCompleted) {
            onboardingCompleted = true
            container.syncOnboardingFromPreferences(true)
        }
    }

    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val showTopChrome = currentRoute == null || currentRoute == ROUTE_MAIN_TABS

    val pagerState = rememberPagerState(
        initialPage = TopTab.TOOLS.ordinal,
        pageCount = { TopTab.entries.size },
    )
    val activeTabIndex by remember {
        derivedStateOf { pagerState.targetPage.coerceIn(0, TopTab.entries.lastIndex) }
    }
    var moduleLaunchNonce by rememberSaveable { mutableIntStateOf(0) }

    var isWmanInstalled by remember { mutableStateOf(container.webmanBridge.isWmanInstalled()) }

    var activePushBanner by remember { mutableStateOf<CompactPushState?>(null) }

    var catalogDocument by remember { mutableStateOf<CdkCatalogDocument?>(null) }
    var isRefreshingCatalog by remember { mutableStateOf(false) }
    var catalogLastUpdatedLabel by remember { mutableStateOf<String?>(null) }
    var catalogErrorMessage by remember { mutableStateOf<String?>(null) }
    var catalogStatusMessage by remember { mutableStateOf<String?>(null) }
    var privateTokenConfigured by remember { mutableStateOf(!container.readCatalogToken().isNullOrBlank()) }
    var showDebugTokenDialog by rememberSaveable { mutableStateOf(false) }

    var moduleDownloadProgress by remember { mutableStateOf<Map<String, Float>>(emptyMap()) }
    var busyModuleIds by remember { mutableStateOf(setOf<String>()) }

    var appUpdateState by remember { mutableStateOf(AppUpdateUiState()) }
    var hasAutoCheckedAppUpdate by rememberSaveable { mutableStateOf(false) }

    var activePickerTarget by remember { mutableStateOf<HubPickerTarget?>(null) }
    var storageBrowserMode by remember { mutableStateOf<StoragePickerMode?>(null) }
    var storageBrowserInitialDir by remember { mutableStateOf<File?>(null) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    fun showSnackbar(message: String) {
        coroutineScope.launch {
            snackbarHostState.showSnackbar(message)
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
        notifySystem: Boolean = true,
        category: SystemNotificationCategory = SystemNotificationCategory.GENERAL,
    ) {
        activePushBanner = CompactPushState(
            title = title,
            body = body,
            actionLabel = actionLabel,
            onAction = onAction,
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

    LaunchedEffect(activePushBanner?.id) {
        if (activePushBanner != null) {
            delay(5_200L)
            activePushBanner = null
        }
    }

    LaunchedEffect(Unit) {
        container.consoleConnectionManager.connectedEvents.collect { event ->
            showCompactPush(
                title = context.getString(R.string.console_notif_connected_title),
                body = context.getString(
                    R.string.console_notif_connected_body,
                    event.host,
                    event.webmanVersion ?: "webMAN MOD",
                ),
                category = SystemNotificationCategory.CONSOLE,
            )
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
            when (finished.state) {
                PkgTaskState.COMPLETED,
                PkgTaskState.FAILED,
                PkgTaskState.CANCELLED,
                -> showCompactPush(
                    title = finished.title,
                    body = finished.detail.ifBlank { finished.state.label },
                    category = SystemNotificationCategory.GENERAL,
                )
                else -> Unit
            }
        }
    }

    fun navigateSingleTop(route: String) {
        navController.navigate(route) {
            launchSingleTop = true
        }
    }

    fun selectTab(tab: TopTab) {
        if (navController.currentBackStackEntry?.destination?.route != ROUTE_MAIN_TABS) {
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

    fun updateOutputRootDir(rawDir: String) {
        val clean = rawDir.trim().ifEmpty { CellDroidWorkspaceDirs.defaultRootDir().absolutePath }
        coroutineScope.launch {
            container.preferencesStore.updatePreferences { it.copy(defaultOutputDir = clean) }
            if (container.storageAccessManager.hasAllFilesAccess()) {
                withContext(Dispatchers.IO) {
                    CellDroidWorkspaceDirs.ensureWorkspaceStructure(File(clean))
                }
            }
        }
    }

    fun openModuleHost(moduleId: String, launchUri: String? = null) {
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

    fun resolveModuleDisplayStrings(record: InstalledModuleRecord): Pair<String, String> {
        val localized = container.cdkModuleRegistry.readModuleStrings(record.manifest.id, localeTag)
        val title = localized[record.manifest.displayNameKey]?.takeIf { it.isNotBlank() }
            ?: record.manifest.displayNameKey.takeIf { it.isNotBlank() && !it.contains('.') }
            ?: record.manifest.id
        val description = localized[record.manifest.descriptionKey]?.takeIf { it.isNotBlank() }
            ?: record.manifest.descriptionKey
        return title to description
    }

    fun refreshModulesCatalog(force: Boolean) {
        if (isRefreshingCatalog) return
        coroutineScope.launch {
            isRefreshingCatalog = true
            catalogErrorMessage = null
            if (force) catalogStatusMessage = null
            val outcome: Result<CdkCatalogFetchResult> = withContext(Dispatchers.IO) {
                runCatching {
                    container.cdkCatalogClient.fetchCatalog(
                        bearerToken = container.readCatalogToken(),
                        forceRefresh = force,
                        allowStaleCacheOnError = true,
                    )
                }
            }
            outcome.onSuccess { fetched ->
                catalogDocument = fetched.document
                val formattedDate = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                    .format(Date(fetched.document.generatedAtEpochSec * 1000L))
                catalogLastUpdatedLabel = formattedDate
                if (force) {
                    catalogStatusMessage = if (fetched.stale) {
                        context.getString(R.string.cdk_catalog_cached)
                    } else {
                        context.getString(R.string.cdk_catalog_updated, fetched.document.modules.size)
                    }
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (force) {
                    catalogErrorMessage = err.message ?: context.getString(R.string.cdk_catalog_failed)
                }
            }
            isRefreshingCatalog = false
        }
    }

    fun onModuleInstalled(record: InstalledModuleRecord) {
        val (title, _) = resolveModuleDisplayStrings(record)
        val msg = context.getString(R.string.cdk_imported, title, record.manifest.version)
        catalogStatusMessage = msg
        showCompactPush(
            title = title,
            body = msg,
            actionLabel = context.getString(R.string.push_open_action),
            onAction = { openModuleHost(record.manifest.id) },
        )
    }

    fun installOrUpdateCatalogModule(moduleId: String) {
        val entry = catalogDocument?.modules?.firstOrNull { it.id == moduleId } ?: return
        if (moduleId in busyModuleIds) return
        coroutineScope.launch {
            busyModuleIds = busyModuleIds + moduleId
            moduleDownloadProgress = moduleDownloadProgress + (moduleId to 0f)
            catalogErrorMessage = null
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
                            val percent = if (total > 0L) ((received * 100L) / total).toInt().coerceIn(0, 100) else -1
                            if (percent != lastPercent && percent >= 0) {
                                lastPercent = percent
                                coroutineScope.launch {
                                    if (moduleId in busyModuleIds) {
                                        moduleDownloadProgress = moduleDownloadProgress + (moduleId to (percent / 100f))
                                    }
                                }
                            }
                        }
                        container.cdkModuleRegistry.installFromFile(tempArchive)
                    }
                } finally {
                    if (tempArchive.exists()) tempArchive.delete()
                }
            }
            busyModuleIds = busyModuleIds - moduleId
            moduleDownloadProgress = moduleDownloadProgress - moduleId
            outcome.onSuccess(::onModuleInstalled).onFailure { err ->
                if (err is CancellationException) throw err
                val msg = err.message ?: context.getString(R.string.cdk_download_failed, entry.id)
                catalogErrorMessage = msg
                showCompactPush(title = entry.id, body = msg, category = SystemNotificationCategory.GENERAL)
            }
        }
    }

    fun importLocalCdkFile(file: File) {
        coroutineScope.launch {
            catalogErrorMessage = null
            val outcome = withContext(Dispatchers.IO) {
                runCatching { container.cdkModuleRegistry.installFromFile(file) }
            }
            outcome.onSuccess(::onModuleInstalled).onFailure { err ->
                if (err is CancellationException) throw err
                val msg = err.message ?: context.getString(R.string.cdk_import_failed)
                catalogErrorMessage = msg
                showCompactPush(title = file.name, body = msg, category = SystemNotificationCategory.GENERAL)
            }
        }
    }

    fun importCdkFromUri(uri: Uri, displayName: String) {
        coroutineScope.launch {
            catalogErrorMessage = null
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        container.cdkModuleRegistry.installFromStream(stream, displayName)
                    } ?: error(context.getString(R.string.cdk_import_failed))
                }
            }
            outcome.onSuccess(::onModuleInstalled).onFailure { err ->
                if (err is CancellationException) throw err
                val msg = err.message ?: context.getString(R.string.cdk_import_failed)
                catalogErrorMessage = msg
                showCompactPush(title = displayName, body = msg, category = SystemNotificationCategory.GENERAL)
            }
        }
    }

    fun uninstallModule(moduleId: String) {
        val label = installedModules.firstOrNull { it.manifest.id == moduleId }
            ?.let { resolveModuleDisplayStrings(it).first }
            ?: moduleId
        coroutineScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { container.cdkModuleRegistry.uninstallModule(moduleId) }
            }
            outcome.onSuccess {
                showCompactPush(
                    title = label,
                    body = context.getString(R.string.cdk_removed, label),
                    category = SystemNotificationCategory.GENERAL,
                )
            }.onFailure { err ->
                if (err is CancellationException) throw err
                showCompactPush(
                    title = label,
                    body = err.message ?: context.getString(R.string.cdk_import_failed),
                    category = SystemNotificationCategory.GENERAL,
                )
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
        if (appUpdateState.isChecking) return
        coroutineScope.launch {
            appUpdateState = appUpdateState.copy(isChecking = true, errorMessage = null)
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
                appUpdateState = appUpdateState.copy(
                    isChecking = false,
                    result = checkResult,
                    errorMessage = null,
                )
                val latest = checkResult.latestRelease
                if (checkResult.hasUpdate && latest != null) {
                    showCompactPush(
                        title = context.getString(R.string.hub_app_update_banner_title),
                        body = context.getString(R.string.hub_app_update_banner_body, latest.versionName),
                        actionLabel = context.getString(R.string.push_open_action),
                        onAction = { navigateSingleTop(ROUTE_APP_UPDATE) },
                        category = SystemNotificationCategory.UPDATE,
                    )
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                appUpdateState = appUpdateState.copy(
                    isChecking = false,
                    errorMessage = if (silentErrors) {
                        null
                    } else {
                        context.getString(R.string.app_update_check_failed, err.message ?: "HTTP")
                    },
                )
            }
        }
    }

    fun downloadAppUpdate(release: AppReleaseInfo) {
        if (appUpdateState.isDownloading) return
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
            outcome.onSuccess { apkFile ->
                appUpdateState = appUpdateState.copy(
                    isDownloading = false,
                    downloadProgress = 1f,
                    downloadedApkFile = apkFile,
                    errorMessage = null,
                )
                showCompactPush(
                    title = context.getString(R.string.app_update_ready_title, release.versionName),
                    body = context.getString(R.string.app_update_ready_body),
                    actionLabel = context.getString(R.string.push_open_action),
                    onAction = { navigateSingleTop(ROUTE_APP_UPDATE) },
                    category = SystemNotificationCategory.UPDATE,
                )
            }.onFailure { err ->
                if (err is CancellationException) throw err
                appUpdateState = appUpdateState.copy(
                    isDownloading = false,
                    downloadProgress = null,
                    errorMessage = context.getString(
                        R.string.app_update_download_failed,
                        err.message ?: "I/O",
                    ),
                )
            }
        }
    }

    fun installDownloadedApk(apkFile: File) {
        if (AppUpdateClient.needsUnknownSourcesPermission(context)) {
            showSnackbar(context.getString(R.string.app_update_permission_needed))
            runCatching { context.startActivity(AppUpdateClient.buildUnknownSourcesSettingsIntent(context)) }
            return
        }
        runCatching {
            context.startActivity(AppUpdateClient.buildInstallApkIntent(context, apkFile))
        }.onFailure { err ->
            showSnackbar(err.message ?: context.getString(R.string.app_update_install_action, ""))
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
            showSnackbar(err.message ?: context.getString(R.string.error_share))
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
            HubPickerTarget.DEFAULT_OUTPUT_DIR -> Unit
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
            container.preferencesStore.setSafTreeUri(uri.toString())
        }
        if (resolvedDir != null) {
            updateOutputRootDir(resolvedDir.absolutePath)
        }
    }

    fun startSystemPicker(target: HubPickerTarget) {
        activePickerTarget = target
        when (target) {
            HubPickerTarget.LOCAL_CDK -> openDocumentLauncher.launch(arrayOf("*/*"))
            HubPickerTarget.DEFAULT_OUTPUT_DIR -> openTreeLauncher.launch(null)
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
                HubPickerTarget.DEFAULT_OUTPUT_DIR -> File(preferences.defaultOutputDir)
                HubPickerTarget.LOCAL_CDK -> runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
            }
            storageBrowserMode = when (target) {
                HubPickerTarget.LOCAL_CDK -> StoragePickerMode.PICK_CDK
                HubPickerTarget.DEFAULT_OUTPUT_DIR -> StoragePickerMode.PICK_OUTPUT_FOLDER
            }
        } else {
            startSystemPicker(target)
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            cleanupOldSafImports(context.cacheDir)
            container.cdkModuleRegistry.refreshInstalled()
        }
        refreshModulesCatalog(force = false)
    }

    LaunchedEffect(preferences.autoCheckAppUpdates) {
        if (preferences.autoCheckAppUpdates && !hasAutoCheckedAppUpdate) {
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
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val incomingUri by pendingExternalUri.collectAsStateWithLifecycle()
    LaunchedEffect(incomingUri, installedModules) {
        val uri = incomingUri ?: return@LaunchedEffect
        val displayName = queryDisplayName(context.contentResolver, uri) ?: uri.lastPathSegment.orEmpty()
        val ext = displayName.substringAfterLast('.', "").lowercase()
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

    val modulesItems = remember(
        catalogDocument,
        installedModules,
        localeTag,
        busyModuleIds,
        moduleDownloadProgress,
    ) {
        val installedById = installedModules.associateBy { it.manifest.id }
        val catalogEntries = catalogDocument?.modules.orEmpty()
        val catalogIds = HashSet<String>(catalogEntries.size)

        val merged = buildList {
            for (entry in catalogEntries) {
                catalogIds += entry.id
                val installed = installedById[entry.id]
                val (resolvedTitle, resolvedDescription) = if (installed != null) {
                    resolveModuleDisplayStrings(installed)
                } else {
                    entry.displayNameKey to entry.descriptionKey
                }
                add(
                    entry.toModuleHubItemUi(
                        resolvedTitle = resolvedTitle,
                        resolvedDescription = resolvedDescription,
                        installedManifest = installed?.manifest,
                        isBusy = entry.id in busyModuleIds,
                        downloadProgress = moduleDownloadProgress[entry.id],
                    ),
                )
            }
            for (record in installedModules) {
                if (record.manifest.id in catalogIds) continue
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
                        status = ModuleCardStatus.INSTALLED,
                        isBusy = record.manifest.id in busyModuleIds,
                        downloadProgress = moduleDownloadProgress[record.manifest.id],
                    ),
                )
            }
        }
        merged
    }

    val hubInstalledModules = remember(modulesItems) {
        modulesItems.filter {
            it.status == ModuleCardStatus.INSTALLED || it.status == ModuleCardStatus.UPDATE_AVAILABLE
        }
    }

    val engineLabel = remember(preferences.nativeThreads) {
        container.cryptoProvider.activeEngineLabel(preferences.nativeThreads)
    }
    val hardwareSummary = remember {
        container.realRepository.hardwareSummary(BuildConfig.DEBUG)
    }

    val availableAppUpdateVersion = appUpdateState.result
        ?.takeIf { it.hasUpdate }
        ?.latestRelease
        ?.versionName

    val pillTabs = listOf(
        TopTab.TOOLS,
        TopTab.MODULES,
        TopTab.SETTINGS,
    ).map { tab ->
        FloatingPillTabItem(
            id = tab.id,
            label = stringResource(tab.labelRes),
            selectedIcon = tab.selectedIcon,
            unselectedIcon = tab.unselectedIcon,
        )
    }

    val showOnboarding = !onboardingCompleted || replayOnboarding

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            AnimatedContent(
                targetState = showOnboarding,
                transitionSpec = {
                    if (reducedMotion) {
                        fadeIn(tween(80)) togetherWith fadeOut(tween(80))
                    } else {
                        (fadeIn(tween(260, easing = PkgStudioMotion.EmphasizedDecelerate)) +
                            scaleIn(
                                initialScale = 0.98f,
                                animationSpec = tween(260, easing = PkgStudioMotion.EmphasizedDecelerate),
                            )) togetherWith
                            fadeOut(tween(180, easing = PkgStudioMotion.EmphasizedAccelerate))
                    }
                },
                label = "onboardingGate",
                modifier = Modifier.fillMaxSize(),
            ) { isOnboarding ->
                if (isOnboarding) {
                    OnboardingScreen(
                        consoleState = consoleState,
                        hasAllFilesAccess = hasAllFilesAccess,
                        onOpenConnectDialog = { connectTargetKey = "NEW" },
                        onRequestAllFilesAccess = {
                            runCatching {
                                context.startActivity(container.storageAccessManager.buildManageAllFilesIntent())
                            }.onFailure { err ->
                                err.message?.let(::showSnackbar)
                            }
                        },
                        onFinish = {
                            val firstLaunch = !onboardingCompleted
                            container.markOnboardingCompleted()
                            onboardingCompleted = true
                            replayOnboarding = false
                            if (firstLaunch && preferences.completionNotificationsEnabled) {
                                ensureNotificationPermissionIfNeeded()
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Row(modifier = Modifier.fillMaxSize()) {
                        androidx.compose.animation.AnimatedVisibility(
                            visible = isWideScreen && showTopChrome,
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
                                        onClick = { selectTab(tab) },
                                        icon = {
                                            Icon(
                                                imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                contentDescription = label,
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

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxSize(),
                        ) {
                            NavHost(
                                navController = navController,
                                startDestination = ROUTE_MAIN_TABS,
                                enterTransition = { PkgStudioMotion.sharedAxisZEnter(reducedMotion, motionScheme) },
                                exitTransition = { PkgStudioMotion.sharedAxisZExit(reducedMotion, motionScheme) },
                                popEnterTransition = { PkgStudioMotion.sharedAxisZPopEnter(reducedMotion, motionScheme) },
                                popExitTransition = { PkgStudioMotion.sharedAxisZPopExit(reducedMotion, motionScheme) },
                            ) {
                                composable(route = ROUTE_MAIN_TABS) {
                                    val pagerScrollEnabled = showTopChrome &&
                                        storageBrowserMode == null &&
                                        !showDebugTokenDialog &&
                                        !isConnectOpen &&
                                        !showConsoleSwitcher
                                    BackHandler(
                                        enabled = pagerScrollEnabled && pagerState.currentPage != TopTab.TOOLS.ordinal,
                                    ) {
                                        selectTab(TopTab.TOOLS)
                                    }

                                    HorizontalPager(
                                        state = pagerState,
                                        key = { TopTab.entries[it].id },
                                        beyondViewportPageCount = 2,
                                        pageSize = PageSize.Fill,
                                        flingBehavior = PagerDefaults.flingBehavior(
                                            state = pagerState,
                                            snapAnimationSpec = PkgStudioMotion.pagerSnapSpec(),
                                        ),
                                        contentPadding = PaddingValues(0.dp),
                                        pageSpacing = 0.dp,
                                        userScrollEnabled = pagerScrollEnabled,
                                        modifier = Modifier.fillMaxSize(),
                                    ) { page ->
                                        when (TopTab.entries[page]) {
                                            TopTab.TOOLS -> HubHomeScreen(
                                                embeddedApps = emptyList(),
                                                installedModules = hubInstalledModules,
                                                isWmanInstalled = isWmanInstalled,
                                                wmanShortcutEnabled = preferences.showWmanShortcut,
                                                activeConsole = preferences.activeConsole,
                                                consoleState = consoleState,
                                                availableAppUpdateVersion = availableAppUpdateVersion,
                                                activeTaskFlow = container.realRepository.activeTask,
                                                debugEngineLabel = if (BuildConfig.DEBUG) engineLabel else "",
                                                onOpenWmanShortcut = { launchWmanApp() },
                                                onOpenConsoleConnect = {
                                                    if (preferences.consoles.isEmpty()) {
                                                        connectTargetKey = "NEW"
                                                    } else {
                                                        showConsoleSwitcher = true
                                                    }
                                                },
                                                onOpenModule = { moduleId -> openModuleHost(moduleId) },
                                                onOpenMoreModules = { selectTab(TopTab.MODULES) },
                                                onOpenAppUpdate = { navigateSingleTop(ROUTE_APP_UPDATE) },
                                                onOpenTaskProgress = {
                                                    if (BuildConfig.DEBUG) {
                                                        navigateSingleTop(ROUTE_DEBUG_PERFORMANCE)
                                                    } else {
                                                        navigateSingleTop(ROUTE_SETTINGS_PERFORMANCE)
                                                    }
                                                },
                                            )

                                            TopTab.MODULES -> ModulesScreen(
                                                state = ModulesHubUiState(
                                                    items = modulesItems,
                                                    isRefreshingCatalog = isRefreshingCatalog,
                                                    catalogLastUpdatedLabel = catalogLastUpdatedLabel,
                                                    errorMessage = catalogErrorMessage,
                                                    statusMessage = catalogStatusMessage,
                                                    privateTokenConfigured = privateTokenConfigured,
                                                ),
                                                onRefreshCatalog = { refreshModulesCatalog(force = true) },
                                                onImportLocalCdk = { startFilePicker(HubPickerTarget.LOCAL_CDK) },
                                                onInstallOrUpdate = { moduleId -> installOrUpdateCatalogModule(moduleId) },
                                                onOpenModule = { moduleId -> openModuleHost(moduleId) },
                                                onUninstallModule = { moduleId -> uninstallModule(moduleId) },
                                                isWmanInstalled = isWmanInstalled,
                                                wmanShortcutEnabled = preferences.showWmanShortcut,
                                                onToggleWmanShortcut = {
                                                    val next = !preferences.showWmanShortcut
                                                    coroutineScope.launch {
                                                        container.preferencesStore.updatePreferences { it.copy(showWmanShortcut = next) }
                                                    }
                                                    showSnackbar(
                                                        context.getString(
                                                            if (next) R.string.wman_shortcut_added else R.string.wman_shortcut_removed,
                                                        ),
                                                    )
                                                },
                                                onLaunchWman = { launchWmanApp() },
                                                showTechnicalDetails = BuildConfig.DEBUG,
                                            )

                                            TopTab.SETTINGS -> SettingsScreen(
                                                preferences = preferences,
                                                isWmanInstalled = isWmanInstalled,
                                                hasAllFilesAccess = hasAllFilesAccess,
                                                availableAppUpdateVersion = availableAppUpdateVersion,
                                                showTechnicalDetails = BuildConfig.DEBUG,
                                                privateTokenConfigured = privateTokenConfigured,
                                                hardwareSummary = hardwareSummary,
                                                engineLabel = engineLabel,
                                                onOpenAppearance = { navigateSingleTop(ROUTE_SETTINGS_APPEARANCE) },
                                                onOpenNotifications = { navigateSingleTop(ROUTE_SETTINGS_NOTIFICATIONS) },
                                                onOpenPerformance = { navigateSingleTop(ROUTE_SETTINGS_PERFORMANCE) },
                                                onOpenAppUpdate = { navigateSingleTop(ROUTE_APP_UPDATE) },
                                                onPickDefaultOutputDir = { startFilePicker(HubPickerTarget.DEFAULT_OUTPUT_DIR) },
                                                onDefaultOutputDirChange = { dir -> updateOutputRootDir(dir) },
                                                onRestoreDefaultOutputDir = {
                                                    updateOutputRootDir(CellDroidWorkspaceDirs.defaultRootDir().absolutePath)
                                                },
                                                onRequestAllFilesAccess = {
                                                    runCatching {
                                                        context.startActivity(container.storageAccessManager.buildManageAllFilesIntent())
                                                    }.onFailure { err ->
                                                        err.message?.let(::showSnackbar)
                                                    }
                                                },
                                                onLanguageChange = { language ->
                                                    coroutineScope.launch {
                                                        container.preferencesStore.updatePreferences {
                                                            it.copy(appLanguage = language)
                                                        }
                                                        val tag = CellDroidLocale.applyLanguage(context, language)
                                                        container.syncLocaleTag(tag)
                                                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                                            activity?.recreate()
                                                        }
                                                    }
                                                },
                                                onWmanShortcutChange = { enabled ->
                                                    coroutineScope.launch {
                                                        container.preferencesStore.updatePreferences { it.copy(showWmanShortcut = enabled) }
                                                    }
                                                },
                                                onBackupSfoChange = { enabled ->
                                                    coroutineScope.launch {
                                                        container.preferencesStore.updatePreferences { it.copy(backupSfoOnSave = enabled) }
                                                    }
                                                },
                                                onSaveManifestChange = { enabled ->
                                                    coroutineScope.launch {
                                                        container.preferencesStore.updatePreferences { it.copy(saveRepackManifest = enabled) }
                                                    }
                                                },
                                                onOpenAbout = { navigateSingleTop(ROUTE_SETTINGS_ABOUT) },
                                                onOpenPrivateTokenDialog = { showDebugTokenDialog = true },
                                            )
                                        }
                                    }
                                }

                                composable(route = ROUTE_SETTINGS_PERFORMANCE) {
                                    PerformanceScreen(
                                        preferences = preferences,
                                        activeTaskFlow = container.realRepository.activeTask,
                                        queuedCountFlow = container.taskCoordinator.queuedCount,
                                        engineLabel = engineLabel,
                                        onPerformancePolicyChange = { policy ->
                                            coroutineScope.launch {
                                                container.preferencesStore.updatePreferences {
                                                    it.copy(performancePolicy = policy)
                                                }
                                            }
                                        },
                                        onNativeThreadsChange = { count ->
                                            coroutineScope.launch {
                                                container.preferencesStore.updatePreferences {
                                                    it.copy(nativeThreads = count)
                                                }
                                            }
                                        },
                                        onCancelActiveTask = { container.realRepository.cancelActiveTask() },
                                        onOpenDebugBenchmark = {
                                            if (BuildConfig.DEBUG) {
                                                navigateSingleTop(ROUTE_DEBUG_PERFORMANCE)
                                            }
                                        },
                                        onBack = { navController.popBackStack() },
                                    )
                                }

                                composable(route = ROUTE_SETTINGS_APPEARANCE) {
                                    AppearanceSettingsScreen(
                                        preferences = preferences,
                                        onBack = { navController.popBackStack() },
                                        onThemeModeChange = { mode ->
                                            coroutineScope.launch {
                                                container.preferencesStore.updatePreferences { it.copy(themeMode = mode) }
                                            }
                                        },
                                        onDynamicColorChange = { enabled ->
                                            coroutineScope.launch {
                                                container.preferencesStore.updatePreferences { it.copy(dynamicColor = enabled) }
                                            }
                                        },
                                        onPureBlackChange = { enabled ->
                                            coroutineScope.launch {
                                                container.preferencesStore.updatePreferences { it.copy(pureBlack = enabled) }
                                            }
                                        },
                                        onColorPaletteChange = { preset ->
                                            coroutineScope.launch {
                                                container.preferencesStore.updatePreferences { it.copy(colorPalette = preset) }
                                            }
                                        },
                                    )
                                }

                    composable(route = ROUTE_SETTINGS_NOTIFICATIONS) {
                        NotificationSettingsScreen(
                            preferences = preferences,
                            onBack = { navController.popBackStack() },
                            onCompletionNotificationsChange = { enabled ->
                                if (enabled) ensureNotificationPermissionIfNeeded()
                                coroutineScope.launch {
                                    container.preferencesStore.updatePreferences {
                                        it.copy(completionNotificationsEnabled = enabled)
                                    }
                                }
                            },
                            onSilentNotificationsChange = { silent ->
                                coroutineScope.launch {
                                    container.preferencesStore.updatePreferences {
                                        it.copy(silentCompletionNotifications = silent)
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
                                if (preferences.completionNotificationsEnabled) {
                                    ensureNotificationPermissionIfNeeded()
                                }
                                showCompactPush(
                                    title = context.getString(R.string.notif_test_title),
                                    body = context.getString(R.string.notif_test_body),
                                    notifySystem = true,
                                )
                            },
                        )
                    }

                    composable(route = ROUTE_SETTINGS_ABOUT) {
                        AboutScreen(
                            releaseChangelog = appUpdateState.result?.latestRelease?.changelog,
                            engineLabel = engineLabel,
                            onBack = { navController.popBackStack() },
                            onReplayOnboarding = { replayOnboarding = true },
                            onOpenUrl = { url ->
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                    .onFailure { err -> showSnackbar(err.message ?: url) }
                            },
                            onDiagnosticsCopied = {
                                showCompactPush(
                                    title = context.getString(R.string.about_diag_copied_title),
                                    body = context.getString(R.string.about_diag_copied_body),
                                    notifySystem = false,
                                )
                            },
                        )
                    }

                    composable(route = ROUTE_APP_UPDATE) {
                        AppUpdateScreen(
                            currentVersion = BuildConfig.VERSION_NAME,
                            state = appUpdateState,
                            autoCheckEnabled = preferences.autoCheckAppUpdates,
                            onBack = { navController.popBackStack() },
                            onCheckNow = { checkForAppUpdates(silentErrors = false) },
                            onDownloadUpdate = { release -> downloadAppUpdate(release) },
                            onInstallApk = { apk -> installDownloadedApk(apk) },
                            onOpenReleasePage = { url ->
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                    .onFailure { err -> showSnackbar(err.message ?: url) }
                            },
                            onAutoCheckChange = { enabled ->
                                coroutineScope.launch {
                                    container.preferencesStore.updatePreferences { it.copy(autoCheckAppUpdates = enabled) }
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
                                container.benchmarkCoordinator.start(mode, preferences.defaultOutputDir)
                            },
                            onCancelBenchmark = { container.benchmarkCoordinator.cancel() },
                            activeTaskFlow = container.realRepository.activeTask,
                            activeMetricsFlow = container.realRepository.activeTaskMetrics,
                            queuedCountFlow = container.taskCoordinator.queuedCount,
                            taskHistory = taskHistory,
                            preferences = preferences,
                            engineLabel = engineLabel,
                            hardwareSummary = hardwareSummary,
                            activeExecutionProfile = activeProfile,
                            telemetrySamples = telemetrySamples,
                            onResetTelemetry = {
                                coroutineScope.launch { container.realRepository.resetTelemetry() }
                            },
                            onCancelActiveTask = { container.realRepository.cancelActiveTask() },
                            onClearHistory = {
                                coroutineScope.launch { container.preferencesStore.clearTaskHistory() }
                            },
                            onShareOutput = { path -> shareOutputFile(path) },
                            onPerformancePolicyChange = { policy ->
                                coroutineScope.launch {
                                    container.preferencesStore.updatePreferences { it.copy(performancePolicy = policy) }
                                }
                            },
                            onNativeThreadsChange = { count ->
                                coroutineScope.launch {
                                    container.preferencesStore.updatePreferences { it.copy(nativeThreads = count) }
                                }
                            },
                            onBack = { navController.popBackStack() },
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
                        val record = remember(installedModules, moduleId) {
                            installedModules.firstOrNull { it.manifest.id == moduleId }
                        }
                        val moduleTitle = remember(record, localeTag, moduleId) {
                            record?.let { resolveModuleDisplayStrings(it).first } ?: moduleId
                        }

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
                                    val module = container.cdkModuleRegistry.loadModule(moduleId)
                                    val host = container.createModuleHostServices(moduleId)
                                    module.createScreen(host, launchUri)
                                }
                            }
                            outcome.onSuccess { created ->
                                controller = created
                            }.onFailure { err ->
                                if (err is CancellationException) throw err
                                loadError = err.message ?: context.getString(R.string.cdk_open_failed, moduleTitle)
                            }
                        }

                        val activeController = controller
                        if (activeController != null) {
                            ModuleHostScreen(
                                title = moduleTitle,
                                controller = activeController,
                                onBack = { navController.popBackStack() },
                            )
                        } else {
                            Scaffold(
                                modifier = Modifier.fillMaxSize(),
                                topBar = {
                                    TopAppBar(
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
                                                onClick = { navController.popBackStack() },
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

                androidx.compose.animation.AnimatedVisibility(
                    visible = !isWideScreen && showTopChrome,
                    enter = PkgStudioMotion.bottomBarEnter(reducedMotion, motionScheme),
                    exit = PkgStudioMotion.bottomBarExit(reducedMotion, motionScheme),
                    modifier = Modifier.align(Alignment.BottomCenter),
                ) {
                    CellDroidFloatingPillBar(
                        tabs = pillTabs,
                        selectedIndex = activeTabIndex,
                        pageOffsetProvider = {
                            (pagerState.currentPage + pagerState.currentPageOffsetFraction)
                                .coerceIn(0f, TopTab.entries.lastIndex.toFloat())
                        },
                        reducedMotion = reducedMotion,
                        onSelectIndex = { idx ->
                            TopTab.entries.getOrNull(idx)?.let(::selectTab)
                        },
                    )
                }

                SnackbarHost(
                    hostState = snackbarHostState,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(
                            bottom = if (!isWideScreen && showTopChrome) 88.dp else MdSpacing.md,
                        ),
                )
            }
        }
                }
            }

            AnimatedVisibility(
                visible = isConnectOpen,
                enter = if (reducedMotion) {
                    fadeIn(tween(80))
                } else {
                    slideInVertically(
                        animationSpec = tween(320, easing = PkgStudioMotion.EmphasizedDecelerate),
                        initialOffsetY = { it / 6 },
                    ) + fadeIn(tween(240, easing = PkgStudioMotion.EmphasizedDecelerate))
                },
                exit = if (reducedMotion) {
                    fadeOut(tween(80))
                } else {
                    slideOutVertically(
                        animationSpec = tween(220, easing = PkgStudioMotion.EmphasizedAccelerate),
                        targetOffsetY = { it / 8 },
                    ) + fadeOut(tween(180, easing = PkgStudioMotion.EmphasizedAccelerate))
                },
            ) {
                lastConnectTarget?.let { target ->
                    val editing = (target as? ConnectTarget.Edit)?.profile
                    BackHandler(enabled = isConnectOpen) { connectTargetKey = null }
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background,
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

        CompactPushBanner(
            push = activePushBanner,
            reducedMotion = reducedMotion,
            onDismiss = { activePushBanner = null },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 64.dp),
        )
        }
    }

    if (showConsoleSwitcher) {
        ConsoleSwitcherSheet(
            consoles = preferences.consoles,
            activeConsoleId = preferences.activeConsoleId,
            onSelect = { profile ->
                coroutineScope.launch { container.preferencesStore.setActiveConsole(profile.id) }
                container.consoleConnectionManager.selectProfile(profile)
                showConsoleSwitcher = false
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
                    container.preferencesStore.removeConsole(profile.id)
                    val remaining = container.preferencesStore.preferences.value.activeConsole
                    container.consoleConnectionManager.onConsoleRemoved(remaining)
                }
            },
            onDismiss = { showConsoleSwitcher = false },
        )
    }

    if (BuildConfig.DEBUG && showDebugTokenDialog) {
        PrivateCatalogTokenDialog(
            hasConfiguredToken = privateTokenConfigured,
            onDismiss = { showDebugTokenDialog = false },
            onSaveToken = { token ->
                container.saveCatalogToken(token)
                privateTokenConfigured = !container.readCatalogToken().isNullOrBlank()
                showDebugTokenDialog = false
                refreshModulesCatalog(force = true)
            },
        )
    }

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
