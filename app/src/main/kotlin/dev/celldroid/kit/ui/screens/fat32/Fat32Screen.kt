package dev.celldroid.kit.ui.screens.fat32

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.snap
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MergeType
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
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
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.kit.R
import dev.celldroid.kit.data.RealPkgWorkspaceRepository
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File

private const val PRESET_FAT32_4G = 0
private const val PRESET_1G = 1
private const val PRESET_512M = 2
private const val PRESET_CUSTOM = 3
private const val ONE_MIB = 1024L * 1024L

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun Fat32Screen(
    defaultOutputDir: String,
    pickedFilePath: String?,
    pickedOutputDirPath: String?,
    onPickFile: () -> Unit,
    onPickOutputDir: () -> Unit,
    onExecuteFat32: (isSplit: Boolean, sourceFile: File, outputTarget: File, partSizeBytes: Long, deleteSourceAfter: Boolean) -> Unit,
    safSourceLabel: String? = null,
    safJoinTreeLabel: String? = null,
    safOutputTreeLabel: String? = null,
    onPickSafFile: () -> Unit = {},
    onClearSafFile: () -> Unit = {},
    onPickSafJoinTree: () -> Unit = {},
    onPickSafOutputTree: () -> Unit = {},
    onClearSafOutputTree: () -> Unit = {},
    onExecuteFat32Saf: (isSplit: Boolean, localInput: File?, partSizeBytes: Long) -> Unit = { _, _, _ -> },
    lastSplitParts: List<File> = emptyList(),
    lastJoinedFile: File? = null,
    lastSafDescription: String? = null,
    onInspectOutputFile: (File) -> Unit = {},
    contentBottomPadding: Dp = 104.dp,
    modifier: Modifier = Modifier,
) {
    var isSplitMode by rememberSaveable { mutableStateOf(true) }
    var inputPath by rememberSaveable { mutableStateOf("") }
    var outputDir by rememberSaveable { mutableStateOf(defaultOutputDir) }
    var userEditedOutputDir by rememberSaveable { mutableStateOf(false) }
    var partPreset by rememberSaveable { mutableIntStateOf(PRESET_FAT32_4G) }
    var customPartMbText by rememberSaveable { mutableStateOf("1024") }
    var deleteSourceAfter by rememberSaveable { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }

    val customPartMb = customPartMbText.trim().toLongOrNull()?.coerceAtLeast(1L)
    val selectedPartSizeBytes = when (partPreset) {
        PRESET_1G -> 1024L * ONE_MIB
        PRESET_512M -> 512L * ONE_MIB
        PRESET_CUSTOM -> (customPartMb ?: 1024L) * ONE_MIB
        else -> PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE
    }
    val partSizeValid = partPreset != PRESET_CUSTOM || customPartMb != null

    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    LaunchedEffect(defaultOutputDir) {
        if (!userEditedOutputDir && pickedOutputDirPath.isNullOrBlank()) {
            outputDir = defaultOutputDir
        }
    }

    LaunchedEffect(pickedFilePath) {
        if (!pickedFilePath.isNullOrBlank()) {
            inputPath = pickedFilePath
            isSplitMode = !StorageAccessManager.isSplitPartName(File(pickedFilePath).name)
        }
    }

    LaunchedEffect(safSourceLabel) {
        if (!safSourceLabel.isNullOrBlank()) {
            isSplitMode = !StorageAccessManager.isSplitPartName(safSourceLabel)
        }
    }

    LaunchedEffect(pickedOutputDirPath) {
        if (!pickedOutputDirPath.isNullOrBlank()) {
            outputDir = pickedOutputDirPath
            userEditedOutputDir = true
        }
    }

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
        item(key = "fat32_mode_toggle") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                TonalToggleButton(
                    checked = isSplitMode,
                    onCheckedChange = { if (it) isSplitMode = true },
                    shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Text(stringResource(R.string.fat_split), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                TonalToggleButton(
                    checked = !isSplitMode,
                    onCheckedChange = { if (it) isSplitMode = false },
                    shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Text(stringResource(R.string.fat_join), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        item(key = "fat32_main_card") {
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
                        targetState = isSplitMode,
                        transitionSpec = {
                            PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme)
                        },
                        label = "fat32ModeHeader",
                    ) { split ->
                        Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                            ExpressiveIconContainer(
                                icon = if (split) Icons.Rounded.ContentCut else Icons.AutoMirrored.Rounded.MergeType,
                                animated = true,
                            )
                            Text(
                                text = if (split) {
                                    stringResource(R.string.fat_split_title)
                                } else {
                                    stringResource(R.string.fat_join_title)
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = if (split) {
                                    stringResource(R.string.fat_split_hint, formatByteSize(selectedPartSizeBytes), selectedPartSizeBytes)
                                } else {
                                    stringResource(R.string.fat_join_hint)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (safSourceLabel != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = buildString {
                                    append(stringResource(R.string.fat_saf_source, safSourceLabel))
                                    if (!safJoinTreeLabel.isNullOrBlank()) append(" ").append(stringResource(R.string.fat_saf_folder, safJoinTreeLabel))
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = onClearSafFile) { Text(stringResource(R.string.action_local)) }
                        }
                    } else {
                        OutlinedTextField(
                            value = inputPath,
                            onValueChange = { inputPath = it },
                            label = { Text(if (isSplitMode) stringResource(R.string.fat_source) else stringResource(R.string.fat_first)) },
                            trailingIcon = {
                                IconButton(onClick = onPickFile) {
                                    Icon(Icons.Rounded.FolderOpen, contentDescription = stringResource(R.string.action_pick_file))
                                }
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        OutlinedButton(
                            onClick = onPickSafFile,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.fat_source_saf), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        AnimatedVisibility(
                            visible = !isSplitMode,
                            enter = if (reducedMotion) {
                                fadeIn(snap())
                            } else {
                                fadeIn(motionScheme.fastEffectsSpec()) + expandHorizontally(PkgStudioMotion.pagerSnapSpec())
                            },
                            exit = if (reducedMotion) {
                                fadeOut(snap())
                            } else {
                                fadeOut(motionScheme.fastEffectsSpec()) + shrinkHorizontally(PkgStudioMotion.pagerSnapSpec())
                            },
                        ) {
                            OutlinedButton(
                                onClick = onPickSafJoinTree,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(stringResource(R.string.fat_parts_saf), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }

                    AnimatedVisibility(
                        visible = isSplitMode,
                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                            TextButton(
                                onClick = { showAdvanced = !showAdvanced },
                                shapes = ButtonDefaults.shapes(),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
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
                                Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                    Text(
                                        text = stringResource(R.string.fat_part_size_label),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        FilterChip(
                                            selected = partPreset == PRESET_FAT32_4G,
                                            onClick = { partPreset = PRESET_FAT32_4G },
                                            label = { Text(stringResource(R.string.fat_preset_4g)) },
                                        )
                                        FilterChip(
                                            selected = partPreset == PRESET_1G,
                                            onClick = { partPreset = PRESET_1G },
                                            label = { Text(stringResource(R.string.fat_preset_1g)) },
                                        )
                                        FilterChip(
                                            selected = partPreset == PRESET_512M,
                                            onClick = { partPreset = PRESET_512M },
                                            label = { Text(stringResource(R.string.fat_preset_512m)) },
                                        )
                                        FilterChip(
                                            selected = partPreset == PRESET_CUSTOM,
                                            onClick = { partPreset = PRESET_CUSTOM },
                                            label = { Text(stringResource(R.string.fat_preset_custom)) },
                                        )
                                    }
                                    if (partPreset == PRESET_CUSTOM) {
                                        OutlinedTextField(
                                            value = customPartMbText,
                                            onValueChange = { raw -> customPartMbText = raw.filter { it.isDigit() } },
                                            label = { Text(stringResource(R.string.fat_custom_mb_label)) },
                                            isError = !partSizeValid,
                                            singleLine = true,
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                    if (safSourceLabel == null && safOutputTreeLabel == null) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(stringResource(R.string.fat_delete_source), style = MaterialTheme.typography.bodyMedium)
                                                Text(
                                                    text = stringResource(R.string.fat_delete_source_hint),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            Switch(
                                                checked = deleteSourceAfter,
                                                onCheckedChange = { deleteSourceAfter = it },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (safOutputTreeLabel != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.fat_output_saf, safOutputTreeLabel),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = onClearSafOutputTree) { Text(stringResource(R.string.action_local)) }
                        }
                    } else {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = outputDir,
                                onValueChange = {
                                    outputDir = it
                                    userEditedOutputDir = true
                                },
                                label = { Text(stringResource(R.string.output_folder)) },
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                singleLine = false,
                                maxLines = 3,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(onClick = onPickOutputDir, shapes = ButtonDefaults.shapes()) {
                                Text(stringResource(R.string.folder))
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = onPickSafOutputTree,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.fat_pick_usb))
                    }

                    val canRun = partSizeValid && if (safSourceLabel != null || safOutputTreeLabel != null) {
                        (safSourceLabel != null || inputPath.isNotBlank()) && safOutputTreeLabel != null
                    } else {
                        inputPath.isNotBlank()
                    }
                    if (safSourceLabel != null && safOutputTreeLabel == null) {
                        Text(
                            text = stringResource(R.string.fat_saf_required),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Button(
                        onClick = {
                            if (safSourceLabel != null || safOutputTreeLabel != null) {
                                val localSrc = if (safSourceLabel == null) inputPath.trim().takeIf { it.isNotEmpty() }?.let(::File) else null
                                onExecuteFat32Saf(isSplitMode, localSrc, selectedPartSizeBytes)
                            } else {
                                val src = File(inputPath.trim())
                                val outBaseDir = File(outputDir.trim().ifEmpty { defaultOutputDir })
                                val target = if (isSplitMode) {
                                    File(outBaseDir, src.name)
                                } else {
                                    File(outBaseDir, RealPkgWorkspaceRepository.defaultJoinDestination(src).name)
                                }
                                onExecuteFat32(
                                    isSplitMode,
                                    src,
                                    target,
                                    selectedPartSizeBytes,
                                    isSplitMode && deleteSourceAfter,
                                )
                            }
                        },
                        enabled = canRun,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (isSplitMode) stringResource(R.string.fat_start_split) else stringResource(R.string.fat_start_join))
                    }
                }
            }
        }

        if (lastSplitParts.isNotEmpty() || lastJoinedFile != null || !lastSafDescription.isNullOrBlank()) {
            item(key = "fat32_result_card") {
                val inspectable = lastJoinedFile ?: lastSplitParts.firstOrNull()
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = CellDroidCardTokens.cardFill(),
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    border = CellDroidCardTokens.cardBorder(accent = true),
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
                            Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.fat_result_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                                val detailText = when {
                                    lastJoinedFile != null -> stringResource(
                                        R.string.fat_result_join_body,
                                        lastJoinedFile.name,
                                        formatByteSize(lastJoinedFile.length()),
                                    )
                                    lastSplitParts.isNotEmpty() -> stringResource(
                                        R.string.fat_result_split_body,
                                        lastSplitParts.size,
                                        lastSplitParts.joinToString(", ") { it.name },
                                    )
                                    else -> lastSafDescription.orEmpty()
                                }
                                Text(
                                    text = detailText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (inspectable != null && (StorageAccessManager.isPkgName(inspectable.name) || StorageAccessManager.isSplitPartName(inspectable.name))) {
                            FilledTonalButton(
                                onClick = { onInspectOutputFile(inspectable) },
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.fat_inspect_output))
                            }
                        }
                    }
                }
            }
        }
    }
}
