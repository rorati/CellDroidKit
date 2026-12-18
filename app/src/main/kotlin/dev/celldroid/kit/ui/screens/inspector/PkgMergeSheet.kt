package dev.celldroid.kit.ui.screens.inspector

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MergeType
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.service.MergeConflictPolicy
import dev.celldroid.core.service.MergeOptions
import dev.celldroid.core.service.PkgMergePlan
import dev.celldroid.core.service.PkgMergeResult
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.kit.R
import dev.celldroid.kit.model.ContentIdValidator
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.contentIdError
import dev.celldroid.kit.ui.components.descriptionRes
import dev.celldroid.kit.ui.components.labelRes
import dev.celldroid.kit.ui.components.stripSplitOrPkgSuffix
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioExpressiveShapes
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.PkgStudioShapes
import dev.celldroid.kit.ui.theme.expressiveContentSize
import dev.celldroid.kit.ui.theme.expressiveItemModifier
import dev.celldroid.kit.ui.theme.expressivePressScale
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun PkgMergeContent(
    packages: List<File>,
    outputDir: String,
    onAddPackageClick: () -> Unit,
    onRemovePackage: (Int) -> Unit,
    onMoveUp: (Int) -> Unit,
    onMoveDown: (Int) -> Unit,
    onPickOutputDir: () -> Unit,
    planMergePackages: suspend (List<File>, MergeOptions) -> PkgMergePlan,
    mergePackages: suspend (List<File>, File, MergeOptions) -> PkgMergeResult,
    safOutputTreeLabel: String? = null,
    onPickSafOutputTree: () -> Unit = {},
    onClearSafOutputTree: () -> Unit = {},
    showDismissButton: Boolean = false,
    onDismiss: () -> Unit = {},
    onMergeRunningChange: (Boolean) -> Unit = {},
    onMergeSuccess: (PkgMergeResult) -> Unit = {},
    onMergeError: (Throwable) -> Unit = {},
    onInspectResult: (File) -> Unit = {},
    onShareResult: (File) -> Unit = {},
    persistedResult: PkgMergeResult? = null,
    activeProgressFraction: Float? = null,
    isMergingExternal: Boolean? = null,
    mergeErrorExternal: String? = null,
    onStartMerge: ((List<File>, File, MergeOptions) -> Unit)? = null,
    contentBottomPadding: Dp = 104.dp,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val defaultOutputName = stringResource(R.string.merge_default_output_name)
    val defaultSuffix = stringResource(R.string.merge_default_suffix)
    val planErrorFallback = stringResource(R.string.merge_plan_error_fallback)
    val mergeErrorFallback = stringResource(R.string.merge_error_fallback)

    var conflictPolicy by rememberSaveable { mutableStateOf(MergeConflictPolicy.KEEP_LAST) }
    var mergeParamSfo by rememberSaveable { mutableStateOf(true) }
    var outputMode by rememberSaveable { mutableStateOf(PkgOutputMode.DEBUG_STANDARD) }
    var splitFat32 by rememberSaveable { mutableStateOf(false) }
    var customContentId by rememberSaveable { mutableStateOf("") }
    var outputFileName by rememberSaveable { mutableStateOf(defaultOutputName) }
    var userEditedFileName by rememberSaveable { mutableStateOf(false) }
    var showAllOverridden by rememberSaveable { mutableStateOf(false) }

    val firstPkgPath = packages.firstOrNull()?.absolutePath
    LaunchedEffect(firstPkgPath, defaultSuffix, defaultOutputName) {
        if (!userEditedFileName) {
            outputFileName = if (packages.isNotEmpty()) {
                val stem = ContentIdValidator.sanitizeFileStem(
                    stripSplitOrPkgSuffix(packages.first().name),
                    "pkg",
                )
                "$stem$defaultSuffix"
            } else {
                defaultOutputName
            }
        }
    }

    val trimmedContentId = customContentId.trim().uppercase(Locale.ROOT)
    val contentIdValidation = remember(trimmedContentId) {
        if (trimmedContentId.isEmpty()) null else ContentIdValidator.validateContentId(trimmedContentId)
    }
    val customContentIdValid = contentIdValidation == null || contentIdValidation.isValid

    val trimmedFileName = outputFileName.trim()
    val validOutputName = remember(trimmedFileName) {
        trimmedFileName.length > 4 &&
            trimmedFileName.endsWith(".pkg", ignoreCase = true) &&
            '/' !in trimmedFileName &&
            '\\' !in trimmedFileName
    }

    val mergeOptions = remember(
        trimmedContentId,
        outputMode,
        conflictPolicy,
        mergeParamSfo,
        splitFat32,
    ) {
        MergeOptions(
            contentIdOverride = trimmedContentId.takeIf { it.isNotEmpty() },
            finalized = outputMode == PkgOutputMode.FINALIZED_HAN,
            conflictPolicy = conflictPolicy,
            mergeParamSfo = mergeParamSfo,
            splitFat32 = splitFat32,
        )
    }

    val packageSizes by produceState<Map<String, Long>>(emptyMap(), packages) {
        value = withContext(Dispatchers.IO) {
            packages.associate { file ->
                file.absolutePath to runCatching { file.length() }.getOrDefault(0L)
            }
        }
    }

    var mergePlan by remember { mutableStateOf<PkgMergePlan?>(null) }
    var isPlanning by remember { mutableStateOf(false) }
    var planError by remember { mutableStateOf<String?>(null) }

    val packagePathsSignature = remember(packages) { packages.map { it.absolutePath } }
    LaunchedEffect(packagePathsSignature, mergeOptions, customContentIdValid) {
        if (packages.size < 2 || !customContentIdValid) {
            mergePlan = null
            planError = null
            isPlanning = false
            return@LaunchedEffect
        }
        isPlanning = true
        planError = null
        try {
            mergePlan = planMergePackages(packages, mergeOptions)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            mergePlan = null
            planError = t.message ?: planErrorFallback
        } finally {
            isPlanning = false
        }
    }

    var localIsMerging by remember { mutableStateOf(false) }
    var localExecutionError by remember { mutableStateOf<String?>(null) }
    var localLastResult by remember { mutableStateOf<PkgMergeResult?>(null) }
    val isMerging = isMergingExternal ?: localIsMerging
    val executionError = if (onStartMerge != null) mergeErrorExternal else localExecutionError
    val shownResult = localLastResult ?: persistedResult

    LaunchedEffect(isMerging) {
        onMergeRunningChange(isMerging)
    }

    val launchMerge: () -> Unit = {
        val destination = File(outputDir, trimmedFileName)
        if (onStartMerge != null) {
            localLastResult = null
            onStartMerge(packages, destination, mergeOptions)
        } else {
            localIsMerging = true
            localExecutionError = null
            localLastResult = null
            scope.launch {
                try {
                    val result = mergePackages(packages, destination, mergeOptions)
                    localLastResult = result
                    onMergeSuccess(result)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: TaskCancelledException) {
                    // Cancelamento intencional não deve exibir cartão de erro.
                } catch (t: Throwable) {
                    localExecutionError = t.message ?: mergeErrorFallback
                    onMergeError(t)
                } finally {
                    localIsMerging = false
                }
            }
        }
    }

    val canExecute = !isMerging &&
        !isPlanning &&
        packages.size >= 2 &&
        mergePlan != null &&
        planError == null &&
        validOutputName &&
        (outputDir.isNotBlank() || safOutputTreeLabel != null) &&
        customContentIdValid

    LaunchedEffect(shownResult, executionError) {
        if (shownResult != null || executionError != null) {
            val total = listState.layoutInfo.totalItemsCount
            if (total > 0) {
                listState.animateScrollToItem(total - 1)
            }
        }
    }

    Column(
        modifier = modifier.let {
            if (showDismissButton) it.fillMaxWidth() else it.fillMaxSize()
        },
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = !showDismissButton),
            contentPadding = PaddingValues(
                start = MdSpacing.md,
                top = MdSpacing.xs,
                end = MdSpacing.md,
                bottom = if (showDismissButton) MdSpacing.md else contentBottomPadding,
            ),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            item(key = "merge_header", contentType = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    ExpressiveIconContainer(
                        icon = Icons.AutoMirrored.Rounded.MergeType,
                        shape = PkgStudioExpressiveShapes.cookie6Sided(),
                        containerSize = 48.dp,
                        iconSize = 24.dp,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.merge_sheet_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = stringResource(R.string.merge_sheet_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            item(key = "sources_header", contentType = "section_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.merge_sources_header, packages.size),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(R.string.merge_sources_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val addInteraction = remember { MutableInteractionSource() }
                    FilledTonalButton(
                        onClick = onAddPackageClick,
                        enabled = !isMerging,
                        shapes = ButtonDefaults.shapes(),
                        interactionSource = addInteraction,
                        modifier = Modifier.expressivePressScale(addInteraction, enabled = !isMerging),
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(MdSpacing.xs))
                        Text(stringResource(R.string.merge_action_add))
                    }
                }
            }

            if (packages.isEmpty()) {
                item(key = "sources_empty", contentType = "empty") {
                    Surface(
                        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                        color = CellDroidCardTokens.cardFill(),
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        border = CellDroidCardTokens.cardBorder(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(MdSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            Text(
                                text = stringResource(R.string.merge_sources_empty_title),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                text = stringResource(R.string.merge_sources_empty_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            } else {
                itemsIndexed(
                    items = packages,
                    key = { index, file -> "$index:${file.absolutePath}" },
                    contentType = { _, _ -> "source_pkg" },
                ) { index, file ->
                    MergePackageItemCard(
                        index = index,
                        totalCount = packages.size,
                        file = file,
                        sizeBytes = packageSizes[file.absolutePath],
                        enabled = !isMerging,
                        onMoveUp = { onMoveUp(index) },
                        onMoveDown = { onMoveDown(index) },
                        onRemove = { onRemovePackage(index) },
                        modifier = expressiveItemModifier(),
                    )
                }

                if (packages.size < 2) {
                    item(key = "need_more_pkgs", contentType = "hint") {
                        Surface(
                            shape = PkgStudioShapes.medium,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(R.string.merge_need_more_hint),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(MdSpacing.sm),
                            )
                        }
                    }
                }
            }

            item(key = "merge_options_card", contentType = "options") {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = CellDroidCardTokens.cardFill(),
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    border = CellDroidCardTokens.cardBorder(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .expressiveContentSize(),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                    ) {
                        Text(
                            text = stringResource(R.string.merge_options_title),
                            style = MaterialTheme.typography.titleMedium,
                        )

                        Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                            Text(
                                text = stringResource(R.string.merge_conflict_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            val policies = MergeConflictPolicy.entries
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                policies.forEachIndexed { idx, policy ->
                                    SegmentedButton(
                                        selected = conflictPolicy == policy,
                                        onClick = { if (!isMerging) conflictPolicy = policy },
                                        enabled = !isMerging,
                                        shape = SegmentedButtonDefaults.itemShape(
                                            index = idx,
                                            count = policies.size,
                                        ),
                                        label = {
                                            Text(
                                                text = stringResource(conflictPolicyLabelRes(policy)),
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        },
                                    )
                                }
                            }
                            Text(
                                text = stringResource(conflictPolicyDescriptionRes(conflictPolicy)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                            Text(
                                text = stringResource(R.string.merge_output_mode_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            val modes = PkgOutputMode.entries
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                            ) {
                                modes.forEachIndexed { index, mode ->
                                    val shapes = if (index == 0) {
                                        ButtonGroupDefaults.connectedLeadingButtonShapes()
                                    } else {
                                        ButtonGroupDefaults.connectedTrailingButtonShapes()
                                    }
                                    TonalToggleButton(
                                        checked = outputMode == mode,
                                        onCheckedChange = { checked ->
                                            if (checked && !isMerging) outputMode = mode
                                        },
                                        enabled = !isMerging,
                                        shapes = shapes,
                                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Text(
                                            text = stringResource(mode.labelRes),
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
                        }

                        MergeSwitchOptionRow(
                            title = stringResource(R.string.merge_sfo_title),
                            description = stringResource(R.string.merge_sfo_desc),
                            checked = mergeParamSfo,
                            enabled = !isMerging,
                            onCheckedChange = { mergeParamSfo = it },
                        )

                        MergeSwitchOptionRow(
                            title = stringResource(R.string.merge_fat32_title),
                            description = stringResource(R.string.merge_fat32_desc),
                            checked = splitFat32,
                            enabled = !isMerging,
                            onCheckedChange = { splitFat32 = it },
                        )

                        OutlinedTextField(
                            value = customContentId,
                            onValueChange = { customContentId = it },
                            enabled = !isMerging,
                            singleLine = true,
                            isError = !customContentIdValid,
                            label = { Text(stringResource(R.string.merge_content_id_label)) },
                            supportingText = {
                                if (!customContentIdValid) {
                                    Text(
                                        text = contentIdError(trimmedContentId),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                } else {
                                    Text(stringResource(R.string.merge_content_id_hint))
                                }
                            },
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            item(key = "output_destination_card", contentType = "destination") {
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
                        Text(
                            text = stringResource(R.string.merge_dest_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        OutlinedTextField(
                            value = outputFileName,
                            onValueChange = {
                                outputFileName = it
                                userEditedFileName = true
                            },
                            enabled = !isMerging,
                            singleLine = true,
                            isError = !validOutputName,
                            label = { Text(stringResource(R.string.merge_dest_filename_label)) },
                            supportingText = if (!validOutputName) {
                                {
                                    Text(
                                        text = stringResource(R.string.merge_dest_filename_error),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            } else {
                                null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (safOutputTreeLabel != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = stringResource(R.string.fat_output_saf, safOutputTreeLabel),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = onClearSafOutputTree, enabled = !isMerging) {
                                    Text(stringResource(R.string.action_local))
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.merge_dest_folder_label),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        text = outputDir.ifBlank { stringResource(R.string.merge_dest_folder_none) },
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                OutlinedButton(
                                    onClick = onPickOutputDir,
                                    enabled = !isMerging,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(MdSpacing.xs))
                                    Text(stringResource(R.string.merge_dest_change))
                                }
                            }
                        }
                        OutlinedButton(
                            onClick = onPickSafOutputTree,
                            enabled = !isMerging,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.fat_pick_usb))
                        }
                    }
                }
            }

            if (isPlanning || mergePlan != null || planError != null) {
                item(key = "merge_plan_preview", contentType = "plan_preview") {
                    MergePlanPreviewCard(
                        plan = mergePlan,
                        isPlanning = isPlanning,
                        planError = planError,
                        splitFat32Selected = splitFat32,
                        showAllOverridden = showAllOverridden,
                        onToggleShowAllOverridden = { showAllOverridden = !showAllOverridden },
                    )
                }
            }

            if (isMerging || executionError != null || shownResult != null) {
                item(key = "merge_execution_state", contentType = "execution_state") {
                    AnimatedVisibility(
                        visible = isMerging || executionError != null || shownResult != null,
                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                            if (isMerging) {
                                Surface(
                                    shape = PkgStudioShapes.large,
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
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
                                            ContainedLoadingIndicator(modifier = Modifier.size(28.dp))
                                            Text(
                                                text = stringResource(R.string.merge_running_status, packages.size),
                                                style = MaterialTheme.typography.titleSmall,
                                            )
                                        }
                                        ExpressiveWavyProgress(
                                            progress = activeProgressFraction,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }

                            executionError?.let { err ->
                                Surface(
                                    shape = PkgStudioShapes.large,
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(MdSpacing.md),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    ) {
                                        Icon(Icons.Rounded.ErrorOutline, contentDescription = null)
                                        Text(
                                            text = err,
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }

                            shownResult?.let { res ->
                                val outPkg = res.outputFiles.firstOrNull()
                                Surface(
                                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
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
                                            Icon(Icons.Rounded.CheckCircle, contentDescription = null)
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = stringResource(R.string.merge_done_title, formatByteSize(res.totalSize)),
                                                    style = MaterialTheme.typography.titleSmall,
                                                    fontWeight = FontWeight.Bold,
                                                )
                                                Text(
                                                    text = stringResource(
                                                        R.string.merge_done_detail,
                                                        res.itemCount,
                                                        res.outputLabels.joinToString(", "),
                                                    ),
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                            }
                                        }
                                        if (!showDismissButton && outPkg != null) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                            ) {
                                                FilledTonalButton(
                                                    onClick = { onInspectResult(outPkg) },
                                                    shapes = ButtonDefaults.shapes(),
                                                    modifier = Modifier.weight(1f),
                                                ) {
                                                    Text(stringResource(R.string.merge_result_inspect), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                }
                                                OutlinedButton(
                                                    onClick = { onShareResult(outPkg) },
                                                    shapes = ButtonDefaults.shapes(),
                                                    modifier = Modifier.weight(1f),
                                                ) {
                                                    Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                                                    Spacer(Modifier.width(6.dp))
                                                    Text(stringResource(R.string.merge_result_send), maxLines = 1, overflow = TextOverflow.Ellipsis)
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

            if (!showDismissButton) {
                item(key = "merge_inline_action") {
                    val runInteraction = remember { MutableInteractionSource() }
                    Button(
                        onClick = launchMerge,
                        enabled = canExecute,
                        shapes = ButtonDefaults.shapes(),
                        interactionSource = runInteraction,
                        modifier = Modifier
                            .fillMaxWidth()
                            .expressivePressScale(runInteraction, enabled = canExecute),
                    ) {
                        if (isMerging) {
                            ContainedLoadingIndicator(modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                        }
                        Text(stringResource(R.string.merge_action_run))
                    }
                }
            }
        }

        if (showDismissButton) {
            HorizontalDivider()
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                val runInteraction = remember { MutableInteractionSource() }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MdSpacing.md, vertical = MdSpacing.sm),
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        enabled = !isMerging,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = stringResource(
                                if (shownResult != null) R.string.merge_action_done else R.string.merge_action_close,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Button(
                        onClick = launchMerge,
                        enabled = canExecute,
                        shapes = ButtonDefaults.shapes(),
                        interactionSource = runInteraction,
                        modifier = Modifier
                            .weight(1.4f)
                            .expressivePressScale(runInteraction, enabled = canExecute),
                    ) {
                        if (isMerging) {
                            ContainedLoadingIndicator(modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(MdSpacing.xs))
                        }
                        Text(
                            text = stringResource(R.string.merge_action_run),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@StringRes
private fun conflictPolicyLabelRes(policy: MergeConflictPolicy): Int = when (policy) {
    MergeConflictPolicy.KEEP_LAST -> R.string.merge_conflict_last
    MergeConflictPolicy.KEEP_FIRST -> R.string.merge_conflict_first
    MergeConflictPolicy.ERROR_ON_CONFLICT -> R.string.merge_conflict_fail
}

@StringRes
private fun conflictPolicyDescriptionRes(policy: MergeConflictPolicy): Int = when (policy) {
    MergeConflictPolicy.KEEP_LAST -> R.string.merge_conflict_last_desc
    MergeConflictPolicy.KEEP_FIRST -> R.string.merge_conflict_first_desc
    MergeConflictPolicy.ERROR_ON_CONFLICT -> R.string.merge_conflict_fail_desc
}

@Composable
private fun MergePackageItemCard(
    index: Int,
    totalCount: Int,
    file: File,
    sizeBytes: Long?,
    enabled: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val roleLabel = when (index) {
        0 -> stringResource(R.string.merge_role_base)
        1 -> stringResource(R.string.merge_role_patch)
        else -> stringResource(R.string.merge_role_addon, index + 1)
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = CellDroidCardTokens.cardFill(),
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = CellDroidCardTokens.cardBorder(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = MdSpacing.sm, vertical = MdSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
        ) {
            Icon(
                imageVector = Icons.Rounded.Archive,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    Surface(
                        shape = PkgStudioShapes.extraSmall,
                        color = if (index == 0) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                        modifier = Modifier.weight(1f, fill = false),
                    ) {
                        Text(
                            text = roleLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (index == 0) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    sizeBytes?.takeIf { it > 0L }?.let { bytes ->
                        Text(
                            text = formatByteSize(bytes),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
                Text(
                    text = file.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onMoveUp,
                enabled = enabled && index > 0,
            ) {
                Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = stringResource(R.string.merge_move_up))
            }
            IconButton(
                onClick = onMoveDown,
                enabled = enabled && index < totalCount - 1,
            ) {
                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = stringResource(R.string.merge_move_down))
            }
            IconButton(
                onClick = onRemove,
                enabled = enabled,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Delete,
                    contentDescription = stringResource(R.string.merge_remove_pkg),
                    tint = if (enabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun MergeSwitchOptionRow(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Surface(
        shape = PkgStudioShapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = CellDroidCardTokens.cardBorder(),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = MdSpacing.md, vertical = MdSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                enabled = enabled,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun MergePlanPreviewCard(
    plan: PkgMergePlan?,
    isPlanning: Boolean,
    planError: String?,
    splitFat32Selected: Boolean,
    showAllOverridden: Boolean,
    onToggleShowAllOverridden: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
        color = CellDroidCardTokens.cardFill(),
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = CellDroidCardTokens.cardBorder(),
        modifier = Modifier
            .fillMaxWidth()
            .expressiveContentSize(),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Text(
                text = stringResource(R.string.merge_plan_title),
                style = MaterialTheme.typography.titleMedium,
            )

            if (isPlanning) {
                ExpressiveWavyProgress(
                    progress = null,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.merge_plan_loading),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            planError?.let { errorMsg ->
                Surface(
                    shape = PkgStudioShapes.medium,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(MdSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Icon(Icons.Rounded.ErrorOutline, contentDescription = null)
                        Text(
                            text = errorMsg,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            if (plan != null && !isPlanning) {
                Text(
                    text = plan.resolvedContentId,
                    style = MaterialTheme.typography.labelLarge,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                )

                val pillScheme = MaterialTheme.colorScheme
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    MergePlanPill(
                        text = stringResource(R.string.merge_plan_size, formatByteSize(plan.estimatedTotalSize)),
                        containerColor = pillScheme.surfaceContainerHighest,
                        contentColor = pillScheme.onSurface,
                        borderColor = pillScheme.outlineVariant,
                    )
                    MergePlanPill(
                        text = stringResource(R.string.merge_plan_files, plan.fileCount, plan.itemCount),
                        containerColor = pillScheme.surfaceContainerHighest,
                        contentColor = pillScheme.onSurface,
                        borderColor = pillScheme.outlineVariant,
                    )
                    val profileText = if (plan.profile == FolderProfile.CUSTOM_PATH) {
                        stringResource(R.string.merge_plan_profile_custom)
                    } else {
                        stringResource(R.string.merge_plan_profile_standard)
                    }
                    MergePlanPill(
                        text = profileText,
                        containerColor = pillScheme.surfaceContainerHighest,
                        contentColor = pillScheme.onSurface,
                        borderColor = pillScheme.outlineVariant,
                    )
                    MergePlanPill(
                        text = stringResource(
                            if (plan.finalized) R.string.merge_plan_mode_final else R.string.merge_plan_mode_standard,
                        ),
                        containerColor = pillScheme.surfaceContainerHighest,
                        contentColor = pillScheme.onSurface,
                        borderColor = pillScheme.outlineVariant,
                    )
                }

                if (plan.exceedsFat32Limit && !splitFat32Selected) {
                    Surface(
                        shape = PkgStudioShapes.medium,
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(MdSpacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            Icon(Icons.Rounded.WarningAmber, contentDescription = null)
                            Text(
                                text = stringResource(R.string.merge_plan_fat32_warning),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                if (plan.overriddenPaths.isNotEmpty()) {
                    Surface(
                        shape = PkgStudioShapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(MdSpacing.sm),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = stringResource(R.string.merge_plan_overridden, plan.overriddenPaths.size),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                if (plan.overriddenPaths.size > 6) {
                                    TextButton(
                                        onClick = onToggleShowAllOverridden,
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Text(
                                            stringResource(
                                                if (showAllOverridden) R.string.merge_plan_collapse else R.string.merge_plan_show_all,
                                            ),
                                        )
                                    }
                                }
                            }
                            val shownPaths = if (showAllOverridden) {
                                plan.overriddenPaths
                            } else {
                                plan.overriddenPaths.take(6)
                            }
                            shownPaths.forEach { path ->
                                Text(
                                    text = "• $path",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MergePlanPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
    borderColor: Color,
) {
    Surface(
        shape = PkgStudioShapes.small,
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}
