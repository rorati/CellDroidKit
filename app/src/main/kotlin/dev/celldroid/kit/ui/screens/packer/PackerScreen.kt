package dev.celldroid.kit.ui.screens.packer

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.WarningAmber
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.celldroid.core.project.ValidationSeverity
import dev.celldroid.core.service.PackResult
import dev.celldroid.core.service.PkgExecutionProfile
import dev.celldroid.core.service.PkgMultiPartPackResult
import dev.celldroid.core.service.PkgPackPlan
import dev.celldroid.core.service.PkgPerformancePolicy
import dev.celldroid.core.service.PkgWorkloadStats
import dev.celldroid.kit.R
import dev.celldroid.kit.data.AtomicPackageKind
import dev.celldroid.kit.data.PkgFolderDraft
import dev.celldroid.kit.data.PkgPackRequest
import dev.celldroid.kit.model.ContentIdValidator
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.contentIdError
import dev.celldroid.kit.ui.components.descriptionRes
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File

private const val FAT32_MODE_SINGLE = 0
private const val FAT32_MODE_SPLIT_PARTS = 1
private const val FAT32_MODE_MULTI_PKG = 2

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun PackerScreen(
    folderDraft: PkgFolderDraft?,
    defaultOutputDir: String,
    pickedOutputDir: String?,
    onPickSourceFolder: () -> Unit,
    onPickOutputFolder: () -> Unit,
    onLoadFolderPath: (String) -> Unit,
    onOpenSfoFile: (File) -> Unit,
    onOpenMediaGenerator: () -> Unit = {},
    onPreview: suspend (PkgFolderDraft, PkgPackProfile, PkgOutputMode, String, Boolean) -> Pair<PkgPackPlan?, PkgExecutionProfile?>,
    onStartPack: (sourceDir: File, outputFile: File, request: PkgPackRequest) -> Unit,
    pickedSafTreeLabel: String? = null,
    onPickSafOutputFolder: () -> Unit = {},
    onClearSafOutputFolder: () -> Unit = {},
    onStartPackToSaf: (sourceDir: File, fileName: String, request: PkgPackRequest) -> Unit = { _, _, _ -> },
    atomicSourceFiles: List<File> = emptyList(),
    onPickAtomicFile: () -> Unit = {},
    onClearAtomicFiles: () -> Unit = {},
    onStartPackAtomic: (files: List<File>, outputFile: File, kind: AtomicPackageKind, finalized: Boolean) -> Unit = { _, _, _, _ -> },
    performancePolicy: PkgPerformancePolicy = PkgPerformancePolicy.AUTO,
    nativeThreads: Int = 4,
    lastPackResult: PackResult? = null,
    lastMultiPackResult: PkgMultiPartPackResult? = null,
    onInspectResult: (File) -> Unit = {},
    onShareResult: (File) -> Unit = {},
    canAutoSignExecutables: Boolean = false,
    contentBottomPadding: Dp = 104.dp,
    modifier: Modifier = Modifier,
) {
    // 0 = pasta de projeto, 1 = arquivos soltos (.rap/.rif/.edat)
    var sourceTab by rememberSaveable { mutableIntStateOf(0) }
    var atomicKind by rememberSaveable { mutableStateOf(AtomicPackageKind.LICENSE_NATIVE) }

    var profile by rememberSaveable { mutableStateOf(PkgPackProfile.STANDARD_APP) }
    var outputMode by rememberSaveable { mutableStateOf(PkgOutputMode.DEBUG_STANDARD) }
    var sourceFolder by rememberSaveable { mutableStateOf("") }
    var outputDir by rememberSaveable { mutableStateOf(defaultOutputDir) }
    var userEditedOutputDir by rememberSaveable { mutableStateOf(false) }
    var titleId by rememberSaveable { mutableStateOf("") }
    var contentId by rememberSaveable { mutableStateOf("") }
    var installDirectory by rememberSaveable { mutableStateOf("") }
    var customHddTargetPath by rememberSaveable { mutableStateOf("") }
    var clampFw340 by rememberSaveable { mutableStateOf(false) }
    var autoSignExecutables by rememberSaveable { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }

    val defaultStem = stringResource(R.string.default_pkg_stem)
    var outputFileName by rememberSaveable { mutableStateOf("$defaultStem.pkg") }
    var fat32Mode by rememberSaveable { mutableIntStateOf(FAT32_MODE_SINGLE) }
    var appliedDraftSignature by rememberSaveable { mutableStateOf("") }

    val splitFat32 = fat32Mode == FAT32_MODE_SPLIT_PARTS
    val multiPkgParts = fat32Mode == FAT32_MODE_MULTI_PKG

    LaunchedEffect(defaultOutputDir) {
        if (!userEditedOutputDir && pickedOutputDir.isNullOrBlank()) {
            outputDir = defaultOutputDir
        }
    }

    LaunchedEffect(pickedOutputDir) {
        if (!pickedOutputDir.isNullOrBlank()) {
            outputDir = pickedOutputDir
            userEditedOutputDir = true
        }
    }

    LaunchedEffect(folderDraft) {
        if (folderDraft != null) {
            val sig = "${folderDraft.sourceDir.absolutePath}|${folderDraft.titleId}|${folderDraft.suggestedContentId}|${folderDraft.fileCount}|${folderDraft.packProfile}"
            if (sig != appliedDraftSignature) {
                appliedDraftSignature = sig
                sourceFolder = folderDraft.sourceDir.absolutePath
                profile = folderDraft.packProfile
                outputMode = folderDraft.suggestedOutputMode
                titleId = folderDraft.titleId
                contentId = folderDraft.suggestedContentId
                    ?: ContentIdValidator.suggestContentId(folderDraft.titleId.ifBlank { "HOME00001" }, folderDraft.packProfile)
                installDirectory = folderDraft.inferredMetadata?.installDirectory.orEmpty()
                val safeName = ContentIdValidator.sanitizeFileStem(
                    folderDraft.titleId.ifBlank { folderDraft.sourceDir.name },
                    defaultStem,
                )
                outputFileName = "$safeName.pkg"
            }
        }
    }

    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val contentIdValidation = remember(contentId) { ContentIdValidator.validateContentId(contentId) }
    val titleIdValidation = remember(titleId) { ContentIdValidator.validateTitleId(titleId) }
    val cleanFileName = outputFileName.trim()
    val outputFileNameValid = remember(cleanFileName) {
        cleanFileName.length > 4 &&
            cleanFileName.endsWith(".pkg", ignoreCase = true) &&
            '/' !in cleanFileName &&
            '\\' !in cleanFileName &&
            ".." !in cleanFileName
    }
    val currentDraft = remember(folderDraft, sourceFolder) {
        folderDraft?.takeIf { it.sourceDir.absolutePath == sourceFolder.trim() }
    }
    val sharedOutput = remember(outputDir) { PkgWorkloadStats.isSharedStoragePath(File(outputDir)) }
    var preview by remember(currentDraft, profile, outputMode, sharedOutput, splitFat32, performancePolicy, nativeThreads) {
        mutableStateOf<Pair<PkgPackPlan?, PkgExecutionProfile?>?>(null)
    }
    LaunchedEffect(currentDraft, profile, outputMode, sharedOutput, splitFat32, performancePolicy, nativeThreads) {
        if (currentDraft != null) {
            preview = onPreview(currentDraft, profile, outputMode, outputDir, splitFat32)
        }
    }
    val plan = preview?.first
    val draftValid = currentDraft == null || (plan != null && plan.itemCount > 0 &&
        (!splitFat32 || plan.recommendedFat32Parts <= 100))
    val canPackFolder = sourceFolder.isNotBlank() &&
        (outputDir.isNotBlank() || pickedSafTreeLabel != null) &&
        outputFileNameValid &&
        contentIdValidation.isValid &&
        draftValid &&
        (profile == PkgPackProfile.CUSTOM_HDD_PATH || titleIdValidation.isValid)
    val canPackAtomic = atomicSourceFiles.isNotEmpty() &&
        outputDir.isNotBlank() &&
        outputFileNameValid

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
        item(key = "packer_source_mode_toggle") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                TonalToggleButton(
                    checked = sourceTab == 0,
                    onCheckedChange = { if (it) sourceTab = 0 },
                    shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Text(stringResource(R.string.packer_source_folder), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                TonalToggleButton(
                    checked = sourceTab == 1,
                    onCheckedChange = { if (it) sourceTab = 1 },
                    shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Text(stringResource(R.string.packer_source_atomic), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        if (sourceTab == 0) {
            item(key = "packer_source_card") {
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
                        Text(stringResource(R.string.packer_source), style = MaterialTheme.typography.titleMedium)
                        OutlinedTextField(
                            value = sourceFolder,
                            onValueChange = { sourceFolder = it },
                            label = { Text(stringResource(R.string.packer_path)) },
                            leadingIcon = { Icon(Icons.Rounded.Folder, contentDescription = null) },
                            singleLine = false,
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
                                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                Text(stringResource(R.string.action_pick_folder), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            OutlinedButton(
                                onClick = { if (sourceFolder.isNotBlank()) onLoadFolderPath(sourceFolder.trim()) },
                                enabled = sourceFolder.isNotBlank(),
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.packer_analyze), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }

                        AnimatedVisibility(
                            visible = currentDraft != null,
                            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                        ) {
                            val draftSnapshot = currentDraft
                            if (draftSnapshot != null) {
                                Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                    val summaryColor = if (draftValid) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(
                                            imageVector = if (draftValid) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                            contentDescription = null,
                                            tint = summaryColor,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Text(
                                            text = stringResource(R.string.file_count, plan?.fileCount ?: draftSnapshot.fileCount) +
                                                if (draftSnapshot.manifest != null) " " + stringResource(R.string.packer_manifest) else "",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = summaryColor,
                                        )
                                    }
                                    val inferred = draftSnapshot.inferredMetadata
                                    if (inferred != null) {
                                        Text(
                                            text = stringResource(
                                                R.string.packer_inferred_summary,
                                                inferred.category ?: inferred.contentProfile.name,
                                                inferred.contentId,
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                        TextButton(
                                            onClick = {
                                                contentId = inferred.contentId
                                                if (!inferred.titleId.isNullOrBlank()) titleId = inferred.titleId.orEmpty()
                                                if (!inferred.installDirectory.isNullOrBlank()) installDirectory = inferred.installDirectory.orEmpty()
                                            },
                                            shapes = ButtonDefaults.shapes(),
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                        ) {
                                            Text(stringResource(R.string.packer_inferred_apply))
                                        }
                                    }
                                    if (plan != null && plan.itemCount > 0) {
                                        Text(
                                            stringResource(R.string.packer_total, formatByteSize(plan.estimatedTotalSize), plan.estimatedTotalSize),
                                            style = MaterialTheme.typography.titleSmall,
                                        )
                                        if (plan.exceedsFat32Limit) {
                                            Text(
                                                stringResource(R.string.packer_limit, plan.recommendedFat32Parts) + " " +
                                                    if (splitFat32) stringResource(R.string.packer_enabled) else stringResource(R.string.packer_enable),
                                                color = MaterialTheme.colorScheme.error,
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                        }
                                    }
                                    if (profile == draftSnapshot.packProfile) draftSnapshot.validation.issues.forEach { issue ->
                                        val icon = when (issue.severity) {
                                            ValidationSeverity.ERROR -> Icons.Rounded.ErrorOutline
                                            ValidationSeverity.WARNING -> Icons.Rounded.WarningAmber
                                            ValidationSeverity.INFO -> Icons.Rounded.Info
                                        }
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Text(
                                                text = issue.message,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "packer_output_card") {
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
                        Text(stringResource(R.string.packer_metadata), style = MaterialTheme.typography.titleMedium)
                        val profiles = PkgPackProfile.entries
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            profiles.forEachIndexed { index, item ->
                                val shapes = if (index == 0) {
                                    ButtonGroupDefaults.connectedLeadingButtonShapes()
                                } else {
                                    ButtonGroupDefaults.connectedTrailingButtonShapes()
                                }
                                TonalToggleButton(
                                    checked = profile == item,
                                    onCheckedChange = { checked ->
                                        if (checked) {
                                            profile = item
                                            if (item == PkgPackProfile.CUSTOM_HDD_PATH) {
                                                contentId = ContentIdValidator.CUSTOM_PATH_DEFAULT_CONTENT_ID
                                            } else if (contentId.isBlank() || contentId == ContentIdValidator.CUSTOM_PATH_DEFAULT_CONTENT_ID) {
                                                contentId = ContentIdValidator.suggestContentId(titleId.ifBlank { "HOME00001" }, item)
                                            }
                                        }
                                    },
                                    shapes = shapes,
                                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(
                                        text = if (item == PkgPackProfile.STANDARD_APP) stringResource(R.string.packer_standard) else stringResource(R.string.packer_custom),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        Text(
                            text = stringResource(profile.descriptionRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (profile == PkgPackProfile.CUSTOM_HDD_PATH) {
                            OutlinedTextField(
                                value = customHddTargetPath,
                                onValueChange = { customHddTargetPath = it },
                                label = { Text(stringResource(R.string.packer_custom_hdd_path)) },
                                placeholder = { Text("dev_hdd0/packages") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        Text(stringResource(R.string.packer_output), style = MaterialTheme.typography.titleMedium)
                        val modes = PkgOutputMode.entries
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            modes.forEachIndexed { index, mode ->
                                val shapes = if (index == 0) {
                                    ButtonGroupDefaults.connectedLeadingButtonShapes()
                                } else {
                                    ButtonGroupDefaults.connectedTrailingButtonShapes()
                                }
                                TonalToggleButton(
                                    checked = outputMode == mode,
                                    onCheckedChange = { if (it) outputMode = mode },
                                    shapes = shapes,
                                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(
                                        text = if (mode == PkgOutputMode.DEBUG_STANDARD) stringResource(R.string.packer_standard_mode) else stringResource(R.string.packer_final_mode),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        Text(
                            text = stringResource(outputMode.descriptionRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        Text(stringResource(R.string.packer_fat32_strategy), style = MaterialTheme.typography.labelLarge)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            FilterChip(
                                selected = fat32Mode == FAT32_MODE_SINGLE,
                                onClick = { fat32Mode = FAT32_MODE_SINGLE },
                                label = { Text(stringResource(R.string.packer_fat32_single)) },
                            )
                            FilterChip(
                                selected = fat32Mode == FAT32_MODE_SPLIT_PARTS,
                                onClick = { fat32Mode = FAT32_MODE_SPLIT_PARTS },
                                label = { Text(stringResource(R.string.packer_fat32_parts)) },
                            )
                            FilterChip(
                                selected = fat32Mode == FAT32_MODE_MULTI_PKG,
                                onClick = { fat32Mode = FAT32_MODE_MULTI_PKG },
                                enabled = pickedSafTreeLabel == null,
                                label = { Text(stringResource(R.string.packer_fat32_multipkg)) },
                            )
                        }

                        if (pickedSafTreeLabel != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = stringResource(R.string.saf_destination, pickedSafTreeLabel),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                TextButton(onClick = onClearSafOutputFolder) { Text(stringResource(R.string.action_local)) }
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
                                OutlinedButton(onClick = onPickOutputFolder, shapes = ButtonDefaults.shapes()) {
                                    Text(stringResource(R.string.folder))
                                }
                            }
                        }
                        OutlinedButton(
                            onClick = onPickSafOutputFolder,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.action_pick_usb))
                        }

                        OutlinedTextField(
                            value = outputFileName,
                            onValueChange = { outputFileName = it },
                            label = { Text(stringResource(R.string.packer_name)) },
                            isError = outputFileName.isNotBlank() && !outputFileNameValid,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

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
                                if (profile == PkgPackProfile.STANDARD_APP) {
                                    OutlinedTextField(
                                        value = titleId,
                                        onValueChange = { titleId = it.uppercase() },
                                        label = { Text(stringResource(R.string.title_id)) },
                                        isError = titleId.isNotEmpty() && !titleIdValidation.isValid,
                                        supportingText = if (titleId.isNotEmpty() && !titleIdValidation.isValid) {
                                            { Text(stringResource(R.string.title_id_error)) }
                                        } else null,
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                OutlinedTextField(
                                    value = contentId,
                                    onValueChange = { contentId = it.uppercase() },
                                    label = { Text(stringResource(R.string.packer_content_id)) },
                                    isError = contentId.isNotEmpty() && !contentIdValidation.isValid,
                                    supportingText = if (contentId.isNotEmpty() && !contentIdValidation.isValid) {
                                        { Text(contentIdError(contentId)) }
                                    } else null,
                                    trailingIcon = {
                                        IconButton(
                                            onClick = {
                                                contentId = ContentIdValidator.suggestContentId(titleId.ifBlank { "HOME00001" }, profile)
                                            },
                                        ) {
                                            Icon(Icons.Rounded.AutoFixHigh, contentDescription = stringResource(R.string.packer_suggest))
                                        }
                                    },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedTextField(
                                    value = installDirectory,
                                    onValueChange = { installDirectory = it },
                                    label = { Text(stringResource(R.string.packer_install_dir)) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(stringResource(R.string.packer_clamp_fw_340), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                    Switch(checked = clampFw340, onCheckedChange = { clampFw340 = it })
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(stringResource(R.string.packer_auto_sign_executables), style = MaterialTheme.typography.bodyMedium)
                                        if (!canAutoSignExecutables) {
                                            Text(
                                                text = stringResource(R.string.packer_auto_sign_missing_keys),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    Switch(
                                        checked = autoSignExecutables && canAutoSignExecutables,
                                        onCheckedChange = { autoSignExecutables = it },
                                        enabled = canAutoSignExecutables,
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                ) {
                                    val sfoFile = sourceFolder.takeIf { it.isNotBlank() }?.let { File(it, "PARAM.SFO") }
                                    OutlinedButton(
                                        onClick = { if (sfoFile != null) onOpenSfoFile(sfoFile) },
                                        enabled = sfoFile != null,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(Icons.Rounded.EditNote, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.packer_edit_sfo_btn), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    OutlinedButton(
                                        onClick = onOpenMediaGenerator,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(Icons.Rounded.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.packer_generate_media_btn), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }

                        val hiddenValidationError = if (!showAdvanced) {
                            when {
                                profile == PkgPackProfile.STANDARD_APP && titleId.isNotEmpty() && !titleIdValidation.isValid ->
                                    stringResource(R.string.title_id_error)
                                contentId.isNotEmpty() && !contentIdValidation.isValid ->
                                    contentIdError(contentId)
                                else -> null
                            }
                        } else {
                            null
                        }
                        if (hiddenValidationError != null) {
                            Text(
                                text = hiddenValidationError,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }

                        Button(
                            onClick = {
                                val rawName = outputFileName.trim()
                                val finalName = if (rawName.endsWith(".pkg", ignoreCase = true)) rawName else "$rawName.pkg"
                                val req = PkgPackRequest(
                                    contentId = contentId.trim().uppercase(),
                                    outputMode = outputMode,
                                    packProfile = profile,
                                    splitFat32 = splitFat32,
                                    useManifest = true,
                                    installDirectory = installDirectory.trim().takeIf { it.isNotEmpty() },
                                    clampMinSystemVersion = if (clampFw340) "03.4000" else null,
                                    customHddTargetPath = customHddTargetPath.trim().takeIf {
                                        profile == PkgPackProfile.CUSTOM_HDD_PATH && it.isNotEmpty()
                                    },
                                    multiPkgFat32Parts = multiPkgParts,
                                    autoSignExecutables = autoSignExecutables && canAutoSignExecutables,
                                )
                                if (pickedSafTreeLabel != null) {
                                    onStartPackToSaf(File(sourceFolder.trim()), finalName, req)
                                } else {
                                    val targetDir = outputDir.trim().ifEmpty { defaultOutputDir }
                                    onStartPack(File(sourceFolder.trim()), File(targetDir, finalName), req)
                                }
                            },
                            enabled = canPackFolder,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.packer_build))
                        }
                    }
                }
            }
        } else {
            item(key = "packer_atomic_card") {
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
                        Text(stringResource(R.string.packer_atomic_type_label), style = MaterialTheme.typography.titleMedium)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            val kindOptions = listOf(
                                AtomicPackageKind.LICENSE_NATIVE to R.string.packer_atomic_license_0b,
                                AtomicPackageKind.AVATAR_EDAT to R.string.packer_atomic_avatar_0d,
                                AtomicPackageKind.THEME_EDAT to R.string.packer_atomic_theme_10,
                            )
                            kindOptions.forEach { (kind, labelRes) ->
                                FilterChip(
                                    selected = atomicKind == kind,
                                    onClick = { atomicKind = kind },
                                    label = { Text(stringResource(labelRes)) },
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FilledTonalButton(
                                onClick = onPickAtomicFile,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.packer_atomic_files_pick), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (atomicSourceFiles.isNotEmpty()) {
                                IconButton(onClick = onClearAtomicFiles) {
                                    Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.action_clear))
                                }
                            }
                        }

                        Text(
                            text = stringResource(R.string.packer_atomic_files_count, atomicSourceFiles.size),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        atomicSourceFiles.forEach { f ->
                            Text(
                                text = "• ${f.name} (${formatByteSize(f.length())})",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        val modes = PkgOutputMode.entries
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            modes.forEachIndexed { index, mode ->
                                val shapes = if (index == 0) {
                                    ButtonGroupDefaults.connectedLeadingButtonShapes()
                                } else {
                                    ButtonGroupDefaults.connectedTrailingButtonShapes()
                                }
                                TonalToggleButton(
                                    checked = outputMode == mode,
                                    onCheckedChange = { if (it) outputMode = mode },
                                    shapes = shapes,
                                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(
                                        text = if (mode == PkgOutputMode.DEBUG_STANDARD) stringResource(R.string.packer_standard_mode) else stringResource(R.string.packer_final_mode),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }

                        OutlinedTextField(
                            value = outputFileName,
                            onValueChange = { outputFileName = it },
                            label = { Text(stringResource(R.string.packer_name)) },
                            isError = outputFileName.isNotBlank() && !outputFileNameValid,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Button(
                            onClick = {
                                val rawName = outputFileName.trim()
                                val finalName = if (rawName.endsWith(".pkg", ignoreCase = true)) rawName else "$rawName.pkg"
                                val targetDir = outputDir.trim().ifEmpty { defaultOutputDir }
                                onStartPackAtomic(
                                    atomicSourceFiles,
                                    File(targetDir, finalName),
                                    atomicKind,
                                    outputMode == PkgOutputMode.FINALIZED_HAN,
                                )
                            },
                            enabled = canPackAtomic,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.packer_build))
                        }
                    }
                }
            }
        }

        if (lastPackResult != null || lastMultiPackResult != null) {
            item(key = "packer_last_result_card") {
                val multi = lastMultiPackResult
                val single = lastPackResult
                val mainOut = multi?.outputFiles?.firstOrNull() ?: single?.outputFiles?.firstOrNull()
                val labelText = multi?.outputFiles?.joinToString(", ") { it.name }
                    ?: single?.outputLabels?.joinToString(", ")
                    ?: mainOut?.name.orEmpty()
                val countItems = multi?.parts?.sumOf { it.itemCount } ?: single?.itemCount ?: 0
                val totalBytes = multi?.totalPayloadBytes ?: single?.totalSize ?: 0L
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
                                    text = stringResource(R.string.packer_last_result_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = stringResource(
                                        R.string.packer_last_result_body,
                                        labelText,
                                        countItems,
                                        formatByteSize(totalBytes),
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (mainOut != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                            ) {
                                FilledTonalButton(
                                    onClick = { onInspectResult(mainOut) },
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(stringResource(R.string.packer_inspect_result))
                                }
                                OutlinedButton(
                                    onClick = { onShareResult(mainOut) },
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.packer_send_result))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
