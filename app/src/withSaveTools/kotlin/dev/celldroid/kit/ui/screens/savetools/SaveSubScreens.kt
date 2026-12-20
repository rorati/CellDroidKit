package dev.celldroid.kit.ui.screens.savetools

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TonalToggleButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.celldroid.kit.R
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.CellDroidHeaderIconButton
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.save.HexChangedRange
import dev.celldroid.save.ValueScanComparison
import dev.celldroid.save.ValueScanEndian
import dev.celldroid.save.ValueScanType
import java.util.Locale

// =============================================================================
// Sub-tela 1 (Função #34): Editor PARAM.SFO de Saves preservando blobs 0x0004
// =============================================================================

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SaveSfoEditorScreen(
    draft: SaveSfoEditDraft,
    onUpdateDraft: ((SaveSfoEditDraft) -> SaveSfoEditDraft) -> Unit,
    onSave: () -> Unit,
    onBack: () -> Unit,
    bottomPadding: Dp = 96.dp,
) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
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
                    text = stringResource(R.string.save_sub_sfo_title),
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = MdSpacing.md,
                end = MdSpacing.md,
                top = MdSpacing.xs,
                bottom = maxOf(bottomPadding, 96.dp),
            ),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            if (draft.preservedSpecialKeys.isNotEmpty()) {
                item(key = "sfo_preserved_banner") {
                    Surface(
                        shape = RoundedCornerShape(MdSpacing.md),
                        color = scheme.secondaryContainer,
                        contentColor = scheme.onSecondaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(
                                R.string.save_sub_sfo_preserved_note,
                                draft.preservedSpecialKeys.joinToString(", "),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(MdSpacing.md),
                        )
                    }
                }
            }

            item(key = "sfo_fields_card") {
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
                        OutlinedTextField(
                            value = draft.title,
                            onValueChange = { v -> onUpdateDraft { it.copy(title = v.take(127)) } },
                            label = { Text(stringResource(R.string.save_sub_sfo_title_field)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = draft.subTitle,
                            onValueChange = { v -> onUpdateDraft { it.copy(subTitle = v.take(127)) } },
                            label = { Text(stringResource(R.string.save_sub_sfo_subtitle_field)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = draft.detail,
                            onValueChange = { v -> onUpdateDraft { it.copy(detail = v.take(1023)) } },
                            label = { Text(stringResource(R.string.save_sub_sfo_detail_field)) },
                            minLines = 3,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = draft.savedataDirectory,
                            onValueChange = { v -> onUpdateDraft { it.copy(savedataDirectory = v.take(63)) } },
                            label = { Text(stringResource(R.string.save_sub_sfo_dir_field)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (draft.hasParentalField) {
                            OutlinedTextField(
                                value = draft.parentalLevel.coerceIn(0, 11).toString(),
                                onValueChange = { raw ->
                                    val num = raw.filter(Char::isDigit).toIntOrNull()?.coerceIn(0, 11) ?: 0
                                    onUpdateDraft { it.copy(parentalLevel = num) }
                                },
                                label = { Text(stringResource(R.string.save_sub_sfo_parental_field)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (draft.hasAttributeField) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = stringResource(R.string.save_sub_sfo_copy_lock),
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(
                                    checked = draft.isCopyProtected,
                                    onCheckedChange = { c -> onUpdateDraft { it.copy(isCopyProtected = c) } },
                                )
                            }
                        }
                        Button(
                            onClick = onSave,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.save_sub_sfo_save_cta))
                        }
                    }
                }
            }
        }
    }
}

// =============================================================================
// Sub-tela 2 (Função #39): Editor Hexadecimal Virtualizado (`PagedHexBuffer`)
// =============================================================================

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun SaveHexEditorScreen(
    hexState: SaveHexEditorUiState,
    onPickFile: () -> Unit,
    onSelectOffset: (Long, Int) -> Unit,
    onLoadWindowRow: (Long) -> Unit,
    onGotoHex: (String) -> Unit,
    onFindPattern: (String) -> Unit,
    onWriteBytesHex: (Long, String) -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onExportSavePatch: () -> Unit,
    onSaveCopy: () -> Unit,
    onSaveInPlace: () -> Unit,
    onBack: () -> Unit,
    bottomPadding: Dp = 96.dp,
) {
    val scheme = MaterialTheme.colorScheme
    val isCompactHex = LocalConfiguration.current.screenWidthDp < 600
    val bytesPerRow = if (isCompactHex) 8 else 16
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    var gotoInput by rememberSaveable { mutableStateOf("") }
    var findInput by rememberSaveable { mutableStateOf("") }
    var inspectorBigEndian by rememberSaveable { mutableStateOf(true) }

    val windowBaseByte = hexState.windowStartRow * 16L
    var writeHexInput by remember(hexState.selectedOffset, hexState.windowBytes) {
        val localIdx = (hexState.selectedOffset - windowBaseByte).toInt()
        val initialHex = if (localIdx in hexState.windowBytes.indices) {
            "%02X".format(hexState.windowBytes[localIdx])
        } else {
            "00"
        }
        mutableStateOf(initialHex)
    }

    LaunchedEffect(hexState.selectedOffset) {
        gotoInput = hexState.selectedOffset.toString(16).uppercase(Locale.ROOT)
    }

    val displayRowCount = if (hexState.windowBytes.isEmpty()) {
        0
    } else {
        (hexState.windowBytes.size + bytesPerRow - 1) / bytesPerRow
    }
    val loadedControllerRows = (hexState.windowBytes.size + 15) / 16
    val totalControllerRows = if (hexState.fileSize > 0L) (hexState.fileSize + 15L) / 16L else 0L
    val offsetDigits = if (hexState.fileSize > 0xFF_FFFFL) 8 else 6

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
            navigationIcon = {
                CellDroidHeaderIconButton(
                    onClick = onBack,
                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.action_back),
                    modifier = Modifier.padding(start = 8.dp, end = 4.dp),
                )
            },
            title = {
                Column {
                    Text(
                        text = hexState.targetFile?.name ?: stringResource(R.string.save_sub_hex_title),
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (hexState.fileSize > 0L) {
                        Text(
                            text = "${formatByteSize(hexState.fileSize)} · 0x${hexState.selectedOffset.toString(16).uppercase(Locale.ROOT)}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            },
            actions = {
                IconButton(onClick = onUndo, enabled = hexState.canUndo) {
                    Icon(Icons.AutoMirrored.Rounded.Undo, contentDescription = stringResource(R.string.save_sub_hex_undo))
                }
                IconButton(onClick = onRedo, enabled = hexState.canRedo) {
                    Icon(Icons.AutoMirrored.Rounded.Redo, contentDescription = stringResource(R.string.save_sub_hex_redo))
                }
                IconButton(onClick = onPickFile) {
                    Icon(
                        imageVector = Icons.Rounded.FolderOpen,
                        contentDescription = stringResource(R.string.save_sub_hex_pick_file),
                    )
                }
            },
        )

        // Barra superior: Offset (hex) + Ir e Buscar hex / AOB em duas linhas independentes
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedTextField(
                    value = gotoInput,
                    onValueChange = { gotoInput = it.take(16) },
                    label = {
                        Text(
                            text = stringResource(R.string.save_sub_hex_goto_label),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                FilledTonalButton(
                    onClick = { onGotoHex(gotoInput) },
                    enabled = hexState.fileSize > 0L,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier
                        .padding(top = 6.dp)
                        .heightIn(min = 48.dp),
                ) {
                    Text(
                        text = stringResource(R.string.save_hex_go_cta),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedTextField(
                    value = findInput,
                    onValueChange = { findInput = it.take(96) },
                    label = {
                        Text(
                            text = stringResource(R.string.save_sub_hex_find_label),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    placeholder = {
                        Text(
                            text = stringResource(R.string.save_sub_hex_find_placeholder),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                FilledTonalIconButton(
                    onClick = { onFindPattern(findInput) },
                    enabled = hexState.fileSize > 0L && findInput.isNotBlank(),
                    modifier = Modifier
                        .padding(top = 6.dp)
                        .size(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = stringResource(R.string.save_sub_hex_find_label),
                    )
                }
            }

            if (hexState.fileSize > 0L) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedTextField(
                        value = writeHexInput,
                        onValueChange = { writeHexInput = it.take(64) },
                        label = {
                            Text(
                                text = stringResource(
                                    R.string.save_sub_hex_edit_byte_label,
                                    hexState.selectedOffset.toString(16).uppercase(Locale.ROOT),
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = { onWriteBytesHex(hexState.selectedOffset, writeHexInput) },
                        enabled = writeHexInput.isNotBlank(),
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.save_sub_hex_apply_byte),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    IconButton(
                        onClick = {
                            onLoadWindowRow((hexState.windowStartRow - SaveToolsController.HEX_WINDOW_ROWS).coerceAtLeast(0L))
                        },
                        enabled = hexState.windowStartRow > 0L,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ChevronLeft,
                            contentDescription = stringResource(R.string.save_sub_hex_prev_page_cd),
                        )
                    }
                    IconButton(
                        onClick = {
                            val next = (hexState.windowStartRow + SaveToolsController.HEX_WINDOW_ROWS)
                                .coerceAtMost((totalControllerRows - 1L).coerceAtLeast(0L))
                            onLoadWindowRow(next)
                        },
                        enabled = hexState.windowStartRow + loadedControllerRows < totalControllerRows,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = stringResource(R.string.save_sub_hex_next_page_cd),
                        )
                    }
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    OutlinedButton(onClick = onExportSavePatch, shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(R.string.save_sub_hex_export_patch), maxLines = 1, softWrap = false)
                    }
                    FilledTonalButton(onClick = onSaveCopy, shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(R.string.save_sub_hex_save_copy), maxLines = 1, softWrap = false)
                    }
                    Button(
                        onClick = onSaveInPlace,
                        enabled = hexState.changedRanges.isNotEmpty(),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Text(stringResource(R.string.save_sub_hex_save_inplace), maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        // Grade hexadecimal responsiva (8 bytes/linha em retrato < 600dp, 16 bytes/linha em >= 600dp)
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = scheme.surfaceContainerLowest,
            border = CellDroidCardTokens.cardBorder(),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = MdSpacing.md),
        ) {
            if (hexState.fileSize <= 0L || displayRowCount <= 0) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(MdSpacing.lg),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = stringResource(R.string.save_sub_hex_pick_file),
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 8.dp,
                        end = 8.dp,
                        top = 6.dp,
                        bottom = maxOf(bottomPadding, 96.dp),
                    ),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(
                        count = displayRowCount,
                        key = { idx -> windowBaseByte + idx.toLong() * bytesPerRow },
                    ) { rowInWin ->
                        val sliceStart = rowInWin * bytesPerRow
                        val sliceLen = minOf(bytesPerRow, hexState.windowBytes.size - sliceStart)
                        val rowBaseOffset = windowBaseByte + sliceStart.toLong()
                        HexGridRow(
                            rowBaseOffset = rowBaseOffset,
                            offsetDigits = offsetDigits,
                            bytesPerRow = bytesPerRow,
                            windowBytes = hexState.windowBytes,
                            sliceStart = sliceStart,
                            sliceLen = sliceLen,
                            selectedOffset = hexState.selectedOffset,
                            changedRanges = hexState.changedRanges,
                            onTapByteOffset = { tapped -> onSelectOffset(tapped, 1) },
                        )
                    }
                }
            }
        }

        // Painel inferior: Inspetor de dados em grade de 2 colunas sem truncamento
        hexState.inspector?.let { insp ->
            val offsetHex = hexState.selectedOffset.toString(16).uppercase(Locale.ROOT)
            val changedCount = hexState.changedRanges.size
            val inspectorTitle = if (changedCount == 1) {
                stringResource(R.string.save_sub_hex_inspector_title_one, offsetHex)
            } else {
                stringResource(R.string.save_sub_hex_inspector_title, offsetHex, changedCount)
            }
            val nums = if (inspectorBigEndian) insp.be else insp.le
            val cleanUtf8 = cleanInspectorText(insp.utf8)
            val cleanSjis = cleanInspectorText(insp.shiftJis)

            Surface(
                shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp),
                color = scheme.surfaceContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
            ) {
                Column(
                    modifier = Modifier.padding(
                        start = MdSpacing.md,
                        end = MdSpacing.md,
                        top = 8.dp,
                        bottom = navBarBottom + 12.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = inspectorTitle,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = scheme.primary,
                            modifier = Modifier.weight(1f),
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                        ) {
                            TonalToggleButton(
                                checked = inspectorBigEndian,
                                onCheckedChange = { inspectorBigEndian = true },
                                shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.heightIn(min = 28.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.save_scan_endian_short_be),
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                            TonalToggleButton(
                                checked = !inspectorBigEndian,
                                onCheckedChange = { inspectorBigEndian = false },
                                shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.heightIn(min = 28.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.save_scan_endian_short_le),
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        InspectorDataCell(
                            label = "i8/u8",
                            value = "${nums.int8 ?: "-"} / ${nums.uint8 ?: "-"}",
                            modifier = Modifier.weight(1f),
                        )
                        InspectorDataCell(
                            label = "i16/u16",
                            value = "${nums.int16 ?: "-"} / ${nums.uint16 ?: "-"}",
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        InspectorDataCell(
                            label = "i32/u32",
                            value = "${nums.int32 ?: "-"} / ${nums.uint32 ?: "-"}",
                            modifier = Modifier.weight(1f),
                        )
                        InspectorDataCell(
                            label = "i64",
                            value = "${nums.int64 ?: "-"}",
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        InspectorDataCell(
                            label = "f32",
                            value = nums.float32?.toString() ?: "-",
                            modifier = Modifier.weight(1f),
                        )
                        InspectorDataCell(
                            label = "f64",
                            value = nums.float64?.toString() ?: "-",
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        InspectorDataCell(
                            label = "UTF-8",
                            value = cleanUtf8,
                            modifier = Modifier.weight(1f),
                        )
                        InspectorDataCell(
                            label = "SJIS",
                            value = cleanSjis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        } ?: Spacer(Modifier.height(navBarBottom + 12.dp))
    }
}

private fun cleanInspectorText(raw: String): String =
    raw.replace('\n', ' ').replace('\r', ' ').replace('\u0000', '·').ifBlank { "-" }

@Composable
private fun InspectorDataCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = scheme.onSurface,
        )
    }
}

@Composable
private fun HexGridRow(
    rowBaseOffset: Long,
    offsetDigits: Int,
    bytesPerRow: Int,
    windowBytes: ByteArray,
    sliceStart: Int,
    sliceLen: Int,
    selectedOffset: Long,
    changedRanges: List<HexChangedRange>,
    onTapByteOffset: (Long) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val asciiText = remember(windowBytes, sliceStart, sliceLen, bytesPerRow) {
        buildString(bytesPerRow) {
            for (i in 0 until sliceLen) {
                val b = windowBytes[sliceStart + i].toInt() and 0xFF
                append(if (b in 0x20..0x7E) b.toChar() else '.')
            }
            for (i in sliceLen until bytesPerRow) {
                append(' ')
            }
        }
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp),
    ) {
        Text(
            text = rowBaseOffset.toString(16).uppercase(Locale.ROOT).padStart(offsetDigits, '0'),
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = scheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.weight(1f),
        ) {
            val midGroup = bytesPerRow / 2
            for (i in 0 until bytesPerRow) {
                if (i == midGroup) {
                    Spacer(Modifier.width(4.dp))
                }
                if (i < sliceLen) {
                    val byteOffset = rowBaseOffset + i
                    val b = windowBytes[sliceStart + i].toInt() and 0xFF
                    val isSelected = byteOffset == selectedOffset
                    val isModified = changedRanges.any { r ->
                        byteOffset >= r.offset && byteOffset < r.offset + r.length
                    }
                    val cellBg = when {
                        isSelected -> scheme.primaryContainer
                        isModified -> scheme.tertiaryContainer
                        else -> Color.Transparent
                    }
                    val cellFg = when {
                        isSelected -> scheme.onPrimaryContainer
                        isModified -> scheme.onTertiaryContainer
                        else -> scheme.onSurface
                    }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(4.dp))
                            .background(cellBg)
                            .clickable { onTapByteOffset(byteOffset) }
                            .padding(vertical = 2.dp),
                    ) {
                        Text(
                            text = "%02X".format(b),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            color = cellFg,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }
            }
        }

        Text(
            text = asciiText,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = scheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
        )
    }
}

// =============================================================================
// Sub-tela 3 (Funções #40 e #42): Scanner de Valores Multi-Snapshot + FTP A→B
// =============================================================================

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun SaveValueScannerScreen(
    scannerState: SaveValueScannerUiState,
    consoleOnline: Boolean,
    onPickFileA: () -> Unit,
    onPickFileB: () -> Unit,
    onFtpCaptureA: () -> Unit,
    onFtpCaptureB: () -> Unit,
    onUpdateConfig: (ValueScanType, ValueScanEndian, Boolean, ValueScanComparison, String, String) -> Unit,
    onRunFirstScan: () -> Unit,
    onRunNextScan: () -> Unit,
    onReset: () -> Unit,
    onJumpToHex: (Long) -> Unit,
    onBack: () -> Unit,
    bottomPadding: Dp = 96.dp,
) {
    val scheme = MaterialTheme.colorScheme
    val noneText = stringResource(R.string.save_keys_none_value)
    val ftpCaptureEnabled = consoleOnline && !scannerState.isScanning
    val ftpOutlinedColors = ButtonDefaults.outlinedButtonColors(
        disabledContentColor = scheme.onSurface.copy(alpha = 0.50f),
    )
    val ftpOutlinedBorder = BorderStroke(
        width = 1.dp,
        color = if (ftpCaptureEnabled) scheme.outline else scheme.outlineVariant,
    )

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
            navigationIcon = {
                CellDroidHeaderIconButton(
                    onClick = onBack,
                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.action_back),
                    modifier = Modifier.padding(start = 8.dp, end = 4.dp),
                )
            },
            title = {
                Column {
                    Text(
                        text = stringResource(R.string.save_sub_scan_title),
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(R.string.save_sub_scan_subtitle),
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = MdSpacing.md,
                end = MdSpacing.md,
                top = MdSpacing.xs,
                bottom = maxOf(bottomPadding, 96.dp),
            ),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            // 1. Seleção de Snapshots Locais ou Captura FTP Consecutiva Save A → Save B (Função #42)
            item(key = "scan_snapshots_card") {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = CellDroidCardTokens.cardFill(),
                    border = CellDroidCardTokens.cardBorder(accent = true),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        Text(
                            text = stringResource(
                                R.string.save_sub_scan_snap_a,
                                scannerState.fileA?.name ?: noneText,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = stringResource(
                                R.string.save_sub_scan_snap_b,
                                scannerState.fileB?.name ?: noneText,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            FilledTonalButton(onClick = onPickFileA, shapes = ButtonDefaults.shapes()) {
                                Text(stringResource(R.string.save_sub_scan_pick_a), maxLines = 1, softWrap = false)
                            }
                            FilledTonalButton(onClick = onPickFileB, shapes = ButtonDefaults.shapes()) {
                                Text(stringResource(R.string.save_sub_scan_pick_b), maxLines = 1, softWrap = false)
                            }
                            OutlinedButton(
                                onClick = onFtpCaptureA,
                                enabled = ftpCaptureEnabled,
                                colors = ftpOutlinedColors,
                                border = ftpOutlinedBorder,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.save_sub_scan_ftp_a), maxLines = 1, softWrap = false)
                            }
                            OutlinedButton(
                                onClick = onFtpCaptureB,
                                enabled = ftpCaptureEnabled,
                                colors = ftpOutlinedColors,
                                border = ftpOutlinedBorder,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.save_sub_scan_ftp_b), maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }

            // 2. Tipo de dado, Endianness, Comparador (+Δ / -Δ) e Execução (Função #40)
            item(key = "scan_config_card") {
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
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            ValueScanType.entries.forEach { t ->
                                FilterChip(
                                    selected = scannerState.scanType == t,
                                    enabled = !scannerState.hasActiveSession,
                                    onClick = {
                                        onUpdateConfig(
                                            t,
                                            scannerState.endian,
                                            scannerState.unsigned,
                                            scannerState.comparison,
                                            scannerState.queryValue,
                                            scannerState.deltaValue,
                                        )
                                    },
                                    label = { Text(valueScanTypeLabel(t)) },
                                )
                            }
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            ValueScanEndian.entries.forEach { e ->
                                FilterChip(
                                    selected = scannerState.endian == e,
                                    enabled = !scannerState.hasActiveSession,
                                    onClick = {
                                        onUpdateConfig(
                                            scannerState.scanType,
                                            e,
                                            scannerState.unsigned,
                                            scannerState.comparison,
                                            scannerState.queryValue,
                                            scannerState.deltaValue,
                                        )
                                    },
                                    label = { Text(valueScanEndianLabel(e)) },
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = scannerState.unsigned,
                                    enabled = !scannerState.hasActiveSession,
                                    onCheckedChange = { u ->
                                        onUpdateConfig(
                                            scannerState.scanType,
                                            scannerState.endian,
                                            u,
                                            scannerState.comparison,
                                            scannerState.queryValue,
                                            scannerState.deltaValue,
                                        )
                                    },
                                )
                                Text(stringResource(R.string.save_sub_scan_unsigned), style = MaterialTheme.typography.bodySmall)
                            }
                        }

                        if (scannerState.hasActiveSession) {
                            HorizontalDivider()
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                ValueScanComparison.entries.forEach { cmp ->
                                    FilterChip(
                                        selected = scannerState.comparison == cmp,
                                        onClick = {
                                            onUpdateConfig(
                                                scannerState.scanType,
                                                scannerState.endian,
                                                scannerState.unsigned,
                                                cmp,
                                                scannerState.queryValue,
                                                scannerState.deltaValue,
                                            )
                                        },
                                        label = { Text(valueScanComparisonLabel(cmp)) },
                                    )
                                }
                            }
                        }

                        OutlinedTextField(
                            value = scannerState.queryValue,
                            onValueChange = { v ->
                                onUpdateConfig(
                                    scannerState.scanType,
                                    scannerState.endian,
                                    scannerState.unsigned,
                                    scannerState.comparison,
                                    v.take(128),
                                    scannerState.deltaValue,
                                )
                            },
                            label = { Text(stringResource(R.string.save_sub_scan_value_label)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        if (
                            scannerState.hasActiveSession &&
                            (scannerState.comparison == ValueScanComparison.INCREASED_BY ||
                                scannerState.comparison == ValueScanComparison.DECREASED_BY)
                        ) {
                            OutlinedTextField(
                                value = scannerState.deltaValue,
                                onValueChange = { d ->
                                    onUpdateConfig(
                                        scannerState.scanType,
                                        scannerState.endian,
                                        scannerState.unsigned,
                                        scannerState.comparison,
                                        scannerState.queryValue,
                                        d.take(64),
                                    )
                                },
                                label = { Text(stringResource(R.string.save_sub_scan_delta_label)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            Button(
                                onClick = onRunFirstScan,
                                enabled = scannerState.fileA != null && scannerState.queryValue.isNotBlank() && !scannerState.isScanning,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(stringResource(R.string.save_sub_scan_first_cta), maxLines = 1, softWrap = false)
                            }
                            FilledTonalButton(
                                onClick = onRunNextScan,
                                enabled = scannerState.hasActiveSession && !scannerState.isScanning,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(stringResource(R.string.save_sub_scan_next_cta), maxLines = 1, softWrap = false)
                            }
                            OutlinedButton(
                                onClick = onReset,
                                enabled = scannerState.hasActiveSession && !scannerState.isScanning,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(stringResource(R.string.save_sub_scan_reset_cta), maxLines = 1, softWrap = false)
                            }
                            if (scannerState.isScanning) {
                                ContainedLoadingIndicator(modifier = Modifier.size(28.dp))
                            }
                        }
                    }
                }
            }

            // 3. Resultados paginados com pulo direto para o Editor Hexadecimal
            if (scannerState.matches.isNotEmpty()) {
                item(key = "scan_matches_header") {
                    Text(
                        text = stringResource(R.string.save_sub_scan_matches_count, scannerState.totalMatchesShown),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                items(
                    items = scannerState.matches,
                    key = { "${it.offset}_${it.endian.ordinal}" },
                ) { m ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = scheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = MdSpacing.sm, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "0x${m.offset.toString(16).uppercase(Locale.ROOT).padStart(8, '0')} (${valueScanEndianShortLabel(m.endian)})",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                val transition = if (m.previousValue != null) {
                                    "${m.previousValue} → ${m.currentValue}"
                                } else {
                                    m.currentValue
                                }
                                Text(
                                    text = transition,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            FilledTonalButton(
                                onClick = { onJumpToHex(m.offset) },
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(Icons.Rounded.Code, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.save_sub_scan_open_hex), maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun valueScanTypeLabel(type: ValueScanType): String = when (type) {
    ValueScanType.INT8 -> stringResource(R.string.save_scan_type_int8)
    ValueScanType.INT16 -> stringResource(R.string.save_scan_type_int16)
    ValueScanType.INT32 -> stringResource(R.string.save_scan_type_int32)
    ValueScanType.INT64 -> stringResource(R.string.save_scan_type_int64)
    ValueScanType.FLOAT32 -> stringResource(R.string.save_scan_type_float32)
    ValueScanType.FLOAT64 -> stringResource(R.string.save_scan_type_float64)
    ValueScanType.STRING_ASCII -> stringResource(R.string.save_scan_type_ascii)
    ValueScanType.STRING_UTF8 -> stringResource(R.string.save_scan_type_utf8)
    ValueScanType.STRING_UTF16_LE -> stringResource(R.string.save_scan_type_utf16le)
    ValueScanType.STRING_UTF16_BE -> stringResource(R.string.save_scan_type_utf16be)
    ValueScanType.STRING_SHIFT_JIS -> stringResource(R.string.save_scan_type_sjis)
    ValueScanType.AOB -> stringResource(R.string.save_scan_type_aob)
}

@Composable
internal fun valueScanEndianLabel(endian: ValueScanEndian): String = when (endian) {
    ValueScanEndian.BE -> stringResource(R.string.save_scan_endian_be)
    ValueScanEndian.LE -> stringResource(R.string.save_scan_endian_le)
    ValueScanEndian.BOTH -> stringResource(R.string.save_scan_endian_both)
}

@Composable
internal fun valueScanEndianShortLabel(endian: ValueScanEndian): String = when (endian) {
    ValueScanEndian.BE -> stringResource(R.string.save_scan_endian_short_be)
    ValueScanEndian.LE -> stringResource(R.string.save_scan_endian_short_le)
    ValueScanEndian.BOTH -> stringResource(R.string.save_scan_endian_short_both)
}

@Composable
internal fun valueScanComparisonLabel(comparison: ValueScanComparison): String = when (comparison) {
    ValueScanComparison.EXACT -> stringResource(R.string.save_scan_cmp_exact)
    ValueScanComparison.EQUAL -> stringResource(R.string.save_scan_cmp_equal)
    ValueScanComparison.NOT_EQUAL -> stringResource(R.string.save_scan_cmp_not_equal)
    ValueScanComparison.GREATER -> stringResource(R.string.save_scan_cmp_greater)
    ValueScanComparison.LESS -> stringResource(R.string.save_scan_cmp_less)
    ValueScanComparison.INCREASED -> stringResource(R.string.save_scan_cmp_increased)
    ValueScanComparison.DECREASED -> stringResource(R.string.save_scan_cmp_decreased)
    ValueScanComparison.INCREASED_BY -> stringResource(R.string.save_scan_cmp_increased_by)
    ValueScanComparison.DECREASED_BY -> stringResource(R.string.save_scan_cmp_decreased_by)
}
