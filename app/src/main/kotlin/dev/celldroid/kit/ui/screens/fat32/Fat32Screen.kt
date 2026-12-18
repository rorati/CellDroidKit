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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.MergeType
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TonalToggleButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.kit.R
import dev.celldroid.kit.data.RealPkgWorkspaceRepository
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun Fat32Screen(
    defaultOutputDir: String,
    pickedFilePath: String?,
    pickedOutputDirPath: String?,
    onBack: () -> Unit,
    onPickFile: () -> Unit,
    onPickOutputDir: () -> Unit,
    onExecuteFat32: (isSplit: Boolean, sourceFile: File, outputTarget: File, partSizeBytes: Long) -> Unit,
    safSourceLabel: String? = null,
    safJoinTreeLabel: String? = null,
    safOutputTreeLabel: String? = null,
    onPickSafFile: () -> Unit = {},
    onClearSafFile: () -> Unit = {},
    onPickSafJoinTree: () -> Unit = {},
    onPickSafOutputTree: () -> Unit = {},
    onClearSafOutputTree: () -> Unit = {},
    onExecuteFat32Saf: (isSplit: Boolean, localInput: File?, partSizeBytes: Long) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier,
) {
    var isSplitMode by rememberSaveable { mutableStateOf(true) }
    var inputPath by rememberSaveable { mutableStateOf("") }
    var outputDir by rememberSaveable { mutableStateOf(defaultOutputDir) }
    val safeSplitSize = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    LaunchedEffect(pickedFilePath) {
        if (!pickedFilePath.isNullOrBlank()) {
            inputPath = pickedFilePath
            isSplitMode = !StorageAccessManager.isSplitPartName(File(pickedFilePath).name)
        }
    }

    LaunchedEffect(pickedOutputDirPath) {
        if (!pickedOutputDirPath.isNullOrBlank()) {
            outputDir = pickedOutputDirPath
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.fat_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    TonalToggleButton(
                        checked = isSplitMode,
                        onCheckedChange = { if (it) isSplitMode = true },
                        shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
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
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.fat_join), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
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
                                )
                                Text(
                                    text = if (split) {
                                        stringResource(R.string.fat_split_hint, formatByteSize(safeSplitSize), safeSplitSize)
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
                                androidx.compose.material3.TextButton(onClick = onClearSafFile) { Text(stringResource(R.string.action_local)) }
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
                                Text(stringResource(R.string.fat_source_saf))
                            }
                            AnimatedVisibility(
                                visible = !isSplitMode,
                                enter = if (reducedMotion) {
                                    fadeIn(snap())
                                } else {
                                    fadeIn(motionScheme.fastEffectsSpec()) + expandHorizontally(motionScheme.fastSpatialSpec())
                                },
                                exit = if (reducedMotion) {
                                    fadeOut(snap())
                                } else {
                                    fadeOut(motionScheme.fastEffectsSpec()) + shrinkHorizontally(motionScheme.fastSpatialSpec())
                                },
                            ) {
                                OutlinedButton(
                                    onClick = onPickSafJoinTree,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.fat_parts_saf))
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
                                androidx.compose.material3.TextButton(onClick = onClearSafOutputTree) { Text(stringResource(R.string.action_local)) }
                            }
                        } else {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedTextField(
                                    value = outputDir,
                                    onValueChange = { outputDir = it },
                                    label = { Text(stringResource(R.string.output_folder)) },
                                    singleLine = true,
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

                        val canRun = if (safSourceLabel != null || safOutputTreeLabel != null) {
                            (safSourceLabel != null || inputPath.isNotBlank()) &&
                                (safOutputTreeLabel != null)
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
                                    onExecuteFat32Saf(isSplitMode, localSrc, safeSplitSize)
                                } else {
                                    val src = File(inputPath.trim())
                                    val outBaseDir = File(outputDir.trim().ifEmpty { defaultOutputDir })
                                    val target = if (isSplitMode) {
                                        File(outBaseDir, src.name)
                                    } else {
                                        File(outBaseDir, RealPkgWorkspaceRepository.defaultJoinDestination(src).name)
                                    }
                                    onExecuteFat32(isSplitMode, src, target, safeSplitSize)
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
        }
    }
}
