package dev.celldroid.kit.ui.screens.savetools

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.celldroid.core.crypto.UnifiedKeyBundle
import dev.celldroid.kit.console.ConsoleConnectionManager
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.data.PkgCryptoProvider
import dev.celldroid.kit.data.PkgPreferencesStore
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.storage.StorageAccessManager
import java.io.File
import kotlinx.coroutines.CoroutineScope

const val ROUTE_SAVE_TOOLS = "save_tools"
const val SAVE_TOOLS_BUILTIN_ID = "builtin-save-tools"

data class UnifiedSaveBundleOutcome(
    val mainEntryCount: Int = 0,
    val saveItemCount: Int = 0,
    val skippedSaveItemCount: Int = 0,
    val saveVaultAvailable: Boolean = true,
    val mainVaultPersisted: Boolean = false,
)

interface SaveToolsFeatureEntry {
    val isIncluded: Boolean
    val route: String
    val builtInModuleId: String
    val supportedExtensions: List<String>

    fun canHandleExternalExtension(ext: String, displayName: String): Boolean
    fun openExternalUri(uri: Uri, displayName: String, resolvedFile: File?)
    fun resetToOpenTab()

    @Composable
    fun hubCardTitle(): String

    @Composable
    fun hubCardSubtitle(): String

    @Composable
    fun moduleDescription(): String

    @Composable
    fun HostScreen(
        storageAccessManager: StorageAccessManager,
        preferences: AppPreferences,
        activeConsole: ConsoleProfile?,
        consoleState: ConsoleConnectionState,
        wmanInstalled: Boolean,
        isWideScreen: Boolean,
        onOpenConsoleConnect: () -> Unit,
        onOpenPerformance: () -> Unit,
        onOpenKeysSettings: () -> Unit,
        onOpenTasksPanel: () -> Unit,
        onRequestDirectStorage: () -> Unit,
        onBack: () -> Unit,
        onShowSnackbar: (String) -> Unit,
        onLaunchIntent: (Intent) -> Unit,
        modifier: Modifier = Modifier,
    )

    fun importUnifiedKeyBundleAtomically(bundle: UnifiedKeyBundle): UnifiedSaveBundleOutcome =
        importUnifiedSaveBundle(bundle)

    fun importUnifiedSaveBundle(bundle: UnifiedKeyBundle): UnifiedSaveBundleOutcome =
        UnifiedSaveBundleOutcome(
            skippedSaveItemCount = bundle.savePayloadCount(),
            saveVaultAvailable = false,
            mainVaultPersisted = false,
        )

    @Composable
    fun KeysSettingsSection(
        activeConsole: ConsoleProfile? = null,
        consoleState: ConsoleConnectionState = ConsoleConnectionState.Disconnected,
        onOpenConsoleConnect: () -> Unit = {},
        onShowMessage: (String) -> Unit,
        modifier: Modifier = Modifier,
    )

    @Composable
    fun settingsKeysSubtitleAddon(): String? = null
}
