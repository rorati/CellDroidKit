package dev.celldroid.kit.ui.screens.savetools

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.core.crypto.UnifiedKeyBundle
import dev.celldroid.core.crypto.ZeroingByteAccumulator
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionManager
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.crypto.AndroidUserKeyVault
import dev.celldroid.kit.data.PkgCryptoProvider
import dev.celldroid.kit.data.PkgPreferencesStore
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.net.ConsoleFtpException
import dev.celldroid.kit.net.ConsoleRemoteUser
import dev.celldroid.kit.net.FtpErrorCode
import dev.celldroid.kit.save.AndroidSaveProfileVault
import dev.celldroid.kit.save.SaveGameConfigParser
import dev.celldroid.kit.save.SaveKeySlot
import dev.celldroid.kit.save.SaveProfileVault
import dev.celldroid.kit.save.SaveVaultErrorKind
import dev.celldroid.kit.save.SaveVaultException
import dev.celldroid.kit.save.SavedConsoleProfile
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.ui.components.CellDroidAnimatedDialog
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.StorageBrowserSheet
import dev.celldroid.kit.ui.components.StoragePickerMode
import dev.celldroid.kit.ui.screens.settings.openAndReadSingleFileSecurely
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.save.PortableCryptoKeys
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun createSaveToolsFeatureEntry(
    context: Context,
    scope: CoroutineScope,
    preferencesStore: PkgPreferencesStore,
    storageAccessManager: StorageAccessManager,
    consoleConnectionManager: ConsoleConnectionManager,
    taskCoordinator: PkgTaskCoordinator,
    @Suppress("UNUSED_PARAMETER") cryptoProvider: PkgCryptoProvider,
): SaveToolsFeatureEntry {
    val appCtx = context.applicationContext
    val userKeyVault = AndroidUserKeyVault(appCtx)
    val vault = AndroidSaveProfileVault(appCtx)
    val controller = SaveToolsController(
        context = appCtx,
        scope = scope,
        preferencesStore = preferencesStore,
        storageAccessManager = storageAccessManager,
        consoleConnectionManager = consoleConnectionManager,
        taskCoordinator = taskCoordinator,
        saveVault = vault,
    )
    return BuiltInSaveToolsFeatureEntry(
        controller = controller,
        vault = vault,
        userKeyVault = userKeyVault,
        storageAccessManager = storageAccessManager,
        preferencesStore = preferencesStore,
    )
}

private class BuiltInSaveToolsFeatureEntry(
    private val controller: SaveToolsController,
    private val vault: SaveProfileVault,
    private val userKeyVault: AndroidUserKeyVault,
    private val storageAccessManager: StorageAccessManager,
    private val preferencesStore: PkgPreferencesStore,
) : SaveToolsFeatureEntry {
    override val isIncluded: Boolean = true
    override val route: String = ROUTE_SAVE_TOOLS
    override val builtInModuleId: String = SAVE_TOOLS_BUILTIN_ID
    override val supportedExtensions: List<String> = SaveToolsController.NEUTRAL_MODULE_EXTENSIONS

    override fun canHandleExternalExtension(ext: String, displayName: String): Boolean =
        controller.canHandleExternalExtension(ext, displayName)

    override fun openExternalUri(uri: Uri, displayName: String, resolvedFile: File?) {
        controller.openExternalUri(uri, displayName, resolvedFile)
    }

    override fun resetToOpenTab() {
        controller.resetToOpenTab()
    }

    @Composable
    override fun hubCardTitle(): String = stringResource(R.string.save_tools_title)

    @Composable
    override fun hubCardSubtitle(): String = stringResource(R.string.save_hub_subtitle)

    @Composable
    override fun moduleDescription(): String = stringResource(R.string.save_module_desc)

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
    ) {
        SaveToolsHostScreen(
            controller = controller,
            storageAccessManager = storageAccessManager,
            preferences = preferences,
            activeConsole = activeConsole,
            consoleState = consoleState,
            wmanInstalled = wmanInstalled,
            isWideScreen = isWideScreen,
            onOpenConsoleConnect = onOpenConsoleConnect,
            onOpenPerformance = onOpenPerformance,
            onOpenKeysSettings = onOpenKeysSettings,
            onOpenTasksPanel = onOpenTasksPanel,
            onRequestDirectStorage = onRequestDirectStorage,
            onBack = onBack,
            onShowSnackbar = onShowSnackbar,
            onLaunchIntent = onLaunchIntent,
            modifier = modifier,
        )
    }

    override fun importUnifiedKeyBundleAtomically(bundle: UnifiedKeyBundle): UnifiedSaveBundleOutcome {
        val result = dev.celldroid.kit.save.importUnifiedKeyBundleAtomically(
            bundle = bundle,
            userKeyVault = userKeyVault,
            saveVault = vault,
        )
        return UnifiedSaveBundleOutcome(
            mainEntryCount = result.mainEntryCount,
            saveItemCount = result.saveSummary.totalImportedItems,
            skippedSaveItemCount = 0,
            saveVaultAvailable = true,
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
    ) {
        SaveDataKeysSection(
            controller = controller,
            vault = vault,
            storageAccessManager = storageAccessManager,
            preferencesStore = preferencesStore,
            activeConsole = activeConsole,
            consoleState = consoleState,
            onOpenConsoleConnect = onOpenConsoleConnect,
            onShowMessage = onShowMessage,
            modifier = modifier,
        )
    }

    @Composable
    override fun settingsKeysSubtitleAddon(): String? {
        val status by vault.statusFlow.collectAsStateWithLifecycle()
        if (status.isEmpty) return null
        val totalKeys = status.presentKeySlots.size +
            status.secureFileIdCount +
            status.portableGameKeyCount +
            (if (status.hasActDat) 1 else 0)
        return stringResource(R.string.save_keys_settings_summary, status.profiles.size, totalKeys)
    }
}

