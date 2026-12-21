package dev.celldroid.kit.di

import android.content.Context
import dev.celldroid.core.service.PkgRuntimeMemory
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.bench.AndroidBenchmarkCoordinator
import dev.celldroid.kit.console.ConsoleConnectionManager
import dev.celldroid.kit.crypto.AndroidUserKeyVault
import dev.celldroid.kit.data.AndroidHardwareStateProvider
import dev.celldroid.kit.data.DataStorePkgPreferencesStore
import dev.celldroid.kit.data.PkgCryptoProvider
import dev.celldroid.kit.data.PkgPreferencesStore
import dev.celldroid.kit.data.RealPkgWorkspaceRepository
import dev.celldroid.kit.integration.WebmanBridge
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
import dev.celldroid.kit.ui.i18n.CellDroidLocale
import dev.celldroid.kit.ui.screens.isotools.IsoToolsController
import dev.celldroid.kit.ui.screens.pkgstudio.PkgStudioController
import dev.celldroid.kit.ui.screens.savetools.SaveToolsFeatureEntry
import dev.celldroid.kit.ui.screens.savetools.createSaveToolsFeatureEntry
import dev.celldroid.kit.update.AppUpdateClient
import dev.celldroid.isokit.IsoKit
import dev.celldroid.isokit.IsoKitConfig
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppContainer(
    private val context: Context,
) {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lifecycleLock = Any()
    @Volatile
    private var appInForeground: Boolean = false
    private var foregroundStartJob: Job? = null
    private var hasRunInitialLaunchScan: Boolean = false

    @Volatile
    var hasPlayedLaunchSplash: Boolean = false

    // ------------------------------------------------------------------ Backend real

    val preferencesStore: PkgPreferencesStore by lazy {
        DataStorePkgPreferencesStore(context.applicationContext, appScope)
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

    val initialOnboardingCompleted: Boolean
        get() = bootPrefs.getBoolean(KEY_ONBOARDING_COMPLETED, false)

    fun markOnboardingCompleted() {
        bootPrefs.edit().putBoolean(KEY_ONBOARDING_COMPLETED, true).commit()
        appScope.launch {
            preferencesStore.updatePreferences { it.copy(onboardingCompleted = true) }
        }
    }

    fun syncOnboardingFromPreferences(completed: Boolean) {
        if (completed && !initialOnboardingCompleted) {
            bootPrefs.edit().putBoolean(KEY_ONBOARDING_COMPLETED, true).apply()
        }
    }

    fun hasActiveBackgroundWork(): Boolean =
        taskCoordinator.activeTask.value != null ||
            taskCoordinator.queuedCount.value > 0 ||
            realRepository.lanCatalogState.value.isRunning

    fun onAppForegrounded() {
        synchronized(lifecycleLock) {
            appInForeground = true
            foregroundStartJob?.cancel()
            foregroundStartJob = appScope.launch {
                val prefs = preferencesStore.awaitLoadedPreferences()
                val wmanInstalled = webmanBridge.isWmanInstalled()
                if (storageAccessManager.hasAllFilesAccess()) {
                    withContext(Dispatchers.IO) {
                        CellDroidWorkspaceDirs.ensureWorkspaceStructure(File(prefs.defaultOutputDir))
                    }
                }
                synchronized(lifecycleLock) {
                    if (!appInForeground) return@launch
                    val allowAutoScan = !hasRunInitialLaunchScan
                    hasRunInitialLaunchScan = true
                    consoleConnectionManager.onForeground(
                        activeProfile = prefs.activeConsole,
                        wmanInstalled = wmanInstalled,
                        allowAutoScan = allowAutoScan,
                        onAutoDiscoveredConsole = { discoveredProfile ->
                            appScope.launch {
                                preferencesStore.upsertConsole(discoveredProfile)
                                preferencesStore.setActiveConsole(discoveredProfile.id)
                            }
                        },
                    )
                }
            }
        }
    }

    fun onAppBackgrounded() {
        synchronized(lifecycleLock) {
            appInForeground = false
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

    fun requestOpenTasksPanel() {
        _openTasksPanelRequests.tryEmit(Unit)
    }

    private val lastCompletionNotifiedTaskId = AtomicReference<String?>(null)

    val taskCoordinator: PkgTaskCoordinator by lazy {
        PkgTaskCoordinator(scope = appScope, preferencesStore = preferencesStore).also { coordinator ->
            val activeId = AtomicReference<String?>(null)
            coordinator.onActiveTaskChanged = { task ->
                val previous = activeId.getAndSet(task?.id)
                if (task != null && (previous != task.id || !PkgTaskService.isRunning.get())) {
                    PkgTaskService.ensureStarted(context.applicationContext)
                } else if (task == null && !appInForeground && !hasActiveBackgroundWork()) {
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
                    PkgTaskService.notifyTaskFinished(
                        context = context.applicationContext,
                        task = finished,
                        silent = prefs.silentCompletionNotifications,
                        enabled = prefs.completionNotificationsEnabled,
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
        )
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
        )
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

    private val _localeTag = MutableStateFlow(resolveCurrentLocaleTag())
    val localeTag: StateFlow<String> = _localeTag.asStateFlow()

    val cdkTrustStore: CdkTrustStore by lazy { CdkTrustStore() }

    val cdkSignatureVerifier: CdkSignatureVerifier by lazy {
        CdkSignatureVerifier(cdkTrustStore)
    }

    val cdkModuleInstaller: CdkModuleInstaller by lazy {
        CdkModuleInstaller(context.applicationContext, cdkSignatureVerifier)
    }

    val cdkModuleRegistry: CdkModuleRegistry by lazy {
        CdkModuleRegistry(context.applicationContext, cdkModuleInstaller, cdkSignatureVerifier)
    }

    val cdkCatalogClient: GithubReleaseCatalogClient by lazy {
        dev.celldroid.kit.module.catalogClient(context.applicationContext, cdkSignatureVerifier)
    }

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

    private companion object {
        const val CATALOG_PREFS_NAME = "celldroid_cdk_catalog"
        const val KEY_CATALOG_TOKEN = "private_bearer_token"
        const val BOOT_PREFS_NAME = "celldroid_ui_boot"
        const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
    }
}
