package dev.celldroid.kit.di

import android.content.Context
import android.os.SystemClock
import androidx.annotation.StringRes
import dev.celldroid.core.service.PkgRuntimeMemory
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.R
import dev.celldroid.kit.bench.AndroidBenchmarkCoordinator
import dev.celldroid.kit.console.ConsoleConnectionManager
import dev.celldroid.kit.crypto.AndroidUserKeyVault
import dev.celldroid.kit.data.AndroidHardwareStateProvider
import dev.celldroid.kit.data.DataStorePkgPreferencesStore
import dev.celldroid.kit.data.PkgCryptoProvider
import dev.celldroid.kit.data.PkgPreferencesStore
import dev.celldroid.kit.data.RealPkgWorkspaceRepository
import dev.celldroid.kit.integration.WebmanBridge
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.module.CdkCatalogException
import dev.celldroid.kit.module.CdkCatalogFetchResult
import dev.celldroid.kit.module.CdkModuleInstaller
import dev.celldroid.kit.module.CdkModuleRegistry
import dev.celldroid.kit.module.CdkSignatureVerifier
import dev.celldroid.kit.module.CdkTrustStore
import dev.celldroid.kit.module.GithubReleaseCatalogClient
import dev.celldroid.kit.module.HostServicesImpl
import dev.celldroid.kit.service.CompactNotificationManager
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.service.PkgTaskService
import dev.celldroid.kit.storage.CellDroidWorkspaceDirs
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.ui.components.CompactPushBannerQueue
import dev.celldroid.kit.ui.i18n.CellDroidLocale
import dev.celldroid.kit.ui.screens.isotools.IsoToolsController
import dev.celldroid.kit.ui.screens.pkgstudio.PkgStudioController
import dev.celldroid.kit.ui.screens.savetools.SaveToolsFeatureEntry
import dev.celldroid.kit.ui.screens.savetools.createSaveToolsFeatureEntry
import dev.celldroid.kit.update.AppUpdateClient
import dev.celldroid.isokit.IsoKit
import dev.celldroid.isokit.IsoKitConfig
import dev.celldroid.runtime.CdkCatalogDocument
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val nextNotificationNavRequestId = AtomicLong(1L)

data class NotificationNavRequest(
    val destination: String,
    val highlightModuleIds: Set<String> = emptySet(),
    val requestId: Long = nextNotificationNavRequestId.getAndIncrement(),
)

sealed interface CatalogUiMessage {
    data class Resource(
        @StringRes val resId: Int,
        val formatArgs: List<Any> = emptyList(),
    ) : CatalogUiMessage

    data class Plain(
        val text: String,
    ) : CatalogUiMessage

    fun resolve(context: Context): String = when (this) {
        is Resource -> if (formatArgs.isEmpty()) {
            context.getString(resId)
        } else {
            context.getString(resId, *formatArgs.toTypedArray())
        }
        is Plain -> text
    }
}

data class ModulesCatalogState(
    val catalogDocument: CdkCatalogDocument? = null,
    val catalogError: CatalogUiMessage? = null,
    val operationError: CatalogUiMessage? = null,
    val operationErrorSeq: Long = 0L,
    val statusMessage: CatalogUiMessage? = null,
    val isRefreshingCatalog: Boolean = false,
    val isCatalogOfflineCopy: Boolean = false,
    val highlightUpdateIds: Set<String> = emptySet(),
    val lastCatalogRefreshElapsedMs: Long = 0L,
    val hasAttemptedRefreshOnce: Boolean = false,
    val hasLoadedInitialModules: Boolean = false,
    val activeModuleNotificationMarkers: Set<String> = emptySet(),
    val publishedModuleShadeMarkers: Set<String> = emptySet(),
    val pendingModuleSilentRebuildMarkers: Set<String> = emptySet(),
    val inMemoryNotifiedModuleMarkers: Set<String> = emptySet(),
    val inMemoryLastNotifiedAppVersion: String? = null,
)

