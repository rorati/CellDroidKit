package dev.celldroid.kit.ui.screens.savetools

import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.SdCard
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TonalToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.net.FtpRemoteEntry
import dev.celldroid.kit.save.SaveVaultStatus
import dev.celldroid.kit.ui.components.CellDroidAnimatedDialog
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import dev.celldroid.save.Classic1CardEngine
import dev.celldroid.save.Classic1SingleFormat
import dev.celldroid.save.Classic1SlotState
import dev.celldroid.save.Classic2ReadOnlyContainerKind
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun SaveClassicsTabScreen(
    session: SaveToolsSessionState,
    vaultStatus: SaveVaultStatus,
    activeConsole: ConsoleProfile?,
    consoleOnline: Boolean,
    onSelectMode: (SaveClassicsMode) -> Unit,
    onOpenKeysSettings: () -> Unit,
    onOpenConsoleConnect: () -> Unit,
    onPickClassic1Card: () -> Unit,
    onCreateClassic1Card: (asVm1: Boolean) -> Unit,
    onConvertClassic1McrGme: () -> Unit,
    onPickMcsToInject: () -> Unit,
    onExtractClassic1Slot: (Int) -> Unit,
    onDeleteClassic1Slot: (Int) -> Unit,
    onUndeleteClassic1Slot: (Int) -> Unit,
    onEditClassic1Header: (slotIndex: Int, region: String, product: String, identifier: String) -> Unit,
    onSelectClassic1SingleFormat: (Classic1SingleFormat) -> Unit,
    onPickClassic1SingleToConvert: () -> Unit,
    onPickClassic2Card: () -> Unit,
    onSetClassic2CreateParams: (sizeMib: Int, withEcc: Boolean) -> Unit,
    onCreateClassic2Card: () -> Unit,
    onRunClassic2Fsck: () -> Unit,
    onToggleClassic2Ecc: () -> Unit,
    onPickPsuToInject: () -> Unit,
    onExtractClassic2Dir: (String) -> Unit,
    onDeleteClassic2Dir: (String) -> Unit,
    onPickClassic2Single: () -> Unit,
    onConvertClassic2SingleTo: (String) -> Unit,
    onPickPsvOrVmpToExtract: () -> Unit,
    onPickMcsToSignPsv: () -> Unit,
    onPickPsuToSignPsv: () -> Unit,
    onPickMcrToSignVmp: () -> Unit,
    onPickVmeToDecrypt: () -> Unit,
    onPickVm2ToEncrypt: () -> Unit,
    onCreateBlankVme: () -> Unit,
    onListRemoteVmcs: () -> Unit,
    onDownloadRemoteVmc: (FtpRemoteEntry) -> Unit,
    onPickVmcToUpload: () -> Unit,
    contentBottomPadding: Dp = 160.dp,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()

    var editingSlotIndex by rememberSaveable { mutableIntStateOf(-1) }
    var headerRegion by rememberSaveable { mutableStateOf("") }
    var headerProduct by rememberSaveable { mutableStateOf("") }
    var headerIdent by rememberSaveable { mutableStateOf("") }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = MdSpacing.md,
            end = MdSpacing.md,
            top = MdSpacing.sm,
            bottom = maxOf(contentBottomPadding, 160.dp),
        ),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        // Seletor de sub-modo da Aba 3 em grupo conectado Expressive
        item(key = "classics_mode_selector") {
            val modes = SaveClassicsMode.entries
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
            ) {
                modes.forEachIndexed { idx, m ->
                    val shapes = when (idx) {
                        0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                        modes.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                    }
                    TonalToggleButton(
                        checked = session.classicsMode == m,
                        onCheckedChange = { onSelectMode(m) },
                        shapes = shapes,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(
                            text = stringResource(m.labelRes),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        when (session.classicsMode) {
            SaveClassicsMode.CLASSIC_1 -> {
                // Funções #23 e #24: Cartão Virtual Clássico 1 (128 KiB, 15 slots, ícones 16×16, Undelete)
                item(key = "c1_card_manager") {
                    Surface(
                        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                        color = CellDroidCardTokens.cardFill(),
                        border = CellDroidCardTokens.cardBorder(accent = session.classic1File != null),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(MdSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = stringResource(R.string.save_c1_card_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                SaveNeutralBadge(text = stringResource(R.string.save_req_no_key), accent = true)
                            }
                            session.classic1File?.let { f ->
                                Text(
                                    text = f.name,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = scheme.primary,
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                Button(
                                    onClick = onPickClassic1Card,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Icon(Icons.Rounded.SdCard, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.save_c1_open_cta))
                                }
                                FilledTonalButton(
                                    onClick = { onCreateClassic1Card(false) },
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.save_c1_create_mcr_cta))
                                }
                                FilledTonalButton(
                                    onClick = { onCreateClassic1Card(true) },
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_c1_create_vm1_cta))
                                }
                                if (session.classic1File != null) {
                                    OutlinedButton(
                                        onClick = onConvertClassic1McrGme,
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Text(stringResource(R.string.save_c1_convert_gme_cta))
                                    }
                                    OutlinedButton(
                                        onClick = onPickMcsToInject,
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Text(stringResource(R.string.save_c1_inject_mcs_cta))
                                    }
                                }
                            }

                            session.classic1Info?.let { info ->
                                Text(
                                    text = stringResource(
                                        R.string.save_c1_summary,
                                        info.usedSlots,
                                        info.freeSlots,
                                        info.recoverableDeletedSlots,
                                        stringResource(
                                            if (info.headerXorValid) R.string.save_status_ok
                                            else R.string.save_status_invalid,
                                        ),
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                )
                                HorizontalDivider()
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    info.slots.forEach { slot ->
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = scheme.surfaceContainerLow,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            when (slot.state) {
                                                Classic1SlotState.FREE -> {
                                                    Text(
                                                        text = stringResource(R.string.save_c1_slot_free, slot.slotIndex + 1),
                                                        style = MaterialTheme.typography.labelMedium,
                                                        color = scheme.onSurfaceVariant,
                                                        modifier = Modifier.padding(horizontal = MdSpacing.sm, vertical = 8.dp),
                                                    )
                                                }
                                                Classic1SlotState.USED_FIRST,
                                                Classic1SlotState.DELETED_FIRST,
                                                -> {
                                                    Column(
                                                        modifier = Modifier.padding(MdSpacing.sm),
                                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                                    ) {
                                                        Row(
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                                            modifier = Modifier.fillMaxWidth(),
                                                        ) {
                                                            if (slot.iconFramesArgb.isNotEmpty()) {
                                                                Classic1PixelArtIcon(
                                                                    frames = slot.iconFramesArgb,
                                                                    animate = !reducedMotion,
                                                                )
                                                            }
                                                            Column(modifier = Modifier.weight(1f)) {
                                                                Text(
                                                                    text = "#${slot.slotIndex + 1} · ${slot.title.ifBlank { slot.fileName }}",
                                                                    style = MaterialTheme.typography.bodyMedium,
                                                                    fontWeight = FontWeight.SemiBold,
                                                                    maxLines = 2,
                                                                    overflow = TextOverflow.Ellipsis,
                                                                )
                                                                val blocksText = if (slot.linkedSlots.size == 1) {
                                                                    stringResource(R.string.save_c1_blocks_one)
                                                                } else {
                                                                    stringResource(R.string.save_c1_blocks_many, slot.linkedSlots.size)
                                                                }
                                                                Text(
                                                                    text = "${slot.fileName} · $blocksText (${slot.dataSizeBytes / 1024} KiB)",
                                                                    style = MaterialTheme.typography.labelSmall,
                                                                    fontFamily = FontFamily.Monospace,
                                                                    color = scheme.onSurfaceVariant,
                                                                )
                                                            }
                                                        }
                                                        if (slot.isRecoverable) {
                                                            FlowRow(
                                                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                                            ) {
                                                                SaveNeutralBadge(text = stringResource(R.string.save_c1_slot_deleted))
                                                            }
                                                        }
                                                        FlowRow(
                                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                                        ) {
                                                            if (slot.state == Classic1SlotState.USED_FIRST) {
                                                                FilledTonalButton(
                                                                    onClick = { onExtractClassic1Slot(slot.slotIndex) },
                                                                    shapes = ButtonDefaults.shapes(),
                                                                ) {
                                                                    Text(stringResource(R.string.save_c1_extract_mcs))
                                                                }
                                                            }
                                                            if (slot.isRecoverable) {
                                                                Button(
                                                                    onClick = { onUndeleteClassic1Slot(slot.slotIndex) },
                                                                    shapes = ButtonDefaults.shapes(),
                                                                ) {
                                                                    Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(16.dp))
                                                                    Spacer(Modifier.width(4.dp))
                                                                    Text(stringResource(R.string.save_c1_undelete))
                                                                }
                                                            }
                                                            OutlinedButton(
                                                                onClick = {
                                                                    editingSlotIndex = slot.slotIndex
                                                                    headerRegion = slot.region
                                                                    headerProduct = slot.productCode
                                                                    headerIdent = slot.identifier
                                                                },
                                                                shapes = ButtonDefaults.shapes(),
                                                            ) {
                                                                Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                                                                Spacer(Modifier.width(4.dp))
                                                                Text(stringResource(R.string.save_c1_edit_header))
                                                            }
                                                            if (slot.state == Classic1SlotState.USED_FIRST) {
                                                                IconButton(onClick = { onDeleteClassic1Slot(slot.slotIndex) }) {
                                                                    Icon(
                                                                        Icons.Rounded.Delete,
                                                                        contentDescription = stringResource(R.string.action_remove),
                                                                    )
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                                else -> {
                                                    Text(
                                                        text = stringResource(R.string.save_c1_slot_link, slot.slotIndex + 1),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = scheme.onSurfaceVariant,
                                                        modifier = Modifier.padding(horizontal = MdSpacing.sm, vertical = 6.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Função #25: Conversor de save avulso Clássico 1 (.mcs pivô)
                item(key = "c1_single_converter") {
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
                                text = stringResource(R.string.save_c1_single_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                Classic1SingleFormat.entries.forEach { fmt ->
                                    val label = when (fmt) {
                                        Classic1SingleFormat.MCS -> stringResource(R.string.save_c1_fmt_mcs)
                                        Classic1SingleFormat.MCB -> stringResource(R.string.save_c1_fmt_mcb)
                                        Classic1SingleFormat.HEADER_54_AR -> stringResource(R.string.save_c1_fmt_ar)
                                        Classic1SingleFormat.RAW_BLOCKS -> stringResource(R.string.save_c1_fmt_raw)
                                    }
                                    FilterChip(
                                        selected = session.classic1TargetFormat == fmt,
                                        onClick = { onSelectClassic1SingleFormat(fmt) },
                                        label = { Text(label) },
                                    )
                                }
                            }
                            Button(
                                onClick = onPickClassic1SingleToConvert,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(stringResource(R.string.save_c1_single_convert_cta))
                            }
                        }
                    }
                }
            }

            SaveClassicsMode.CLASSIC_2 -> {
                // Funções #26, #27, #28: Cartão Virtual Clássico 2 MCFS (8–64 MiB, ECC 528↔512, fsck, diretórios)
                item(key = "c2_card_manager") {
                    Surface(
                        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                        color = CellDroidCardTokens.cardFill(),
                        border = CellDroidCardTokens.cardBorder(accent = session.classic2File != null),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(MdSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = stringResource(R.string.save_c2_card_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                SaveNeutralBadge(text = stringResource(R.string.save_req_no_key), accent = true)
                            }
                            session.classic2File?.let { f ->
                                Text(text = f.name, style = MaterialTheme.typography.labelLarge, color = scheme.primary)
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                Button(onClick = onPickClassic2Card, shapes = ButtonDefaults.shapes()) {
                                    Icon(Icons.Rounded.SdCard, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.save_c2_open_cta))
                                }
                                if (session.classic2File != null) {
                                    FilledTonalButton(onClick = onRunClassic2Fsck, shapes = ButtonDefaults.shapes()) {
                                        Text(stringResource(R.string.save_c2_fsck_cta))
                                    }
                                    OutlinedButton(onClick = onToggleClassic2Ecc, shapes = ButtonDefaults.shapes()) {
                                        Text(stringResource(R.string.save_c2_toggle_ecc_cta))
                                    }
                                    OutlinedButton(onClick = onPickPsuToInject, shapes = ButtonDefaults.shapes()) {
                                        Text(stringResource(R.string.save_c2_inject_psu_cta))
                                    }
                                }
                            }

                            HorizontalDivider()
                            Text(stringResource(R.string.save_c2_size_label), style = MaterialTheme.typography.labelMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                listOf(8, 16, 32, 64).forEach { sz ->
                                    FilterChip(
                                        selected = session.classic2NewSizeMib == sz,
                                        onClick = { onSetClassic2CreateParams(sz, session.classic2NewWithEcc) },
                                        label = { Text("$sz MiB") },
                                    )
                                }
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = stringResource(R.string.save_c2_ecc_toggle),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(
                                    checked = session.classic2NewWithEcc,
                                    onCheckedChange = { onSetClassic2CreateParams(session.classic2NewSizeMib, it) },
                                )
                            }
                            FilledTonalButton(onClick = onCreateClassic2Card, shapes = ButtonDefaults.shapes()) {
                                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.save_c2_create_cta))
                            }

                            session.classic2FsckReport?.let { rep ->
                                Text(
                                    text = if (rep.isClean) {
                                        stringResource(
                                            R.string.save_c2_fsck_ok,
                                            rep.sizeMib,
                                            stringResource(
                                                if (rep.hasEcc) R.string.save_bool_yes
                                                else R.string.save_bool_no,
                                            ),
                                            rep.usedClusters,
                                            rep.totalAllocatableClusters,
                                            rep.correctedEccPages.size,
                                        )
                                    } else {
                                        stringResource(
                                            R.string.save_c2_fsck_issues,
                                            rep.fatCycles.size,
                                            rep.orphanClusters.size,
                                            rep.crossLinkedClusters.size,
                                            rep.invalidPointers.size,
                                            rep.uncorrectableEccPages.size,
                                        )
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (rep.isClean) scheme.primary else scheme.error,
                                )
                            }

                            if (session.classic2Dirs.isNotEmpty()) {
                                HorizontalDivider()
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    session.classic2Dirs.forEach { dir ->
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = scheme.surfaceContainerLow,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(MdSpacing.sm),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = dir.iconSys?.fullTitle?.replace('\n', ' ')?.takeIf { it.isNotBlank() }
                                                            ?: dir.dirName,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.SemiBold,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Text(
                                                        text = "${dir.dirName} · ${stringResource(R.string.save_c2_dir_meta, dir.fileCount, formatByteSize(dir.totalBytes))}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = scheme.onSurfaceVariant,
                                                    )
                                                }
                                                FilledTonalButton(
                                                    onClick = { onExtractClassic2Dir(dir.dirName) },
                                                    shapes = ButtonDefaults.shapes(),
                                                ) {
                                                    Text(stringResource(R.string.save_c2_extract_psu))
                                                }
                                                IconButton(onClick = { onDeleteClassic2Dir(dir.dirName) }) {
                                                    Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.action_remove))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Função #29: Conversor de save avulso Clássico 2 (.psu ↔ .max ↔ .xps/.sps + aviso .cbs/.npo)
                item(key = "c2_single_converter") {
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
                                text = stringResource(R.string.save_c2_single_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = stringResource(R.string.save_c2_single_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                            Button(onClick = onPickClassic2Single, shapes = ButtonDefaults.shapes()) {
                                Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.save_c2_single_pick_cta))
                            }
                            session.classic2SingleFile?.let { src ->
                                Text(text = src.name, style = MaterialTheme.typography.labelLarge, color = scheme.primary)
                                val ro = session.classic2ReadOnlyInfo
                                if (ro != null) {
                                    val roKindLabel = when (ro.kind) {
                                        Classic2ReadOnlyContainerKind.CBS -> ".cbs"
                                        Classic2ReadOnlyContainerKind.NPO -> ".npo"
                                    }
                                    Text(
                                        text = stringResource(
                                            R.string.save_c2_readonly_detected,
                                            roKindLabel,
                                            formatByteSize(ro.totalBytes.toLong()),
                                            ro.dirNameHint ?: "-",
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurfaceVariant,
                                    )
                                } else {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        FilledTonalButton(onClick = { onConvertClassic2SingleTo("psu") }, shapes = ButtonDefaults.shapes()) {
                                            Text(stringResource(R.string.save_c2_to_psu_cta))
                                        }
                                        FilledTonalButton(onClick = { onConvertClassic2SingleTo("max") }, shapes = ButtonDefaults.shapes()) {
                                            Text(stringResource(R.string.save_c2_to_max_cta))
                                        }
                                        FilledTonalButton(onClick = { onConvertClassic2SingleTo("xps") }, shapes = ButtonDefaults.shapes()) {
                                            Text(stringResource(R.string.save_c2_to_xps_cta))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            SaveClassicsMode.CONTAINERS -> {
                // Funções #30 e #31: Contêineres .PSV & .VMP (extração plana sem chave + assinatura simétrica)
                item(key = "cont_psv_vmp_card") {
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
                                text = stringResource(R.string.save_cont_psv_vmp_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Button(
                                onClick = onPickPsvOrVmpToExtract,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(stringResource(R.string.save_cont_extract_psv_vmp_cta))
                            }
                            if (!vaultStatus.hasPsvKeys || !vaultStatus.hasPs2PsvKeys || !vaultStatus.hasVmpKeys) {
                                MissingRequirementCallout(
                                    hint = stringResource(R.string.save_missing_keys_hint),
                                    ctaLabel = stringResource(R.string.save_cta_open_keys),
                                    onCta = onOpenKeysSettings,
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                FilledTonalButton(
                                    onClick = onPickMcsToSignPsv,
                                    enabled = vaultStatus.hasPsvKeys && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_cont_sign_psv1_cta))
                                }
                                FilledTonalButton(
                                    onClick = onPickPsuToSignPsv,
                                    enabled = vaultStatus.hasPs2PsvKeys && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_cont_sign_psv2_cta))
                                }
                                FilledTonalButton(
                                    onClick = onPickMcrToSignVmp,
                                    enabled = vaultStatus.hasVmpKeys && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_cont_sign_vmp_cta))
                                }
                            }
                        }
                    }
                }

                // Função #32: VMC criptografado Clássico 2 (.VME ↔ .VM2)
                item(key = "cont_vme_card") {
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
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = stringResource(R.string.save_cont_vme_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                SaveNeutralBadge(text = stringResource(R.string.save_req_user_key))
                            }
                            Text(
                                text = stringResource(R.string.save_cont_vme_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                            if (!vaultStatus.hasVmeKey) {
                                MissingRequirementCallout(
                                    hint = stringResource(R.string.save_missing_keys_hint),
                                    ctaLabel = stringResource(R.string.save_cta_open_keys),
                                    onCta = onOpenKeysSettings,
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                Button(
                                    onClick = onPickVmeToDecrypt,
                                    enabled = vaultStatus.hasVmeKey && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_cont_vme_decrypt_cta))
                                }
                                FilledTonalButton(
                                    onClick = onPickVm2ToEncrypt,
                                    enabled = vaultStatus.hasVmeKey && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_cont_vme_encrypt_cta))
                                }
                                OutlinedButton(
                                    onClick = onCreateBlankVme,
                                    enabled = vaultStatus.hasVmeKey && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_cont_vme_create_cta))
                                }
                            }
                        }
                    }
                }

                // Função #33: Sincronia FTP de VMCs com o Console (/dev_hdd0/savedata/vmc)
                item(key = "cont_ftp_vmc_card") {
                    Surface(
                        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                        color = CellDroidCardTokens.cardFill(),
                        border = CellDroidCardTokens.cardBorder(accent = consoleOnline),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(MdSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            Text(
                                text = stringResource(R.string.save_cont_vmc_ftp_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (activeConsole == null || activeConsole.host.isBlank()) {
                                MissingRequirementCallout(
                                    hint = stringResource(R.string.save_missing_console_hint),
                                    ctaLabel = stringResource(R.string.save_cta_connect_console),
                                    onCta = onOpenConsoleConnect,
                                )
                            } else {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                ) {
                                    Button(
                                        onClick = onListRemoteVmcs,
                                        enabled = !session.isBusy,
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.save_cont_vmc_list_cta))
                                    }
                                    FilledTonalButton(
                                        onClick = onPickVmcToUpload,
                                        enabled = !session.isBusy,
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Icon(Icons.Rounded.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.save_cont_vmc_upload_cta))
                                    }
                                }
                                if (session.remoteVmcs.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        session.remoteVmcs.forEach { entry ->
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
                                                            text = entry.name,
                                                            style = MaterialTheme.typography.bodyMedium,
                                                            fontWeight = FontWeight.Medium,
                                                        )
                                                        Text(
                                                            text = formatByteSize(entry.sizeBytes),
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = scheme.onSurfaceVariant,
                                                        )
                                                    }
                                                    FilledTonalButton(
                                                        onClick = { onDownloadRemoteVmc(entry) },
                                                        enabled = !session.isBusy,
                                                        shapes = ButtonDefaults.shapes(),
                                                    ) {
                                                        Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                                                        Spacer(Modifier.width(4.dp))
                                                        Text(stringResource(R.string.save_cont_vmc_download))
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Diálogo de edição de cabeçalho de slot Clássico 1 (Função #24)
    CellDroidAnimatedDialog(
        visible = editingSlotIndex >= 0,
        onDismissRequest = { editingSlotIndex = -1 },
        title = { Text(stringResource(R.string.save_c1_header_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                OutlinedTextField(
                    value = headerRegion,
                    onValueChange = { headerRegion = it.take(2) },
                    label = { Text(stringResource(R.string.save_c1_region_code)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = headerProduct,
                    onValueChange = { headerProduct = it.take(10) },
                    label = { Text(stringResource(R.string.save_c1_product_code)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = headerIdent,
                    onValueChange = { headerIdent = it.take(8) },
                    label = { Text(stringResource(R.string.save_c1_identifier)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val slot = editingSlotIndex
                    editingSlotIndex = -1
                    if (slot >= 0) {
                        onEditClassic1Header(slot, headerRegion, headerProduct, headerIdent)
                    }
                },
                enabled = headerRegion.trim().length == 2 && headerProduct.isNotBlank(),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = { editingSlotIndex = -1 }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

/** Renderizador pixel-art 16×16 em Compose Canvas para os 1–3 quadros de ícone do Clássico 1. */
@Composable
private fun Classic1PixelArtIcon(
    frames: List<IntArray>,
    animate: Boolean,
    modifier: Modifier = Modifier,
) {
    var frameIdx by remember(frames) { mutableIntStateOf(0) }
    LaunchedEffect(frames.size, animate) {
        if (animate && frames.size > 1) {
            while (true) {
                delay(280L)
                frameIdx = (frameIdx + 1) % frames.size
            }
        } else {
            frameIdx = 0
        }
    }
    val pixels = frames.getOrElse(frameIdx) { frames.first() }
    Canvas(
        modifier = modifier
            .size(36.dp)
            .clip(RoundedCornerShape(6.dp)),
    ) {
        val side = Classic1CardEngine.ICON_SIDE
        val cellW = size.width / side
        val cellH = size.height / side
        for (y in 0 until side) {
            for (x in 0 until side) {
                val argb = pixels.getOrElse(y * side + x) { 0 }
                if ((argb ushr 24) != 0) {
                    drawRect(
                        color = Color(argb),
                        topLeft = Offset(x * cellW, y * cellH),
                        size = Size(cellW + 0.5f, cellH + 0.5f),
                    )
                }
            }
        }
    }
}
