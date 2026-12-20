package dev.celldroid.kit.ui.screens.savetools

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionManager
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.data.PkgCryptoProvider
import dev.celldroid.kit.data.PkgPreferencesStore
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.save.AndroidSaveProfileVault
import dev.celldroid.kit.save.SaveGameConfigParser
import dev.celldroid.kit.save.SaveKeySlot
import dev.celldroid.kit.save.SaveProfileVault
import dev.celldroid.kit.save.SavedConsoleProfile
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.ui.components.CellDroidAnimatedDialog
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.theme.MdSpacing
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
    )
}

private class BuiltInSaveToolsFeatureEntry(
    private val controller: SaveToolsController,
    private val vault: SaveProfileVault,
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

    @Composable
    override fun KeysSettingsSection(
        onShowMessage: (String) -> Unit,
        modifier: Modifier,
    ) {
        SaveDataKeysSection(
            vault = vault,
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

private enum class VaultDocPickTarget {
    GAMES_CONF,
    GAMEKEYS_TXT,
    ACT_DAT,
    SLOT_BINARY,
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun SaveDataKeysSection(
    vault: SaveProfileVault,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val status by vault.statusFlow.collectAsStateWithLifecycle()

    var busy by rememberSaveable { mutableStateOf(false) }
    var docPickTargetName by rememberSaveable { mutableStateOf<String?>(null) }
    var activeSlotName by rememberSaveable { mutableStateOf<String?>(null) }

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

    val openDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        val target = docPickTargetName?.let { runCatching { VaultDocPickTarget.valueOf(it) }.getOrNull() }
        val slot = activeSlotName?.let { runCatching { SaveKeySlot.valueOf(it) }.getOrNull() }
        docPickTargetName = null
        if (uri == null || target == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val rawBytes = readUriBytesBounded(context, uri, SaveGameConfigParser.MAX_CONFIG_FILE_BYTES)
                    try {
                        when (target) {
                            VaultDocPickTarget.GAMES_CONF -> vault.importGamesConfBytes(rawBytes)
                            VaultDocPickTarget.GAMEKEYS_TXT -> vault.importGameKeysTxtBytes(rawBytes)
                            VaultDocPickTarget.ACT_DAT -> vault.saveActDat(rawBytes)
                            VaultDocPickTarget.SLOT_BINARY -> {
                                val targetSlot = slot ?: error("Missing slot")
                                vault.putFormatKey(targetSlot, rawBytes)
                            }
                        }
                    } finally {
                        rawBytes.fill(0)
                    }
                }
            }
            busy = false
            outcome.onSuccess {
                showSlotHexDialog = false
                onShowMessage(context.getString(R.string.save_keys_msg_saved))
            }.onFailure { err ->
                if (err is CancellationException) throw err
                onShowMessage(context.getString(R.string.save_keys_msg_invalid))
            }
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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.save_keys_profiles_title, status.profiles.size),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(
                        R.string.save_keys_slots_title,
                        status.presentKeySlots.size,
                        SaveKeySlot.entries.size,
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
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
                    onClick = {
                        docPickTargetName = VaultDocPickTarget.GAMES_CONF.name
                        openDocLauncher.launch(arrayOf("*/*"))
                    },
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
                    onClick = {
                        docPickTargetName = VaultDocPickTarget.GAMEKEYS_TXT.name
                        openDocLauncher.launch(arrayOf("*/*"))
                    },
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
                Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                    OutlinedButton(
                        onClick = {
                            docPickTargetName = VaultDocPickTarget.ACT_DAT.name
                            openDocLauncher.launch(arrayOf("*/*"))
                        },
                        enabled = !busy,
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Text(stringResource(R.string.save_keys_act_dat_import))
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

    // -------------------------------------------------------------------------
    // Diálogos do Cofre de Saves
    // -------------------------------------------------------------------------

    CellDroidAnimatedDialog(
        visible = showAddProfileDialog,
        onDismissRequest = { showAddProfileDialog = false },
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
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching {
                                val prof = SavedConsoleProfile(
                                    id = "manual-${UUID.randomUUID().toString().take(8)}",
                                    label = profileLabel,
                                    userId8 = profileUserId,
                                    accountIdHex16 = profileAccountId.ifBlank { null },
                                    psidHex32 = profilePsid.ifBlank { null },
                                    idpsHex32 = profileIdps.ifBlank { null },
                                    fuseIdHex = profileFuseId.ifBlank { null },
                                    sourceLabel = "Manual",
                                )
                                vault.upsertProfile(prof, makeActive = true)
                            }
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
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = { showAddProfileDialog = false }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    val selectedSlot = activeSlotName?.let { runCatching { SaveKeySlot.valueOf(it) }.getOrNull() }
    CellDroidAnimatedDialog(
        visible = showSlotHexDialog && selectedSlot != null,
        onDismissRequest = { showSlotHexDialog = false },
        title = {
            val slotTitle = selectedSlot?.let { slotShortLabel(it) }.orEmpty()
            Text("${stringResource(R.string.save_keys_slot_dialog_title)}: $slotTitle")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                OutlinedTextField(
                    value = slotHexValue,
                    onValueChange = { slotHexValue = it.take(4096) },
                    label = { Text(stringResource(R.string.save_keys_slot_hex_label)) },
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
                        onClick = {
                            docPickTargetName = VaultDocPickTarget.SLOT_BINARY.name
                            openDocLauncher.launch(arrayOf("*/*"))
                        },
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.save_keys_slot_pick_bin))
                    }
                    if (selectedSlot != null && selectedSlot in status.presentKeySlots) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    withContext(Dispatchers.IO) { vault.removeFormatKey(selectedSlot) }
                                    showSlotHexDialog = false
                                    onShowMessage(context.getString(R.string.save_keys_msg_saved))
                                }
                            },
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
                    val slot = selectedSlot ?: return@Button
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching { vault.putFormatKeyHex(slot, slotHexValue) }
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
                enabled = slotHexValue.isNotBlank(),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = { showSlotHexDialog = false }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    CellDroidAnimatedDialog(
        visible = showBatchDialog,
        onDismissRequest = { showBatchDialog = false },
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
                    val snapshot = batchText
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching { importBatchFormatKeys(vault, snapshot) }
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
                enabled = batchText.isNotBlank(),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = { showBatchDialog = false }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    CellDroidAnimatedDialog(
        visible = showTitleKeyDialog,
        onDismissRequest = { showTitleKeyDialog = false },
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
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching {
                                if (isPortableTitleKey) {
                                    vault.putPortableGameKeyHex(titlePrefix, titleKeyHex32)
                                } else {
                                    vault.putSecureFileIdHex(titlePrefix, titleKeyHex32)
                                }
                            }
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
                enabled = titlePrefix.isNotBlank() && titleKeyHex32.isNotBlank(),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = { showTitleKeyDialog = false }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    CellDroidAnimatedDialog(
        visible = profileIdPendingDelete != null,
        onDismissRequest = { profileIdPendingDelete = null },
        title = { Text(stringResource(R.string.action_remove)) },
        text = {
            val label = status.profiles.firstOrNull { it.id == profileIdPendingDelete }?.label.orEmpty()
            Text(label)
        },
        confirmButton = {
            Button(
                onClick = {
                    val id = profileIdPendingDelete ?: return@Button
                    profileIdPendingDelete = null
                    scope.launch {
                        withContext(Dispatchers.IO) { vault.removeProfile(id) }
                        onShowMessage(context.getString(R.string.save_keys_msg_saved))
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = scheme.error, contentColor = scheme.onError),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_remove))
            }
        },
        dismissButton = {
            TextButton(onClick = { profileIdPendingDelete = null }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    CellDroidAnimatedDialog(
        visible = showClearVaultConfirm,
        onDismissRequest = { showClearVaultConfirm = false },
        title = { Text(stringResource(R.string.save_keys_clear_confirm_title)) },
        text = { Text(stringResource(R.string.save_keys_clear_confirm_body)) },
        confirmButton = {
            Button(
                onClick = {
                    showClearVaultConfirm = false
                    scope.launch {
                        withContext(Dispatchers.IO) { vault.clear() }
                        onShowMessage(context.getString(R.string.save_keys_msg_cleared))
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = scheme.error, contentColor = scheme.onError),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.save_keys_clear_all))
            }
        },
        dismissButton = {
            TextButton(onClick = { showClearVaultConfirm = false }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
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
    SaveKeySlot.VME_KEY_16 -> stringResource(R.string.save_slot_vme_key)
    SaveKeySlot.PORTABLE_KIRK_BUNDLE -> stringResource(R.string.save_slot_portable_bundle)
}

private fun importBatchFormatKeys(vault: SaveProfileVault, rawText: String): Int {
    var count = 0
    for (line in rawText.lineSequence()) {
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
            "VME_KEY", "VMC_KEY" -> SaveKeySlot.VME_KEY_16
            "PORTABLE_BUNDLE", "KIRK_BUNDLE" -> SaveKeySlot.PORTABLE_KIRK_BUNDLE
            else -> null
        } ?: continue
        vault.putFormatKeyHex(slot, hex)
        count++
    }
    return count
}

private fun readUriBytesBounded(context: Context, uri: Uri, maxBytes: Int): ByteArray {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            require(total <= maxBytes) { "File exceeds limit" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    } ?: error("Cannot open URI")
}
