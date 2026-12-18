package dev.celldroid.kit.ui.screens.pkgstudio

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.CompareArrows
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.MergeType
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.BatchPrediction
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.celldroid.core.crypto.KeyCapability
import dev.celldroid.core.crypto.UserKeyVaultStatus
import dev.celldroid.core.service.PkgDiffReport
import dev.celldroid.core.service.PkgMergePlan
import dev.celldroid.core.service.PkgMergeResult
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.core.service.UnpackFolderNaming
import dev.celldroid.core.service.UnpackPreset
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.kit.R
import dev.celldroid.kit.data.SfoEditorState
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.model.SfoFieldUi
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.descriptionRes
import dev.celldroid.kit.ui.components.labelRes
import dev.celldroid.kit.ui.screens.inspector.PkgDiffContent
import dev.celldroid.kit.ui.screens.inspector.PkgMergeContent
import dev.celldroid.kit.ui.screens.sfo.SfoEditorScreen
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File

private data class ModifyMenuOption(
    val tool: PkgModifyTool,
    val titleRes: Int,
    val descRes: Int,
    val icon: ImageVector,
)

private val ModifyOptions = listOf(
    ModifyMenuOption(PkgModifyTool.CONVERT, R.string.modify_convert_title, R.string.modify_convert_desc, Icons.Rounded.Autorenew),
    ModifyMenuOption(PkgModifyTool.MERGE, R.string.modify_merge_title, R.string.modify_merge_desc, Icons.AutoMirrored.Rounded.MergeType),
    ModifyMenuOption(PkgModifyTool.SFO_EDITOR, R.string.modify_sfo_title, R.string.modify_sfo_desc, Icons.Rounded.EditNote),
    ModifyMenuOption(PkgModifyTool.PATCH, R.string.modify_patch_title, R.string.modify_patch_desc, Icons.Rounded.Build),
    ModifyMenuOption(PkgModifyTool.DIFF, R.string.modify_diff_title, R.string.modify_diff_desc, Icons.AutoMirrored.Rounded.CompareArrows),
    ModifyMenuOption(PkgModifyTool.BATCH_UNPACK, R.string.modify_batch_title, R.string.modify_batch_desc, Icons.Rounded.BatchPrediction),
    ModifyMenuOption(PkgModifyTool.SIGN_CRYPTO, R.string.modify_sign_crypto_title, R.string.modify_sign_crypto_desc, Icons.Rounded.Key),
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun PkgModifyScreen(
    showToolList: Boolean,
    activeTool: PkgModifyTool,
    session: PkgStudioSessionState,
    sfoEditor: SfoEditorState?,
    backupSfoOnSave: Boolean,
    defaultPackagesDir: String,
    activeTask: PkgTaskUi?,
    onSelectTool: (PkgModifyTool) -> Unit,
    onBackToToolList: () -> Unit,
    // Convert
    onPickConvertLocal: () -> Unit,
    onPickConvertSaf: () -> Unit,
    onConvertLocal: (File, PkgOutputMode, Boolean) -> Unit,
    onConvertSafToSaf: (PkgOutputMode, Boolean) -> Unit,
    // Merge
    onAddMergePkg: () -> Unit,
    onRemoveMergePkg: (Int) -> Unit,
    onMoveMergeUp: (Int) -> Unit,
    onMoveMergeDown: (Int) -> Unit,
    onPickMergeOutputDir: () -> Unit,
    onPickMergeSafOutputTree: () -> Unit,
    onClearMergeSafOutputTree: () -> Unit,
    planMerge: suspend (List<File>, dev.celldroid.core.service.MergeOptions) -> PkgMergePlan,
    mergePackages: suspend (List<File>, File, dev.celldroid.core.service.MergeOptions) -> PkgMergeResult,
    onStartMerge: (List<File>, File, dev.celldroid.core.service.MergeOptions) -> Unit,
    // SFO
    onPickSfoFile: () -> Unit,
    onLoadSfoPath: (String) -> Unit,
    onImportSfoXml: () -> Unit,
    onExportSfoXml: (File, List<SfoFieldUi>) -> Unit,
    onExportSfoReadableReport: (List<SfoFieldUi>) -> Unit,
    onCreateSfoFromPreset: (SfoPresetKind, String, String, String, String, String) -> Unit,
    onToggleSfoBackup: (Boolean) -> Unit,
    onSaveSfo: (File, List<SfoFieldUi>) -> Unit,
    onDismissSfoNotice: () -> Unit,
    // Patch
    onPickPatchBasePkg: () -> Unit,
    onPickPatchInjectFile: () -> Unit,
    onStartPatch: (outputFile: File, replacements: List<PkgVirtualEntry>, removals: Set<String>, clampMinFw: Boolean) -> Unit,
    suggestUniquePatchName: (File) -> String,
    // Diff
    onPickDiffFirstLocal: () -> Unit,
    onPickDiffFirstSaf: () -> Unit,
    onPickDiffSecondLocal: () -> Unit,
    onPickDiffSecondSaf: () -> Unit,
    onCancelDiff: () -> Unit,
    // Batch
    onPickBatchConvertSource: () -> Unit,
    onPickBatchConvertOutput: () -> Unit,
    onRunBatchConvertOrVerify: (verifyOnly: Boolean, PkgOutputMode) -> Unit,
    onPickBatchUnpackSource: () -> Unit,
    onPickBatchUnpackOutput: () -> Unit,
    onRunBatchUnpack: (UnpackPreset, UnpackFolderNaming, Boolean) -> Unit,
    // Result actions
    onInspectFile: (File) -> Unit,
    onShareFile: (File) -> Unit,
    // User-key signing & crypto
    keyVaultStatus: UserKeyVaultStatus = UserKeyVaultStatus(),
    onOpenKeysSettings: () -> Unit = {},
    onPickSignCryptoInput: () -> Unit = {},
    onRunSelfCrypto: (SelfCryptoAction) -> Unit = {},
    onRunEdatCrypto: (encrypt: Boolean, contentId: String, version: Int, isSdat: Boolean) -> Unit = { _, _, _, _ -> },
    onRunCreateC00: (contentId: String) -> Unit = {},
    contentBottomPadding: Dp = 104.dp,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val targetScreen: PkgModifyTool? = if (showToolList) null else activeTool

    AnimatedContent(
        targetState = targetScreen,
        transitionSpec = { PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme) },
        label = "pkgModifyScreenMode",
        modifier = modifier.fillMaxSize(),
    ) { selectedTool ->
        if (selectedTool == null) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = MdSpacing.md,
                    top = MdSpacing.xs,
                    end = MdSpacing.md,
                    bottom = contentBottomPadding,
                ),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                item(key = "modify_header_hint") {
                    Text(
                        text = stringResource(R.string.pkg_modify_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                    )
                }
                ModifyOptions.forEach { option ->
                    item(key = "modify_opt_${option.tool.name}") {
                        Surface(
                            shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                            color = CellDroidCardTokens.cardFill(),
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            border = CellDroidCardTokens.cardBorder(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(CellDroidCardTokens.OuterCorner))
                                .clickable { onSelectTool(option.tool) },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 68.dp)
                                    .padding(MdSpacing.md),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.md),
                            ) {
                                ExpressiveIconContainer(
                                    icon = option.icon,
                                    containerSize = 44.dp,
                                    iconSize = 22.dp,
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = stringResource(option.titleRes),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = stringResource(option.descRes),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        } else {
            val activeMeta = ModifyOptions.firstOrNull { it.tool == selectedTool }
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MdSpacing.md, vertical = MdSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    FilledTonalButton(
                        onClick = onBackToToolList,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.pkg_back_to_modify))
                    }
                    activeMeta?.let {
                        Text(
                            text = stringResource(it.titleRes),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(start = 6.dp),
                        )
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when (selectedTool) {
                        PkgModifyTool.CONVERT -> ModifyConvertSection(
                            session = session,
                            onPickLocal = onPickConvertLocal,
                            onPickSaf = onPickConvertSaf,
                            onConvertLocal = onConvertLocal,
                            onConvertSafToSaf = onConvertSafToSaf,
                            onInspectFile = onInspectFile,
                            onShareFile = onShareFile,
                            contentBottomPadding = contentBottomPadding,
                        )

                        PkgModifyTool.MERGE -> PkgMergeContent(
                            packages = session.mergeSourcePackages,
                            outputDir = session.mergePickedOutputDir ?: defaultPackagesDir,
                            onAddPackageClick = onAddMergePkg,
                            onRemovePackage = onRemoveMergePkg,
                            onMoveUp = onMoveMergeUp,
                            onMoveDown = onMoveMergeDown,
                            onPickOutputDir = onPickMergeOutputDir,
                            planMergePackages = planMerge,
                            mergePackages = mergePackages,
                            safOutputTreeLabel = session.mergeSafOutputTreeLabel,
                            onPickSafOutputTree = onPickMergeSafOutputTree,
                            onClearSafOutputTree = onClearMergeSafOutputTree,
                            onInspectResult = onInspectFile,
                            onShareResult = onShareFile,
                            persistedResult = session.lastMergeResult,
                            activeProgressFraction = activeTask?.progressFraction,
                            isMergingExternal = session.isMerging,
                            mergeErrorExternal = session.mergeError,
                            onStartMerge = onStartMerge,
                            contentBottomPadding = contentBottomPadding,
                        )

                        PkgModifyTool.SFO_EDITOR -> ModifySfoSection(
                            sfoEditor = sfoEditor,
                            backupSfoOnSave = backupSfoOnSave,
                            sfoSavedNotice = session.sfoSavedNotice,
                            sfoReportNotice = session.sfoReportNotice,
                            isSavingSfo = session.isSavingSfo,
                            onPickSfoFile = onPickSfoFile,
                            onLoadSfoPath = onLoadSfoPath,
                            onImportSfoXml = onImportSfoXml,
                            onExportSfoXml = onExportSfoXml,
                            onExportReadableReport = onExportSfoReadableReport,
                            onCreateSfoFromPreset = onCreateSfoFromPreset,
                            onToggleBackup = onToggleSfoBackup,
                            onSaveSfo = onSaveSfo,
                            onDismissNotice = onDismissSfoNotice,
                            contentBottomPadding = contentBottomPadding,
                        )

                        PkgModifyTool.PATCH -> ModifyPatchSection(
                            session = session,
                            defaultPackagesDir = defaultPackagesDir,
                            onPickBasePkg = onPickPatchBasePkg,
                            onPickInjectFile = onPickPatchInjectFile,
                            onStartPatch = onStartPatch,
                            suggestUniquePatchName = suggestUniquePatchName,
                            onInspectFile = onInspectFile,
                            onShareFile = onShareFile,
                            contentBottomPadding = contentBottomPadding,
                        )

                        PkgModifyTool.DIFF -> PkgDiffContent(
                            firstLabel = session.diffFirstLabel,
                            secondLabel = session.diffSecondLabel,
                            isComparing = session.isComparingDiff,
                            report = session.diffReport,
                            onPickFirstLocal = onPickDiffFirstLocal,
                            onPickFirstSaf = onPickDiffFirstSaf,
                            onPickSecondLocal = onPickDiffSecondLocal,
                            onPickSecondSaf = onPickDiffSecondSaf,
                            onCancelCompare = onCancelDiff,
                            contentBottomPadding = contentBottomPadding,
                        )

                        PkgModifyTool.BATCH_UNPACK -> ModifyBatchSection(
                            session = session,
                            defaultPackagesDir = defaultPackagesDir,
                            onPickConvertSource = onPickBatchConvertSource,
                            onPickConvertOutput = onPickBatchConvertOutput,
                            onRunBatchConvertOrVerify = onRunBatchConvertOrVerify,
                            onPickUnpackSource = onPickBatchUnpackSource,
                            onPickUnpackOutput = onPickBatchUnpackOutput,
                            onRunBatchUnpack = onRunBatchUnpack,
                            contentBottomPadding = contentBottomPadding,
                        )

                        PkgModifyTool.SIGN_CRYPTO -> ModifySignCryptoSection(
                            session = session,
                            keyVaultStatus = keyVaultStatus,
                            isBusy = activeTask != null,
                            onOpenKeysSettings = onOpenKeysSettings,
                            onPickInput = onPickSignCryptoInput,
                            onRunSelfCrypto = onRunSelfCrypto,
                            onRunEdatCrypto = onRunEdatCrypto,
                            onRunCreateC00 = onRunCreateC00,
                            onShareFile = onShareFile,
                            contentBottomPadding = contentBottomPadding,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ModifyConvertSection(
    session: PkgStudioSessionState,
    onPickLocal: () -> Unit,
    onPickSaf: () -> Unit,
    onConvertLocal: (File, PkgOutputMode, Boolean) -> Unit,
    onConvertSafToSaf: (PkgOutputMode, Boolean) -> Unit,
    onInspectFile: (File) -> Unit,
    onShareFile: (File) -> Unit,
    contentBottomPadding: Dp,
) {
    var targetMode by rememberSaveable { mutableStateOf(PkgOutputMode.FINALIZED_HAN) }
    var splitFat32 by rememberSaveable { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    val sourceFile = session.convertSourceFile
    val safUri = session.convertSourceSafUri
    val sourceLabel = sourceFile?.name ?: session.convertSourceSafName
    val canConvert = sourceFile != null || safUri != null

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = MdSpacing.md, top = MdSpacing.xs, end = MdSpacing.md, bottom = contentBottomPadding),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        item(key = "convert_card") {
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
                    Text(stringResource(R.string.convert_source_label), style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = sourceLabel ?: stringResource(R.string.convert_pick_first),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = if (sourceLabel != null) FontFamily.Monospace else FontFamily.Default,
                        color = if (sourceLabel != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                        FilledTonalButton(
                            onClick = onPickLocal,
                            shapes = ButtonDefaults.shapes(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.action_pick_file), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = onPickSaf,
                            shapes = ButtonDefaults.shapes(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.storage_pick_system_short), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                        PkgOutputMode.entries.forEachIndexed { idx, mode ->
                            val shapes = if (idx == 0) {
                                ButtonGroupDefaults.connectedLeadingButtonShapes()
                            } else {
                                ButtonGroupDefaults.connectedTrailingButtonShapes()
                            }
                            TonalToggleButton(
                                checked = targetMode == mode,
                                onCheckedChange = { if (it) targetMode = mode },
                                shapes = shapes,
                                colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(stringResource(mode.labelRes), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Text(
                        text = stringResource(targetMode.descriptionRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(stringResource(R.string.convert_split_fat32), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            Switch(checked = splitFat32, onCheckedChange = { splitFat32 = it })
                        }
                    }

                    Button(
                        onClick = {
                            if (sourceFile != null) {
                                onConvertLocal(sourceFile, targetMode, splitFat32)
                            } else if (safUri != null) {
                                onConvertSafToSaf(targetMode, splitFat32)
                            }
                        },
                        enabled = canConvert,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.convert_start))
                    }
                }
            }
        }

        session.lastConvertResult?.let { res ->
            val outPkg = res.outputFiles.firstOrNull()
            item(key = "convert_result_card") {
                PkgNextStepsResultCard(
                    title = stringResource(R.string.convert_result_title),
                    subtitle = res.outputLabels.joinToString(", ").ifBlank { outPkg?.name.orEmpty() },
                    inspectFile = outPkg,
                    onInspectFile = onInspectFile,
                    onShareFile = onShareFile,
                )
            }
        }
    }
}

@Composable
private fun ModifySfoSection(
    sfoEditor: SfoEditorState?,
    backupSfoOnSave: Boolean,
    sfoSavedNotice: String?,
    sfoReportNotice: String?,
    isSavingSfo: Boolean,
    onPickSfoFile: () -> Unit,
    onLoadSfoPath: (String) -> Unit,
    onImportSfoXml: () -> Unit,
    onExportSfoXml: (File, List<SfoFieldUi>) -> Unit,
    onExportReadableReport: (List<SfoFieldUi>) -> Unit,
    onCreateSfoFromPreset: (SfoPresetKind, String, String, String, String, String) -> Unit,
    onToggleBackup: (Boolean) -> Unit,
    onSaveSfo: (File, List<SfoFieldUi>) -> Unit,
    onDismissNotice: () -> Unit,
    contentBottomPadding: Dp,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        if (!sfoReportNotice.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MdSpacing.md, vertical = MdSpacing.xs),
            ) {
                Text(
                    text = sfoReportNotice,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    maxLines = 8,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(MdSpacing.sm),
                )
            }
        }
        SfoEditorScreen(
            editorState = sfoEditor,
            backupEnabled = backupSfoOnSave,
            savedNotice = sfoSavedNotice,
            onPickSfoFile = onPickSfoFile,
            onLoadSfoPath = onLoadSfoPath,
            onImportSfoXml = onImportSfoXml,
            onExportSfoXml = onExportSfoXml,
            onCreateFromPreset = onCreateSfoFromPreset,
            onToggleBackup = onToggleBackup,
            onSaveSfo = onSaveSfo,
            onDismissNotice = onDismissNotice,
            onExportReadableReport = onExportReadableReport,
            isSaving = isSavingSfo,
            contentBottomPadding = contentBottomPadding,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ModifyPatchSection(
    session: PkgStudioSessionState,
    defaultPackagesDir: String,
    onPickBasePkg: () -> Unit,
    onPickInjectFile: () -> Unit,
    onStartPatch: (outputFile: File, replacements: List<PkgVirtualEntry>, removals: Set<String>, clampMinFw: Boolean) -> Unit,
    suggestUniquePatchName: (File) -> String,
    onInspectFile: (File) -> Unit,
    onShareFile: (File) -> Unit,
    contentBottomPadding: Dp,
) {
    val draft = session.patchDraft
    val basePkg = draft?.source ?: session.patchSourceFile
    val replacement = draft?.replacement
    val removals = draft?.removals.orEmpty()
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    var injectTargetPath by rememberSaveable(basePkg?.absolutePath, replacement?.path) {
        mutableStateOf(replacement?.path.orEmpty())
    }
    var outFileName by rememberSaveable(basePkg?.absolutePath) {
        mutableStateOf(basePkg?.let(suggestUniquePatchName) ?: "patched.pkg")
    }
    var clampMinFw by rememberSaveable { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(basePkg?.absolutePath) {
        if (basePkg != null) outFileName = suggestUniquePatchName(basePkg)
    }

    val cleanOutName = outFileName.trim()
    val validOutName = cleanOutName.length > 4 &&
        cleanOutName.endsWith(".pkg", ignoreCase = true) &&
        '/' !in cleanOutName &&
        '\\' !in cleanOutName
    val validPath = replacement == null || runCatching {
        PkgVirtualEntry.normalizePath(injectTargetPath) == injectTargetPath.trim()
    }.getOrDefault(false)
    val hasChanges = replacement != null || removals.isNotEmpty() || clampMinFw

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = MdSpacing.md, top = MdSpacing.xs, end = MdSpacing.md, bottom = contentBottomPadding),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        item(key = "patch_card") {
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
                    Text(stringResource(R.string.patch_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = basePkg?.let { stringResource(R.string.patch_source, it.name) }
                            ?: stringResource(R.string.pick_pkg),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (basePkg != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                        FilledTonalButton(onClick = onPickBasePkg, shapes = ButtonDefaults.shapes(), modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.pick_pkg), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = onPickInjectFile,
                            enabled = basePkg != null,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.pick_patch_file), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    when (replacement) {
                        is PkgVirtualEntry.FromFile -> {
                            Text(stringResource(R.string.patch_local, replacement.file.name), style = MaterialTheme.typography.bodySmall)
                            OutlinedTextField(
                                value = injectTargetPath,
                                onValueChange = { injectTargetPath = it },
                                label = { Text(stringResource(R.string.patch_path)) },
                                supportingText = { Text(stringResource(R.string.patch_hint)) },
                                isError = !validPath,
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        is PkgVirtualEntry.FromBytes -> {
                            Text(stringResource(R.string.patch_replace, replacement.path), style = MaterialTheme.typography.bodySmall)
                        }
                        is PkgVirtualEntry.Directory, null -> Unit
                    }

                    if (removals.isNotEmpty()) {
                        Text(stringResource(R.string.patch_remove, removals.size), style = MaterialTheme.typography.bodySmall)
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
                        Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(stringResource(R.string.packer_clamp_fw_340), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                Switch(checked = clampMinFw, onCheckedChange = { clampMinFw = it })
                            }
                            OutlinedTextField(
                                value = outFileName,
                                onValueChange = { outFileName = it },
                                label = { Text(stringResource(R.string.patch_name)) },
                                isError = !validOutName,
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(stringResource(R.string.patch_destination, defaultPackagesDir), style = MaterialTheme.typography.bodySmall)
                        }
                    }

                    Button(
                        onClick = {
                            val finalEntry = if (replacement is PkgVirtualEntry.FromFile) {
                                replacement.copy(path = injectTargetPath.trim())
                            } else {
                                replacement
                            }
                            onStartPatch(
                                File(defaultPackagesDir, cleanOutName),
                                listOfNotNull(finalEntry),
                                removals,
                                clampMinFw,
                            )
                        },
                        enabled = basePkg != null && validOutName && validPath && hasChanges,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.patch_generate))
                    }
                }
            }
        }

        session.lastPatchResult?.let { res ->
            val outPkg = res.outputFiles.firstOrNull()
            item(key = "patch_result_card") {
                PkgNextStepsResultCard(
                    title = stringResource(R.string.pkg_result_next_steps),
                    subtitle = res.outputLabels.joinToString(", ").ifBlank { outPkg?.name.orEmpty() },
                    inspectFile = outPkg,
                    onInspectFile = onInspectFile,
                    onShareFile = onShareFile,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ModifyBatchSection(
    session: PkgStudioSessionState,
    defaultPackagesDir: String,
    onPickConvertSource: () -> Unit,
    onPickConvertOutput: () -> Unit,
    onRunBatchConvertOrVerify: (verifyOnly: Boolean, PkgOutputMode) -> Unit,
    onPickUnpackSource: () -> Unit,
    onPickUnpackOutput: () -> Unit,
    onRunBatchUnpack: (UnpackPreset, UnpackFolderNaming, Boolean) -> Unit,
    contentBottomPadding: Dp,
) {
    // 0 = verificar, 1 = converter, 2 = extrair tudo
    var batchAction by rememberSaveable { mutableIntStateOf(0) }
    var targetMode by rememberSaveable { mutableStateOf(PkgOutputMode.FINALIZED_HAN) }
    var unpackPreset by rememberSaveable { mutableStateOf(UnpackPreset.ALL) }
    var unpackNaming by rememberSaveable { mutableStateOf(UnpackFolderNaming.PACKAGE_NAME) }
    var cumulativeFolder by rememberSaveable { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    val isUnpack = batchAction == 2
    val srcDir = if (isUnpack) session.batchUnpackSourceDir else session.convertBatchSourceDir
    val outDir = if (isUnpack) {
        session.batchUnpackOutputDir
    } else {
        session.convertBatchOutputDir ?: File(defaultPackagesDir)
    }
    val summary = if (isUnpack) session.lastBatchUnpackSummary else session.lastBatchSummary
    val sameConvertDir = batchAction == 1 &&
        srcDir != null &&
        outDir != null &&
        runCatching { srcDir.canonicalFile == outDir.canonicalFile }.getOrDefault(false)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = MdSpacing.md, top = MdSpacing.xs, end = MdSpacing.md, bottom = contentBottomPadding),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        item(key = "batch_card") {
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
                    Text(stringResource(R.string.batch_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.batch_scope), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                        listOf(R.string.action_verify, R.string.action_convert, R.string.batch_action_unpack).forEachIndexed { idx, labelRes ->
                            val shapes = when (idx) {
                                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                2 -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                            }
                            TonalToggleButton(
                                checked = batchAction == idx,
                                onCheckedChange = { if (it) batchAction = idx },
                                shapes = shapes,
                                colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(stringResource(labelRes), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = { if (isUnpack) onPickUnpackSource() else onPickConvertSource() },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(srcDir?.absolutePath ?: stringResource(R.string.pick_source_folder), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }

                    if (batchAction == 1 || isUnpack) {
                        OutlinedButton(
                            onClick = { if (isUnpack) onPickUnpackOutput() else onPickConvertOutput() },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(outDir?.absolutePath ?: stringResource(R.string.output_folder), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    if (batchAction == 1) {
                        Text(stringResource(R.string.batch_mode), style = MaterialTheme.typography.labelLarge)
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                            PkgOutputMode.entries.forEachIndexed { idx, mode ->
                                val shapes = if (idx == 0) {
                                    ButtonGroupDefaults.connectedLeadingButtonShapes()
                                } else {
                                    ButtonGroupDefaults.connectedTrailingButtonShapes()
                                }
                                TonalToggleButton(
                                    checked = targetMode == mode,
                                    onCheckedChange = { if (it) targetMode = mode },
                                    shapes = shapes,
                                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                    modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(stringResource(mode.labelRes), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                        if (sameConvertDir) {
                            Text(stringResource(R.string.batch_warning), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }

                    if (isUnpack) {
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
                            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                Text(stringResource(R.string.unpack_preset_label), style = MaterialTheme.typography.labelLarge)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                    UnpackPreset.entries.forEach { preset ->
                                        FilterChip(
                                            selected = unpackPreset == preset,
                                            onClick = { unpackPreset = preset },
                                            label = { Text(stringResource(unpackPresetLabelRes(preset))) },
                                        )
                                    }
                                }
                                Text(stringResource(R.string.unpack_naming_label), style = MaterialTheme.typography.labelLarge)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                    UnpackFolderNaming.entries.forEach { naming ->
                                        FilterChip(
                                            selected = unpackNaming == naming,
                                            onClick = { unpackNaming = naming },
                                            label = { Text(stringResource(unpackNamingLabelRes(naming))) },
                                        )
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(stringResource(R.string.batch_unpack_cumulative), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                    Switch(checked = cumulativeFolder, onCheckedChange = { cumulativeFolder = it })
                                }
                            }
                        }
                    }

                    Button(
                        onClick = {
                            if (isUnpack) {
                                onRunBatchUnpack(unpackPreset, unpackNaming, cumulativeFolder)
                            } else {
                                onRunBatchConvertOrVerify(batchAction == 0, targetMode)
                            }
                        },
                        enabled = srcDir != null && !sameConvertDir,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.batch_start))
                    }
                }
            }
        }

        summary?.let { rep ->
            item(key = "batch_result_card") {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = CellDroidCardTokens.cardFill(),
                    border = CellDroidCardTokens.cardBorder(accent = rep.failureCount == 0),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                            Icon(
                                imageVector = if (rep.failureCount == 0) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = if (rep.failureCount == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                            )
                            Text(
                                text = stringResource(R.string.pkg_msg_batch_done, rep.successCount, rep.failureCount),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        if (rep.outputDir != null) {
                            Text(
                                text = rep.outputDir.absolutePath,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (rep.failureDetails.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.batch_failures_title, rep.failureDetails.size),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.error,
                            )
                            rep.failureDetails.forEach { detail ->
                                Text(
                                    text = "• $detail",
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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PkgNextStepsResultCard(
    title: String,
    subtitle: String,
    inspectFile: File?,
    onInspectFile: (File) -> Unit,
    onShareFile: (File) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
        color = CellDroidCardTokens.cardFill(),
        border = CellDroidCardTokens.cardBorder(accent = true),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (inspectFile != null) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                    FilledTonalButton(
                        onClick = { onInspectFile(inspectFile) },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.packer_inspect_result))
                    }
                    OutlinedButton(
                        onClick = { onShareFile(inspectFile) },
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

internal fun unpackPresetLabelRes(preset: UnpackPreset): Int = when (preset) {
    UnpackPreset.ALL -> R.string.unpack_preset_all
    UnpackPreset.ROOT_INFO_MEDIA -> R.string.unpack_preset_metadata
    UnpackPreset.TROPHIES_ONLY -> R.string.unpack_preset_trophies
    UnpackPreset.C00_ONLY -> R.string.unpack_preset_c00
}

internal fun unpackNamingLabelRes(naming: UnpackFolderNaming): Int = when (naming) {
    UnpackFolderNaming.PACKAGE_NAME -> R.string.unpack_naming_pkg_name
    UnpackFolderNaming.INSTALL_DIRECTORY -> R.string.unpack_naming_install_dir
    UnpackFolderNaming.CONTENT_ID -> R.string.unpack_naming_folder_cid
    UnpackFolderNaming.TITLE_ID -> R.string.unpack_naming_title_id
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ModifySignCryptoSection(
    session: PkgStudioSessionState,
    keyVaultStatus: UserKeyVaultStatus,
    isBusy: Boolean,
    onOpenKeysSettings: () -> Unit,
    onPickInput: () -> Unit,
    onRunSelfCrypto: (SelfCryptoAction) -> Unit,
    onRunEdatCrypto: (encrypt: Boolean, contentId: String, version: Int, isSdat: Boolean) -> Unit,
    onRunCreateC00: (contentId: String) -> Unit,
    onShareFile: (File) -> Unit,
    contentBottomPadding: Dp,
) {
    val scheme = MaterialTheme.colorScheme
    val caps = keyVaultStatus.capabilities
    val canSignSelf = KeyCapability.SIGN_SELF in caps
    val canDecryptSelf = KeyCapability.DECRYPT_SELF in caps
    val canEdat = KeyCapability.ENCRYPT_EDAT in caps || KeyCapability.DECRYPT_EDAT in caps
    val canC00 = KeyCapability.CREATE_C00_EDAT in caps
    var contentId by rememberSaveable { mutableStateOf("") }
    var edatVersion by rememberSaveable { mutableIntStateOf(3) }
    var isSdat by rememberSaveable { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = MdSpacing.md, end = MdSpacing.md, top = MdSpacing.xs, bottom = contentBottomPadding),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        if (!keyVaultStatus.hasKeys) {
            item(key = "sign_crypto_missing") {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = scheme.secondaryContainer,
                    contentColor = scheme.onSecondaryContainer,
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
                            Icon(Icons.Rounded.Lock, contentDescription = null)
                            Text(
                                text = stringResource(R.string.sign_crypto_missing_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Text(
                            text = stringResource(R.string.sign_crypto_missing_body),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(
                            onClick = onOpenKeysSettings,
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.sign_crypto_open_keys))
                        }
                    }
                }
            }
        }

        item(key = "sign_crypto_input") {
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
                    OutlinedButton(
                        onClick = onPickInput,
                        enabled = !isBusy && keyVaultStatus.hasKeys,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = session.signCryptoInputFile?.name ?: stringResource(R.string.sign_crypto_pick_input),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        item(key = "sign_crypto_self_card") {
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
                        text = stringResource(R.string.sign_crypto_self_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val hasFile = session.signCryptoInputFile != null
                    Button(
                        onClick = { onRunSelfCrypto(SelfCryptoAction.SIGN_ELF) },
                        enabled = !isBusy && hasFile && canSignSelf,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.sign_crypto_sign_self))
                    }
                    FilledTonalButton(
                        onClick = { onRunSelfCrypto(SelfCryptoAction.DECRYPT_SELF) },
                        enabled = !isBusy && hasFile && canDecryptSelf,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.sign_crypto_decrypt_self), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = { onRunSelfCrypto(SelfCryptoAction.RESIGN_SELF) },
                        enabled = !isBusy && hasFile && canSignSelf && canDecryptSelf,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.sign_crypto_resign_self), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        item(key = "sign_crypto_edat_card") {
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
                        text = stringResource(R.string.sign_crypto_edat_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    OutlinedTextField(
                        value = contentId,
                        onValueChange = { contentId = it },
                        enabled = !isBusy && keyVaultStatus.hasKeys,
                        label = { Text(stringResource(R.string.sign_crypto_cid_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                        listOf(2, 3, 4).forEach { ver ->
                            FilterChip(
                                selected = edatVersion == ver,
                                onClick = { edatVersion = ver },
                                enabled = !isBusy && canEdat,
                                label = { Text("v$ver") },
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = MdSpacing.minTouchTarget)
                            .clip(MaterialTheme.shapes.small)
                            .toggleable(
                                value = isSdat,
                                enabled = !isBusy && canEdat,
                                role = Role.Switch,
                                onValueChange = { isSdat = it },
                            )
                            .padding(horizontal = MdSpacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.sign_crypto_sdat_toggle),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = isSdat, onCheckedChange = null, enabled = !isBusy && canEdat)
                    }
                    val hasFile = session.signCryptoInputFile != null
                    val hasCid = contentId.trim().isNotEmpty()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Button(
                            onClick = { onRunEdatCrypto(true, contentId.trim(), edatVersion, isSdat) },
                            enabled = !isBusy && hasFile && hasCid && canEdat,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = stringResource(R.string.sign_crypto_encrypt_edat),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        FilledTonalButton(
                            onClick = { onRunEdatCrypto(false, contentId.trim(), edatVersion, isSdat) },
                            enabled = !isBusy && hasFile && canEdat,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = stringResource(R.string.sign_crypto_decrypt_edat),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = { onRunCreateC00(contentId.trim()) },
                        enabled = !isBusy && hasCid && canC00,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.sign_crypto_create_c00))
                    }
                }
            }
        }

        val lastOut = session.lastSignCryptoOutput
        if (lastOut != null) {
            item(key = "sign_crypto_result") {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = CellDroidCardTokens.cardFill(),
                    border = CellDroidCardTokens.cardBorder(accent = true),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                            Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = scheme.primary)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.sign_crypto_done_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                Text(
                                    session.lastSignCryptoSummary.orEmpty().ifBlank { lastOut.name },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = { onShareFile(lastOut) },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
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
