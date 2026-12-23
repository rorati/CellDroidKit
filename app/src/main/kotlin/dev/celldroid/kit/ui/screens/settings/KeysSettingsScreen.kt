package dev.celldroid.kit.ui.screens.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.provider.DocumentsContract
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Timeline
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import dev.celldroid.core.crypto.BinaryKeyBundleParser
import dev.celldroid.core.crypto.KeyCapability
import dev.celldroid.core.crypto.KeyParseErrorKind
import dev.celldroid.core.crypto.KeyParseException
import dev.celldroid.core.crypto.KeyVaultCorruptedException
import dev.celldroid.core.crypto.ScetoolKeyParser
import dev.celldroid.core.crypto.UnifiedKeyBundle
import dev.celldroid.core.crypto.UserKeySet
import dev.celldroid.core.crypto.UserKeyVault
import dev.celldroid.core.crypto.UserKeyVaultStatus
import dev.celldroid.core.crypto.ZeroingByteAccumulator
import dev.celldroid.kit.R
import dev.celldroid.kit.crypto.AndroidUserKeyVault
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.ui.components.CellDroidAnimatedDialog
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.CellDroidHeaderIconButton
import dev.celldroid.kit.ui.components.StorageBrowserSheet
import dev.celldroid.kit.ui.components.StoragePickerMode
import dev.celldroid.kit.ui.screens.savetools.UnifiedSaveBundleOutcome
import dev.celldroid.kit.ui.theme.MdSpacing
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_IMPORT_BYTES = 4 * 1024 * 1024
private const val MAX_PASTE_CHARS = 256 * 1024

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun KeysSettingsScreen(
    status: UserKeyVaultStatus,
    onImportKeysText: suspend (rawText: String, curvesText: String?) -> Result<UserKeyVaultStatus>,
    onImportKeySet: suspend (UserKeySet) -> Result<UserKeyVaultStatus>,
    onClearKeys: suspend () -> Unit,
    onBack: () -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
    onImportUnifiedSaveBundle: (suspend (UnifiedKeyBundle) -> UnifiedSaveBundleOutcome)? = null,
    onImportExternalKeysText: (suspend (
        rawText: String,
        curvesText: String?,
        allowUnprefixedHexCtype: Boolean,
    ) -> Result<UserKeyVaultStatus>)? = null,
    extraSection: (@Composable () -> Unit)? = null,
    storageAccessManager: StorageAccessManager? = null,
    defaultOutputDir: String = "",
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    var pendingCurvesMode by rememberSaveable { mutableStateOf(false) }
    var internalPickerModeName by rememberSaveable { mutableStateOf<String?>(null) }
    val internalPickerMode = internalPickerModeName?.let {
        runCatching { StoragePickerMode.valueOf(it) }.getOrNull()
    }
    var pendingInternalCurvesMode by rememberSaveable { mutableStateOf(false) }
    var showPasteDialog by rememberSaveable { mutableStateOf(false) }
    var showClearConfirm by rememberSaveable { mutableStateOf(false) }
    var showHelpSheet by rememberSaveable { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }
    var revealPasteText by remember { mutableStateOf(false) }
    var pasteAsCurves by rememberSaveable { mutableStateOf(false) }
    var pendingArchiveUriString by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingArchiveFilePath by rememberSaveable { mutableStateOf<String?>(null) }
    var archivePassword by remember { mutableStateOf("") }
    var revealArchivePassword by remember { mutableStateOf(false) }
    var archivePasswordError by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val hasDirectStorageAccess = storageAccessManager?.hasAllFilesAccess() == true
    LaunchedEffect(internalPickerModeName, hasDirectStorageAccess) {
        if (internalPickerModeName != null && (internalPickerMode == null || !hasDirectStorageAccess)) {
            pendingInternalCurvesMode = false
            internalPickerModeName = null
        }
    }

    DisposableEffect(context) {
        val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>()
            .firstOrNull()
        val window = activity?.window
        val hadSecureFlag = window != null && (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            if (!hadSecureFlag) {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }

    fun launchFileImport(
        asCurves: Boolean,
        onPasswordRequired: () -> Unit,
        readBytes: suspend () -> ByteArray,
    ) {
        busy = true
        scope.launch {
            val outcome = try {
                withContext(Dispatchers.IO) {
                    var rawBytes: ByteArray? = null
                    try {
                        val bytes = readBytes().also { rawBytes = it }
                        val msg = importSelectedKeyBytes(
                            context = context,
                            bytes = bytes,
                            asCurves = asCurves,
                            vaultCorrupted = status.corrupted,
                            onImportKeysText = onImportKeysText,
                            onImportKeySet = onImportKeySet,
                            onImportUnifiedSaveBundle = onImportUnifiedSaveBundle,
                            onImportExternalKeysText = onImportExternalKeysText,
                        )
                        Result.success(msg)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        Result.failure(t)
                    } finally {
                        rawBytes?.fill(0)
                    }
                }
            } finally {
                busy = false
            }
            outcome.onSuccess { successMsg ->
                onShowMessage(successMsg)
            }.onFailure { err ->
                if (!asCurves && err is KeyParseException && err.kind == KeyParseErrorKind.PASSWORD_REQUIRED) {
                    archivePassword = ""
                    revealArchivePassword = false
                    archivePasswordError = null
                    onPasswordRequired()
                } else {
                    onShowMessage(localizeKeyImportError(context, err))
                }
            }
        }
    }

    fun launchFolderImport(populateEntries: suspend (MutableMap<String, ByteArray>) -> Unit) {
        busy = true
        scope.launch {
            val outcome = try {
                withContext(Dispatchers.IO) {
                    val coroutineCtx = currentCoroutineContext()
                    val entries = LinkedHashMap<String, ByteArray>()
                    try {
                        populateEntries(entries)
                        coroutineCtx.ensureActive()
                        val unified = BinaryKeyBundleParser.parseEntriesUnified(entries).use { bundle ->
                            applyUnifiedKeyBundle(
                                bundle = bundle,
                                onImportKeySet = onImportKeySet,
                                onImportUnifiedSaveBundle = onImportUnifiedSaveBundle,
                            )
                        }
                        Result.success(formatUnifiedSuccessMessage(context, unified))
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        Result.failure(t)
                    } finally {
                        entries.values.forEach { it.fill(0) }
                        entries.clear()
                    }
                }
            } finally {
                busy = false
            }
            outcome.onSuccess { successMsg ->
                onShowMessage(successMsg)
            }.onFailure { err ->
                onShowMessage(localizeKeyImportError(context, err))
            }
        }
    }

    val openFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        val asCurves = pendingCurvesMode
        pendingCurvesMode = false
        if (uri == null) return@rememberLauncherForActivityResult
        val maxRead = if (asCurves) MAX_IMPORT_BYTES else BinaryKeyBundleParser.MAX_TOTAL_BYTES
        launchFileImport(
            asCurves = asCurves,
            onPasswordRequired = {
                pendingArchiveFilePath = null
                pendingArchiveUriString = uri.toString()
            },
        ) {
            val coroutineCtx = currentCoroutineContext()
            readBoundedBytes(context, uri, maxRead) { coroutineCtx.ensureActive() }
        }
    }

    val openFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri: Uri? ->
        if (treeUri == null) return@rememberLauncherForActivityResult
        launchFolderImport { entries ->
            val coroutineCtx = currentCoroutineContext()
            readUnifiedKeyTree(context, treeUri, entries) { coroutineCtx.ensureActive() }
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = scheme.background,
        contentColor = scheme.onBackground,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = scheme.surfaceContainer,
                ),
                navigationIcon = {
                    CellDroidHeaderIconButton(
                        onClick = onBack,
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        modifier = Modifier.padding(start = 8.dp, end = 4.dp),
                    )
                },
                title = {
                    Text(
                        text = stringResource(R.string.keys_screen_title),
                        fontWeight = FontWeight.Bold,
                    )
                },
                actions = {
                    AssistChip(
                        onClick = { showHelpSheet = true },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.HelpOutline,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        label = { Text(stringResource(R.string.keys_help_button)) },
                        modifier = Modifier.padding(end = 12.dp),
                    )
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(
                start = MdSpacing.md,
                end = MdSpacing.md,
                top = MdSpacing.sm,
                bottom = 40.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            item(key = "keys_privacy_note") {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = scheme.secondaryContainer,
                    contentColor = scheme.onSecondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(MdSpacing.md),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(20.dp))
                        Text(
                            text = stringResource(R.string.keys_privacy_note),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            item(key = "keys_status_card") {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = CellDroidCardTokens.cardFill(),
                    border = CellDroidCardTokens.cardBorder(accent = status.hasKeys),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            Icon(
                                imageVector = if (status.hasKeys) Icons.Rounded.CheckCircle else Icons.Rounded.Key,
                                contentDescription = null,
                                tint = if (status.hasKeys) scheme.primary else scheme.onSurfaceVariant,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (status.hasKeys) {
                                        stringResource(R.string.keys_status_loaded)
                                    } else {
                                        stringResource(R.string.keys_status_empty)
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = if (status.hasKeys) {
                                        stringResource(
                                            R.string.keys_status_counts,
                                            status.scetoolEntryCount,
                                            status.curveCount,
                                            status.rapCount,
                                        )
                                    } else {
                                        stringResource(R.string.keys_status_empty_desc)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                        }

                        if (status.capabilities.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                status.capabilities.forEach { cap ->
                                    Surface(
                                        shape = CircleShape,
                                        color = scheme.secondaryContainer,
                                        contentColor = scheme.onSecondaryContainer,
                                    ) {
                                        Text(
                                            text = stringResource(capLabelRes(cap)),
                                            style = MaterialTheme.typography.labelLarge,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "keys_import_actions") {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = CellDroidCardTokens.cardFill(),
                    border = CellDroidCardTokens.cardBorder(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Text(
                            text = stringResource(R.string.keys_import_section),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Button(
                            onClick = {
                                if (storageAccessManager?.hasAllFilesAccess() == true) {
                                    pendingInternalCurvesMode = false
                                    internalPickerModeName = StoragePickerMode.PICK_FILE.name
                                } else {
                                    pendingCurvesMode = false
                                    openFileLauncher.launch(arrayOf("*/*"))
                                }
                            },
                            enabled = !busy,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.sm))
                            Text(stringResource(R.string.keys_import_file))
                        }
                        FilledTonalButton(
                            onClick = {
                                if (storageAccessManager?.hasAllFilesAccess() == true) {
                                    pendingInternalCurvesMode = false
                                    internalPickerModeName = StoragePickerMode.PICK_FOLDER.name
                                } else {
                                    openFolderLauncher.launch(null)
                                }
                            },
                            enabled = !busy,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.sm))
                            Text(stringResource(R.string.keys_import_folder))
                        }
                        FilledTonalButton(
                            onClick = {
                                if (storageAccessManager?.hasAllFilesAccess() == true) {
                                    pendingInternalCurvesMode = true
                                    internalPickerModeName = StoragePickerMode.PICK_FILE.name
                                } else {
                                    pendingCurvesMode = true
                                    openFileLauncher.launch(arrayOf("*/*"))
                                }
                            },
                            enabled = !busy,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.Timeline, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.sm))
                            Text(stringResource(R.string.keys_import_curves))
                        }
                        OutlinedButton(
                            onClick = {
                                pasteAsCurves = false
                                pasteText = ""
                                revealPasteText = false
                                showPasteDialog = true
                            },
                            enabled = !busy,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.sm))
                            Text(stringResource(R.string.keys_paste_action))
                        }
                    }
                }
            }

            if (status.corrupted) {
                item(key = "keys_corrupted_banner") {
                    Surface(
                        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                        color = scheme.errorContainer,
                        contentColor = scheme.onErrorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(MdSpacing.md),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.Warning, contentDescription = null)
                            Text(
                                text = stringResource(R.string.keys_corrupted_warning),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }

            if (status.hasKeys || status.corrupted) {
                item(key = "keys_danger_clear") {
                    OutlinedButton(
                        onClick = { showClearConfirm = true },
                        enabled = !busy,
                        shapes = ButtonDefaults.shapes(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(MdSpacing.sm))
                        Text(stringResource(R.string.keys_clear_action))
                    }
                }
            }

            if (extraSection != null) {
                item(key = "keys_extra_section") {
                    extraSection()
                }
            }
        }
    }

    CellDroidAnimatedDialog(
        visible = showPasteDialog,
        onDismissRequest = {
            pasteText = ""
            revealPasteText = false
            showPasteDialog = false
        },
        title = { Text(stringResource(R.string.keys_paste_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                Text(
                    text = stringResource(R.string.keys_paste_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = pasteText,
                    onValueChange = { if (it.length <= MAX_PASTE_CHARS) pasteText = it },
                    minLines = 4,
                    maxLines = 8,
                    visualTransformation = if (revealPasteText) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        androidx.compose.material3.IconButton(onClick = { revealPasteText = !revealPasteText }) {
                            Icon(
                                imageVector = if (revealPasteText) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = stringResource(R.string.keys_toggle_visibility_cd),
                            )
                        }
                    },
                    label = { Text(stringResource(R.string.keys_paste_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val snapshot = pasteText
                    pasteText = ""
                    revealPasteText = false
                    showPasteDialog = false
                    busy = true
                    scope.launch {
                        val res = try {
                            withContext(Dispatchers.IO) {
                                currentCoroutineContext().ensureActive()
                                if (pasteAsCurves) onImportKeysText("", snapshot) else onImportKeysText(snapshot, null)
                            }
                        } finally {
                            busy = false
                        }
                        res.onSuccess {
                            onShowMessage(context.getString(R.string.keys_import_success))
                        }.onFailure { err ->
                            onShowMessage(localizeKeyImportError(context, err))
                        }
                    }
                },
                enabled = pasteText.isNotBlank() && !busy,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    pasteText = ""
                    revealPasteText = false
                    showPasteDialog = false
                },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    CellDroidAnimatedDialog(
        visible = showClearConfirm,
        onDismissRequest = { showClearConfirm = false },
        title = { Text(stringResource(R.string.keys_clear_confirm_title)) },
        text = { Text(stringResource(R.string.keys_clear_confirm_body)) },
        confirmButton = {
            Button(
                onClick = {
                    showClearConfirm = false
                    busy = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { onClearKeys() }
                        } finally {
                            busy = false
                        }
                        onShowMessage(context.getString(R.string.keys_cleared_msg))
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = scheme.error,
                    contentColor = scheme.onError,
                ),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.keys_clear_action))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { showClearConfirm = false },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    val pickerMode = internalPickerMode
    if (pickerMode != null && storageAccessManager != null && storageAccessManager.hasAllFilesAccess()) {
        StorageBrowserSheet(
            mode = pickerMode,
            storageAccessManager = storageAccessManager,
            defaultOutputDir = defaultOutputDir,
            onSelectFile = { file ->
                val asCurves = pendingInternalCurvesMode
                pendingInternalCurvesMode = false
                internalPickerModeName = null
                if (!busy) {
                    val maxRead = if (asCurves) MAX_IMPORT_BYTES else BinaryKeyBundleParser.MAX_TOTAL_BYTES
                    launchFileImport(
                        asCurves = asCurves,
                        onPasswordRequired = {
                            pendingArchiveUriString = null
                            pendingArchiveFilePath = file.absolutePath
                        },
                    ) {
                        val coroutineCtx = currentCoroutineContext()
                        readBoundedLocalFileBytes(file, maxRead) { coroutineCtx.ensureActive() }
                    }
                }
            },
            onSelectFolder = { folder ->
                pendingInternalCurvesMode = false
                internalPickerModeName = null
                if (!busy) {
                    launchFolderImport { entries ->
                        val coroutineCtx = currentCoroutineContext()
                        readUnifiedKeyLocalDirectory(folder, entries) { coroutineCtx.ensureActive() }
                    }
                }
            },
            onUseSystemPicker = {
                val asCurves = pendingInternalCurvesMode
                pendingInternalCurvesMode = false
                internalPickerModeName = null
                if (pickerMode.isFolderMode) {
                    openFolderLauncher.launch(null)
                } else {
                    pendingCurvesMode = asCurves
                    openFileLauncher.launch(arrayOf("*/*"))
                }
            },
            onDismiss = {
                pendingInternalCurvesMode = false
                internalPickerModeName = null
            },
            customTitle = stringResource(
                if (pickerMode.isFolderMode) R.string.keys_pick_folder_title else R.string.keys_pick_file_title,
            ),
            customExtensions = null,
            secureWindow = true,
        )
    }

    CellDroidAnimatedDialog(
        visible = pendingArchiveUriString != null || pendingArchiveFilePath != null,
        onDismissRequest = {
            if (!busy) {
                pendingArchiveUriString = null
                pendingArchiveFilePath = null
                archivePassword = ""
                revealArchivePassword = false
                archivePasswordError = null
            }
        },
        title = { Text(stringResource(R.string.keys_password_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                Text(
                    text = stringResource(R.string.keys_password_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = archivePassword,
                    onValueChange = {
                        archivePassword = it.take(256)
                        archivePasswordError = null
                    },
                    singleLine = true,
                    isError = archivePasswordError != null,
                    supportingText = archivePasswordSupportingText(archivePasswordError),
                    visualTransformation = if (revealArchivePassword) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { revealArchivePassword = !revealArchivePassword }) {
                            Icon(
                                imageVector = if (revealArchivePassword) {
                                    Icons.Rounded.VisibilityOff
                                } else {
                                    Icons.Rounded.Visibility
                                },
                                contentDescription = stringResource(R.string.keys_toggle_visibility_cd),
                            )
                        }
                    },
                    label = { Text(stringResource(R.string.keys_password_field_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val uriStr = pendingArchiveUriString
                    val filePath = pendingArchiveFilePath
                    if (uriStr == null && filePath == null) return@Button
                    val passwordChars = archivePassword.toCharArray()
                    archivePassword = ""
                    archivePasswordError = null
                    busy = true
                    try {
                        val job = scope.launch {
                            val res = try {
                                withContext(Dispatchers.IO) {
                                    val coroutineCtx = currentCoroutineContext()
                                    var rawBytes: ByteArray? = null
                                    try {
                                        val bytes = when {
                                            filePath != null -> readBoundedLocalFileBytes(
                                                file = File(filePath),
                                                maxBytes = BinaryKeyBundleParser.MAX_TOTAL_BYTES,
                                            ) { coroutineCtx.ensureActive() }
                                            uriStr != null -> readBoundedBytes(
                                                context = context,
                                                uri = Uri.parse(uriStr),
                                                maxBytes = BinaryKeyBundleParser.MAX_TOTAL_BYTES,
                                            ) { coroutineCtx.ensureActive() }
                                            else -> throw KeyImportUiException(R.string.keys_error_open_selected_file)
                                        }.also { rawBytes = it }
                                        coroutineCtx.ensureActive()
                                        val unified = BinaryKeyBundleParser.parseArchiveUnified(bytes, passwordChars).use { bundle ->
                                            applyUnifiedKeyBundle(
                                                bundle = bundle,
                                                onImportKeySet = onImportKeySet,
                                                onImportUnifiedSaveBundle = onImportUnifiedSaveBundle,
                                            )
                                        }
                                        Result.success(formatUnifiedSuccessMessage(context, unified))
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (t: Throwable) {
                                        Result.failure(t)
                                    } finally {
                                        passwordChars.fill('\u0000')
                                        rawBytes?.fill(0)
                                    }
                                }
                            } finally {
                                passwordChars.fill('\u0000')
                                busy = false
                            }
                            res.onSuccess { successMsg ->
                                pendingArchiveUriString = null
                                pendingArchiveFilePath = null
                                revealArchivePassword = false
                                archivePasswordError = null
                                onShowMessage(successMsg)
                            }.onFailure { err ->
                                if (
                                    err is KeyParseException &&
                                    (err.kind == KeyParseErrorKind.WRONG_PASSWORD ||
                                        err.kind == KeyParseErrorKind.PASSWORD_REQUIRED)
                                ) {
                                    val wrongMsg = context.getString(R.string.keys_error_wrong_password)
                                    archivePasswordError = wrongMsg
                                    onShowMessage(wrongMsg)
                                } else {
                                    pendingArchiveUriString = null
                                    pendingArchiveFilePath = null
                                    revealArchivePassword = false
                                    archivePasswordError = null
                                    onShowMessage(localizeKeyImportError(context, err))
                                }
                            }
                        }
                        job.invokeOnCompletion {
                            passwordChars.fill('\u0000')
                        }
                    } catch (t: Throwable) {
                        passwordChars.fill('\u0000')
                        busy = false
                        throw t
                    }
                },
                enabled = archivePassword.isNotEmpty() && !busy,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.keys_password_unlock_action))
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    pendingArchiveUriString = null
                    pendingArchiveFilePath = null
                    archivePassword = ""
                    revealArchivePassword = false
                    archivePasswordError = null
                },
                enabled = !busy,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    if (showHelpSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showHelpSheet = false },
            sheetState = sheetState,
            containerColor = scheme.surfaceContainerLow,
            contentColor = scheme.onSurface,
        ) {
            val sheetDialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
            SideEffect {
                sheetDialogWindow?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = MdSpacing.md, end = MdSpacing.md, bottom = 36.dp),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    modifier = Modifier.padding(bottom = MdSpacing.xs),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.HelpOutline,
                        contentDescription = null,
                        tint = scheme.primary,
                    )
                    Text(
                        text = stringResource(R.string.keys_help_sheet_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                }

                KeysHelpTopicCard(
                    icon = Icons.Rounded.CheckCircle,
                    title = stringResource(R.string.keys_help_no_keys_title),
                    body = stringResource(R.string.keys_help_no_keys_body),
                    accent = true,
                )
                KeysHelpTopicCard(
                    icon = Icons.Rounded.Key,
                    title = stringResource(R.string.keys_help_general_title),
                    body = stringResource(R.string.keys_help_general_body),
                )
                KeysHelpTopicCard(
                    icon = Icons.Rounded.Person,
                    title = stringResource(R.string.keys_help_profiles_title),
                    body = stringResource(R.string.keys_help_profiles_body),
                )
                KeysHelpTopicCard(
                    icon = Icons.Rounded.Timeline,
                    title = stringResource(R.string.keys_help_slots_title),
                    body = stringResource(R.string.keys_help_slots_body),
                )
                KeysHelpTopicCard(
                    icon = Icons.Rounded.FileOpen,
                    title = stringResource(R.string.keys_help_games_conf_title),
                    body = stringResource(R.string.keys_help_games_conf_body),
                )
                KeysHelpTopicCard(
                    icon = Icons.Rounded.VerifiedUser,
                    title = stringResource(R.string.keys_help_act_dat_title),
                    body = stringResource(R.string.keys_help_act_dat_body),
                )
                KeysHelpTopicCard(
                    icon = Icons.Rounded.FolderOpen,
                    title = stringResource(R.string.keys_help_formats_title),
                    body = stringResource(R.string.keys_help_formats_body),
                )
            }
        }
    }
}

private fun archivePasswordSupportingText(
    errorText: String?,
): (@Composable () -> Unit)? =
    errorText?.let { err -> { ArchivePasswordErrorText(err) } }

@Composable
private fun ArchivePasswordErrorText(errorText: String) {
    Text(errorText)
}

@Composable
private fun KeysHelpTopicCard(
    icon: ImageVector,
    title: String,
    body: String,
    accent: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
        color = CellDroidCardTokens.cardFill(),
        border = CellDroidCardTokens.cardBorder(accent = accent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (accent) scheme.primary else scheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
    }
}

internal fun decodeExternalKeyText(bytes: ByteArray): String {
    if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
        return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE).removePrefix("\uFEFF")
    }
    if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
        return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE).removePrefix("\uFEFF")
    }
    val offset = if (bytes.size >= 3 &&
        bytes[0] == 0xEF.toByte() &&
        bytes[1] == 0xBB.toByte() &&
        bytes[2] == 0xBF.toByte()
    ) {
        3
    } else {
        0
    }
    return String(bytes, offset, bytes.size - offset, Charsets.UTF_8).removePrefix("\uFEFF")
}

internal suspend fun importExternalKeysFileText(
    rawText: String,
    asCurves: Boolean,
    vaultCorrupted: Boolean = false,
    corruptedMessage: String = "Cofre de chaves corrompido ou ilegível.",
    onImportKeysText: suspend (rawText: String, curvesText: String?) -> Result<UserKeyVaultStatus> = { _, _ ->
        Result.failure(UnsupportedOperationException())
    },
    onImportKeySet: suspend (UserKeySet) -> Result<UserKeyVaultStatus> = {
        Result.failure(UnsupportedOperationException())
    },
    onImportExternalKeysText: (suspend (
        rawText: String,
        curvesText: String?,
        allowUnprefixedHexCtype: Boolean,
    ) -> Result<UserKeyVaultStatus>)? = null,
    userKeyVault: UserKeyVault? = null,
): UserKeyVaultStatus {
    val cleanText = rawText.removePrefix("\uFEFF")
    if (asCurves) {
        if (userKeyVault is AndroidUserKeyVault) {
            return userKeyVault.saveRawPayload(
                rawText = "",
                curvesText = cleanText,
                allowUnprefixedHexCtype = false,
            )
        }
        if (onImportExternalKeysText != null) {
            return onImportExternalKeysText("", cleanText, false).getOrThrow()
        }
        return onImportKeysText("", cleanText).getOrThrow()
    }
    if (userKeyVault is AndroidUserKeyVault) {
        return userKeyVault.saveRawPayload(
            rawText = cleanText,
            curvesText = null,
            allowUnprefixedHexCtype = true,
        )
    }
    if (onImportExternalKeysText != null) {
        return onImportExternalKeysText(cleanText, null, true).getOrThrow()
    }
    if (vaultCorrupted) {
        throw KeyVaultCorruptedException(corruptedMessage)
    }
    val parsed = ScetoolKeyParser.parse(
        keysText = cleanText,
        curvesText = null,
        allowUnprefixedHexCtype = true,
    )
    return try {
        onImportKeySet(parsed).getOrThrow()
    } finally {
        parsed.clear()
    }
}

internal fun enforceSafDirectoryDepthLimit(depth: Int, errorMessage: String) {
    if (depth >= BinaryKeyBundleParser.MAX_DIRECTORY_DEPTH) {
        throw KeyParseException(
            kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
            message = errorMessage,
        )
    }
}

private fun countMainEntries(mainKeys: UserKeySet?): Int {
    if (mainKeys == null) return 0
    return mainKeys.scetoolKeys.size +
        mainKeys.curves.size +
        mainKeys.npdrmKeys.size +
        mainKeys.klics.size +
        mainKeys.rapFiles.size +
        (if (mainKeys.idps != null && mainKeys.idps!!.isNotEmpty()) 1 else 0)
}

internal suspend fun applyUnifiedKeyBundle(
    bundle: UnifiedKeyBundle,
    onImportKeySet: suspend (UserKeySet) -> Result<UserKeyVaultStatus>,
    onImportUnifiedSaveBundle: (suspend (UnifiedKeyBundle) -> UnifiedSaveBundleOutcome)?,
): UnifiedSaveBundleOutcome = bundle.use { parsed ->
    currentCoroutineContext().ensureActive()
    if (onImportUnifiedSaveBundle != null) {
        val outcome = onImportUnifiedSaveBundle(parsed)
        var mainCount = outcome.mainEntryCount
        if (!outcome.mainVaultPersisted) {
            val mainKeys = parsed.mainKeys?.takeIf { it.status().hasKeys || it.curves.isNotEmpty() }
            if (mainKeys != null) {
                onImportKeySet(mainKeys).getOrThrow()
                mainCount = countMainEntries(mainKeys)
            }
        }
        val effective = outcome.copy(mainEntryCount = mainCount)
        if (effective.mainEntryCount == 0 &&
            effective.saveItemCount == 0 &&
            (effective.saveVaultAvailable || effective.skippedSaveItemCount == 0)
        ) {
            throw KeyParseException(
                kind = KeyParseErrorKind.INVALID_BINARY_BUNDLE,
                message = "No valid keys imported.",
            )
        }
        effective
    } else {
        val mainKeys = parsed.mainKeys?.takeIf { it.status().hasKeys || it.curves.isNotEmpty() }
        val skippedSave = parsed.savePayloadCount()
        var mainCount = 0
        if (mainKeys != null) {
            onImportKeySet(mainKeys).getOrThrow()
            mainCount = countMainEntries(mainKeys)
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
}

internal fun formatUnifiedSuccessMessage(context: Context, outcome: UnifiedSaveBundleOutcome): String =
    when {
        !outcome.saveVaultAvailable && outcome.skippedSaveItemCount > 0 -> {
            val unavailableMsg = context.getString(
                R.string.keys_import_save_vault_unavailable,
                outcome.skippedSaveItemCount,
            )
            if (outcome.mainEntryCount > 0) {
                "${context.getString(R.string.keys_import_unified_success)} · $unavailableMsg"
            } else {
                unavailableMsg
            }
        }
        outcome.mainEntryCount > 0 && outcome.saveItemCount > 0 ->
            context.getString(
                R.string.keys_import_unified_summary,
                outcome.mainEntryCount,
                outcome.saveItemCount,
            )
        else -> context.getString(R.string.keys_import_unified_success)
    }

private fun capLabelRes(cap: KeyCapability): Int = when (cap) {
    KeyCapability.SIGN_SELF -> R.string.keys_cap_sign_self
    KeyCapability.DECRYPT_SELF -> R.string.keys_cap_decrypt_self
    KeyCapability.ENCRYPT_EDAT -> R.string.keys_cap_encrypt_edat
    KeyCapability.DECRYPT_EDAT -> R.string.keys_cap_decrypt_edat
    KeyCapability.CREATE_C00_EDAT -> R.string.keys_cap_c00
}

internal class KeyImportUiException(val messageResId: Int) : IllegalArgumentException()

internal fun sanitizeErrorDetail(raw: String?, fallbackCategory: String = "—"): String =
    ScetoolKeyParser.sanitizeDiagnosticCategory(raw, fallback = fallbackCategory)

private fun localizeKeyImportError(context: Context, err: Throwable): String = when (err) {
    is KeyImportUiException -> context.getString(err.messageResId)
    is KeyVaultCorruptedException -> context.getString(R.string.keys_error_vault_corrupted)
    is KeyParseException -> when (err.kind) {
        KeyParseErrorKind.KEYS_TOO_LARGE -> context.getString(R.string.keys_error_parse_keys_too_large)
        KeyParseErrorKind.CURVES_TOO_LARGE -> context.getString(R.string.keys_error_parse_curves_too_large)
        KeyParseErrorKind.INVALID_RAP_LENGTH -> context.getString(R.string.keys_error_parse_rap_len, sanitizeErrorDetail(err.detail, "RAP"))
        KeyParseErrorKind.INVALID_KLIC_LENGTH -> context.getString(R.string.keys_error_parse_klic_len, sanitizeErrorDetail(err.detail, "KLicensee"))
        KeyParseErrorKind.INVALID_KEY_LENGTH -> context.getString(R.string.keys_error_parse_key_len, sanitizeErrorDetail(err.detail, "SELF"))
        KeyParseErrorKind.INVALID_HEX -> context.getString(R.string.keys_error_parse_invalid_hex)
        KeyParseErrorKind.INVALID_CTYPE -> context.getString(R.string.keys_error_parse_invalid_ctype, sanitizeErrorDetail(err.detail, "SELF"))
        KeyParseErrorKind.INVALID_BINARY_BUNDLE -> context.getString(R.string.keys_error_parse_invalid_bundle)
        KeyParseErrorKind.BUNDLE_TOO_LARGE -> context.getString(R.string.keys_error_parse_bundle_too_large)
        KeyParseErrorKind.PASSWORD_REQUIRED -> context.getString(R.string.keys_error_password_required)
        KeyParseErrorKind.WRONG_PASSWORD -> context.getString(R.string.keys_error_wrong_password)
    }
    else -> context.getString(R.string.keys_import_failed)
}

private suspend fun importSelectedKeyBytes(
    context: Context,
    bytes: ByteArray,
    asCurves: Boolean,
    vaultCorrupted: Boolean,
    onImportKeysText: suspend (rawText: String, curvesText: String?) -> Result<UserKeyVaultStatus>,
    onImportKeySet: suspend (UserKeySet) -> Result<UserKeyVaultStatus>,
    onImportUnifiedSaveBundle: (suspend (UnifiedKeyBundle) -> UnifiedSaveBundleOutcome)?,
    onImportExternalKeysText: (suspend (
        rawText: String,
        curvesText: String?,
        allowUnprefixedHexCtype: Boolean,
    ) -> Result<UserKeyVaultStatus>)?,
): String {
    val coroutineCtx = currentCoroutineContext()
    coroutineCtx.ensureActive()
    return when {
        !asCurves && (BinaryKeyBundleParser.isZipMagic(bytes) || BinaryKeyBundleParser.isSevenZipMagic(bytes)) -> {
            val unified = BinaryKeyBundleParser.parseArchiveUnified(bytes, password = null).use { bundle ->
                applyUnifiedKeyBundle(
                    bundle = bundle,
                    onImportKeySet = onImportKeySet,
                    onImportUnifiedSaveBundle = onImportUnifiedSaveBundle,
                )
            }
            formatUnifiedSuccessMessage(context, unified)
        }
        asCurves && BinaryKeyBundleParser.isBinaryCurveTableCandidate(bytes) -> {
            val curves = BinaryKeyBundleParser.parseCurvesBinary(bytes)
            val parsed = UserKeySet(curves = curves)
            try {
                coroutineCtx.ensureActive()
                onImportKeySet(parsed).getOrThrow()
            } finally {
                parsed.clear()
            }
            context.getString(R.string.keys_import_success)
        }
        else -> {
            if (bytes.size > MAX_IMPORT_BYTES) {
                throw KeyImportUiException(R.string.keys_error_file_too_large)
            }
            val text = decodeExternalKeyText(bytes)
            coroutineCtx.ensureActive()
            importExternalKeysFileText(
                rawText = text,
                asCurves = asCurves,
                vaultCorrupted = vaultCorrupted,
                corruptedMessage = context.getString(R.string.keys_error_vault_corrupted),
                onImportKeysText = onImportKeysText,
                onImportKeySet = onImportKeySet,
                onImportExternalKeysText = onImportExternalKeysText,
            )
            context.getString(R.string.keys_import_success)
        }
    }
}

private val SECURE_READ_NOFOLLOW_OPTIONS: Set<OpenOption> = setOf(
    StandardOpenOption.READ,
    LinkOption.NOFOLLOW_LINKS,
)

internal fun hasNoSymlinkAncestors(
    path: Path,
    trustedRootDir: Path? = null,
): Boolean {
    for (i in 0 until path.nameCount) {
        val rawSeg = path.getName(i).toString()
        if (rawSeg.isEmpty() || rawSeg == "..") return false
    }
    val absPath = try {
        if (path.isAbsolute) path else path.toAbsolutePath()
    } catch (_: Exception) {
        return false
    }
    for (i in 0 until absPath.nameCount) {
        val rawSeg = absPath.getName(i).toString()
        if (rawSeg.isEmpty() || rawSeg == "..") return false
    }
    if (trustedRootDir != null) {
        for (i in 0 until trustedRootDir.nameCount) {
            val rawSeg = trustedRootDir.getName(i).toString()
            if (rawSeg.isEmpty() || rawSeg == "..") return false
        }
        val absRoot = try {
            if (trustedRootDir.isAbsolute) trustedRootDir else trustedRootDir.toAbsolutePath()
        } catch (_: Exception) {
            return false
        }
        for (i in 0 until absRoot.nameCount) {
            val rawSeg = absRoot.getName(i).toString()
            if (rawSeg.isEmpty() || rawSeg == "..") return false
        }
        val rootAnchor = absRoot.root ?: return false
        if (rootAnchor != absPath.root) return false
        val rootSegments = (0 until absRoot.nameCount)
            .map { absRoot.getName(it) }
            .filter { it.toString() != "." }
        val targetSegments = (0 until absPath.nameCount)
            .map { absPath.getName(it) }
            .filter { it.toString() != "." }
        if (targetSegments.size < rootSegments.size) return false
        var cursor: Path = rootAnchor
        for (i in rootSegments.indices) {
            if (targetSegments[i] != rootSegments[i]) return false
            cursor = cursor.resolve(rootSegments[i])
        }
        if (Files.isSymbolicLink(cursor)) return false
        for (i in rootSegments.size until targetSegments.size) {
            cursor = cursor.resolve(targetSegments[i])
            if (Files.isSymbolicLink(cursor)) return false
        }
        return true
    }

    var cursor: Path = absPath.root ?: return false
    if (Files.isSymbolicLink(cursor)) return false
    for (i in 0 until absPath.nameCount) {
        val seg = absPath.getName(i)
        val segStr = seg.toString()
        if (segStr.isEmpty() || segStr == "..") return false
        if (segStr == ".") continue
        cursor = cursor.resolve(seg)
        if (Files.isSymbolicLink(cursor)) return false
    }
    return true
}

internal fun isVerifiedOpenedDirectoryIdentity(
    openedAttrs: BasicFileAttributes?,
    expectedKey: Any?,
): Boolean {
    if (openedAttrs == null || expectedKey == null) return false
    if (openedAttrs.isSymbolicLink || !openedAttrs.isDirectory) return false
    val openedKey = openedAttrs.fileKey() ?: return false
    return openedKey == expectedKey
}

internal fun openAndReadSingleFileSecurely(
    file: File,
    maxBytes: Int,
    trustedRootDir: File? = null,
    forceFallback: Boolean = false,
    onCheckCancel: () -> Unit = {},
    onExceedSize: (maxBytes: Int) -> Throwable,
    onOpenError: () -> Throwable,
): ByteArray {
    onCheckCancel()
    val path = try {
        file.toPath()
    } catch (_: Exception) {
        throw onOpenError()
    }
    for (i in 0 until path.nameCount) {
        val rawSeg = path.getName(i).toString()
        if (rawSeg.isEmpty() || rawSeg == "..") {
            throw onOpenError()
        }
    }
    if (!path.isAbsolute) {
        throw onOpenError()
    }

    val baseDirPath: Path
    val segments: List<Path>
    if (trustedRootDir != null) {
        val rootPath = try {
            trustedRootDir.toPath()
        } catch (_: Exception) {
            throw onOpenError()
        }
        for (i in 0 until rootPath.nameCount) {
            val rawSeg = rootPath.getName(i).toString()
            if (rawSeg.isEmpty() || rawSeg == "..") {
                throw onOpenError()
            }
        }
        if (!rootPath.isAbsolute) {
            throw onOpenError()
        }
        val rootAnchor = rootPath.root ?: throw onOpenError()
        if (rootAnchor != path.root) {
            throw onOpenError()
        }
        val rootSegments = (0 until rootPath.nameCount)
            .map { rootPath.getName(it) }
            .filter { it.toString() != "." }
        val targetSegments = (0 until path.nameCount)
            .map { path.getName(it) }
            .filter { it.toString() != "." }
        if (targetSegments.size <= rootSegments.size) {
            throw onOpenError()
        }
        var cursor: Path = rootAnchor
        for (i in rootSegments.indices) {
            if (targetSegments[i] != rootSegments[i]) {
                throw onOpenError()
            }
            cursor = cursor.resolve(rootSegments[i])
        }
        baseDirPath = cursor
        segments = targetSegments.subList(rootSegments.size, targetSegments.size)
    } else {
        val rootAnchor = path.root ?: throw onOpenError()
        val targetSegments = (0 until path.nameCount)
            .map { path.getName(it) }
            .filter { it.toString() != "." }
        if (targetSegments.isEmpty()) {
            throw onOpenError()
        }
        baseDirPath = rootAnchor
        segments = targetSegments
    }

    onCheckCancel()
    if (Files.isSymbolicLink(baseDirPath)) {
        throw onOpenError()
    }
    val baseAttrsBefore = try {
        Files.readAttributes(baseDirPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: Exception) {
        throw onOpenError()
    }
    if (baseAttrsBefore.isSymbolicLink || !baseAttrsBefore.isDirectory) {
        throw onOpenError()
    }
    val baseKeyBefore = baseAttrsBefore.fileKey() ?: throw onOpenError()

    if (!forceFallback) {
        val initialStream = try {
            Files.newDirectoryStream(baseDirPath)
        } catch (_: AccessDeniedException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        } catch (_: Exception) {
            throw onOpenError()
        }
        if (initialStream != null) {
            @Suppress("UNCHECKED_CAST")
            val secureBase = initialStream as? SecureDirectoryStream<Path>
            if (secureBase == null) {
                runCatching { initialStream.close() }
            } else {
                var curStream: SecureDirectoryStream<Path>? = secureBase
                var fallbackDueToAccessDenied = false
                try {
                    if (Files.isSymbolicLink(baseDirPath)) {
                        throw onOpenError()
                    }
                    val baseAttrsAfter = try {
                        Files.readAttributes(baseDirPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    } catch (_: Exception) {
                        null
                    }
                    val openBaseAttrs = try {
                        secureBase.getFileAttributeView(BasicFileAttributeView::class.java)?.readAttributes()
                    } catch (_: Exception) {
                        null
                    }
                    if (!isVerifiedOpenedDirectoryIdentity(openBaseAttrs, baseKeyBefore) ||
                        !isVerifiedOpenedDirectoryIdentity(baseAttrsAfter, baseKeyBefore)
                    ) {
                        throw onOpenError()
                    }

                    for (i in 0 until segments.lastIndex) {
                        onCheckCancel()
                        val active = curStream!!
                        val seg = segments[i]
                        val segAttrs = try {
                            active.getFileAttributeView(
                                seg,
                                BasicFileAttributeView::class.java,
                                LinkOption.NOFOLLOW_LINKS,
                            )?.readAttributes()
                        } catch (_: Exception) {
                            null
                        } ?: throw onOpenError()
                        if (segAttrs.isSymbolicLink || !segAttrs.isDirectory) {
                            throw onOpenError()
                        }
                        val segKey = segAttrs.fileKey() ?: throw onOpenError()
                        val nextStream = try {
                            active.newDirectoryStream(seg, LinkOption.NOFOLLOW_LINKS)
                        } catch (_: AccessDeniedException) {
                            fallbackDueToAccessDenied = true
                            break
                        } catch (_: UnsupportedOperationException) {
                            fallbackDueToAccessDenied = true
                            break
                        } catch (_: Exception) {
                            throw onOpenError()
                        }
                        val openedNextAttrs = try {
                            nextStream.getFileAttributeView(BasicFileAttributeView::class.java)?.readAttributes()
                        } catch (_: Exception) {
                            null
                        }
                        if (!isVerifiedOpenedDirectoryIdentity(openedNextAttrs, segKey)) {
                            runCatching { nextStream.close() }
                            throw onOpenError()
                        }
                        curStream = nextStream
                        runCatching { active.close() }
                    }

                    if (!fallbackDueToAccessDenied) {
                        val parentStream = curStream!!
                        val leafName = segments.last()
                        onCheckCancel()
                        val leafAttrsBefore = try {
                            parentStream.getFileAttributeView(
                                leafName,
                                BasicFileAttributeView::class.java,
                                LinkOption.NOFOLLOW_LINKS,
                            )?.readAttributes()
                        } catch (_: Exception) {
                            null
                        } ?: throw onOpenError()
                        if (leafAttrsBefore.isSymbolicLink || !leafAttrsBefore.isRegularFile) {
                            throw onOpenError()
                        }
                        if (leafAttrsBefore.size() > maxBytes.toLong()) {
                            throw onExceedSize(maxBytes)
                        }
                        return readSecureChannelBoundedInternal(
                            secureDir = parentStream,
                            childName = leafName,
                            attrsBefore = leafAttrsBefore,
                            maxBytes = maxBytes,
                            onCheckCancel = onCheckCancel,
                            onExceedSize = onExceedSize,
                            onOpenError = onOpenError,
                        )
                    }
                } finally {
                    runCatching { curStream?.close() }
                }
            }
        }
    }

    // Fallback: valida e captura fileKey() de cada diretório desde baseDirPath até o pai da folha
    val dirChain = ArrayList<Path>(segments.size)
    var cursor: Path = baseDirPath
    dirChain.add(cursor)
    for (i in 0 until segments.lastIndex) {
        cursor = cursor.resolve(segments[i])
        dirChain.add(cursor)
    }
    val resolvedLeafPath = cursor.resolve(segments.last())

    val dirKeysBefore = ArrayList<Pair<Path, Any>>(dirChain.size)
    for (dir in dirChain) {
        onCheckCancel()
        if (Files.isSymbolicLink(dir)) {
            throw onOpenError()
        }
        val dirAttrs = try {
            Files.readAttributes(dir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            throw onOpenError()
        }
        if (dirAttrs.isSymbolicLink || !dirAttrs.isDirectory) {
            throw onOpenError()
        }
        val dirKey = dirAttrs.fileKey() ?: throw onOpenError()
        dirKeysBefore.add(dir to dirKey)
    }

    onCheckCancel()
    if (Files.isSymbolicLink(resolvedLeafPath)) {
        throw onOpenError()
    }
    val leafAttrsBefore = try {
        Files.readAttributes(resolvedLeafPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: Exception) {
        throw onOpenError()
    }
    if (leafAttrsBefore.isSymbolicLink || !leafAttrsBefore.isRegularFile) {
        throw onOpenError()
    }
    val leafKeyBefore = leafAttrsBefore.fileKey() ?: throw onOpenError()
    if (leafAttrsBefore.size() > maxBytes.toLong()) {
        throw onExceedSize(maxBytes)
    }
    val stream = try {
        Files.newInputStream(resolvedLeafPath, LinkOption.NOFOLLOW_LINKS)
    } catch (_: Exception) {
        throw onOpenError()
    }
    var resultBytes: ByteArray? = null
    try {
        stream.use { input ->
            val out = ZeroingByteAccumulator()
            val buf = ByteArray(8192)
            var total = 0L
            try {
                while (true) {
                    onCheckCancel()
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    total += n
                    if (total > maxBytes.toLong()) {
                        throw onExceedSize(maxBytes)
                    }
                    out.write(buf, 0, n)
                }
                resultBytes = out.toByteArray()
            } finally {
                buf.fill(0)
                out.clear()
            }
        }
        onCheckCancel()
        for ((dir, expectedKey) in dirKeysBefore) {
            onCheckCancel()
            if (Files.isSymbolicLink(dir)) {
                throw onOpenError()
            }
            val dirAttrsAfter = try {
                Files.readAttributes(dir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                throw onOpenError()
            }
            if (dirAttrsAfter.isSymbolicLink || !dirAttrsAfter.isDirectory) {
                throw onOpenError()
            }
            val actualKey = dirAttrsAfter.fileKey()
            if (actualKey == null || actualKey != expectedKey) {
                throw onOpenError()
            }
        }
        if (Files.isSymbolicLink(resolvedLeafPath)) {
            throw onOpenError()
        }
        val leafAttrsAfter = try {
            Files.readAttributes(resolvedLeafPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            throw onOpenError()
        }
        val sameIdentity = leafAttrsAfter.isRegularFile &&
            !leafAttrsAfter.isSymbolicLink &&
            leafAttrsAfter.size() == leafAttrsBefore.size() &&
            leafAttrsAfter.size() == (resultBytes?.size?.toLong() ?: -1L) &&
            leafAttrsAfter.lastModifiedTime() == leafAttrsBefore.lastModifiedTime() &&
            leafAttrsAfter.fileKey() != null &&
            leafAttrsAfter.fileKey() == leafKeyBefore
        if (!sameIdentity) {
            throw onOpenError()
        }
        val safeResult = resultBytes!!
        resultBytes = null
        return safeResult
    } finally {
        resultBytes?.fill(0)
    }
}

internal fun readBoundedLocalFileBytes(
    file: File,
    maxBytes: Int,
    onCheckCancel: () -> Unit = {},
): ByteArray = readBoundedLocalFileBytes(
    file = file,
    maxBytes = maxBytes,
    trustedRootDir = null,
    forceFallback = false,
    onCheckCancel = onCheckCancel,
)

internal fun readBoundedLocalFileBytes(
    file: File,
    maxBytes: Int,
    trustedRootDir: Path?,
    forceFallback: Boolean = false,
    onCheckCancel: () -> Unit = {},
): ByteArray = openAndReadSingleFileSecurely(
    file = file,
    maxBytes = maxBytes,
    trustedRootDir = trustedRootDir?.toFile(),
    forceFallback = forceFallback,
    onCheckCancel = onCheckCancel,
    onExceedSize = { limit ->
        if (limit > MAX_IMPORT_BYTES) {
            KeyParseException(
                kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                message = "Key bundle exceeds maximum allowed size.",
            )
        } else {
            KeyImportUiException(R.string.keys_error_file_too_large)
        }
    },
    onOpenError = { KeyImportUiException(R.string.keys_error_open_selected_file) },
)

private fun readSecureChannelBoundedInternal(
    secureDir: SecureDirectoryStream<Path>,
    childName: Path,
    attrsBefore: BasicFileAttributes,
    maxBytes: Int,
    onCheckCancel: () -> Unit,
    onExceedSize: (maxBytes: Int) -> Throwable,
    onOpenError: () -> Throwable,
): ByteArray {
    if (attrsBefore.size() > maxBytes.toLong()) {
        throw onExceedSize(maxBytes)
    }
    val channel = try {
        secureDir.newByteChannel(childName, SECURE_READ_NOFOLLOW_OPTIONS)
    } catch (_: Exception) {
        throw onOpenError()
    }
    var resultBytes: ByteArray? = null
    try {
        channel.use { ch ->
            val out = ZeroingByteAccumulator()
            val buf = ByteArray(8192)
            val byteBuf = ByteBuffer.wrap(buf)
            var total = 0L
            try {
                while (true) {
                    onCheckCancel()
                    byteBuf.clear()
                    val n = ch.read(byteBuf)
                    if (n < 0) break
                    if (n == 0) continue
                    total += n
                    if (total > maxBytes.toLong()) {
                        throw onExceedSize(maxBytes)
                    }
                    out.write(buf, 0, n)
                }
                resultBytes = out.toByteArray()
            } finally {
                buf.fill(0)
                out.clear()
            }
        }
        onCheckCancel()
        val attrsAfter = try {
            secureDir.getFileAttributeView(
                childName,
                BasicFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )?.readAttributes()
        } catch (_: Exception) {
            null
        } ?: throw onOpenError()
        val sameIdentity = attrsAfter.isRegularFile &&
            !attrsAfter.isSymbolicLink &&
            attrsAfter.size() == attrsBefore.size() &&
            attrsAfter.size() == (resultBytes?.size?.toLong() ?: -1L) &&
            attrsAfter.lastModifiedTime() == attrsBefore.lastModifiedTime() &&
            attrsBefore.fileKey() != null &&
            attrsAfter.fileKey() != null &&
            attrsAfter.fileKey() == attrsBefore.fileKey()
        if (!sameIdentity) {
            throw onOpenError()
        }
        val safeResult = resultBytes!!
        resultBytes = null
        return safeResult
    } finally {
        resultBytes?.fill(0)
    }
}

private fun readSecureChannelBounded(
    secureDir: SecureDirectoryStream<Path>,
    childName: Path,
    attrsBefore: BasicFileAttributes,
    maxBytes: Int,
    onCheckCancel: () -> Unit,
): ByteArray = readSecureChannelBoundedInternal(
    secureDir = secureDir,
    childName = childName,
    attrsBefore = attrsBefore,
    maxBytes = maxBytes,
    onCheckCancel = onCheckCancel,
    onExceedSize = {
        KeyParseException(
            kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
            message = "Key file exceeds maximum allowed size.",
        )
    },
    onOpenError = { KeyImportUiException(R.string.keys_error_open_selected_file) },
)

internal fun readUnifiedKeyLocalDirectory(
    rootDir: File,
    outEntries: MutableMap<String, ByteArray>,
    onCheckCancel: () -> Unit = {},
) = readUnifiedKeyLocalDirectory(
    rootDir = rootDir,
    outEntries = outEntries,
    trustedRootDir = null,
    forceFallback = false,
    onCheckCancel = onCheckCancel,
)

internal fun readUnifiedKeyLocalDirectory(
    rootDir: File,
    outEntries: MutableMap<String, ByteArray>,
    trustedRootDir: Path?,
    forceFallback: Boolean = false,
    onCheckCancel: () -> Unit = {},
) {
    onCheckCancel()
    val rootPath = try {
        rootDir.toPath()
    } catch (_: Exception) {
        throw KeyImportUiException(R.string.keys_error_open_selected_folder)
    }
    if (!hasNoSymlinkAncestors(rootPath, trustedRootDir) ||
        Files.isSymbolicLink(rootPath) ||
        !Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)
    ) {
        throw KeyImportUiException(R.string.keys_error_open_selected_folder)
    }
    val rootAttrsBefore = try {
        Files.readAttributes(rootPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: Exception) {
        throw KeyImportUiException(R.string.keys_error_open_selected_folder)
    }
    if (rootAttrsBefore.isSymbolicLink || !rootAttrsBefore.isDirectory) {
        throw KeyImportUiException(R.string.keys_error_open_selected_folder)
    }
    val rootDirKey = rootAttrsBefore.fileKey()
        ?: throw KeyImportUiException(R.string.keys_error_open_selected_folder)
    val rootCanonical = try {
        if (trustedRootDir == null) {
            rootPath.toRealPath(LinkOption.NOFOLLOW_LINKS)
        } else {
            rootPath.toRealPath()
        }
    } catch (_: Exception) {
        throw KeyImportUiException(R.string.keys_error_open_selected_folder)
    }
    var entryCount = 0
    var totalBytes = 0L

    try {
        fun visitSecure(secureStream: SecureDirectoryStream<Path>, relPrefix: String, depth: Int) {
            onCheckCancel()
            val childNames = ArrayList<Path>()
            for (child in secureStream) {
                onCheckCancel()
                entryCount++
                if (entryCount > BinaryKeyBundleParser.MAX_ENTRY_COUNT) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                        message = "Key directory exceeds maximum entry count.",
                    )
                }
                val childName = child.fileName ?: continue
                val name = childName.toString()
                if (name.isBlank() || name == "." || name == "..") continue
                if (name == "__MACOSX" || name.startsWith("._")) continue
                childNames.add(childName)
            }
            childNames.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.toString() })

            for (childName in childNames) {
                onCheckCancel()
                val name = childName.toString()
                val attrs = try {
                    secureStream.getFileAttributeView(
                        childName,
                        BasicFileAttributeView::class.java,
                        LinkOption.NOFOLLOW_LINKS,
                    )?.readAttributes()
                } catch (_: Exception) {
                    null
                } ?: continue
                if (attrs.isSymbolicLink) continue
                val relPath = if (relPrefix.isEmpty()) name else "$relPrefix/$name"

                if (attrs.isDirectory) {
                    enforceSafDirectoryDepthLimit(
                        depth = depth,
                        errorMessage = "Key directory exceeds maximum nesting depth.",
                    )
                    val expectedSubKey = attrs.fileKey()
                        ?: throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                    val subStream = try {
                        secureStream.newDirectoryStream(childName, LinkOption.NOFOLLOW_LINKS)
                    } catch (_: Exception) {
                        throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                    }
                    subStream.use { openedSub ->
                        val openedAttrs = try {
                            openedSub.getFileAttributeView(BasicFileAttributeView::class.java)?.readAttributes()
                        } catch (_: Exception) {
                            null
                        }
                        if (!isVerifiedOpenedDirectoryIdentity(openedAttrs, expectedSubKey)) {
                            throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                        }
                        visitSecure(openedSub, relPath, depth + 1)
                    }
                    continue
                }
                if (!attrs.isRegularFile) continue
                if (!BinaryKeyBundleParser.isRecognizedUnifiedEntryFileName(name)) continue
                val bytes = readSecureChannelBounded(
                    secureDir = secureStream,
                    childName = childName,
                    attrsBefore = attrs,
                    maxBytes = BinaryKeyBundleParser.MAX_SINGLE_FILE_BYTES,
                    onCheckCancel = onCheckCancel,
                )
                totalBytes += bytes.size.toLong()
                if (totalBytes > BinaryKeyBundleParser.MAX_TOTAL_BYTES.toLong()) {
                    bytes.fill(0)
                    throw KeyParseException(
                        kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                        message = "Key directory exceeds maximum total size.",
                    )
                }
                outEntries.put(relPath, bytes)?.fill(0)
            }
        }

        fun captureFallbackDirectoryKey(dir: Path): Any {
            if (Files.isSymbolicLink(dir)) {
                throw KeyImportUiException(R.string.keys_error_open_selected_folder)
            }
            val dirAttrs = try {
                Files.readAttributes(dir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                throw KeyImportUiException(R.string.keys_error_open_selected_folder)
            }
            if (dirAttrs.isSymbolicLink || !dirAttrs.isDirectory) {
                throw KeyImportUiException(R.string.keys_error_open_selected_folder)
            }
            return dirAttrs.fileKey() ?: throw KeyImportUiException(R.string.keys_error_open_selected_folder)
        }

        fun verifyFallbackDirectoryKeys(expectedKeys: List<Pair<Path, Any>>) {
            for ((dir, expectedKey) in expectedKeys) {
                val actualKey = captureFallbackDirectoryKey(dir)
                if (actualKey != expectedKey) {
                    throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                }
            }
        }

        fun captureInitialFallbackAncestorKeys(absDir: Path): List<Pair<Path, Any>> {
            val keys = ArrayList<Pair<Path, Any>>()
            if (trustedRootDir != null) {
                val absTrusted = try {
                    if (trustedRootDir.isAbsolute) trustedRootDir else trustedRootDir.toAbsolutePath()
                } catch (_: Exception) {
                    throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                }
                val rootAnchor = absTrusted.root ?: throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                if (rootAnchor != absDir.root) {
                    throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                }
                val trustedSegs = (0 until absTrusted.nameCount)
                    .map { absTrusted.getName(it) }
                    .filter { it.toString() != "." }
                val targetSegs = (0 until absDir.nameCount)
                    .map { absDir.getName(it) }
                    .filter { it.toString() != "." }
                if (targetSegs.size < trustedSegs.size) {
                    throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                }
                var cursor: Path = rootAnchor
                for (i in trustedSegs.indices) {
                    if (targetSegs[i] != trustedSegs[i]) {
                        throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                    }
                    cursor = cursor.resolve(trustedSegs[i])
                }
                if (targetSegs.size > trustedSegs.size) {
                    keys.add(cursor to captureFallbackDirectoryKey(cursor))
                    for (i in trustedSegs.size until targetSegs.lastIndex) {
                        cursor = cursor.resolve(targetSegs[i])
                        keys.add(cursor to captureFallbackDirectoryKey(cursor))
                    }
                }
            } else {
                val rootAnchor = absDir.root ?: throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                val targetSegs = (0 until absDir.nameCount)
                    .map { absDir.getName(it) }
                    .filter { it.toString() != "." }
                if (targetSegs.isNotEmpty()) {
                    var cursor: Path = rootAnchor
                    keys.add(cursor to captureFallbackDirectoryKey(cursor))
                    for (i in 0 until targetSegs.lastIndex) {
                        cursor = cursor.resolve(targetSegs[i])
                        keys.add(cursor to captureFallbackDirectoryKey(cursor))
                    }
                }
            }
            return keys
        }

        fun visitFallback(
            dirPath: Path,
            expectedDirKey: Any,
            ancestorChain: List<Pair<Path, Any>>,
            relPrefix: String,
            depth: Int,
        ) {
            onCheckCancel()
            if (!hasNoSymlinkAncestors(dirPath, trustedRootDir) || Files.isSymbolicLink(dirPath)) {
                throw KeyImportUiException(R.string.keys_error_open_selected_folder)
            }
            val dirAttrs = try {
                Files.readAttributes(dirPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                throw KeyImportUiException(R.string.keys_error_open_selected_folder)
            }
            if (dirAttrs.isSymbolicLink || !dirAttrs.isDirectory || dirAttrs.fileKey() != expectedDirKey) {
                throw KeyImportUiException(R.string.keys_error_open_selected_folder)
            }
            val dirReal = try {
                if (trustedRootDir == null) dirPath.toRealPath(LinkOption.NOFOLLOW_LINKS) else dirPath.toRealPath()
            } catch (_: Exception) {
                throw KeyImportUiException(R.string.keys_error_open_selected_folder)
            }
            if (!dirReal.startsWith(rootCanonical)) {
                throw KeyImportUiException(R.string.keys_error_open_selected_folder)
            }
            val currentChain = ancestorChain + (dirPath to expectedDirKey)
            verifyFallbackDirectoryKeys(currentChain)

            val dirStream = try {
                Files.newDirectoryStream(dirPath)
            } catch (_: Exception) {
                throw KeyImportUiException(R.string.keys_error_open_selected_folder)
            }
            val children = ArrayList<Path>()
            dirStream.use { stream ->
                for (child in stream) {
                    onCheckCancel()
                    entryCount++
                    if (entryCount > BinaryKeyBundleParser.MAX_ENTRY_COUNT) {
                        throw KeyParseException(
                            kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                            message = "Key directory exceeds maximum entry count.",
                        )
                    }
                    val name = child.fileName?.toString()?.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: continue
                    if (name == "__MACOSX" || name.startsWith("._")) continue
                    if (Files.isSymbolicLink(child)) continue
                    children.add(child)
                }
            }
            verifyFallbackDirectoryKeys(currentChain)
            children.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.fileName?.toString().orEmpty() })

            for (child in children) {
                onCheckCancel()
                val name = child.fileName?.toString()?.takeIf { it.isNotBlank() } ?: continue
                if (Files.isSymbolicLink(child)) continue
                if (!hasNoSymlinkAncestors(child, trustedRootDir)) {
                    throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                }
                val childReal = try {
                    if (trustedRootDir == null) child.toRealPath(LinkOption.NOFOLLOW_LINKS) else child.toRealPath()
                } catch (_: Exception) {
                    continue
                }
                if (!childReal.startsWith(rootCanonical)) {
                    throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                }
                val attrsBefore = try {
                    Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: Exception) {
                    continue
                }
                if (attrsBefore.isSymbolicLink) continue
                val relPath = if (relPrefix.isEmpty()) name else "$relPrefix/$name"

                if (attrsBefore.isDirectory) {
                    enforceSafDirectoryDepthLimit(
                        depth = depth,
                        errorMessage = "Key directory exceeds maximum nesting depth.",
                    )
                    val childDirKey = attrsBefore.fileKey()
                        ?: throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                    visitFallback(
                        dirPath = child,
                        expectedDirKey = childDirKey,
                        ancestorChain = currentChain,
                        relPrefix = relPath,
                        depth = depth + 1,
                    )
                    verifyFallbackDirectoryKeys(currentChain)
                    continue
                }
                if (!attrsBefore.isRegularFile) continue
                if (!BinaryKeyBundleParser.isRecognizedUnifiedEntryFileName(name)) continue
                val childKeyBefore = attrsBefore.fileKey()
                    ?: throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                if (attrsBefore.size() > BinaryKeyBundleParser.MAX_SINGLE_FILE_BYTES.toLong()) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                        message = "Key file exceeds maximum allowed size.",
                    )
                }
                val bytes = readBoundedLocalFileBytes(
                    file = child.toFile(),
                    maxBytes = BinaryKeyBundleParser.MAX_SINGLE_FILE_BYTES,
                    trustedRootDir = trustedRootDir,
                    forceFallback = true,
                    onCheckCancel = onCheckCancel,
                )
                try {
                    verifyFallbackDirectoryKeys(currentChain)
                } catch (t: Throwable) {
                    bytes.fill(0)
                    throw t
                }
                val attrsAfter = try {
                    Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: Exception) {
                    bytes.fill(0)
                    throw KeyImportUiException(R.string.keys_error_open_selected_file)
                }
                val childRealAfter = try {
                    if (trustedRootDir == null) child.toRealPath(LinkOption.NOFOLLOW_LINKS) else child.toRealPath()
                } catch (_: Exception) {
                    bytes.fill(0)
                    throw KeyImportUiException(R.string.keys_error_open_selected_file)
                }
                if (!childRealAfter.startsWith(rootCanonical) ||
                    attrsAfter.fileKey() == null ||
                    attrsAfter.fileKey() != childKeyBefore ||
                    attrsAfter.size() != attrsBefore.size() ||
                    attrsAfter.lastModifiedTime() != attrsBefore.lastModifiedTime()
                ) {
                    bytes.fill(0)
                    throw KeyImportUiException(R.string.keys_error_open_selected_file)
                }
                totalBytes += bytes.size.toLong()
                if (totalBytes > BinaryKeyBundleParser.MAX_TOTAL_BYTES.toLong()) {
                    bytes.fill(0)
                    throw KeyParseException(
                        kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                        message = "Key directory exceeds maximum total size.",
                    )
                }
                outEntries.put(relPath, bytes)?.fill(0)
            }
        }

        var usedSecure = false
        if (!forceFallback) {
            val initialStream = try {
                Files.newDirectoryStream(rootPath)
            } catch (_: Exception) {
                throw KeyImportUiException(R.string.keys_error_open_selected_folder)
            }
            initialStream.use { stream ->
                if (!hasNoSymlinkAncestors(rootPath, trustedRootDir) || Files.isSymbolicLink(rootPath)) {
                    throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                }
                @Suppress("UNCHECKED_CAST")
                val secureRoot = stream as? SecureDirectoryStream<Path>
                if (secureRoot != null) {
                    usedSecure = true
                    val openRootAttrs = try {
                        secureRoot.getFileAttributeView(BasicFileAttributeView::class.java)?.readAttributes()
                    } catch (_: Exception) {
                        null
                    }
                    if (!isVerifiedOpenedDirectoryIdentity(openRootAttrs, rootDirKey)) {
                        throw KeyImportUiException(R.string.keys_error_open_selected_folder)
                    }
                    visitSecure(secureRoot, "", depth = 0)
                }
            }
        }
        if (!usedSecure) {
            val absRootPath = try {
                if (rootPath.isAbsolute) rootPath else rootPath.toAbsolutePath()
            } catch (_: Exception) {
                throw KeyImportUiException(R.string.keys_error_open_selected_folder)
            }
            val initialParentKeys = captureInitialFallbackAncestorKeys(absRootPath)
            visitFallback(
                dirPath = absRootPath,
                expectedDirKey = rootDirKey,
                ancestorChain = initialParentKeys,
                relPrefix = "",
                depth = 0,
            )
        }
    } catch (t: Throwable) {
        outEntries.values.forEach { it.fill(0) }
        outEntries.clear()
        throw t
    }
}

private fun readBoundedBytes(
    context: Context,
    uri: Uri,
    maxBytes: Int,
    onCheckCancel: () -> Unit = {},
): ByteArray {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val out = ZeroingByteAccumulator()
        val buf = ByteArray(8192)
        var total = 0
        try {
            while (true) {
                onCheckCancel()
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    if (maxBytes > MAX_IMPORT_BYTES) {
                        throw KeyParseException(
                            kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                            message = context.getString(R.string.keys_error_parse_bundle_too_large),
                        )
                    }
                    throw KeyImportUiException(R.string.keys_error_file_too_large)
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            buf.fill(0)
            out.clear()
        }
    } ?: throw KeyImportUiException(R.string.keys_error_open_selected_file)
}

private fun readUnifiedKeyTree(
    context: Context,
    treeUri: Uri,
    outEntries: MutableMap<String, ByteArray>,
    onCheckCancel: () -> Unit = {},
) {
    val resolver = context.contentResolver
    val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
    var entryCount = 0
    var totalBytes = 0L

    fun visit(parentDocId: String, relPrefix: String, depth: Int) {
        onCheckCancel()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val cursor = try {
            resolver.query(childrenUri, projection, null, null, null)
        } catch (_: SecurityException) {
            throw KeyImportUiException(R.string.keys_error_open_selected_folder)
        } ?: throw KeyImportUiException(R.string.keys_error_open_selected_folder)

        cursor.use { c ->
            val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            while (c.moveToNext()) {
                onCheckCancel()
                entryCount++
                if (entryCount > BinaryKeyBundleParser.MAX_ENTRY_COUNT) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                        message = context.getString(R.string.keys_error_parse_bundle_too_large),
                    )
                }
                val docId = if (idIdx >= 0) c.getString(idIdx) else null
                val displayName = if (nameIdx >= 0) c.getString(nameIdx) else null
                val mime = if (mimeIdx >= 0) c.getString(mimeIdx) else null
                if (docId.isNullOrBlank() || displayName.isNullOrBlank()) continue
                if (displayName == "__MACOSX" || displayName.startsWith("._")) continue
                val relPath = if (relPrefix.isEmpty()) displayName else "$relPrefix/$displayName"

                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    enforceSafDirectoryDepthLimit(
                        depth = depth,
                        errorMessage = context.getString(R.string.keys_error_parse_bundle_too_large),
                    )
                    visit(docId, relPath, depth + 1)
                    continue
                }
                if (!BinaryKeyBundleParser.isRecognizedUnifiedEntryFileName(displayName)) continue
                val reportedSize = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else -1L
                if (reportedSize > BinaryKeyBundleParser.MAX_SINGLE_FILE_BYTES) {
                    throw KeyParseException(
                        kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                        message = context.getString(R.string.keys_error_parse_bundle_too_large),
                    )
                }
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                val bytes = readBoundedBytes(context, docUri, BinaryKeyBundleParser.MAX_SINGLE_FILE_BYTES, onCheckCancel)
                totalBytes += bytes.size.toLong()
                if (totalBytes > BinaryKeyBundleParser.MAX_TOTAL_BYTES) {
                    bytes.fill(0)
                    throw KeyParseException(
                        kind = KeyParseErrorKind.BUNDLE_TOO_LARGE,
                        message = context.getString(R.string.keys_error_parse_bundle_too_large),
                    )
                }
                outEntries.put(relPath, bytes)?.fill(0)
            }
        }
    }

    visit(rootDocId, "", depth = 0)
}
