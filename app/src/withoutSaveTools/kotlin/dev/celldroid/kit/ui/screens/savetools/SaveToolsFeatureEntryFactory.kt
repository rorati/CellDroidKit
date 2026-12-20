package dev.celldroid.kit.ui.screens.savetools

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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

fun createSaveToolsFeatureEntry(
    context: Context,
    scope: CoroutineScope,
    preferencesStore: PkgPreferencesStore,
    storageAccessManager: StorageAccessManager,
    consoleConnectionManager: ConsoleConnectionManager,
    taskCoordinator: PkgTaskCoordinator,
    cryptoProvider: PkgCryptoProvider,
): SaveToolsFeatureEntry = AbsentSaveToolsFeatureEntry

private object AbsentSaveToolsFeatureEntry : SaveToolsFeatureEntry {
    override val isIncluded: Boolean = false
    override val route: String = ROUTE_SAVE_TOOLS
    override val builtInModuleId: String = SAVE_TOOLS_BUILTIN_ID
    override val supportedExtensions: List<String> = emptyList()

    override fun canHandleExternalExtension(ext: String, displayName: String): Boolean = false
    override fun openExternalUri(uri: Uri, displayName: String, resolvedFile: File?) = Unit
    override fun resetToOpenTab() = Unit

    @Composable
    override fun hubCardTitle(): String = ""

    @Composable
    override fun hubCardSubtitle(): String = ""

    @Composable
    override fun moduleDescription(): String = ""

    @Composable
    override fun HostScreen(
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
        modifier: Modifier,
    ) = Unit

    @Composable
    override fun KeysSettingsSection(
        onShowMessage: (String) -> Unit,
        modifier: Modifier,
    ) = Unit
}
