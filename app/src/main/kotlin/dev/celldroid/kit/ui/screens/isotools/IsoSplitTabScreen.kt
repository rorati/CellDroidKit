package dev.celldroid.kit.ui.screens.isotools

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MergeType
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.VerifiedUser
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TonalToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.celldroid.isokit.FAT32_ISO_SPLIT_SIZE
import dev.celldroid.kit.R
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File

private const val SPLIT_PRESET_FAT32_4G = 0
private const val SPLIT_PRESET_1G = 1
private const val SPLIT_PRESET_512M = 2
private const val SPLIT_PRESET_CUSTOM = 3
private const val ONE_MIB_BYTES = 1024L * 1024L

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun IsoSplitTabScreen(
    session: IsoToolsSessionState,
    defaultOutputDir: String,
    onSelectMode: (IsoSplitMode) -> Unit,
    onPickLocalFile: () -> Unit,
    onPickLocalOutputDir: () -> Unit,
    onPickSafFile: () -> Unit,
    onClearSafFile: () -> Unit,
    onPickSafJoinTree: () -> Unit,
    onPickSafOutputTree: () -> Unit,
    onClearSafOutputTree: () -> Unit,
    onExecuteSplitIso: (maxPartBytes: Long) -> Unit,
    onExecuteJoinIso: () -> Unit,
    onExecuteBigFile666: (split: Boolean, maxPartBytes: Long) -> Unit,
    onValidateSequence: () -> Unit,
    onSyncRenameSequence: (newStem: String) -> Unit,
    onInspectOutputFile: (File) -> Unit,
    onShareOutputFile: (File, Boolean) -> Unit,
    contentBottomPadding: Dp = 104.dp,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    var partPreset by rememberSaveable { mutableIntStateOf(SPLIT_PRESET_FAT32_4G) }
    var customPartMbText by rememberSaveable { mutableStateOf("1024") }
    var showPartSizeOptions by rememberSaveable { mutableStateOf(false) }
    var split666SubMode by rememberSaveable { mutableStateOf(true) }
    var syncRenameStem by rememberSaveable { mutableStateOf("") }

    val customPartMb = customPartMbText.trim().toLongOrNull()?.coerceAtLeast(1L)
    val selectedPartSizeBytes = when (partPreset) {
        SPLIT_PRESET_1G -> 1024L * ONE_MIB_BYTES
        SPLIT_PRESET_512M -> 512L * ONE_MIB_BYTES
        SPLIT_PRESET_CUSTOM -> (customPartMb ?: 1024L) * ONE_MIB_BYTES
        else -> FAT32_ISO_SPLIT_SIZE
    }
    val partSizeValid = partPreset != SPLIT_PRESET_CUSTOM || customPartMb != null

    LaunchedEffect(session.splitPickedFile) {
        val f = session.splitPickedFile
        if (f != null) {
            if (IsoToolsController.isBigFile666PartName(f.name)) {
                split666SubMode = false
            }
            syncRenameStem = IsoToolsController.stripIsoSuffix(f.name)
        }
    }

    val effectiveOutputDir = session.splitPickedOutputDir ?: defaultOutputDir
    val mode = session.activeSplitMode

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = MdSpacing.md,
            top = MdSpacing.xs,
            end = MdSpacing.md,
            bottom = contentBottomPadding,
        ),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        // Seletor 2x2 conectado — zero truncamento em 360dp nos 3 idiomas
        item(key = "iso_split_mode_selector") {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    TonalToggleButton(
                        checked = mode == IsoSplitMode.SPLIT_ISO,
                        onCheckedChange = { if (it) onSelectMode(IsoSplitMode.SPLIT_ISO) },
                        shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_split_mode_split), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TonalToggleButton(
                        checked = mode == IsoSplitMode.JOIN_ISO,
                        onCheckedChange = { if (it) onSelectMode(IsoSplitMode.JOIN_ISO) },
                        shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_split_mode_join), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    TonalToggleButton(
                        checked = mode == IsoSplitMode.BIG_FILES_666,
                        onCheckedChange = { if (it) onSelectMode(IsoSplitMode.BIG_FILES_666) },
                        shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_split_mode_big666), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TonalToggleButton(
                        checked = mode == IsoSplitMode.VALIDATE_SEQUENCE,
                        onCheckedChange = { if (it) onSelectMode(IsoSplitMode.VALIDATE_SEQUENCE) },
                        shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_split_mode_validate), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        item(key = "iso_split_main_card") {
            Surface(
                shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                color = CellDroidCardTokens.cardFill(),
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = CellDroidCardTokens.cardBorder(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    AnimatedContent(
                        targetState = mode,
                        transitionSpec = { PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme) },
                        label = "isoSplitHeader",
                    ) { target ->
                        Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                            ExpressiveIconContainer(
                                icon = when (target) {
                                    IsoSplitMode.SPLIT_ISO -> Icons.Rounded.ContentCut
                                    IsoSplitMode.JOIN_ISO -> Icons.AutoMirrored.Rounded.MergeType
                                    IsoSplitMode.BIG_FILES_666 -> Icons.Rounded.ContentCut
                                    IsoSplitMode.VALIDATE_SEQUENCE -> Icons.Rounded.VerifiedUser
                                },
                                animated = true,
                            )
                            Text(
                                text = stringResource(
                                    when (target) {
                                        IsoSplitMode.SPLIT_ISO -> R.string.iso_split_title
                                        IsoSplitMode.JOIN_ISO -> R.string.iso_join_title
                                        IsoSplitMode.BIG_FILES_666 -> R.string.iso_big666_title
                                        IsoSplitMode.VALIDATE_SEQUENCE -> R.string.iso_seq_validate_title
                                    },
                                ),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = when (target) {
                                    IsoSplitMode.SPLIT_ISO -> stringResource(
                                        R.string.iso_split_hint,
                                        formatByteSize(selectedPartSizeBytes),
                                    )
                                    IsoSplitMode.JOIN_ISO -> stringResource(R.string.iso_join_hint)
                                    IsoSplitMode.BIG_FILES_666 -> stringResource(R.string.iso_big666_hint)
                                    IsoSplitMode.VALIDATE_SEQUENCE -> stringResource(R.string.iso_seq_validate_hint)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    // Fonte (Local ou SAF nos modos SPLIT_ISO / JOIN_ISO)
                    val supportsSaf = mode == IsoSplitMode.SPLIT_ISO || mode == IsoSplitMode.JOIN_ISO
                    if (supportsSaf && session.splitSafSourceLabel != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = buildString {
                                    append(stringResource(R.string.fat_saf_source, session.splitSafSourceLabel))
                                    if (!session.splitSafJoinTreeLabel.isNullOrBlank()) {
                                        append(" ").append(stringResource(R.string.fat_saf_folder, session.splitSafJoinTreeLabel))
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = onClearSafFile) { Text(stringResource(R.string.action_local)) }
                        }
                    } else {
                        OutlinedTextField(
                            value = session.splitPickedFile?.absolutePath.orEmpty(),
                            onValueChange = {},
                            readOnly = true,
                            label = {
                                Text(
                                    stringResource(
                                        if (mode == IsoSplitMode.JOIN_ISO || mode == IsoSplitMode.VALIDATE_SEQUENCE) {
                                            R.string.iso_split_first_part_label
                                        } else {
                                            R.string.iso_split_source_label
                                        },
                                    ),
                                )
                            },
                            trailingIcon = {
                                IconButton(onClick = onPickLocalFile) {
                                    Icon(Icons.Rounded.FolderOpen, contentDescription = stringResource(R.string.action_pick_file))
                                }
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (supportsSaf) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            OutlinedButton(
                                onClick = onPickSafFile,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(stringResource(R.string.fat_source_saf), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (mode == IsoSplitMode.JOIN_ISO) {
                                OutlinedButton(
                                    onClick = onPickSafJoinTree,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(stringResource(R.string.fat_parts_saf), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }

                    if (mode == IsoSplitMode.BIG_FILES_666) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            TonalToggleButton(
                                checked = split666SubMode,
                                onCheckedChange = { if (it) split666SubMode = true },
                                shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                                colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(stringResource(R.string.iso_big666_split), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            TonalToggleButton(
                                checked = !split666SubMode,
                                onCheckedChange = { if (it) split666SubMode = false },
                                shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                                colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(stringResource(R.string.iso_big666_join), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }

                    // Tamanho das partes quando dividindo
                    val showPartSizer = mode == IsoSplitMode.SPLIT_ISO || (mode == IsoSplitMode.BIG_FILES_666 && split666SubMode)
                    AnimatedVisibility(
                        visible = showPartSizer,
                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                            TextButton(
                                onClick = { showPartSizeOptions = !showPartSizeOptions },
                                shapes = ButtonDefaults.shapes(),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = if (showPartSizeOptions) {
                                        "${stringResource(R.string.fat_part_size_label)} ▲"
                                    } else {
                                        "${stringResource(R.string.fat_part_size_label)} (${formatByteSize(selectedPartSizeBytes)}) ▼"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                            AnimatedVisibility(
                                visible = showPartSizeOptions,
                                enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        FilterChip(
                                            selected = partPreset == SPLIT_PRESET_FAT32_4G,
                                            onClick = { partPreset = SPLIT_PRESET_FAT32_4G },
                                            label = { Text(stringResource(R.string.fat_preset_4g)) },
                                        )
                                        FilterChip(
                                            selected = partPreset == SPLIT_PRESET_1G,
                                            onClick = { partPreset = SPLIT_PRESET_1G },
                                            label = { Text(stringResource(R.string.fat_preset_1g)) },
                                        )
                                        FilterChip(
                                            selected = partPreset == SPLIT_PRESET_512M,
                                            onClick = { partPreset = SPLIT_PRESET_512M },
                                            label = { Text(stringResource(R.string.fat_preset_512m)) },
                                        )
                                        FilterChip(
                                            selected = partPreset == SPLIT_PRESET_CUSTOM,
                                            onClick = { partPreset = SPLIT_PRESET_CUSTOM },
                                            label = { Text(stringResource(R.string.fat_preset_custom)) },
                                        )
                                    }
                                    if (partPreset == SPLIT_PRESET_CUSTOM) {
                                        OutlinedTextField(
                                            value = customPartMbText,
                                            onValueChange = { customPartMbText = it.filter { ch -> ch.isDigit() }.take(6) },
                                            label = { Text(stringResource(R.string.fat_custom_mb_label)) },
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                            isError = !partSizeValid,
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Pasta de destino (exceto VALIDATE_SEQUENCE)
                    if (mode != IsoSplitMode.VALIDATE_SEQUENCE) {
                        if (supportsSaf && session.splitSafOutTreeLabel != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "SAF: ${session.splitSafOutTreeLabel}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = onClearSafOutputTree) {
                                    Text(stringResource(R.string.action_local))
                                }
                            }
                        } else {
                            OutlinedTextField(
                                value = effectiveOutputDir,
                                onValueChange = {},
                                readOnly = true,
                                label = { Text(stringResource(R.string.fat_output_dir)) },
                                trailingIcon = {
                                    IconButton(onClick = onPickLocalOutputDir) {
                                        Icon(Icons.Rounded.FolderOpen, contentDescription = stringResource(R.string.action_pick_folder))
                                    }
                                },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (supportsSaf) {
                                OutlinedButton(
                                    onClick = onPickSafOutputTree,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(stringResource(R.string.iso_pick_saf_output))
                                }
                            }
                        }
                    }

                    when (mode) {
                        IsoSplitMode.SPLIT_ISO -> {
                            val canRun = (session.splitPickedFile != null || session.splitSafSourceUri != null) && partSizeValid
                            Button(
                                onClick = { onExecuteSplitIso(selectedPartSizeBytes) },
                                enabled = canRun,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(stringResource(R.string.iso_split_execute_cta))
                            }
                        }

                        IsoSplitMode.JOIN_ISO -> {
                            val canRun = session.splitPickedFile != null || session.splitSafSourceUri != null
                            Button(
                                onClick = onExecuteJoinIso,
                                enabled = canRun,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(stringResource(R.string.iso_join_execute_cta))
                            }
                        }

                        IsoSplitMode.BIG_FILES_666 -> {
                            Button(
                                onClick = { onExecuteBigFile666(split666SubMode, selectedPartSizeBytes) },
                                enabled = session.splitPickedFile != null && (!split666SubMode || partSizeValid),
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(
                                    stringResource(
                                        if (split666SubMode) R.string.iso_split_execute_cta else R.string.iso_join_execute_cta,
                                    ),
                                )
                            }
                        }

                        IsoSplitMode.VALIDATE_SEQUENCE -> {
                            FilledTonalButton(
                                onClick = onValidateSequence,
                                enabled = session.splitPickedFile != null,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Icon(Icons.Rounded.VerifiedUser, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.iso_seq_validate_cta))
                            }

                            session.sequenceValidation?.let { seq ->
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = if (seq.isValid) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = if (seq.isValid) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                    )
                                    Text(
                                        text = if (seq.isValid) {
                                            stringResource(R.string.iso_seq_valid_status, seq.parts.size, formatByteSize(seq.totalBytes))
                                        } else {
                                            seq.errorDetail ?: stringResource(R.string.iso_seq_invalid_status)
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (seq.isValid) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                    )
                                }
                                seq.parts.take(20).forEach { part ->
                                    Text(
                                        text = "${part.name} · ${formatByteSize(part.length())}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                            OutlinedTextField(
                                value = syncRenameStem,
                                onValueChange = { syncRenameStem = it },
                                label = { Text(stringResource(R.string.iso_seq_rename_label)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(
                                onClick = { onSyncRenameSequence(syncRenameStem) },
                                enabled = session.splitPickedFile != null && syncRenameStem.isNotBlank(),
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Icon(Icons.Rounded.DriveFileRenameOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.iso_seq_rename_cta))
                            }
                        }
                    }
                }
            }
        }

        session.lastSplitSummary?.let { summary ->
            item(key = "iso_split_summary") {
                IsoOperationSummaryCard(
                    outcome = summary,
                    onInspect = summary.primaryFile?.let { { f -> onInspectOutputFile(f) } },
                    onShare = summary.primaryFile?.let { { f, isPkg -> onShareOutputFile(f, isPkg) } },
                )
            }
        }
    }
}