class AppContainer internal constructor(
    private val context: Context,
    private val preferencesStoreOverride: PkgPreferencesStore? = null,
    initialLocaleTag: String? = null,
    startBackgroundCollectors: Boolean = true,
) {
    constructor(context: Context) : this(
        context = context,
        preferencesStoreOverride = null,
        initialLocaleTag = null,
        startBackgroundCollectors = true,
    )
    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lifecycleLock = Any()
    @Volatile
    var isAppInForeground: Boolean = false
    @Volatile
    var activeRoute: String? = null
    @Volatile
    var activeModuleId: String? = null
    @Volatile
    var isTasksPanelOpen: Boolean = false
    @Volatile
    var lastModulesCatalogAttemptElapsedMs: Long = 0L
    @Volatile
    var hasAttemptedModulesCatalogOnce: Boolean = false
    private var foregroundStartJob: Job? = null
    private var hasRunInitialLaunchScan: Boolean = false

    @Volatile
    var hasPlayedLaunchSplash: Boolean = false

    @Volatile
    private var pkgStudioControllerCreated: Boolean = false
    @Volatile
    private var isoToolsControllerCreated: Boolean = false

    // ------------------------------------------------------------------ Backend real

    val preferencesStore: PkgPreferencesStore by lazy {
        preferencesStoreOverride ?: DataStorePkgPreferencesStore(context.applicationContext, appScope)
    }

    val storageAccessManager: StorageAccessManager by lazy {
        StorageAccessManager(context.applicationContext)
    }

    val cryptoProvider: PkgCryptoProvider by lazy { PkgCryptoProvider() }

    val userKeyVault: AndroidUserKeyVault by lazy {
        AndroidUserKeyVault(context.applicationContext)
    }

    val hardwareStateProvider: AndroidHardwareStateProvider by lazy {
        AndroidHardwareStateProvider(context.applicationContext)
    }

    val webmanBridge: WebmanBridge by lazy { WebmanBridge(context.applicationContext) }

    val compactNotificationManager: CompactNotificationManager by lazy {
        CompactNotificationManager(context.applicationContext)
    }

    val appUpdateClient: AppUpdateClient by lazy {
        AppUpdateClient(context.applicationContext)
    }

    val consoleConnectionManager: ConsoleConnectionManager by lazy {
        ConsoleConnectionManager(context.applicationContext, appScope)
    }

    private val bootPrefs by lazy {
        context.applicationContext.getSharedPreferences(BOOT_PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val _preferenceSaveErrorEvents = MutableSharedFlow<Int>(extraBufferCapacity = 4)
    val preferenceSaveErrorEvents: SharedFlow<Int> = _preferenceSaveErrorEvents.asSharedFlow()

    fun notifyPreferencesSaveFailed(@StringRes resId: Int = R.string.preferences_save_failed) {
        _preferenceSaveErrorEvents.tryEmit(resId)
    }

    internal suspend inline fun <T> runPersistPreferences(
        @StringRes errorResId: Int = R.string.preferences_save_failed,
        block: () -> T,
    ): Result<T> = runCatching { block() }.onFailure { err ->
        if (err is CancellationException) throw err
        notifyPreferencesSaveFailed(errorResId)
    }

    internal suspend fun awaitInitialLoadOrError(): Boolean {
        if (preferencesStore.loadError.value != null) return false
        if (preferencesStore.isLoaded.value) return true
        return combine(
            preferencesStore.isLoaded,
            preferencesStore.loadError,
        ) { loaded, loadErr ->
            when {
                loadErr != null -> false
                loaded -> true
                else -> null
            }
        }.filterNotNull().first()
    }

    internal suspend fun awaitDisabledStateReadyOrLoadError(): Boolean {
        if (preferencesStore.loadError.value != null) return false
        if (cdkModuleRegistry.isDisabledStateReady.value) return true
        return combine(
            cdkModuleRegistry.isDisabledStateReady,
            preferencesStore.loadError,
        ) { ready, loadErr ->
            when {
                loadErr != null -> false
                ready -> true
                else -> null
            }
        }.filterNotNull().first()
    }

    val initialOnboardingCompleted: Boolean
        get() = bootPrefs.getBoolean(KEY_ONBOARDING_COMPLETED, false)

    suspend fun persistOnboardingCompleted(): Boolean {
        return runPersistPreferences {
            preferencesStore.updatePreferences { it.copy(onboardingCompleted = true) }
            withContext(Dispatchers.IO) {
                if (!bootPrefs.edit().putBoolean(KEY_ONBOARDING_COMPLETED, true).commit()) {
                    error("Failed to commit onboarding flag")
                }
            }
        }.isSuccess
    }

    fun markOnboardingCompleted() {
        appScope.launch {
            persistOnboardingCompleted()
        }
    }

    fun syncOnboardingFromPreferences(completed: Boolean) {
        if (completed && !initialOnboardingCompleted) {
            runCatching { bootPrefs.edit().putBoolean(KEY_ONBOARDING_COMPLETED, true).apply() }
        }
    }

    fun hasActiveBackgroundWork(): Boolean =
        taskCoordinator.activeTask.value != null ||
            taskCoordinator.queuedCount.value > 0 ||
            realRepository.lanCatalogState.value.isRunning

    fun onAppForegrounded() {
        synchronized(lifecycleLock) {
            isAppInForeground = true
            foregroundStartJob?.cancel()
            foregroundStartJob = appScope.launch {
                cdkModuleRegistry.startBootstrapAsync(appScope)
                awaitInitialLoadOrError()
                val prefs = preferencesStore.preferences.value
                val wmanInstalled = webmanBridge.isWmanInstalled()
                if (storageAccessManager.hasAllFilesAccess()) {
                    withContext(Dispatchers.IO) {
                        CellDroidWorkspaceDirs.ensureWorkspaceStructure(File(prefs.defaultOutputDir))
                    }
                }
                synchronized(lifecycleLock) {
                    if (!isAppInForeground) return@launch
                    val allowAutoScan = !hasRunInitialLaunchScan
                    hasRunInitialLaunchScan = true
                    consoleConnectionManager.onForeground(
                        activeProfile = prefs.activeConsole,
                        wmanInstalled = wmanInstalled,
                        allowAutoScan = allowAutoScan,
                        onAutoDiscoveredConsole = { discoveredProfile ->
                            runPersistPreferences {
                                preferencesStore.upsertAndActivateConsole(discoveredProfile)
                            }.isSuccess
                        },
                    )
                }
            }
        }
    }

    fun onAppBackgrounded() {
        synchronized(lifecycleLock) {
            isAppInForeground = false
            foregroundStartJob?.cancel()
            foregroundStartJob = null
            consoleConnectionManager.suspendForBackground()
        }
        if (!hasActiveBackgroundWork()) {
            realRepository.stopLanLogReceiver()
            PkgRuntimeMemory.releaseIdleBuffers()
        }
    }

    private val _openTasksPanelRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val openTasksPanelRequests: SharedFlow<Unit> = _openTasksPanelRequests.asSharedFlow()
    private val pendingOpenTasksPanelFlag = AtomicBoolean(false)

    fun requestOpenTasksPanel() {
        pendingOpenTasksPanelFlag.set(true)
        _openTasksPanelRequests.tryEmit(Unit)
    }

    fun consumePendingOpenTasksPanel(): Boolean = pendingOpenTasksPanelFlag.getAndSet(false)

    private val _pendingNotificationDestination = MutableSharedFlow<NotificationNavRequest>(
        replay = 1,
        extraBufferCapacity = 4,
    )
    val pendingNotificationDestination: SharedFlow<NotificationNavRequest> =
        _pendingNotificationDestination.asSharedFlow()
    private val lastHandledNotificationRequestId = AtomicLong(0L)

    fun requestNotificationNavigation(
        destination: String,
        highlightModuleIds: Set<String> = emptySet(),
    ) {
        val cleanDest = destination.trim()
        if (cleanDest.isEmpty()) return
        _pendingNotificationDestination.tryEmit(
            NotificationNavRequest(
                destination = cleanDest,
                highlightModuleIds = highlightModuleIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            ),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun markNotificationDestinationHandled(requestId: Long): Boolean {
        while (true) {
            val current = lastHandledNotificationRequestId.get()
            if (requestId <= current) return false
            if (lastHandledNotificationRequestId.compareAndSet(current, requestId)) {
                _pendingNotificationDestination.resetReplayCache()
                return true
            }
        }
    }

    private val lastCompletionNotifiedTaskId = AtomicReference<String?>(null)

    val taskCoordinator: PkgTaskCoordinator by lazy {
        PkgTaskCoordinator(scope = appScope, preferencesStore = preferencesStore).also { coordinator ->
            val activeId = AtomicReference<String?>(null)
            coordinator.onActiveTaskChanged = { task ->
                val previous = activeId.getAndSet(task?.id)
                if (task != null && (previous != task.id || !PkgTaskService.isRunning.get())) {
                    PkgTaskService.ensureStarted(context.applicationContext)
                } else if (task == null && !isAppInForeground && !hasActiveBackgroundWork()) {
                    realRepository.stopLanLogReceiver()
                    PkgRuntimeMemory.releaseIdleBuffers()
                }
            }
            appScope.launch {
                coordinator.lastFinishedTask.collect { finished ->
                    if (finished == null) return@collect
                    val prev = lastCompletionNotifiedTaskId.getAndSet(finished.id)
                    if (prev == finished.id) return@collect
                    val prefs = preferencesStore.preferences.value
                    val hostedModuleId = activeModuleId
                    val hostedModuleTitles = if (!hostedModuleId.isNullOrBlank()) {
                        resolveInstalledModuleTitles(hostedModuleId)
                    } else {
                        emptySet()
                    }
                    val suppressSystem = isViewingTaskOnScreen(
                        isAppInForeground = isAppInForeground,
                        isTasksPanelOpen = isTasksPanelOpen,
                        activeRoute = activeRoute,
                        activeModuleId = hostedModuleId,
                        activeModuleTitles = hostedModuleTitles,
                        task = finished,
                        handledByPkgStudio = pkgStudioControllerCreated &&
                            pkgStudioController.isTaskHandledByController(finished.id),
                        handledByIsoTools = isoToolsControllerCreated &&
                            isoToolsController.isTaskHandledByController(finished.id),
                    )
                    PkgTaskService.notifyTaskFinished(
                        context = context.applicationContext,
                        task = finished,
                        silent = prefs.silentCompletionNotifications,
                        enabled = prefs.completionNotificationsEnabled,
                        suppressSystemNotification = suppressSystem,
                    )
                }
            }
        }
    }

    val benchmarkCoordinator: AndroidBenchmarkCoordinator by lazy {
        AndroidBenchmarkCoordinator(context.applicationContext, appScope, taskCoordinator, cryptoProvider, hardwareStateProvider)
    }

    val isoKit: IsoKit
        get() = realRepository.isoKit()

    val realRepository: RealPkgWorkspaceRepository by lazy {
        RealPkgWorkspaceRepository(
            preferencesStore = preferencesStore,
            storageAccessManager = storageAccessManager,
            cryptoProvider = cryptoProvider,
            taskCoordinator = taskCoordinator,
            webmanBridge = webmanBridge,
            hardwareStateProvider = hardwareStateProvider,
            appContext = context.applicationContext,
            userKeyVault = userKeyVault,
        )
    }

    val pkgStudioController: PkgStudioController by lazy {
        PkgStudioController(
            context = context.applicationContext,
            scope = appScope,
            repository = realRepository,
            preferencesStore = preferencesStore,
            storageAccessManager = storageAccessManager,
            userKeyVault = userKeyVault,
        ).also { pkgStudioControllerCreated = true }
    }

    val isoToolsController: IsoToolsController by lazy {
        IsoToolsController(
            context = context.applicationContext,
            scope = appScope,
            repository = realRepository,
            preferencesStore = preferencesStore,
            storageAccessManager = storageAccessManager,
            consoleConnectionManager = consoleConnectionManager,
            userKeyVault = userKeyVault,
        ).also { isoToolsControllerCreated = true }
    }

    val saveToolsFeature: SaveToolsFeatureEntry by lazy {
        createSaveToolsFeatureEntry(
            context = context.applicationContext,
            scope = appScope,
            preferencesStore = preferencesStore,
            storageAccessManager = storageAccessManager,
            consoleConnectionManager = consoleConnectionManager,
            taskCoordinator = taskCoordinator,
            cryptoProvider = cryptoProvider,
        )
    }

    // ------------------------------------------------------------------ Infraestrutura de módulos .cdk

    private val _localeTag = MutableStateFlow(initialLocaleTag ?: resolveCurrentLocaleTag())
    val localeTag: StateFlow<String> = _localeTag.asStateFlow()

    val cdkTrustStore: CdkTrustStore by lazy { CdkTrustStore() }

    val cdkSignatureVerifier: CdkSignatureVerifier by lazy {
        CdkSignatureVerifier(cdkTrustStore)
    }

    val cdkModuleInstaller: CdkModuleInstaller by lazy {
        CdkModuleInstaller(context.applicationContext, cdkSignatureVerifier)
    }

    val cdkModuleRegistry: CdkModuleRegistry by lazy {
        CdkModuleRegistry(
            context = context.applicationContext,
            installer = cdkModuleInstaller,
            verifier = cdkSignatureVerifier,
            initialDisabledStateReady = false,
        )
    }

    val cdkCatalogClient: GithubReleaseCatalogClient by lazy {
        dev.celldroid.kit.module.catalogClient(context.applicationContext, cdkSignatureVerifier)
    }

    inner class ModulesCatalogStateHolder {
        private val holderLock = Any()
        private var initialLoadJob: Job? = null
        private var inFlightManual: Boolean = false

        private val _state = MutableStateFlow(ModulesCatalogState())
        val state: StateFlow<ModulesCatalogState> = _state.asStateFlow()

        fun ensureInitialLoaded(onCleanupCache: () -> Unit = {}) {
            synchronized(holderLock) {
                if (_state.value.hasLoadedInitialModules || initialLoadJob?.isActive == true) return
                initialLoadJob = appScope.launch(Dispatchers.IO) {
                    runCatching { onCleanupCache() }
                    cdkModuleRegistry.startBootstrapAsync(appScope)
                    cdkModuleRegistry.awaitBootstrapReady()
                    val disabledStateReady = awaitDisabledStateReadyOrLoadError()
                    if (!disabledStateReady) {
                        setOperationErrorResource(R.string.preferences_save_failed)
                    }
                    val cachedState = runCatching { cdkCatalogClient.cachedCatalogStateOrNull() }.getOrNull()
                    _state.update { current ->
                        if (cachedState != null && current.catalogDocument == null) {
                            current.copy(
                                catalogDocument = cachedState.document,
                                isCatalogOfflineCopy = true,
                                hasLoadedInitialModules = true,
                            )
                        } else {
                            current.copy(hasLoadedInitialModules = true)
                        }
                    }
                }
            }
        }

        fun refreshCatalog(force: Boolean) {
            val nowElapsed = SystemClock.elapsedRealtime()
            val shouldStart = synchronized(holderLock) {
                if (_state.value.isRefreshingCatalog) {
                    if (force) {
                        inFlightManual = true
                        hasAttemptedModulesCatalogOnce = true
                        lastModulesCatalogAttemptElapsedMs = nowElapsed
                        _state.update {
                            it.copy(
                                catalogError = null,
                                statusMessage = null,
                                lastCatalogRefreshElapsedMs = nowElapsed,
                                hasAttemptedRefreshOnce = true,
                            )
                        }
                    }
                    false
                } else {
                    inFlightManual = force
                    hasAttemptedModulesCatalogOnce = true
                    lastModulesCatalogAttemptElapsedMs = nowElapsed
                    _state.update {
                        it.copy(
                            isRefreshingCatalog = true,
                            catalogError = null,
                            statusMessage = if (force) null else it.statusMessage,
                            lastCatalogRefreshElapsedMs = nowElapsed,
                            hasAttemptedRefreshOnce = true,
                        )
                    }
                    true
                }
            }
            if (!shouldStart) return

            appScope.launch {
                val outcome: Result<CdkCatalogFetchResult> = withContext(Dispatchers.IO) {
                    runCatching {
                        cdkCatalogClient.fetchCatalog(
                            bearerToken = readCatalogToken(),
                            forceRefresh = force,
                            allowStaleCacheOnError = true,
                        )
                    }
                }
                val treatAsManual = synchronized(holderLock) {
                    val m = inFlightManual
                    inFlightManual = false
                    m
                }
                outcome.onSuccess { fetched ->
                    _state.update { current ->
                        if (fetched.stale) {
                            current.copy(
                                catalogDocument = fetched.document,
                                isCatalogOfflineCopy = true,
                                isRefreshingCatalog = false,
                                statusMessage = null,
                                catalogError = CatalogUiMessage.Resource(
                                    R.string.modules_catalog_error_with_cache,
                                ),
                            )
                        } else {
                            current.copy(
                                catalogDocument = fetched.document,
                                isCatalogOfflineCopy = false,
                                isRefreshingCatalog = false,
                                catalogError = null,
                                statusMessage = if (treatAsManual) {
                                    CatalogUiMessage.Resource(
                                        R.string.cdk_catalog_updated,
                                        listOf(fetched.document.modules.size),
                                    )
                                } else {
                                    null
                                },
                            )
                        }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    val currentDoc = _state.value.catalogDocument
                    val cachedFallback = currentDoc ?: withContext(Dispatchers.IO) {
                        cdkCatalogClient.cachedCatalogOrNull()
                    }
                    val hasValidCache = cachedFallback != null ||
                        (err as? CdkCatalogException)?.hasValidCache == true
                    val errResId = if (hasValidCache) {
                        R.string.modules_catalog_error_with_cache
                    } else {
                        R.string.modules_catalog_error_no_cache
                    }
                    _state.update { current ->
                        current.copy(
                            catalogDocument = current.catalogDocument ?: cachedFallback,
                            isCatalogOfflineCopy = hasValidCache,
                            isRefreshingCatalog = false,
                            statusMessage = null,
                            catalogError = CatalogUiMessage.Resource(errResId),
                        )
                    }
                }
            }
        }

        fun shouldAutoRefresh(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean {
            val snap = _state.value
            return shouldAutoRefreshModulesCatalog(
                hasAttemptedOnce = snap.hasAttemptedRefreshOnce,
                lastAttemptElapsedMs = snap.lastCatalogRefreshElapsedMs,
                nowElapsedMs = nowElapsedMs,
            )
        }

        fun setHighlightUpdateIds(ids: Set<String>) {
            _state.update { it.copy(highlightUpdateIds = ids) }
        }

        fun retainHighlightUpdateIds(stillUpdatable: Set<String>) {
            _state.update { current ->
                if (current.highlightUpdateIds.isEmpty()) {
                    current
                } else {
                    current.copy(highlightUpdateIds = current.highlightUpdateIds intersect stillUpdatable)
                }
            }
        }

        fun setOperationError(message: String?) {
            val clean = message?.trim()?.takeIf { it.isNotEmpty() }
            _state.update { current ->
                current.copy(
                    operationError = clean?.let(CatalogUiMessage::Plain),
                    operationErrorSeq = if (clean != null) current.operationErrorSeq + 1L else current.operationErrorSeq,
                )
            }
        }

        fun setOperationErrorResource(@StringRes resId: Int, vararg args: Any) {
            _state.update { current ->
                current.copy(
                    operationError = CatalogUiMessage.Resource(resId, args.toList()),
                    operationErrorSeq = current.operationErrorSeq + 1L,
                )
            }
        }

        internal fun reportModuleInstallOrUpdateFailure(
            moduleTitle: String,
            isViewingModulesTabInForeground: Boolean,
        ): Boolean {
            setOperationErrorResource(R.string.cdk_download_failed, moduleTitle)
            return !isViewingModulesTabInForeground
        }

        internal fun reportModuleImportFailure(
            isViewingModulesTabInForeground: Boolean,
        ): Boolean {
            setOperationErrorResource(R.string.cdk_import_failed)
            return !isViewingModulesTabInForeground
        }

        fun dismissCatalogError() {
            _state.update { it.copy(catalogError = null) }
        }

        fun dismissOperationError() {
            _state.update { it.copy(operationError = null) }
        }

        fun dismissStatusMessage() {
            _state.update { it.copy(statusMessage = null) }
        }

        fun setActiveModuleNotificationMarkers(markers: Set<String>) {
            _state.update {
                it.copy(
                    activeModuleNotificationMarkers = markers,
                    publishedModuleShadeMarkers = markers,
                )
            }
        }

        fun updateModuleNotificationTracking(
            publishedShadeMarkers: Set<String>,
            pendingSilentRebuildMarkers: Set<String>,
            inMemoryNotifiedModuleMarkers: Set<String>? = null,
        ) {
            _state.update { current ->
                current.copy(
                    activeModuleNotificationMarkers = publishedShadeMarkers,
                    publishedModuleShadeMarkers = publishedShadeMarkers,
                    pendingModuleSilentRebuildMarkers = pendingSilentRebuildMarkers,
                    inMemoryNotifiedModuleMarkers = inMemoryNotifiedModuleMarkers
                        ?: current.inMemoryNotifiedModuleMarkers,
                )
            }
        }

        fun updateInMemoryLastNotifiedAppVersion(version: String?) {
            _state.update { current ->
                current.copy(inMemoryLastNotifiedAppVersion = version)
            }
        }

        fun resolveEffectiveLastNotifiedAppVersion(
            latestVersion: String,
            persistedLastNotified: String?,
        ): String? {
            val cleanLatest = latestVersion.trim()
            val inMemory = _state.value.inMemoryLastNotifiedAppVersion
            return if (cleanLatest.isNotEmpty() && cleanLatest == inMemory) {
                inMemory
            } else {
                persistedLastNotified ?: inMemory
            }
        }

        internal fun pruneInMemoryNotifiedForModule(
            moduleId: String,
            maxVersionCode: Int? = null,
        ) {
            _state.update { current ->
                if (current.inMemoryNotifiedModuleMarkers.isEmpty()) {
                    current
                } else {
                    val pruned = current.inMemoryNotifiedModuleMarkers.filterNot { marker ->
                        val markerId = marker.substringBeforeLast(':')
                        if (markerId != moduleId) {
                            false
                        } else if (maxVersionCode == null) {
                            true
                        } else {
                            val markerVer = marker.substringAfterLast(':').toIntOrNull()
                            markerVer == null || markerVer <= maxVersionCode
                        }
                    }.toSet()
                    current.copy(inMemoryNotifiedModuleMarkers = pruned)
                }
            }
        }
    }

    val modulesCatalogStateHolder = ModulesCatalogStateHolder()

    private val catalogPrefs by lazy {
        context.applicationContext.getSharedPreferences(CATALOG_PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun syncLocaleTag(overrideTag: String? = null) {
        _localeTag.value = overrideTag?.takeIf { it.isNotBlank() } ?: resolveCurrentLocaleTag()
    }

    fun readCatalogToken(): String? {
        if (!BuildConfig.DEBUG) return null
        return catalogPrefs.getString(KEY_CATALOG_TOKEN, null)?.takeIf { it.isNotBlank() }
    }

    fun saveCatalogToken(token: String) {
        val clean = token.trim()
        catalogPrefs.edit().apply {
            if (clean.isEmpty()) remove(KEY_CATALOG_TOKEN) else putString(KEY_CATALOG_TOKEN, clean)
        }.apply()
    }

    fun createModuleHostServices(
        moduleId: String,
        pick: suspend (Boolean) -> String? = { null },
        pickMultiple: suspend () -> List<String> = { emptyList() },
        inspect: (File) -> Unit = { pkgStudioController.openLocalPackage(it) },
        moduleDisplayName: String = moduleId,
    ): HostServicesImpl {
        syncLocaleTag()
        return HostServicesImpl(
            pickDocument = pick,
            pickMultipleDocuments = pickMultiple,
            inspectPackage = inspect,
            moduleDisplayName = moduleDisplayName,
            context = context.applicationContext,
            moduleId = moduleId,
            cryptoProvider = cryptoProvider,
            storageAccessManager = storageAccessManager,
            taskCoordinator = taskCoordinator,
            signatureVerifier = cdkSignatureVerifier,
            scope = appScope,
            localeTag = localeTag,
            stringsLoader = { tag -> cdkModuleRegistry.readModuleStrings(moduleId, tag) },
            outputDirPath = CellDroidWorkspaceDirs.moduleOutputDir(
                File(preferencesStore.preferences.value.defaultOutputDir),
                moduleId,
            ).absolutePath,
        )
    }

    private fun resolveInstalledModuleTitles(moduleId: String): Set<String> {
        val record = cdkModuleRegistry.installedModules.value.firstOrNull { it.manifest.id == moduleId }
            ?: return emptySet()
        return buildSet {
            for (tag in listOf(_localeTag.value, "pt-BR", "en-US", "es")) {
                cdkModuleRegistry.readModuleStrings(moduleId, tag)[record.manifest.displayNameKey]
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let(::add)
            }
        }
    }

    private fun resolveCurrentLocaleTag(): String {
        val persisted = CellDroidLocale.readPersistedLanguage(context)
        if (persisted != dev.celldroid.kit.model.AppLanguage.SYSTEM) {
            return CellDroidLocale.resolveLocale(persisted).toLanguageTag()
        }
        val locales = context.resources.configuration.locales
        val configTag = if (!locales.isEmpty) {
            locales[0]?.toLanguageTag()?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        return configTag ?: Locale.getDefault().toLanguageTag().ifBlank { "pt-BR" }
    }

    private val lastConsoleConnectedEpochMs = AtomicLong(0L)

    init {
        if (startBackgroundCollectors) {
            cdkModuleRegistry.startBootstrapAsync(appScope)
            appScope.launch {
                if (!awaitInitialLoadOrError()) {
                    notifyPreferencesSaveFailed()
                }
                preferencesStore.awaitInitialLoad()
                preferencesStore.disabledModulesSnapshot.collect { snapshot ->
                    cdkModuleRegistry.syncDisabledModules(snapshot.ids, snapshot.sequence)
                }
            }
            appScope.launch {
                consoleConnectionManager.unexpectedDisconnectEvents.collect {
                    val suppressDisconnect = shouldSuppressPs3DisconnectNotification(
                        activeTask = taskCoordinator.activeTask.value,
                        lastFinishedTask = taskCoordinator.lastFinishedTask.value,
                        nowEpochMs = System.currentTimeMillis(),
                        lastConnectedEpochMs = lastConsoleConnectedEpochMs.get(),
                    )
                    if (!suppressDisconnect) {
                        val prefs = preferencesStore.preferences.value
                        compactNotificationManager.notifyPs3Disconnected(
                            silent = prefs.silentCompletionNotifications,
                            enabled = prefs.completionNotificationsEnabled,
                        )
                    }
                }
            }
            appScope.launch {
                consoleConnectionManager.connectedEvents.collect {
                    lastConsoleConnectedEpochMs.set(System.currentTimeMillis())
                    compactNotificationManager.cancelPs3DisconnectedNotification()
                }
            }
        }
    }

    companion object {
        const val MODULES_CATALOG_AUTO_REFRESH_COOLDOWN_MS = 30_000L
        const val CONSOLE_DISCONNECT_CORRELATION_WINDOW_MS = 30_000L
        private const val CATALOG_PREFS_NAME = "celldroid_cdk_catalog"
        private const val KEY_CATALOG_TOKEN = "private_bearer_token"
        private const val BOOT_PREFS_NAME = "celldroid_ui_boot"
        private const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"

        internal fun shouldAutoRefreshModulesCatalog(
            hasAttemptedOnce: Boolean,
            lastAttemptElapsedMs: Long,
            nowElapsedMs: Long,
            cooldownMs: Long = MODULES_CATALOG_AUTO_REFRESH_COOLDOWN_MS,
        ): Boolean = !hasAttemptedOnce || (nowElapsedMs - lastAttemptElapsedMs) >= cooldownMs

        internal fun isActiveTransferTask(task: PkgTaskUi?): Boolean =
            task != null && task.state == PkgTaskState.RUNNING && task.requiresConsoleSession

        internal fun shouldSuppressPs3DisconnectNotification(
            activeTask: PkgTaskUi?,
            lastFinishedTask: PkgTaskUi? = null,
            nowEpochMs: Long = System.currentTimeMillis(),
            lastConnectedEpochMs: Long = 0L,
            correlationWindowMs: Long = CONSOLE_DISCONNECT_CORRELATION_WINDOW_MS,
        ): Boolean {
            if (isActiveTransferTask(activeTask)) return true
            if (lastFinishedTask != null &&
                lastFinishedTask.state == PkgTaskState.FAILED &&
                lastFinishedTask.requiresConsoleSession
            ) {
                val finishedAtMs = lastFinishedTask.startedAtMillis + lastFinishedTask.durationMillis.coerceAtLeast(0L)
                if (finishedAtMs >= lastConnectedEpochMs &&
                    nowEpochMs >= finishedAtMs &&
                    (nowEpochMs - finishedAtMs) <= correlationWindowMs
                ) {
                    return true
                }
            }
            return false
        }

        internal fun isViewingAppUpdateInForeground(
            isAppInForeground: Boolean,
            activeRoute: String?,
            isConnectOverlayOpen: Boolean = false,
        ): Boolean = isAppInForeground && !isConnectOverlayOpen && activeRoute == "app_update"

        internal fun isViewingModulesTabInForeground(
            isAppInForeground: Boolean,
            activeRoute: String?,
            hasSubScreen: Boolean,
            currentTabOrdinal: Int,
            modulesTabOrdinal: Int,
            isOnboardingVisible: Boolean = false,
            isConnectOverlayOpen: Boolean = false,
            hasBlockingOverlay: Boolean = false,
        ): Boolean = isAppInForeground &&
            !isOnboardingVisible &&
            !isConnectOverlayOpen &&
            !hasBlockingOverlay &&
            !hasSubScreen &&
            (activeRoute == null || activeRoute == "main_tabs") &&
            currentTabOrdinal == modulesTabOrdinal

        internal fun dismissDuplicateModuleOperationBanners(pushQueue: CompactPushBannerQueue) {
            pushQueue.items
                .filter {
                    it.dedupKey?.startsWith("module_err_") == true ||
                        it.dedupKey == "module_import_err" ||
                        it.dedupKey == "preferences_save_failed"
                }
                .forEach { pushQueue.dismiss(it.id) }
        }

        internal fun dispatchModuleBannerOpenAction(
            moduleId: String,
            isDisabledStateReadyLive: () -> Boolean,
            liveRegistryDisabledIds: () -> Set<String>,
            liveFallbackPrefsDisabledIds: () -> Set<String>,
            liveCorruptModuleIds: () -> Set<String> = { emptySet() },
            onOpenModuleHost: (String) -> Unit,
            onBlockedModule: (String) -> Unit,
        ): Boolean {
            val cleanId = moduleId.trim()
            if (cleanId.isEmpty()) return false
            val disabledIds = if (isDisabledStateReadyLive()) {
                liveRegistryDisabledIds()
            } else {
                liveFallbackPrefsDisabledIds()
            }
            if (cleanId in disabledIds || cleanId in liveCorruptModuleIds()) {
                onBlockedModule(cleanId)
                return false
            }
            onOpenModuleHost(cleanId)
            return true
        }

        internal fun isViewingTaskOnScreen(
            isAppInForeground: Boolean,
            isTasksPanelOpen: Boolean,
            activeRoute: String?,
            activeModuleId: String?,
            activeModuleTitles: Set<String> = emptySet(),
            task: PkgTaskUi,
            handledByPkgStudio: Boolean = false,
            handledByIsoTools: Boolean = false,
        ): Boolean {
            if (!isAppInForeground) return false
            if (isTasksPanelOpen) return true
            val route = activeRoute ?: return false
            return when {
                route == "settings_performance" || route == "debug_performance" -> true
                route == "pkg_studio" -> handledByPkgStudio || task.source.equals("PKG Studio", ignoreCase = true)
                route == "iso_tools" -> handledByIsoTools || task.source.equals("ISO Tools", ignoreCase = true)
                route == "save_tools" -> task.source.contains("Save", ignoreCase = true)
                route.startsWith("module_host") -> {
                    val modId = activeModuleId?.trim()?.takeIf { it.isNotEmpty() }
                    modId == null ||
                        task.source.contains(modId, ignoreCase = true) ||
                        activeModuleTitles.any { it.isNotBlank() && task.source.contains(it, ignoreCase = true) }
                }
                else -> false
            }
        }
    }
}