internal enum class VaultDocPickTarget {
    GLOBAL_CONF,
    GAMES_CONF,
    GAMEKEYS_TXT,
    ACT_DAT,
    SLOT_BINARY,
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun SaveDataKeysSection(
    controller: SaveToolsController,
    vault: SaveProfileVault,
    storageAccessManager: StorageAccessManager,
    preferencesStore: PkgPreferencesStore,
    activeConsole: ConsoleProfile?,
    consoleState: ConsoleConnectionState,
    onOpenConsoleConnect: () -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val status by vault.statusFlow.collectAsStateWithLifecycle()
    val preferences by preferencesStore.preferences.collectAsStateWithLifecycle()
    val isConsoleConnected = consoleState is ConsoleConnectionState.Connected && activeConsole != null

    var busy by remember { mutableStateOf(false) }
    var docPickTargetName by rememberSaveable { mutableStateOf<String?>(null) }
    var activeSlotName by rememberSaveable { mutableStateOf<String?>(null) }
    var showInternalVaultPicker by rememberSaveable { mutableStateOf(false) }

    var showAddProfileDialog by rememberSaveable { mutableStateOf(false) }
    var profileLabel by rememberSaveable { mutableStateOf("") }
    var profileUserId by rememberSaveable { mutableStateOf("00000001") }
    var profileAccountId by remember { mutableStateOf("") }
    var profilePsid by remember { mutableStateOf("") }
    var profileIdps by remember { mutableStateOf("") }
    var profileFuseId by remember { mutableStateOf("") }

    var profileIdPendingDelete by rememberSaveable { mutableStateOf<String?>(null) }
    var showClearVaultConfirm by rememberSaveable { mutableStateOf(false) }

    var showSlotHexDialog by rememberSaveable { mutableStateOf(false) }
    var slotHexValue by remember { mutableStateOf("") }
    var revealSlotHex by remember { mutableStateOf(false) }

    var showBatchDialog by rememberSaveable { mutableStateOf(false) }
    var batchText by remember { mutableStateOf("") }
    var revealBatch by remember { mutableStateOf(false) }

    var showTitleKeyDialog by rememberSaveable { mutableStateOf(false) }
    var isPortableTitleKey by rememberSaveable { mutableStateOf(false) }
    var titlePrefix by rememberSaveable { mutableStateOf("") }
    var titleKeyHex32 by remember { mutableStateOf("") }

    var showRemoteProfilesDialog by rememberSaveable { mutableStateOf(false) }
    var showRemoteActDatDialog by rememberSaveable { mutableStateOf(false) }
    var loadingRemoteUsers by remember { mutableStateOf(false) }
    var remoteUsersLoadFailed by remember { mutableStateOf(false) }
    var remoteUsers by remember { mutableStateOf<List<ConsoleRemoteUser>>(emptyList()) }
    var selectedProfileUserIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var includeRemoteXRegistry by rememberSaveable { mutableStateOf(false) }
    var includeRemoteActDat by rememberSaveable { mutableStateOf(false) }
    var selectedActDatUserId8 by rememberSaveable { mutableStateOf<String?>(null) }

    val hasDirectStorageAccess = storageAccessManager.hasAllFilesAccess()
    LaunchedEffect(showInternalVaultPicker, hasDirectStorageAccess) {
        if (showInternalVaultPicker && !hasDirectStorageAccess) {
            showInternalVaultPicker = false
            docPickTargetName = null
        }
    }

    LaunchedEffect(
        showRemoteProfilesDialog || showRemoteActDatDialog,
        isConsoleConnected,
        activeConsole?.id,
        activeConsole?.host,
    ) {
        if (!(showRemoteProfilesDialog || showRemoteActDatDialog)) return@LaunchedEffect
        if (consoleState !is ConsoleConnectionState.Connected) return@LaunchedEffect
        val targetConsole = activeConsole ?: return@LaunchedEffect
        loadingRemoteUsers = true
        remoteUsersLoadFailed = false
        val result = controller.fetchRemoteUsersForKeys(targetConsole)
        loadingRemoteUsers = false
        result.onSuccess { fetched ->
            remoteUsers = fetched
            selectedProfileUserIds = selectedProfileUserIds
                .filterTo(LinkedHashSet()) { uid -> fetched.any { it.userId8 == uid } }
                .ifEmpty { fetched.firstOrNull()?.let { setOf(it.userId8) } ?: emptySet() }
            if (selectedActDatUserId8 == null || fetched.none { it.userId8 == selectedActDatUserId8 }) {
                selectedActDatUserId8 = fetched.firstOrNull()?.userId8
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            remoteUsers = emptyList()
            remoteUsersLoadFailed = true
        }
    }

    fun runVaultDocImport(
        target: VaultDocPickTarget,
        slot: SaveKeySlot?,
        readBytes: (onCheckCancel: () -> Unit) -> ByteArray,
    ) {
        busy = true
        scope.launch {
            val outcome = try {
                withContext(Dispatchers.IO) {
                    val coroutineCtx = currentCoroutineContext()
                    var rawBytes: ByteArray? = null
                    try {
                        val bytes = readBytes { coroutineCtx.ensureActive() }.also { rawBytes = it }
                        coroutineCtx.ensureActive()
                        Result.success(applyVaultDocBytes(vault, target, slot, bytes))
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Result.failure(t)
                    } finally {
                        rawBytes?.fill(0)
                    }
                }
            } finally {
                busy = false
            }
            outcome.onSuccess { messageResId ->
                showSlotHexDialog = false
                onShowMessage(context.getString(messageResId))
            }.onFailure { err ->
                if (err is CancellationException) throw err
                onShowMessage(context.getString(R.string.save_keys_msg_invalid))
            }
        }
    }

    val openDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        val target = docPickTargetName?.let { runCatching { VaultDocPickTarget.valueOf(it) }.getOrNull() }
        val slot = activeSlotName?.let { runCatching { SaveKeySlot.valueOf(it) }.getOrNull() }
        docPickTargetName = null
        if (uri == null || target == null) return@rememberLauncherForActivityResult
        runVaultDocImport(target, slot) { onCheckCancel ->
            readUriBytesBounded(context, uri, SaveGameConfigParser.MAX_CONFIG_FILE_BYTES, onCheckCancel)
        }
    }

    fun launchVaultFilePicker(target: VaultDocPickTarget) {
        if (busy) return
        docPickTargetName = target.name
        if (storageAccessManager.hasAllFilesAccess()) {
            showInternalVaultPicker = true
        } else {
            openDocLauncher.launch(arrayOf("*/*"))
        }
    }

    val noneText = stringResource(R.string.save_keys_none_value)

    Surface(
        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
        color = CellDroidCardTokens.cardFill(),
        border = CellDroidCardTokens.cardBorder(accent = !status.isEmpty),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                Icon(
                    imageVector = if (!status.isEmpty) Icons.Rounded.CheckCircle else Icons.Rounded.Key,
                    contentDescription = null,
                    tint = if (!status.isEmpty) scheme.primary else scheme.onSurfaceVariant,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.save_keys_section_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.save_keys_section_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            if (status.corrupted) {
                Surface(
                    shape = RoundedCornerShape(MdSpacing.md),
                    color = scheme.errorContainer,
                    contentColor = scheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(MdSpacing.sm),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.Warning, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(
                            text = stringResource(R.string.save_keys_corrupted_banner),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            HorizontalDivider()

            // 1. Perfis do Console mascarados (`•••• XXXX`)
            Text(
                text = stringResource(R.string.save_keys_profiles_title, status.profiles.size),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                FilledTonalButton(
                    onClick = {
                        profileLabel = ""
                        profileUserId = SavedConsoleProfile.DEFAULT_USER_ID8
                        profileAccountId = ""
                        profilePsid = ""
                        profileIdps = ""
                        profileFuseId = ""
                        showAddProfileDialog = true
                    },
                    enabled = !busy,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.save_keys_profile_add))
                }
                OutlinedButton(
                    onClick = {
                        includeRemoteXRegistry = false
                        includeRemoteActDat = false
                        showRemoteProfilesDialog = true
                    },
                    enabled = !busy,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.save_keys_import_ps3_profiles))
                }
            }

            if (!isConsoleConnected) {
                ConsoleDisconnectedKeysCallout(onConnect = onOpenConsoleConnect)
            }

            if (status.profiles.isEmpty()) {
                Text(
                    text = stringResource(R.string.save_keys_profiles_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                    status.profiles.forEach { prof ->
                        Surface(
                            shape = RoundedCornerShape(MdSpacing.md),
                            color = if (prof.isActive) scheme.secondaryContainer else scheme.surfaceContainerLow,
                            contentColor = if (prof.isActive) scheme.onSecondaryContainer else scheme.onSurface,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(MdSpacing.sm),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                ) {
                                    Icon(Icons.Rounded.Person, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Text(
                                        text = prof.label,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (prof.isActive) {
                                        Surface(
                                            shape = CircleShape,
                                            color = scheme.primary,
                                            contentColor = scheme.onPrimary,
                                        ) {
                                            Text(
                                                text = stringResource(R.string.save_keys_profile_active),
                                                style = MaterialTheme.typography.labelSmall,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                            )
                                        }
                                    } else {
                                        TextButton(
                                            onClick = {
                                                scope.launch(Dispatchers.IO) { vault.setActiveProfile(prof.id) }
                                            },
                                            shapes = ButtonDefaults.shapes(),
                                        ) {
                                            Text(stringResource(R.string.save_keys_profile_set_active))
                                        }
                                    }
                                    IconButton(onClick = { profileIdPendingDelete = prof.id }) {
                                        Icon(
                                            Icons.Rounded.Delete,
                                            contentDescription = stringResource(R.string.action_remove),
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                                Text(
                                    text = stringResource(
                                        R.string.save_keys_profile_meta,
                                        prof.userId8,
                                        prof.maskedAccountId ?: noneText,
                                        prof.maskedPsid ?: noneText,
                                        prof.maskedIdps ?: noneText,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                if (prof.maskedFuseId != null) {
                                    Text(
                                        text = stringResource(R.string.save_keys_profile_fuse_meta, prof.maskedFuseId),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider()

            // 2. Chaves de formato (PFD, VMP, PSV, VME, Portátil)
            Text(
                text = stringResource(
                    R.string.save_keys_slots_title,
                    status.presentKeySlots.size,
                    SaveKeySlot.entries.size,
                ),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                FilledTonalButton(
                    onClick = { launchVaultFilePicker(VaultDocPickTarget.GLOBAL_CONF) },
                    enabled = !busy,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.save_keys_import_global_conf))
                }
                OutlinedButton(
                    onClick = {
                        batchText = ""
                        revealBatch = false
                        showBatchDialog = true
                    },
                    enabled = !busy,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.save_keys_slot_batch))
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                SaveKeySlot.entries.forEach { slot ->
                    val present = slot in status.presentKeySlots
                    FilterChip(
                        selected = present,
                        enabled = !busy,
                        onClick = {
                            activeSlotName = slot.name
                            slotHexValue = ""
                            revealSlotHex = false
                            showSlotHexDialog = true
                        },
                        label = {
                            val sizeLabel = when {
                                slot.expectedBytes != null && slot.alternateBytes != null ->
                                    "${slot.expectedBytes}/${slot.alternateBytes}B"
                                slot.expectedBytes != null -> "${slot.expectedBytes}B"
                                else -> "BIN"
                            }
                            Text("${slotShortLabel(slot)} ($sizeLabel)")
                        },
                    )
                }
            }

            HorizontalDivider()

            // 3. Chaves de títulos do Console (`games.conf`) e Portátil (`gamekeys.txt`)
            Text(
                text = stringResource(R.string.save_keys_games_conf_title, status.secureFileIdCount),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                FilledTonalButton(
                    onClick = { launchVaultFilePicker(VaultDocPickTarget.GAMES_CONF) },
                    enabled = !busy,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.save_keys_import_games_conf))
                }
                OutlinedButton(
                    onClick = {
                        isPortableTitleKey = false
                        titlePrefix = ""
                        titleKeyHex32 = ""
                        showTitleKeyDialog = true
                    },
                    enabled = !busy,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.save_keys_add_title_key))
                }
                if (status.secureFileIdCount > 0) {
                    AssistChip(
                        onClick = {
                            scope.launch(Dispatchers.IO) { vault.clearSecureFileIds() }
                            onShowMessage(context.getString(R.string.save_keys_msg_saved))
                        },
                        label = { Text(stringResource(R.string.action_clear)) },
                    )
                }
            }

            Text(
                text = stringResource(R.string.save_keys_gamekeys_title, status.portableGameKeyCount),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                FilledTonalButton(
                    onClick = { launchVaultFilePicker(VaultDocPickTarget.GAMEKEYS_TXT) },
                    enabled = !busy,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.save_keys_import_gamekeys))
                }
                OutlinedButton(
                    onClick = {
                        isPortableTitleKey = true
                        titlePrefix = ""
                        titleKeyHex32 = ""
                        showTitleKeyDialog = true
                    },
                    enabled = !busy,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.save_keys_add_title_key))
                }
                if (status.portableGameKeyCount > 0) {
                    AssistChip(
                        onClick = {
                            scope.launch(Dispatchers.IO) { vault.clearPortableGameKeys() }
                            onShowMessage(context.getString(R.string.save_keys_msg_saved))
                        },
                        label = { Text(stringResource(R.string.action_clear)) },
                    )
                }
            }

            HorizontalDivider()

            // 4. act.dat e limpeza total do cofre de saves
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.save_keys_act_dat_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (status.hasActDat) {
                            stringResource(R.string.save_keys_act_dat_loaded, status.actDatSizeBytes)
                        } else {
                            stringResource(R.string.save_keys_act_dat_empty)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
                if (status.hasActDat) {
                    IconButton(onClick = {
                        scope.launch(Dispatchers.IO) { vault.removeActDat() }
                        onShowMessage(context.getString(R.string.save_keys_msg_saved))
                    }) {
                        Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.action_remove))
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                FilledTonalButton(
                    onClick = { launchVaultFilePicker(VaultDocPickTarget.ACT_DAT) },
                    enabled = !busy,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.save_keys_act_dat_import))
                }
                OutlinedButton(
                    onClick = { showRemoteActDatDialog = true },
                    enabled = !busy,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.save_keys_import_ps3_act_dat))
                }
            }

