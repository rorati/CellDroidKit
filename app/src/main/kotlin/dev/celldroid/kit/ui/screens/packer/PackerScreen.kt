package dev.celldroid.kit.ui.screens.packer

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TonalToggleButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.celldroid.core.project.ValidationSeverity
import dev.celldroid.core.service.PkgExecutionProfile
import dev.celldroid.core.service.PkgPackPlan
import dev.celldroid.core.service.PkgWorkloadStats
import dev.celldroid.kit.R
import dev.celldroid.kit.data.PkgFolderDraft
import dev.celldroid.kit.data.PkgPackRequest
import dev.celldroid.kit.model.ContentIdValidator
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.components.contentIdError
import dev.celldroid.kit.ui.components.descriptionRes
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PackerScreen(
    folderDraft: PkgFolderDraft?,
    defaultOutputDir: String,
    pickedOutputDir: String?,
    onPickSourceFolder: () -> Unit,
    onPickOutputFolder: () -> Unit,
    onLoadFolderPath: (String) -> Unit,
    onOpenSfoFile: (File) -> Unit,
    onPreview: suspend (PkgFolderDraft, PkgPackProfile, PkgOutputMode, String, Boolean) -> Pair<PkgPackPlan?, PkgExecutionProfile?>,
    onStartPack: (sourceDir: File, outputFile: File, request: PkgPackRequest) -> Unit,
    pickedSafTreeLabel: String? = null,
    onPickSafOutputFolder: () -> Unit = {},
    onClearSafOutputFolder: () -> Unit = {},
    onStartPackToSaf: (sourceDir: File, fileName: String, request: PkgPackRequest) -> Unit = { _, _, _ -> },
    onOpenMediaStudio: (File) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var profile by rememberSaveable { mutableStateOf(PkgPackProfile.STANDARD_APP) }
    var outputMode by rememberSaveable { mutableStateOf(PkgOutputMode.DEBUG_STANDARD) }
    var sourceFolder by rememberSaveable { mutableStateOf("") }
    var outputDir by rememberSaveable { mutableStateOf(defaultOutputDir) }
    var titleId by rememberSaveable { mutableStateOf("") }
    var contentId by rememberSaveable { mutableStateOf("") }
    val defaultStem = stringResource(R.string.default_pkg_stem)
    var outputFileName by rememberSaveable { mutableStateOf("$defaultStem.pkg") }
    var splitFat32 by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(pickedOutputDir) {
        if (!pickedOutputDir.isNullOrBlank()) {
            outputDir = pickedOutputDir
        }
    }

    LaunchedEffect(folderDraft) {
        if (folderDraft != null) {
            sourceFolder = folderDraft.sourceDir.absolutePath
            profile = folderDraft.packProfile
            outputMode = folderDraft.suggestedOutputMode
            titleId = folderDraft.titleId
            contentId = folderDraft.suggestedContentId
                ?: ContentIdValidator.suggestContentId(folderDraft.titleId.ifBlank { "HOME00001" }, folderDraft.packProfile)
            val safeName = ContentIdValidator.sanitizeFileStem(
                folderDraft.titleId.ifBlank { folderDraft.sourceDir.name },
                defaultStem,
            )
            outputFileName = "$safeName.pkg"
        }
    }

    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val contentIdValidation = remember(contentId) { ContentIdValidator.validateContentId(contentId) }
    val titleIdValidation = remember(titleId) { ContentIdValidator.validateTitleId(titleId) }
    val currentDraft = remember(folderDraft, sourceFolder) {
        folderDraft?.takeIf { it.sourceDir.absolutePath == sourceFolder.trim() }
    }
    val sharedOutput = remember(outputDir) { PkgWorkloadStats.isSharedStoragePath(File(outputDir)) }
    var preview by remember(currentDraft, profile, outputMode, sharedOutput, splitFat32) {
        mutableStateOf<Pair<PkgPackPlan?, PkgExecutionProfile?>?>(null)
    }
    LaunchedEffect(currentDraft, profile, outputMode, sharedOutput, splitFat32) {
        if (currentDraft != null) preview = onPreview(currentDraft, profile, outputMode, outputDir, splitFat32)
    }
    val plan = preview?.first
    val draftValid = currentDraft == null || (plan != null && plan.itemCount > 0 &&
        (!splitFat32 || plan.recommendedFat32Parts <= 100))
    val canPack = sourceFolder.isNotBlank() &&
        (outputDir.isNotBlank() || pickedSafTreeLabel != null) &&
        outputFileName.isNotBlank() &&
        contentIdValidation.isValid &&
        draftValid &&
        (profile == PkgPackProfile.CUSTOM_HDD_PATH || titleIdValidation.isValid)

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(title = { Text(stringResource(R.string.packer_title)) })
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
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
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
                                Text(stringResource(R.string.action_pick_folder))
                            }
                            OutlinedButton(
                                onClick = { if (sourceFolder.isNotBlank()) onLoadFolderPath(sourceFolder.trim()) },
                                enabled = sourceFolder.isNotBlank(),
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.packer_analyze))
                            }
                        }
                        AnimatedVisibility(
                            visible = sourceFolder.isNotBlank(),
                            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                        ) {
                            OutlinedButton(
                                onClick = { onOpenMediaStudio(File(sourceFolder.trim())) },
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.packer_covers))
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
                                    val summaryColor = if (draftValid) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.error
                                    }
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
                                    if (plan != null && plan.itemCount > 0) {
                                        Text(
                                            stringResource(R.string.packer_total, formatByteSize(plan.estimatedTotalSize), plan.estimatedTotalSize),
                                            style = MaterialTheme.typography.titleSmall,
                                        )
                                        preview?.second?.let { Text(stringResource(R.string.packer_profile, it.shortSummary())) }
                                        if (plan.exceedsFat32Limit) {
                                            Text(
                                                stringResource(R.string.packer_limit, plan.recommendedFat32Parts) + " " +
                                                    if (splitFat32) stringResource(R.string.packer_enabled) else stringResource(R.string.packer_enable),
                                                color = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                    }
                                    if (profile != draftSnapshot.packProfile && plan?.itemCount == 0) {
                                        Text(stringResource(R.string.packer_structure), color = MaterialTheme.colorScheme.error)
                                    }
                                    if (splitFat32 && plan != null && plan.recommendedFat32Parts > 100) {
                                        Text(stringResource(R.string.packer_max), color = MaterialTheme.colorScheme.error)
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
                        AnimatedContent(
                            targetState = stringResource(profile.descriptionRes),
                            transitionSpec = {
                                PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme)
                            },
                            label = "packerProfileSubtitle",
                        ) { subtitleText ->
                            Text(
                                text = subtitleText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        AnimatedVisibility(
                            visible = profile == PkgPackProfile.STANDARD_APP,
                            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                        ) {
                            val sfoFile = sourceFolder.takeIf { it.isNotBlank() }?.let { File(it, "PARAM.SFO") }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedTextField(
                                    value = titleId,
                                    onValueChange = { titleId = it.uppercase() },
                                    label = { Text(stringResource(R.string.title_id)) },
                                    isError = titleId.isNotEmpty() && !titleIdValidation.isValid,
                                    supportingText = if (titleId.isNotEmpty() && !titleIdValidation.isValid) {
                                        { Text(stringResource(R.string.title_id_error)) }
                                    } else null,
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedButton(
                                    onClick = { if (sfoFile != null) onOpenSfoFile(sfoFile) },
                                    enabled = sfoFile != null,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Icon(Icons.Rounded.EditNote, contentDescription = null)
                                    Text(stringResource(R.string.param_sfo))
                                }
                            }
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
                        AnimatedContent(
                            targetState = stringResource(outputMode.descriptionRes),
                            transitionSpec = {
                                PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme)
                            },
                            label = "packerModeDescription",
                        ) { desc ->
                            Text(
                                text = desc,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.packer_split), style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = stringResource(R.string.packer_split_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(checked = splitFat32, onCheckedChange = { splitFat32 = it })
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
                                androidx.compose.material3.TextButton(onClick = onClearSafOutputFolder) { Text(stringResource(R.string.action_local)) }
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
                                    singleLine = false,
                                    maxLines = 2,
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
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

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
                                )
                                if (pickedSafTreeLabel != null) {
                                    onStartPackToSaf(File(sourceFolder.trim()), finalName, req)
                                } else {
                                    onStartPack(File(sourceFolder.trim()), File(outputDir.trim(), finalName), req)
                                }
                            },
                            enabled = canPack,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.packer_build))
                        }
                    }
                }
            }
        }
    }
}
