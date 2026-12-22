package dev.celldroid.kit.ui.screens.savetools

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.celldroid.core.crypto.KeyParseErrorKind
import dev.celldroid.core.crypto.KeyParseException
import dev.celldroid.core.crypto.UnifiedKeyBundle
import dev.celldroid.core.crypto.UserKeyVault
import dev.celldroid.kit.console.ConsoleConnectionManager
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.crypto.AndroidUserKeyVault
import dev.celldroid.kit.crypto.CrossVaultCoordinator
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
): SaveToolsFeatureEntry = AbsentSaveToolsFeatureEntry(AndroidUserKeyVault(context.applicationContext))

internal class AbsentSaveToolsFeatureEntry(
    private val userKeyVault: UserKeyVault,
) : SaveToolsFeatureEntry {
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

    override fun importUnifiedKeyBundleAtomically(bundle: UnifiedKeyBundle): UnifiedSaveBundleOutcome =
        CrossVaultCoordinator.withMainVaultLock {
            val incomingMain = bundle.mainKeys?.takeIf { it.status().hasKeys || it.curves.isNotEmpty() }
            val skippedSave = bundle.savePayloadCount()
            var mainCount = 0
            if (incomingMain != null) {
                if (userKeyVault is AndroidUserKeyVault) {
                    userKeyVault.prevalidateIncomingKeySet(incomingMain)
                }
                userKeyVault.saveKeySet(incomingMain)
                mainCount = incomingMain.scetoolKeys.size +
                    incomingMain.curves.size +
                    incomingMain.npdrmKeys.size +
                    incomingMain.klics.size +
                    incomingMain.rapFiles.size +
                    (if (incomingMain.idps != null && incomingMain.idps!!.isNotEmpty()) 1 else 0)
            }
            if (mainCount == 0 && skippedSave == 0) {
                throw KeyParseException(
                    kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                    message = "No valid keys imported.",
                )
            }
            UnifiedSaveBundleOutcome(
                mainEntryCount = mainCount,
                saveItemCount = 0,
                skippedSaveItemCount = skippedSave,
                saveVaultAvailable = false,
                mainVaultPersisted = true,
            )
        }

    override fun importUnifiedSaveBundle(bundle: UnifiedKeyBundle): UnifiedSaveBundleOutcome =
        importUnifiedKeyBundleAtomically(bundle)

    @Composable
    override fun KeysSettingsSection(
        activeConsole: ConsoleProfile?,
        consoleState: ConsoleConnectionState,
        onOpenConsoleConnect: () -> Unit,
        onShowMessage: (String) -> Unit,
        modifier: Modifier,
    ) = Unit
}
