package dev.celldroid.kit.ui.screens.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Timeline
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.celldroid.core.crypto.KeyCapability
import dev.celldroid.core.crypto.KeyParseErrorKind
import dev.celldroid.core.crypto.KeyParseException
import dev.celldroid.core.crypto.UserKeyVaultStatus
import dev.celldroid.kit.R
import dev.celldroid.kit.ui.components.CellDroidAnimatedDialog
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.CellDroidHeaderIconButton
import dev.celldroid.kit.ui.theme.MdSpacing
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_IMPORT_BYTES = 4 * 1024 * 1024
private const val MAX_PASTE_CHARS = 256 * 1024

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun KeysSettingsScreen(
    status: UserKeyVaultStatus,
    onImportKeysText: suspend (rawText: String, curvesText: String?) -> Result<UserKeyVaultStatus>,
    onClearKeys: suspend () -> Unit,
    onBack: () -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    var pendingCurvesMode by rememberSaveable { mutableStateOf(false) }
    var showPasteDialog by rememberSaveable { mutableStateOf(false) }
    var showClearConfirm by rememberSaveable { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }
    var revealPasteText by remember { mutableStateOf(false) }
    var pasteAsCurves by rememberSaveable { mutableStateOf(false) }
    var busy by rememberSaveable { mutableStateOf(false) }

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

    val openFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        val asCurves = pendingCurvesMode
        pendingCurvesMode = false
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val text = readBoundedUtf8(context, uri)
                    if (asCurves) {
                        onImportKeysText("", text).getOrThrow()
                    } else {
                        onImportKeysText(text, null).getOrThrow()
                    }
                }
            }
            busy = false
            outcome.onSuccess {
                onShowMessage(context.getString(R.string.keys_import_success))
            }.onFailure { err ->
                onShowMessage(localizeKeyImportError(context, err))
            }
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
                                pendingCurvesMode = false
                                openFileLauncher.launch(arrayOf("*/*"))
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
                                pendingCurvesMode = true
                                openFileLauncher.launch(arrayOf("*/*"))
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
                        val res = withContext(Dispatchers.IO) {
                            if (pasteAsCurves) onImportKeysText("", snapshot) else onImportKeysText(snapshot, null)
                        }
                        busy = false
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
                        withContext(Dispatchers.IO) { onClearKeys() }
                        busy = false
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
}

private fun capLabelRes(cap: KeyCapability): Int = when (cap) {
    KeyCapability.SIGN_SELF -> R.string.keys_cap_sign_self
    KeyCapability.DECRYPT_SELF -> R.string.keys_cap_decrypt_self
    KeyCapability.ENCRYPT_EDAT -> R.string.keys_cap_encrypt_edat
    KeyCapability.DECRYPT_EDAT -> R.string.keys_cap_decrypt_edat
    KeyCapability.CREATE_C00_EDAT -> R.string.keys_cap_c00
}

private fun localizeKeyImportError(context: Context, err: Throwable): String = when (err) {
    is KeyParseException -> when (err.kind) {
        KeyParseErrorKind.KEYS_TOO_LARGE -> context.getString(R.string.keys_error_parse_keys_too_large)
        KeyParseErrorKind.CURVES_TOO_LARGE -> context.getString(R.string.keys_error_parse_curves_too_large)
        KeyParseErrorKind.INVALID_RAP_LENGTH -> context.getString(R.string.keys_error_parse_rap_len, err.detail.orEmpty())
        KeyParseErrorKind.INVALID_KLIC_LENGTH -> context.getString(R.string.keys_error_parse_klic_len, err.detail.orEmpty())
        KeyParseErrorKind.INVALID_KEY_LENGTH -> context.getString(R.string.keys_error_parse_key_len, err.detail.orEmpty())
        KeyParseErrorKind.INVALID_HEX -> context.getString(R.string.keys_error_parse_invalid_hex)
        KeyParseErrorKind.INVALID_CTYPE -> context.getString(R.string.keys_error_parse_invalid_ctype, err.detail.orEmpty())
    }
    else -> err.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.keys_import_failed)
}

private fun readBoundedUtf8(context: Context, uri: Uri): String {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            require(total <= MAX_IMPORT_BYTES) { context.getString(R.string.keys_error_file_too_large) }
            out.write(buf, 0, n)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    } ?: error(context.getString(R.string.keys_error_open_selected_file))
}