            if (!status.isEmpty || status.corrupted) {
                OutlinedButton(
                    onClick = { showClearVaultConfirm = true },
                    enabled = !busy,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(MdSpacing.xs))
                    Text(stringResource(R.string.save_keys_clear_all))
                }
            }
        }
    }

    if (showInternalVaultPicker && storageAccessManager.hasAllFilesAccess()) {
        StorageBrowserSheet(
            mode = StoragePickerMode.PICK_FILE,
            storageAccessManager = storageAccessManager,
            defaultOutputDir = preferences.defaultOutputDir,
            onSelectFile = { file ->
                val target = docPickTargetName?.let { runCatching { VaultDocPickTarget.valueOf(it) }.getOrNull() }
                val slot = activeSlotName?.let { runCatching { SaveKeySlot.valueOf(it) }.getOrNull() }
                showInternalVaultPicker = false
                docPickTargetName = null
                if (!busy && target != null) {
                    runVaultDocImport(target, slot) { onCheckCancel ->
                        readLocalFileBytesBounded(file, SaveGameConfigParser.MAX_CONFIG_FILE_BYTES, onCheckCancel)
                    }
                }
            },
            onSelectFolder = {
                showInternalVaultPicker = false
            },
            onUseSystemPicker = {
                showInternalVaultPicker = false
                openDocLauncher.launch(arrayOf("*/*"))
            },
            onDismiss = {
                showInternalVaultPicker = false
                docPickTargetName = null
            },
            customTitle = stringResource(R.string.save_keys_pick_file_title),
            customExtensions = null,
            secureWindow = true,
        )
    }

    // -------------------------------------------------------------------------
    // Diálogos do Cofre de Saves
    // -------------------------------------------------------------------------

    CellDroidAnimatedDialog(
        visible = showAddProfileDialog,
        onDismissRequest = { if (!busy) showAddProfileDialog = false },
        title = { Text(stringResource(R.string.save_keys_profile_add)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                OutlinedTextField(
                    value = profileLabel,
                    onValueChange = { profileLabel = it.take(60) },
                    label = { Text(stringResource(R.string.save_keys_profile_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = profileUserId,
                    onValueChange = { profileUserId = it.filter(Char::isDigit).take(8) },
                    label = { Text(stringResource(R.string.save_keys_profile_userid)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = profileAccountId,
                    onValueChange = { profileAccountId = it.take(24) },
                    label = { Text(stringResource(R.string.save_keys_profile_accountid)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = profilePsid,
                    onValueChange = { profilePsid = it.take(48) },
                    label = { Text(stringResource(R.string.save_keys_profile_psid)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = profileIdps,
                    onValueChange = { profileIdps = it.take(48) },
                    label = { Text(stringResource(R.string.save_keys_profile_idps)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = profileFuseId,
                    onValueChange = { profileFuseId = it.take(48) },
                    label = { Text(stringResource(R.string.save_keys_profile_fuseid)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (busy) return@Button
                    val labelSnapshot = profileLabel
                    val userIdSnapshot = profileUserId
                    val accountIdSnapshot = profileAccountId.ifBlank { null }
                    val psidSnapshot = profilePsid.ifBlank { null }
                    val idpsSnapshot = profileIdps.ifBlank { null }
                    val fuseIdSnapshot = profileFuseId.ifBlank { null }
                    busy = true
                    scope.launch {
                        val res = try {
                            withContext(Dispatchers.IO) {
                                val coroutineCtx = currentCoroutineContext()
                                try {
                                    val prof = SavedConsoleProfile(
                                        id = "manual-${UUID.randomUUID().toString().take(8)}",
                                        label = labelSnapshot,
                                        userId8 = userIdSnapshot,
                                        accountIdHex16 = accountIdSnapshot,
                                        psidHex32 = psidSnapshot,
                                        idpsHex32 = idpsSnapshot,
                                        fuseIdHex = fuseIdSnapshot,
                                        sourceLabel = "Manual",
                                    )
                                    coroutineCtx.ensureActive()
                                    Result.success(vault.upsertProfile(prof, makeActive = true))
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    Result.failure(t)
                                }
                            }
                        } finally {
                            busy = false
                        }
                        res.onSuccess {
                            profileAccountId = ""
                            profilePsid = ""
                            profileIdps = ""
                            profileFuseId = ""
                            showAddProfileDialog = false
                            onShowMessage(context.getString(R.string.save_keys_msg_saved))
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            onShowMessage(context.getString(R.string.save_keys_msg_invalid))
                        }
                    }
                },
                enabled = !busy,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { showAddProfileDialog = false },
                enabled = !busy,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    val selectedSlot = activeSlotName?.let { runCatching { SaveKeySlot.valueOf(it) }.getOrNull() }
    val isPortableBundleSlot = selectedSlot == SaveKeySlot.PORTABLE_KIRK_BUNDLE
    val slotMaxChars = if (isPortableBundleSlot) MAX_PORTABLE_BUNDLE_SLOT_CHARS else MAX_HEX_SLOT_CHARS
    val slotInputTooLong = slotHexValue.length > slotMaxChars
    val slotHintResId = selectedSlot?.let(::slotHintRes)
    CellDroidAnimatedDialog(
        visible = showSlotHexDialog && selectedSlot != null,
        onDismissRequest = { if (!busy) showSlotHexDialog = false },
        title = {
            val slotTitle = selectedSlot?.let { slotShortLabel(it) }.orEmpty()
            Text("${stringResource(R.string.save_keys_slot_dialog_title)}: $slotTitle")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                if (slotHintResId != null) {
                    Text(
                        text = stringResource(slotHintResId),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = slotHexValue,
                    onValueChange = { next ->
                        slotHexValue = if (next.length <= MAX_SLOT_FIELD_HARD_CAP_CHARS) {
                            next
                        } else {
                            next.take(MAX_SLOT_FIELD_HARD_CAP_CHARS)
                        }
                    },
                    label = { Text(stringResource(R.string.save_keys_slot_hex_label)) },
                    isError = slotInputTooLong,
                    supportingText = slotLengthSupportingText(slotInputTooLong, slotMaxChars),
                    minLines = if (isPortableBundleSlot) 3 else 1,
                    maxLines = if (isPortableBundleSlot) 8 else Int.MAX_VALUE,
                    visualTransformation = if (revealSlotHex) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { revealSlotHex = !revealSlotHex }) {
                            Icon(
                                imageVector = if (revealSlotHex) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = null,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                    FilledTonalButton(
                        onClick = { launchVaultFilePicker(VaultDocPickTarget.SLOT_BINARY) },
                        enabled = !busy,
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.save_keys_slot_pick_bin))
                    }
                    if (selectedSlot != null && selectedSlot in status.presentKeySlots) {
                        OutlinedButton(
                            onClick = {
                                if (busy) return@OutlinedButton
                                busy = true
                                scope.launch {
                                    val res = try {
                                        withContext(Dispatchers.IO) {
                                            val coroutineCtx = currentCoroutineContext()
                                            try {
                                                coroutineCtx.ensureActive()
                                                vault.removeFormatKey(selectedSlot)
                                                Result.success(Unit)
                                            } catch (ce: CancellationException) {
                                                throw ce
                                            } catch (t: Throwable) {
                                                Result.failure(t)
                                            }
                                        }
                                    } finally {
                                        busy = false
                                    }
                                    res.onSuccess {
                                        showSlotHexDialog = false
                                        onShowMessage(context.getString(R.string.save_keys_msg_saved))
                                    }.onFailure { err ->
                                        if (err is CancellationException) throw err
                                        onShowMessage(context.getString(R.string.save_keys_msg_invalid))
                                    }
                                }
                            },
                            enabled = !busy,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Text(stringResource(R.string.action_remove))
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (busy) return@Button
                    val slot = selectedSlot ?: return@Button
                    val inputSnapshot = slotHexValue
                    busy = true
                    scope.launch {
                        val res = try {
                            withContext(Dispatchers.IO) {
                                val coroutineCtx = currentCoroutineContext()
                                try {
                                    coroutineCtx.ensureActive()
                                    saveSlotTextInput(vault, slot, inputSnapshot) { coroutineCtx.ensureActive() }
                                    Result.success(Unit)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    Result.failure(t)
                                }
                            }
                        } finally {
                            busy = false
                        }
                        res.onSuccess {
                            slotHexValue = ""
                            showSlotHexDialog = false
                            onShowMessage(context.getString(R.string.save_keys_msg_saved))
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            onShowMessage(context.getString(R.string.save_keys_msg_invalid))
                        }
                    }
                },
                enabled = !busy && slotHexValue.isNotBlank() && !slotInputTooLong,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { showSlotHexDialog = false },
                enabled = !busy,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    CellDroidAnimatedDialog(
        visible = showBatchDialog,
        onDismissRequest = { if (!busy) showBatchDialog = false },
        title = { Text(stringResource(R.string.save_keys_batch_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                Text(
                    text = stringResource(R.string.save_keys_batch_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = batchText,
                    onValueChange = { if (it.length <= 65_536) batchText = it },
                    minLines = 4,
                    maxLines = 8,
                    visualTransformation = if (revealBatch) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { revealBatch = !revealBatch }) {
                            Icon(
                                imageVector = if (revealBatch) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = null,
                            )
                        }
                    },
                    label = { Text(stringResource(R.string.save_keys_slot_hex_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (busy) return@Button
                    val snapshot = batchText
                    busy = true
                    scope.launch {
                        val res = try {
                            withContext(Dispatchers.IO) {
                                val coroutineCtx = currentCoroutineContext()
                                try {
                                    coroutineCtx.ensureActive()
                                    Result.success(
                                        importBatchFormatKeys(vault, snapshot) { coroutineCtx.ensureActive() },
                                    )
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    Result.failure(t)
                                }
                            }
                        } finally {
                            busy = false
                        }
                        res.onSuccess { importedCount ->
                            if (importedCount > 0) {
                                batchText = ""
                                showBatchDialog = false
                                onShowMessage(context.getString(R.string.save_keys_msg_saved))
                            } else {
                                onShowMessage(context.getString(R.string.save_keys_msg_invalid))
                            }
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            onShowMessage(context.getString(R.string.save_keys_msg_invalid))
                        }
                    }
                },
                enabled = !busy && batchText.isNotBlank(),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { showBatchDialog = false },
                enabled = !busy,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    CellDroidAnimatedDialog(
        visible = showTitleKeyDialog,
        onDismissRequest = { if (!busy) showTitleKeyDialog = false },
        title = { Text(stringResource(R.string.save_keys_add_title_key)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                OutlinedTextField(
                    value = titlePrefix,
                    onValueChange = { titlePrefix = it.take(32) },
                    label = { Text(stringResource(R.string.save_keys_title_prefix_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = titleKeyHex32,
                    onValueChange = { titleKeyHex32 = it.take(64) },
                    label = { Text(stringResource(R.string.save_keys_title_hex32_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (busy) return@Button
                    val portableSnapshot = isPortableTitleKey
                    val prefixSnapshot = titlePrefix
                    val keyHexSnapshot = titleKeyHex32
                    busy = true
                    scope.launch {
                        val res = try {
                            withContext(Dispatchers.IO) {
                                val coroutineCtx = currentCoroutineContext()
                                try {
                                    coroutineCtx.ensureActive()
                                    if (portableSnapshot) {
                                        vault.putPortableGameKeyHex(prefixSnapshot, keyHexSnapshot)
                                    } else {
                                        vault.putSecureFileIdHex(prefixSnapshot, keyHexSnapshot)
                                    }
                                    Result.success(Unit)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    Result.failure(t)
                                }
                            }
                        } finally {
                            busy = false
                        }
                        res.onSuccess {
                            titleKeyHex32 = ""
                            showTitleKeyDialog = false
                            onShowMessage(context.getString(R.string.save_keys_msg_saved))
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            onShowMessage(context.getString(R.string.save_keys_msg_invalid))
                        }
                    }
                },
                enabled = !busy && titlePrefix.isNotBlank() && titleKeyHex32.isNotBlank(),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { showTitleKeyDialog = false },
                enabled = !busy,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    CellDroidAnimatedDialog(
        visible = profileIdPendingDelete != null,
        onDismissRequest = { if (!busy) profileIdPendingDelete = null },
        title = { Text(stringResource(R.string.action_remove)) },
        text = {
            val label = status.profiles.firstOrNull { it.id == profileIdPendingDelete }?.label.orEmpty()
            Text(label)
        },
        confirmButton = {
            Button(
                onClick = {
                    if (busy) return@Button
                    val id = profileIdPendingDelete ?: return@Button
                    busy = true
                    scope.launch {
                        val res = try {
                            withContext(Dispatchers.IO) {
                                val coroutineCtx = currentCoroutineContext()
                                try {
                                    coroutineCtx.ensureActive()
                                    vault.removeProfile(id)
                                    Result.success(Unit)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    Result.failure(t)
                                }
                            }
                        } finally {
                            busy = false
                        }
                        res.onSuccess {
                            profileIdPendingDelete = null
                            onShowMessage(context.getString(R.string.save_keys_msg_saved))
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            onShowMessage(context.getString(R.string.save_keys_msg_invalid))
                        }
                    }
                },
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(containerColor = scheme.error, contentColor = scheme.onError),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_remove))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { profileIdPendingDelete = null },
                enabled = !busy,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    CellDroidAnimatedDialog(
        visible = showClearVaultConfirm,
        onDismissRequest = { if (!busy) showClearVaultConfirm = false },
        title = { Text(stringResource(R.string.save_keys_clear_confirm_title)) },
        text = { Text(stringResource(R.string.save_keys_clear_confirm_body)) },
        confirmButton = {
            Button(
                onClick = {
                    if (busy) return@Button
                    busy = true
                    scope.launch {
                        val res = try {
                            withContext(Dispatchers.IO) {
                                val coroutineCtx = currentCoroutineContext()
                                try {
                                    coroutineCtx.ensureActive()
                                    vault.clear()
                                    Result.success(Unit)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    Result.failure(t)
                                }
                            }
                        } finally {
                            busy = false
                        }
                        res.onSuccess {
                            showClearVaultConfirm = false
                            onShowMessage(context.getString(R.string.save_keys_msg_cleared))
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            onShowMessage(context.getString(R.string.save_keys_msg_invalid))
                        }
                    }
                },
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(containerColor = scheme.error, contentColor = scheme.onError),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.save_keys_clear_all))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { showClearVaultConfirm = false },
                enabled = !busy,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    val chosenProfileUsers = remember(remoteUsers, selectedProfileUserIds) {
        remoteUsers.filter { it.userId8 in selectedProfileUserIds }
    }
    CellDroidAnimatedDialog(
        visible = showRemoteProfilesDialog,
        onDismissRequest = {
            if (!busy) showRemoteProfilesDialog = false
        },
        title = { Text(stringResource(R.string.save_keys_import_ps3_profiles)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                when {
                    !isConsoleConnected -> {
                        ConsoleDisconnectedKeysCallout(onConnect = onOpenConsoleConnect)
                    }
                    loadingRemoteUsers -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            ContainedLoadingIndicator(modifier = Modifier.size(28.dp))
                            Text(
                                text = stringResource(R.string.save_keys_ps3_loading_users),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    remoteUsers.isEmpty() -> {
                        Text(
                            text = stringResource(
                                if (remoteUsersLoadFailed) {
                                    R.string.save_keys_ps3_import_failed
                                } else {
                                    R.string.save_keys_ps3_no_users
                                },
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    else -> {
                        val allSelected = selectedProfileUserIds.size == remoteUsers.size
                        FilterChip(
                            selected = allSelected,
                            onClick = {
                                selectedProfileUserIds = if (allSelected) {
                                    emptySet()
                                } else {
                                    remoteUsers.mapTo(LinkedHashSet()) { it.userId8 }
                                }
                            },
                            label = { Text(stringResource(R.string.save_keys_ps3_select_all)) },
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            remoteUsers.forEach { user ->
                                val checked = user.userId8 in selectedProfileUserIds
                                val labelText = if (
                                    user.localUsername.isNotBlank() &&
                                    user.localUsername != user.userId8
                                ) {
                                    "${user.localUsername} (${user.userId8})"
                                } else {
                                    user.userId8
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(MdSpacing.sm))
                                        .clickable {
                                            val updated = LinkedHashSet(selectedProfileUserIds)
                                            if (!updated.add(user.userId8)) {
                                                updated.remove(user.userId8)
                                            }
                                            selectedProfileUserIds = updated
                                        }
                                        .padding(horizontal = MdSpacing.xs, vertical = 6.dp),
                                ) {
                                    Checkbox(checked = checked, onCheckedChange = null)
                                    Text(
                                        text = labelText,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }

                        HorizontalDivider()

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(MdSpacing.sm))
                                .clickable { includeRemoteXRegistry = !includeRemoteXRegistry }
                                .padding(vertical = 4.dp),
                        ) {
                            Checkbox(
                                checked = includeRemoteXRegistry,
                                onCheckedChange = { includeRemoteXRegistry = it },
                            )
                            Text(
                                text = stringResource(R.string.save_keys_ps3_include_xregistry),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(MdSpacing.sm))
                                .clickable { includeRemoteActDat = !includeRemoteActDat }
                                .padding(vertical = 4.dp),
                        ) {
                            Checkbox(
                                checked = includeRemoteActDat,
                                onCheckedChange = { includeRemoteActDat = it },
                            )
                            Text(
                                text = stringResource(R.string.save_keys_ps3_include_act_dat),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val targetConsole = activeConsole ?: return@Button
                    val usersSnapshot = chosenProfileUsers
                    if (usersSnapshot.isEmpty()) return@Button
                    val actTargetUid = if (includeRemoteActDat) {
                        usersSnapshot.firstOrNull()?.userId8
                    } else {
                        null
                    }
                    val xRegOptIn = includeRemoteXRegistry
                    busy = true
                    scope.launch {
                        val res = try {
                            controller.importProfilesAndOptionalActDatFromPs3(
                                console = targetConsole,
                                selectedUsers = usersSnapshot,
                                readXRegistryAccountId = xRegOptIn,
                                alsoImportActDatForUserId = actTargetUid,
                                setFirstActive = true,
                            )
                        } finally {
                            busy = false
                        }
                        res.onSuccess { imported ->
                            showRemoteProfilesDialog = false
                            val baseMsg = if (imported.actDatImported) {
                                context.getString(
                                    R.string.save_keys_ps3_profiles_and_act_imported,
                                    imported.profilesImported,
                                )
                            } else {
                                context.getString(
                                    R.string.save_keys_ps3_profiles_imported,
                                    imported.profilesImported,
                                )
                            }
                            val finalMsg = when {
                                imported.actDatMissing ->
                                    "$baseMsg · ${context.getString(R.string.save_keys_ps3_act_dat_missing)}"
                                imported.actDatTooLarge ->
                                    "$baseMsg · ${context.getString(R.string.save_keys_ps3_act_dat_too_large)}"
                                else -> baseMsg
                            }
                            onShowMessage(finalMsg)
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            onShowMessage(context.getString(R.string.save_keys_ps3_import_failed))
                        }
                    }
                },
                enabled = !busy && !loadingRemoteUsers && isConsoleConnected && chosenProfileUsers.isNotEmpty(),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.save_keys_ps3_import_cta))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { showRemoteProfilesDialog = false },
                enabled = !busy,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    val chosenActDatUser = selectedActDatUserId8?.takeIf { uid ->
        remoteUsers.any { it.userId8 == uid }
    }
    CellDroidAnimatedDialog(
        visible = showRemoteActDatDialog,
        onDismissRequest = {
            if (!busy) showRemoteActDatDialog = false
        },
        title = { Text(stringResource(R.string.save_keys_import_ps3_act_dat)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                when {
                    !isConsoleConnected -> {
                        ConsoleDisconnectedKeysCallout(onConnect = onOpenConsoleConnect)
                    }
                    loadingRemoteUsers -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            ContainedLoadingIndicator(modifier = Modifier.size(28.dp))
                            Text(
                                text = stringResource(R.string.save_keys_ps3_loading_users),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    remoteUsers.isEmpty() -> {
                        Text(
                            text = stringResource(
                                if (remoteUsersLoadFailed) {
                                    R.string.save_keys_ps3_import_failed
                                } else {
                                    R.string.save_keys_ps3_no_users
                                },
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    else -> {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            remoteUsers.forEach { user ->
                                val selected = chosenActDatUser == user.userId8
                                val labelText = if (
                                    user.localUsername.isNotBlank() &&
                                    user.localUsername != user.userId8
                                ) {
                                    "${user.localUsername} (${user.userId8})"
                                } else {
                                    user.userId8
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(MdSpacing.sm))
                                        .clickable { selectedActDatUserId8 = user.userId8 }
                                        .padding(horizontal = MdSpacing.xs, vertical = 6.dp),
                                ) {
                                    RadioButton(selected = selected, onClick = null)
                                    Text(
                                        text = labelText,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val targetConsole = activeConsole ?: return@Button
                    val uid = chosenActDatUser ?: return@Button
                    busy = true
                    scope.launch {
                        val res = try {
                            controller.importActDatFromPs3(targetConsole, uid)
                        } finally {
                            busy = false
                        }
                        res.onSuccess { byteCount ->
                            showRemoteActDatDialog = false
                            onShowMessage(
                                context.getString(R.string.save_keys_ps3_act_dat_imported, byteCount),
                            )
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            val msg = when {
                                err is ConsoleFtpException &&
                                    (err.code == FtpErrorCode.SOURCE_UNAVAILABLE || err.replyCode == 550) ->
                                    context.getString(R.string.save_keys_ps3_act_dat_missing)
                                err is ConsoleFtpException && err.code == FtpErrorCode.TOO_LARGE ->
                                    context.getString(R.string.save_keys_ps3_act_dat_too_large)
                                err is SaveVaultException && err.kind == SaveVaultErrorKind.INPUT_TOO_LARGE ->
                                    context.getString(R.string.save_keys_ps3_act_dat_too_large)
                                else ->
                                    context.getString(R.string.save_keys_ps3_import_failed)
                            }
                            onShowMessage(msg)
                        }
                    }
                },
                enabled = !busy && !loadingRemoteUsers && isConsoleConnected && chosenActDatUser != null,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.save_keys_ps3_import_cta))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { showRemoteActDatDialog = false },
                enabled = !busy,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ConsoleDisconnectedKeysCallout(
    onConnect: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(MdSpacing.md),
        color = scheme.secondaryContainer,
        contentColor = scheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(MdSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Text(
                text = stringResource(R.string.save_keys_ps3_disconnected_hint),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            FilledTonalButton(
                onClick = onConnect,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.save_keys_ps3_connect_cta))
            }
        }
    }
}

private fun slotLengthSupportingText(
    tooLong: Boolean,
    maxChars: Int,
): (@Composable () -> Unit)? =
    if (tooLong) {
        { SlotLengthErrorText(maxChars) }
    } else {
        null
    }

@Composable
private fun SlotLengthErrorText(maxChars: Int) {
    Text(stringResource(R.string.save_keys_slot_input_too_long, maxChars))
}

@Composable
private fun slotShortLabel(slot: SaveKeySlot): String = when (slot) {
    SaveKeySlot.PFD_SYSCON_MANAGER_16 -> stringResource(R.string.save_slot_pfd_syscon)
    SaveKeySlot.PFD_KEYGEN_20 -> stringResource(R.string.save_slot_pfd_keygen)
    SaveKeySlot.PFD_SFO_HASH_20 -> stringResource(R.string.save_slot_pfd_sfo_hash)
    SaveKeySlot.PFD_DISC_HASH_20 -> stringResource(R.string.save_slot_pfd_disc_hash)
    SaveKeySlot.PFD_ENTRY_PAD_4 -> stringResource(R.string.save_slot_pfd_pad)
    SaveKeySlot.PFD_AUTH_ID_8 -> stringResource(R.string.save_slot_pfd_auth)
    SaveKeySlot.VMP_KEY_16 -> stringResource(R.string.save_slot_vmp_key)
    SaveKeySlot.VMP_IV_16 -> stringResource(R.string.save_slot_vmp_iv)
    SaveKeySlot.VMP_SALT_20 -> stringResource(R.string.save_slot_vmp_salt)
    SaveKeySlot.PSV_KEY_16 -> stringResource(R.string.save_slot_psv_key)
    SaveKeySlot.PSV_IV_16 -> stringResource(R.string.save_slot_psv_iv)
    SaveKeySlot.PSV_SALT_20 -> stringResource(R.string.save_slot_psv_salt)
    SaveKeySlot.PSV_PS2_KEY_16 -> stringResource(R.string.save_slot_psv_ps2_key)
    SaveKeySlot.VME_KEY_16 -> stringResource(R.string.save_slot_vme_key)
    SaveKeySlot.PORTABLE_KIRK_BUNDLE -> stringResource(R.string.save_slot_portable_bundle)
}

@StringRes
private fun slotHintRes(slot: SaveKeySlot): Int? = when (slot) {
    SaveKeySlot.VME_KEY_16 -> R.string.save_slot_hint_vme_key
    SaveKeySlot.PSV_PS2_KEY_16 -> R.string.save_slot_hint_psv_ps2_key
    SaveKeySlot.VMP_SALT_20, SaveKeySlot.PSV_SALT_20 -> R.string.save_slot_hint_optional_seed
    SaveKeySlot.PORTABLE_KIRK_BUNDLE -> R.string.save_slot_hint_portable_bundle
    else -> null
}

internal const val MAX_PORTABLE_BUNDLE_SLOT_CHARS = 16_384
internal const val MAX_HEX_SLOT_CHARS = 4096
private const val MAX_SLOT_FIELD_HARD_CAP_CHARS = 256_000

internal fun isStructuredPortableBundleText(text: String): Boolean =
    '=' in text ||
        '\n' in text ||
        '\r' in text ||
        text.contains("kirk7", ignoreCase = true) ||
        text.contains("sd_hash_key", ignoreCase = true)

internal fun saveSlotTextInput(
    vault: SaveProfileVault,
    slot: SaveKeySlot,
    rawInput: String,
    onCheckCancel: () -> Unit = {},
) {
    onCheckCancel()
    val maxChars = if (slot == SaveKeySlot.PORTABLE_KIRK_BUNDLE) {
        MAX_PORTABLE_BUNDLE_SLOT_CHARS
    } else {
        MAX_HEX_SLOT_CHARS
    }
    if (rawInput.length > maxChars) {
        throw SaveVaultException(
            SaveVaultErrorKind.INPUT_TOO_LARGE,
            "Slot input exceeds maximum allowed length ($maxChars chars).",
        )
    }
    if (slot == SaveKeySlot.PORTABLE_KIRK_BUNDLE && isStructuredPortableBundleText(rawInput)) {
        val rawUtf8 = rawInput.trim().toByteArray(Charsets.UTF_8)
        try {
            if (rawUtf8.isEmpty() || rawUtf8.size > SaveKeySlot.MAX_KIRK_BUNDLE_BYTES) {
                throw SaveVaultException(
                    if (rawUtf8.size > SaveKeySlot.MAX_KIRK_BUNDLE_BYTES) {
                        SaveVaultErrorKind.INPUT_TOO_LARGE
                    } else {
                        SaveVaultErrorKind.INVALID_KEY_LENGTH
                    },
                    "Portable bundle outside allowed byte size bounds.",
                )
            }
            PortableCryptoKeys.fromKirkBundle(rawUtf8).clear()
            onCheckCancel()
            vault.putFormatKey(SaveKeySlot.PORTABLE_KIRK_BUNDLE, rawUtf8)
        } finally {
            rawUtf8.fill(0)
        }
    } else {
        onCheckCancel()
        vault.putFormatKeyHex(slot, rawInput)
    }
}

@StringRes
internal fun applyVaultDocBytes(
    vault: SaveProfileVault,
    target: VaultDocPickTarget,
    slot: SaveKeySlot?,
    rawBytes: ByteArray,
): Int {
    try {
        return when (target) {
            VaultDocPickTarget.GLOBAL_CONF -> {
                val importedSlots = vault.importGlobalConfBytes(rawBytes)
                if (importedSlots == 0) {
                    R.string.save_keys_global_conf_empty
                } else {
                    R.string.save_keys_msg_saved
                }
            }
            VaultDocPickTarget.GAMES_CONF -> {
                vault.importGamesConfBytes(rawBytes)
                R.string.save_keys_msg_saved
            }
            VaultDocPickTarget.GAMEKEYS_TXT -> {
                vault.importGameKeysTxtBytes(rawBytes)
                R.string.save_keys_msg_saved
            }
            VaultDocPickTarget.ACT_DAT -> {
                vault.saveActDat(rawBytes)
                R.string.save_keys_msg_saved
            }
            VaultDocPickTarget.SLOT_BINARY -> {
                val targetSlot = slot ?: error("Missing slot")
                vault.putFormatKey(targetSlot, rawBytes)
                R.string.save_keys_msg_saved
            }
        }
    } finally {
        rawBytes.fill(0)
    }
}

private fun importBatchFormatKeys(
    vault: SaveProfileVault,
    rawText: String,
    onCheckCancel: () -> Unit = {},
): Int {
    onCheckCancel()
    var count = 0
    for (line in rawText.lineSequence()) {
        onCheckCancel()
        val clean = line.trim()
        if (clean.isEmpty() || clean.startsWith('#') || clean.startsWith(';') || clean.startsWith('[')) continue
        val eq = clean.indexOf('=')
        if (eq <= 0) continue
        val name = clean.substring(0, eq).trim().uppercase(Locale.ROOT)
        val rawHex = clean.substring(eq + 1)
        val commentCut = listOf(rawHex.indexOf(';'), rawHex.indexOf('#'), rawHex.indexOf("//"))
            .filter { it >= 0 }
            .minOrNull()
        val hex = (if (commentCut != null) rawHex.substring(0, commentCut) else rawHex).trim()
        if (hex.isEmpty()) continue
        val slot = runCatching { SaveKeySlot.valueOf(name) }.getOrNull() ?: when (name) {
            "SYSCON_MANAGER_KEY" -> SaveKeySlot.PFD_SYSCON_MANAGER_16
            "KEYGEN_KEY" -> SaveKeySlot.PFD_KEYGEN_20
            "PARAM_SFO_HASH_KEY", "SAVEGAME_PARAM_SFO_KEY" -> SaveKeySlot.PFD_SFO_HASH_20
            "DISC_HASH_KEY", "FALLBACK_DISC_HASH_KEY" -> SaveKeySlot.PFD_DISC_HASH_20
            "PFD_ENTRY_PAD", "ENTRY_PAD" -> SaveKeySlot.PFD_ENTRY_PAD_4
            "AUTHENTICATION_ID", "AUTH_ID" -> SaveKeySlot.PFD_AUTH_ID_8
            "VMP_KEY" -> SaveKeySlot.VMP_KEY_16
            "VMP_IV" -> SaveKeySlot.VMP_IV_16
            "VMP_SALT", "VMP_SEED" -> SaveKeySlot.VMP_SALT_20
            "PSV_KEY" -> SaveKeySlot.PSV_KEY_16
            "PSV_IV" -> SaveKeySlot.PSV_IV_16
            "PSV_SALT", "PSV_SEED" -> SaveKeySlot.PSV_SALT_20
            "PSV_PS2_KEY", "PSV_TYPE2_KEY", "PS2_PSV_KEY" -> SaveKeySlot.PSV_PS2_KEY_16
            "VME_KEY", "VMC_KEY" -> SaveKeySlot.VME_KEY_16
            "PORTABLE_BUNDLE", "KIRK_BUNDLE" -> SaveKeySlot.PORTABLE_KIRK_BUNDLE
            else -> null
        } ?: continue
        onCheckCancel()
        vault.putFormatKeyHex(slot, hex)
        count++
    }
    return count
}

private fun readUriBytesBounded(
    context: Context,
    uri: Uri,
    maxBytes: Int,
    onCheckCancel: () -> Unit = {},
): ByteArray {
    onCheckCancel()
    var resultBytes: ByteArray? = null
    try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ZeroingByteAccumulator()
            val buf = ByteArray(8192)
            var total = 0
            try {
                while (true) {
                    onCheckCancel()
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    total += n
                    require(total <= maxBytes) { "File exceeds limit" }
                    out.write(buf, 0, n)
                }
                resultBytes = out.toByteArray()
            } finally {
                buf.fill(0)
                out.clear()
            }
        } ?: error("Cannot open URI")
        onCheckCancel()
        val safeResult = resultBytes!!
        resultBytes = null
        return safeResult
    } finally {
        resultBytes?.fill(0)
    }
}

internal fun readLocalFileBytesBounded(
    file: File,
    maxBytes: Int,
    onCheckCancel: () -> Unit = {},
): ByteArray = readLocalFileBytesBounded(
    file = file,
    maxBytes = maxBytes,
    forceFallback = false,
    onCheckCancel = onCheckCancel,
)

internal fun readLocalFileBytesBounded(
    file: File,
    maxBytes: Int,
    forceFallback: Boolean,
    onCheckCancel: () -> Unit = {},
): ByteArray = openAndReadSingleFileSecurely(
    file = file,
    maxBytes = maxBytes,
    trustedRootDir = null,
    forceFallback = forceFallback,
    onCheckCancel = onCheckCancel,
    onExceedSize = { IllegalArgumentException("File exceeds limit") },
    onOpenError = { IllegalArgumentException("Invalid or non-regular file") },
)
