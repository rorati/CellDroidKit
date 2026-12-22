package dev.celldroid.kit

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.kit.service.CompactNotificationManager
import dev.celldroid.kit.service.PkgTaskService
import dev.celldroid.kit.ui.components.CellDroidLaunchSplashOverlay
import dev.celldroid.kit.ui.i18n.CellDroidLocale
import dev.celldroid.kit.ui.navigation.PkgStudioNavGraph
import dev.celldroid.kit.ui.theme.CellDroidKitTheme
import dev.celldroid.core.bench.BenchmarkSuiteMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

class MainActivity : ComponentActivity() {
    private val pendingExternalUri = MutableStateFlow<Uri?>(null)

    private val requestStorageLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        if (results.any { (permission, granted) -> !granted && !shouldShowRequestPermissionRationale(permission) }) {
            runCatching { startActivity((application as CellDroidKitApp).container.storageAccessManager.buildManageAllFilesIntent()) }
        }
    }

    private val requestNotificationsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    // Old releases did not mark their navigation state. Never restore a different
    // APK's transient Compose/Navigation objects into the current class loader.
    private fun canRestore(state: Bundle): Boolean =
        runCatching { state.getInt(STATE_BUILD, -1) == BuildConfig.VERSION_CODE }.getOrDefault(false)

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_BUILD, BuildConfig.VERSION_CODE)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState.takeIf(::canRestore) ?: Bundle())
    }

    private companion object {
        const val STATE_BUILD = "dev.celldroid.kit.activity.version"
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(CellDroidLocale.wrapContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState?.takeIf(::canRestore))

        if (savedInstanceState == null) {
            captureExternalUri(intent)
            captureBenchmark(intent)
            captureOpenTasksExtra(intent)
            captureNotificationDestination(intent)
        }

        val container = (application as CellDroidKitApp).container
        setContent {
            val initialPrefs = remember(container) { container.preferencesStore.preferences.value }
            val themeModeFlow = remember(container) {
                container.preferencesStore.preferences.map { it.themeMode }.distinctUntilChanged()
            }
            val dynamicColorFlow = remember(container) {
                container.preferencesStore.preferences.map { it.dynamicColor }.distinctUntilChanged()
            }
            val colorPaletteFlow = remember(container) {
                container.preferencesStore.preferences.map { it.colorPalette }.distinctUntilChanged()
            }
            val pureBlackFlow = remember(container) {
                container.preferencesStore.preferences.map { it.pureBlack }.distinctUntilChanged()
            }
            val themeMode by themeModeFlow.collectAsStateWithLifecycle(initialValue = initialPrefs.themeMode)
            val dynamicColor by dynamicColorFlow.collectAsStateWithLifecycle(initialValue = initialPrefs.dynamicColor)
            val colorPalette by colorPaletteFlow.collectAsStateWithLifecycle(initialValue = initialPrefs.colorPalette)
            val pureBlack by pureBlackFlow.collectAsStateWithLifecycle(initialValue = initialPrefs.pureBlack)
            CellDroidKitTheme(
                themeMode = themeMode,
                dynamicColor = dynamicColor,
                colorPalette = colorPalette,
                pureBlack = pureBlack,
            ) {
                var showLaunchSplash by remember(container) {
                    mutableStateOf(!container.hasPlayedLaunchSplash && intent?.getStringExtra("bench_suite") == null)
                }
                Box(modifier = Modifier.fillMaxSize()) {
                    PkgStudioNavGraph(
                        container = container,
                        pendingExternalUri = pendingExternalUri,
                        onRequestLegacyStorage = { requestStorageLauncher.launch(it) },
                        onConsumeExternalUri = { pendingExternalUri.value = null },
                        isLaunchSplashVisible = showLaunchSplash,
                    )
                    CellDroidLaunchSplashOverlay(
                        visible = showLaunchSplash,
                        onFinished = {
                            container.hasPlayedLaunchSplash = true
                            showLaunchSplash = false
                        },
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (application as CellDroidKitApp).container.onAppForegrounded()
    }

    override fun onStop() {
        (application as CellDroidKitApp).container.onAppBackgrounded()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureExternalUri(intent)
        captureBenchmark(intent)
        captureOpenTasksExtra(intent)
        captureNotificationDestination(intent)
    }

    private fun captureNotificationDestination(intent: Intent?) {
        if (intent == null || (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        val destination = intent.getStringExtra(CompactNotificationManager.EXTRA_NAV_DESTINATION)
            ?.trim()
            ?.takeIf {
                it == CompactNotificationManager.DEST_APP_UPDATE ||
                    it == CompactNotificationManager.DEST_MODULES ||
                    it == CompactNotificationManager.DEST_CONSOLE_CONNECT
            } ?: return
        val highlightIds = intent.getStringArrayListExtra(CompactNotificationManager.EXTRA_HIGHLIGHT_MODULE_IDS)
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        intent.removeExtra(CompactNotificationManager.EXTRA_NAV_DESTINATION)
        intent.removeExtra(CompactNotificationManager.EXTRA_HIGHLIGHT_MODULE_IDS)
        (application as CellDroidKitApp).container.requestNotificationNavigation(
            destination = destination,
            highlightModuleIds = highlightIds,
        )
    }

    private fun captureOpenTasksExtra(intent: Intent?) {
        if (intent == null || (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        if (intent.getBooleanExtra(PkgTaskService.EXTRA_OPEN_TASKS_PANEL, false)) {
            intent.removeExtra(PkgTaskService.EXTRA_OPEN_TASKS_PANEL)
            (application as CellDroidKitApp).container.requestOpenTasksPanel()
        }
    }

    private fun captureBenchmark(intent: Intent) {
        if (!BuildConfig.DEBUG || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val id = intent.getStringExtra("bench_suite") ?: return
        val suite = BenchmarkSuiteMode.entries.firstOrNull { it.id == id } ?: return
        val pkgDir = intent.getStringExtra("bench_pkg_dir")?.takeIf { it.startsWith('/') && '\u0000' !in it }
        intent.removeExtra("bench_suite")
        intent.removeExtra("bench_pkg_dir")
        (application as CellDroidKitApp).container.benchmarkCoordinator.start(suite, pkgDir)
    }

    private fun captureExternalUri(intent: Intent?) {
        if (intent == null || (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        if (intent.action == Intent.ACTION_VIEW) {
            intent.data?.let { uri ->
                if (intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0) {
                    (application as CellDroidKitApp).container.storageAccessManager.tryPersistDocumentReadPermission(uri)
                }
                pendingExternalUri.value = uri
                intent.data = null
            }
        }
    }
}
