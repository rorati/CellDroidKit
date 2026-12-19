package dev.celldroid.kit.ui.screens.isotools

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.material.icons.rounded.WarningAmber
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
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TonalToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.celldroid.isokit.IrdHeaderMode
import dev.celldroid.isokit.IsoBuildOptions
import dev.celldroid.kit.R
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.irdHeaderModeLabelRes
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun IsoCreateTabScreen(
    session: IsoToolsSessionState,
    defaultOutputDir: String,
    onSelectMode: (IsoCreateMode) -> Unit,
    // Folder -> ISO (#17, #19–#24, #27)
    onPickSourceFolder: () -> Unit,
    onLoadSourceFolderPath: (String) -> Unit,
    onPickLocalOutputDir: () -> Unit,
    onPickSafOutputTree: () -> Unit,
    onClearSafOutputTree: () -> Unit,
    onBuildFromFolder: (
        sourceDir: File,
        outputFileName: String,
        options: IsoBuildOptions,
        splitFat32: Boolean,
        sanitizeWebman: Boolean,
        allowExtendedAscii: Boolean,
    ) -> Unit,
    // Tree -> ISO (#18)
    onPickTreeFile: () -> Unit,
    onPickTreeFolder: () -> Unit,
    onAddGeneratedLicToTree: (String) -> Unit,
    onUpdateTreeItemPath: (id: String, newPath: String) -> Unit,
    onRemoveTreeItem: (String) -> Unit,
    onClearTreeItems: () -> Unit,
    onBuildFromTree: (outputFileName: String, splitFat32: Boolean, volumeId: String?) -> Unit,
    // IRD 1:1 & Generate (#25, #26)
    onPickIrdRebuildFolder: () -> Unit,
    onPickIrdFile: () -> Unit,
    onRebuildWithIrd: (IrdHeaderMode) -> Unit,
    onPickGenIrdIso: () -> Unit,
    onGenerateIrd: (gameNameOverride: String?) -> Unit,
    // Batch Queue (#28)
    onPickBatchFolder: () -> Unit,
    onRemoveBatchFolder: (File) -> Unit,
    onClearBatchFolders: () -> Unit,
    onRunBatchBuild: (splitFat32: Boolean, options: IsoBuildOptions, sanitizeNames: Boolean) -> Unit,
    // Resultados
    onInspectOutputFile: (File) -> Unit,
    onShareOutputFile: (File, Boolean) -> Unit,
    contentBottomPadding: Dp = 104.dp,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    var folderPathText by rememberSaveable { mutableStateOf("") }
    var outputFileName by rememberSaveable { mutableStateOf("disc.iso") }
    var splitFat32 by rememberSaveable { mutableStateOf(false) }
    var omitUpdateDir by rememberSaveable { mutableStateOf(true) }
    var sanitizeForWebman by rememberSaveable { mutableStateOf(true) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var volumeIdOverride by rememberSaveable { mutableStateOf("") }
    var join666Files by rememberSaveable { mutableStateOf(true) }
    var generateSfbIfMissing by rememberSaveable { mutableStateOf(true) }
    var generateLicIfMissing by rememberSaveable { mutableStateOf(false) }
    var allowExtendedAscii by rememberSaveable { mutableStateOf(false) }

    // Tree mode state
    var treeOutputName by rememberSaveable { mutableStateOf("custom_tree.iso") }
    var treeLicTitleId by rememberSaveable { mutableStateOf("BLUS00001") }

    // IRD mode state
    var isIrdGenerateSubMode by rememberSaveable { mutableStateOf(false) }
    var irdHeaderMode by rememberSaveable { mutableStateOf(IrdHeaderMode.PLAIN) }
    var irdGameNameOverride by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(session.createFolderSource, session.createFolderValidation) {
        val folder = session.createFolderSource
        if (folder != null) {
            folderPathText = folder.absolutePath
            val sfo = session.createFolderValidation?.sfo
            val suggestedStem = if (sfo != null && !sfo.title.isNullOrBlank()) {
                val tid = sfo.titleId?.takeIf { it.isNotBlank() }?.let { " [$it]" }.orEmpty()
                "${sfo.title}$tid"
            } else {
                folder.name
            }
            outputFileName = "$suggestedStem.iso"
        }
    }

    val effectiveOutputDir = session.createLocalOutputDir ?: defaultOutputDir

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
        // Seletor 2x2 sem truncamento em 360dp (en / pt-BR / es)
        item(key = "iso_create_mode_grid") {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    TonalToggleButton(
                        checked = session.activeCreateMode == IsoCreateMode.FOLDER,
                        onCheckedChange = { if (it) onSelectMode(IsoCreateMode.FOLDER) },
                        shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_create_mode_folder), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TonalToggleButton(
                        checked = session.activeCreateMode == IsoCreateMode.TREE,
                        onCheckedChange = { if (it) onSelectMode(IsoCreateMode.TREE) },
                        shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_create_mode_tree), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    TonalToggleButton(
                        checked = session.activeCreateMode == IsoCreateMode.IRD,
                        onCheckedChange = { if (it) onSelectMode(IsoCreateMode.IRD) },
                        shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_create_mode_ird), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TonalToggleButton(
                        checked = session.activeCreateMode == IsoCreateMode.BATCH,
                        onCheckedChange = { if (it) onSelectMode(IsoCreateMode.BATCH) },
                        shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_create_mode_batch), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        when (session.activeCreateMode) {
            IsoCreateMode.FOLDER -> {
                item(key = "iso_create_folder_source_card") {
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
                                text = stringResource(R.string.packer_source),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            OutlinedTextField(
                                value = folderPathText,
                                onValueChange = { folderPathText = it },
                                label = { Text(stringResource(R.string.packer_path)) },
                                leadingIcon = { Icon(Icons.Rounded.Folder, contentDescription = null) },
                                maxLines = 2,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                            ) {
                                FilledTonalButton(
                                    onClick = onPickSourceFolder,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.action_pick_folder), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                OutlinedButton(
                                    onClick = { if (folderPathText.isNotBlank()) onLoadSourceFolderPath(folderPathText.trim()) },
                                    enabled = folderPathText.isNotBlank(),
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(stringResource(R.string.packer_analyze), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }

                            session.createFolderValidation?.let { valRes ->
                                val okColor = if (valRes.isValid) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                ) {
                                    Icon(
                                        imageVector = if (valRes.isValid) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = okColor,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = "${stringResource(R.string.file_count, valRes.fileCount)} · ${formatByteSize(valRes.totalDataBytes)}",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = okColor,
                                    )
                                }
                                valRes.sfo?.let { sfo ->
                                    Text(
                                        text = "${sfo.title.orEmpty()} (${sfo.titleId.orEmpty()})",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                                session.createFolderPresence?.let { pres ->
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        IsoPresenceStatusPill(label = "DISC.SFB", present = pres.hasSfb)
                                        IsoPresenceStatusPill(label = "LIC.DAT", present = pres.hasLicDat)
                                        IsoPresenceStatusPill(label = stringResource(R.string.iso_badge_update_folder), present = pres.hasUpdateDir)
                                    }
                                }
                                valRes.errors.forEach { err ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                        Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
                                        Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                    }
                                }
                                valRes.warnings.forEach { warn ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                        Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary, modifier = Modifier.size(16.dp))
                                        Text(warn, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "iso_create_folder_options_card") {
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
                                text = stringResource(R.string.iso_create_step_output),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                FilterChip(
                                    selected = !splitFat32,
                                    onClick = { splitFat32 = false },
                                    label = { Text(stringResource(R.string.iso_output_single)) },
                                )
                                FilterChip(
                                    selected = splitFat32,
                                    onClick = { splitFat32 = true },
                                    label = { Text(stringResource(R.string.iso_output_split_fat32)) },
                                )
                            }

                            if (session.createSafTreeLabel != null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = stringResource(R.string.saf_destination, session.createSafTreeLabel),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = onClearSafOutputTree) {
                                        Text(stringResource(R.string.action_local))
                                    }
                                }
                            } else {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    Text(
                                        text = effectiveOutputDir,
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    OutlinedButton(onClick = onPickLocalOutputDir, shapes = ButtonDefaults.shapes()) {
                                        Text(stringResource(R.string.folder))
                                    }
                                }
                            }

                            OutlinedButton(
                                onClick = onPickSafOutputTree,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.action_pick_usb))
                            }

                            OutlinedTextField(
                                value = outputFileName,
                                onValueChange = { outputFileName = it },
                                label = { Text(stringResource(R.string.iso_output_name_label)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            // Opções essenciais visíveis (#21, #27)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = stringResource(R.string.iso_opt_omit_update),
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(checked = omitUpdateDir, onCheckedChange = { omitUpdateDir = it })
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = stringResource(R.string.iso_opt_sanitize_webman),
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(checked = sanitizeForWebman, onCheckedChange = { sanitizeForWebman = it })
                            }

                            TextButton(
                                onClick = { showAdvanced = !showAdvanced },
                                shapes = ButtonDefaults.shapes(),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = if (showAdvanced) {
                                        "${stringResource(R.string.pkg_advanced_options)} ▲"
                                    } else {
                                        "${stringResource(R.string.pkg_advanced_options)} ▼"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }

                            AnimatedVisibility(
                                visible = showAdvanced,
                                enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                                    OutlinedTextField(
                                        value = volumeIdOverride,
                                        onValueChange = { volumeIdOverride = it.take(32) },
                                        label = { Text(stringResource(R.string.iso_opt_volume_id)) },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = stringResource(R.string.iso_opt_join_666),
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Switch(checked = join666Files, onCheckedChange = { join666Files = it })
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = stringResource(R.string.iso_opt_gen_sfb),
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Switch(checked = generateSfbIfMissing, onCheckedChange = { generateSfbIfMissing = it })
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = stringResource(R.string.iso_opt_gen_lic),
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Switch(checked = generateLicIfMissing, onCheckedChange = { generateLicIfMissing = it })
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = stringResource(R.string.iso_opt_extended_ascii),
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Switch(checked = allowExtendedAscii, onCheckedChange = { allowExtendedAscii = it })
                                    }
                                }
                            }

                            val canBuild = folderPathText.isNotBlank() &&
                                outputFileName.isNotBlank() &&
                                (session.createFolderValidation?.isValid != false)

                            Button(
                                onClick = {
                                    onBuildFromFolder(
                                        File(folderPathText.trim()),
                                        outputFileName.trim(),
                                        IsoBuildOptions(
                                            omitUpdateDir = omitUpdateDir,
                                            joinSplit666Files = join666Files,
                                            generateMinimalSfbIfMissing = generateSfbIfMissing,
                                            generateLicDatIfMissing = generateLicIfMissing,
                                            volumeIdOverride = volumeIdOverride.trim().takeIf { it.isNotEmpty() },
                                        ),
                                        splitFat32,
                                        sanitizeForWebman,
                                        allowExtendedAscii,
                                    )
                                },
                                enabled = canBuild,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Icon(Icons.Rounded.Album, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.iso_build_start_cta))
                            }
                        }
                    }
                }
            }

            IsoCreateMode.TREE -> {
                item(key = "iso_create_tree_card") {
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
                                text = stringResource(R.string.iso_tree_card_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = stringResource(R.string.iso_tree_card_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                FilledTonalButton(
                                    onClick = onPickTreeFile,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.action_pick_file), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                OutlinedButton(
                                    onClick = onPickTreeFolder,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.action_pick_folder), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                OutlinedTextField(
                                    value = treeLicTitleId,
                                    onValueChange = { treeLicTitleId = it.uppercase().take(10) },
                                    label = { Text(stringResource(R.string.title_id)) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedButton(
                                    onClick = { onAddGeneratedLicToTree(treeLicTitleId) },
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("+ LIC.DAT")
                                }
                            }

                            if (session.treeDraftItems.isNotEmpty()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "${stringResource(R.string.file_count, session.treeDraftItems.size)} · " +
                                            formatByteSize(session.treeDraftItems.sumOf { it.sizeBytes }),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    TextButton(onClick = onClearTreeItems) {
                                        Text(stringResource(R.string.action_clear))
                                    }
                                }

                                session.treeDraftItems.take(30).forEach { item ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        OutlinedTextField(
                                            value = item.isoPath,
                                            onValueChange = { onUpdateTreeItemPath(item.id, it) },
                                            label = { Text(item.localFile?.name ?: "LIC.DAT (64 KB)") },
                                            singleLine = true,
                                            modifier = Modifier.weight(1f),
                                        )
                                        IconButton(onClick = { onRemoveTreeItem(item.id) }) {
                                            Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.action_remove))
                                        }
                                    }
                                }
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                            OutlinedTextField(
                                value = treeOutputName,
                                onValueChange = { treeOutputName = it },
                                label = { Text(stringResource(R.string.iso_output_name_label)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = volumeIdOverride,
                                onValueChange = { volumeIdOverride = it.take(32) },
                                label = { Text(stringResource(R.string.iso_opt_volume_id)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(stringResource(R.string.iso_output_split_fat32), style = MaterialTheme.typography.bodyMedium)
                                Switch(checked = splitFat32, onCheckedChange = { splitFat32 = it })
                            }

                            Button(
                                onClick = {
                                    onBuildFromTree(
                                        treeOutputName.trim(),
                                        splitFat32,
                                        volumeIdOverride.trim().takeIf { it.isNotEmpty() },
                                    )
                                },
                                enabled = session.treeDraftItems.isNotEmpty() && treeOutputName.isNotBlank(),
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(stringResource(R.string.iso_build_start_cta))
                            }
                        }
                    }
                }
            }

            IsoCreateMode.IRD -> {
                item(key = "iso_create_ird_card") {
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
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                TonalToggleButton(
                                    checked = !isIrdGenerateSubMode,
                                    onCheckedChange = { if (it) isIrdGenerateSubMode = false },
                                    shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                    modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(stringResource(R.string.iso_ird_tab_rebuild), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                TonalToggleButton(
                                    checked = isIrdGenerateSubMode,
                                    onCheckedChange = { if (it) isIrdGenerateSubMode = true },
                                    shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                    modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(stringResource(R.string.iso_ird_tab_generate), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }

                            if (!isIrdGenerateSubMode) {
                                Text(
                                    text = stringResource(R.string.iso_ird_rebuild_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FilledTonalButton(
                                    onClick = onPickIrdRebuildFolder,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = session.createIrdSourceFolder?.name ?: stringResource(R.string.action_pick_folder),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                OutlinedButton(
                                    onClick = onPickIrdFile,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(
                                        text = session.createIrdFile?.name ?: stringResource(R.string.pick_ird),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }

                                session.createIrdDescriptor?.let { ird ->
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainer,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(modifier = Modifier.padding(MdSpacing.sm), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = "${ird.gameName} (${ird.gameId})",
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            Text(
                                                text = "IRD v${ird.version} · ${ird.fileHashes.size} files · CRC=${if (ird.crcValid) "OK" else "!"}",
                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                }

                                Text(
                                    text = stringResource(R.string.iso_ird_header_mode_label),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                    IrdHeaderMode.entries.forEach { mode ->
                                        FilterChip(
                                            selected = irdHeaderMode == mode,
                                            onClick = { irdHeaderMode = mode },
                                            label = { Text(stringResource(irdHeaderModeLabelRes(mode))) },
                                        )
                                    }
                                }

                                Button(
                                    onClick = { onRebuildWithIrd(irdHeaderMode) },
                                    enabled = session.createIrdSourceFolder != null && session.createIrdDescriptor != null,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(stringResource(R.string.iso_ird_rebuild_cta))
                                }
                            } else {
                                Text(
                                    text = stringResource(R.string.iso_ird_generate_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FilledTonalButton(
                                    onClick = onPickGenIrdIso,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Icon(Icons.Rounded.Album, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = session.createGenIrdSourceIso?.name ?: stringResource(R.string.pick_iso_image),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                OutlinedTextField(
                                    value = irdGameNameOverride,
                                    onValueChange = { irdGameNameOverride = it },
                                    label = { Text(stringResource(R.string.iso_ird_game_name_optional)) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Button(
                                    onClick = { onGenerateIrd(irdGameNameOverride.trim().takeIf { it.isNotEmpty() }) },
                                    enabled = session.createGenIrdSourceIso != null,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(stringResource(R.string.iso_ird_generate_cta))
                                }
                            }
                        }
                    }
                }
            }

            IsoCreateMode.BATCH -> {
                item(key = "iso_create_batch_card") {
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
                                text = stringResource(R.string.iso_batch_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = stringResource(R.string.iso_batch_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                FilledTonalButton(
                                    onClick = onPickBatchFolder,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.action_pick_folder), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (session.batchFolders.isNotEmpty()) {
                                    OutlinedButton(
                                        onClick = onClearBatchFolders,
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Text(stringResource(R.string.action_clear))
                                    }
                                }
                            }

                            session.batchFolders.forEach { dir ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = dir.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    IconButton(onClick = { onRemoveBatchFolder(dir) }) {
                                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_remove))
                                    }
                                }
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(stringResource(R.string.iso_output_split_fat32), style = MaterialTheme.typography.bodyMedium)
                                Switch(checked = splitFat32, onCheckedChange = { splitFat32 = it })
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(stringResource(R.string.iso_opt_omit_update), style = MaterialTheme.typography.bodyMedium)
                                Switch(checked = omitUpdateDir, onCheckedChange = { omitUpdateDir = it })
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(stringResource(R.string.iso_opt_sanitize_webman), style = MaterialTheme.typography.bodyMedium)
                                Switch(checked = sanitizeForWebman, onCheckedChange = { sanitizeForWebman = it })
                            }

                            Button(
                                onClick = {
                                    onRunBatchBuild(
                                        splitFat32,
                                        IsoBuildOptions(
                                            omitUpdateDir = omitUpdateDir,
                                            joinSplit666Files = join666Files,
                                            generateMinimalSfbIfMissing = generateSfbIfMissing,
                                            generateLicDatIfMissing = generateLicIfMissing,
                                        ),
                                        sanitizeForWebman,
                                    )
                                },
                                enabled = session.batchFolders.isNotEmpty(),
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(stringResource(R.string.iso_batch_run_cta, session.batchFolders.size))
                            }

                            if (session.batchResults.isNotEmpty()) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                session.batchResults.forEach { item ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        Icon(
                                            imageVector = if (item.succeeded) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                            contentDescription = null,
                                            tint = if (item.succeeded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(item.request.sourceDir.name, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                                            Text(
                                                text = item.result?.let { formatByteSize(it.totalSize) } ?: item.errorMessage.orEmpty(),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (item.succeeded) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                                            )
                                        }
                                        val builtFile = item.result?.outputFiles?.firstOrNull()
                                        if (builtFile != null) {
                                            TextButton(onClick = { onInspectOutputFile(builtFile) }) {
                                                Text(stringResource(R.string.packer_inspect_result))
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

        session.lastCreateSummary?.let { outcome ->
            item(key = "iso_create_summary_card") {
                IsoOperationSummaryCard(
                    outcome = outcome,
                    onInspect = onInspectOutputFile,
                    onShare = onShareOutputFile,
                )
            }
        }
    }
}

@Composable
private fun IsoPresenceStatusPill(
    label: String,
    present: Boolean,
) {
    val scheme = MaterialTheme.colorScheme
    val container = if (present) scheme.primaryContainer else scheme.surfaceContainerHigh
    val content = if (present) scheme.onPrimaryContainer else scheme.onSurfaceVariant
    val stateLabel = stringResource(if (present) R.string.iso_status_present else R.string.iso_status_missing)
    Surface(
        shape = RoundedCornerShape(50),
        color = container,
        contentColor = content,
        modifier = Modifier.semantics(mergeDescendants = true) { stateDescription = stateLabel },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = if (present) Icons.Rounded.CheckCircle else Icons.Rounded.RemoveCircleOutline,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
