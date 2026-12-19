package dev.celldroid.kit.ui.screens.isotools

import androidx.compose.animation.AnimatedContent
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.runtime.remember
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.celldroid.core.crypto.KeyCapability
import dev.celldroid.core.crypto.UserKeyVaultStatus
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.isokit.IsoHeaderKind
import dev.celldroid.isokit.IsoWebmanTag
import dev.celldroid.isokit.MselfContainerTools
import dev.celldroid.isokit.PsarcCompression
import dev.celldroid.kit.R
import dev.celldroid.kit.model.ContentIdValidator
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.cfw2OfwIssueLabelRes
import dev.celldroid.kit.ui.components.isoHeaderKindLabelRes
import dev.celldroid.kit.ui.components.psarcCompressionLabelRes
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File

private data class IsoConvertMenuOption(
    val tool: IsoConvertTool,
    val titleRes: Int,
    val descRes: Int,
    val icon: ImageVector,
)

private val ConvertMenuOptions = listOf(
    IsoConvertMenuOption(
        IsoConvertTool.CRYPTO_HEADER,
        R.string.iso_conv_crypto_title,
        R.string.iso_conv_crypto_desc,
        Icons.Rounded.Lock,
    ),
    IsoConvertMenuOption(
        IsoConvertTool.STREAMING_EDIT,
        R.string.iso_conv_stream_title,
        R.string.iso_conv_stream_desc,
        Icons.Rounded.Build,
    ),
    IsoConvertMenuOption(
        IsoConvertTool.RENAME_SIDECARS,
        R.string.iso_conv_rename_title,
        R.string.iso_conv_rename_desc,
        Icons.Rounded.DriveFileRenameOutline,
    ),
    IsoConvertMenuOption(
        IsoConvertTool.CLASSIC_FORMATS,
        R.string.iso_conv_classic_title,
        R.string.iso_conv_classic_desc,
        Icons.Rounded.Autorenew,
    ),
    IsoConvertMenuOption(
        IsoConvertTool.GAME_CONTAINERS,
        R.string.iso_conv_containers_title,
        R.string.iso_conv_containers_desc,
        Icons.Rounded.Archive,
    ),
    IsoConvertMenuOption(
        IsoConvertTool.CLASSIC2_AND_PKG,
        R.string.iso_conv_pkg_bridge_title,
        R.string.iso_conv_pkg_bridge_desc,
        Icons.Rounded.Inventory2,
    ),
)

private fun suggestBridgeContentId(rawTitleId: String): String {
    val safeTitle = rawTitleId.uppercase().filter { it.isLetterOrDigit() }.padEnd(9, '0').take(9)
    return "UP0001-${safeTitle}_00-0000000000000000"
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun IsoConvertTabScreen(
    showToolList: Boolean,
    activeTool: IsoConvertTool,
    session: IsoToolsSessionState,
    keyVaultStatus: UserKeyVaultStatus,
    onSelectTool: (IsoConvertTool) -> Unit,
    onBackToToolList: () -> Unit,
    onOpenKeysSettings: () -> Unit,
    // 1. CRYPTO_HEADER (#29, #30)
    onPickCryptoLocalIso: () -> Unit,
    onPickCryptoSafIso: () -> Unit,
    onCryptoKeyHexChange: (String) -> Unit,
    onPickCryptoKeyLocal: () -> Unit,
    onPickCryptoKeySaf: () -> Unit,
    onPickCryptoSafOutTree: () -> Unit,
    onClearCryptoSafOutTree: () -> Unit,
    onRunTransformCrypto: (encrypt: Boolean, splitFat32: Boolean) -> Unit,
    onDetectHeader: () -> Unit,
    onStripHeader: () -> Unit,
    // 2. STREAMING_EDIT (#31–#34)
    onPickStreamingSourceIso: () -> Unit,
    onPickStreamingInjectFile: () -> Unit,
    onClearStreamingInjectFile: () -> Unit,
    onPickStreamingSafOutTree: () -> Unit,
    onClearStreamingSafOutTree: () -> Unit,
    onRunStreamingPatch: (targetIsoPath: String?, removalPaths: Set<String>) -> Unit,
    onRunShrinkRemoveUpdate: () -> Unit,
    onRunInjectOrExportLic: (titleId: String, exportStandaloneOnly: Boolean) -> Unit,
    onRunPatchMinFirmware: (targetVersion: String, inPlace: Boolean) -> Unit,
    onPickGamePatcherFolder: () -> Unit,
    onRunGamePatcher: (targetVersion: String, resignExecutables: Boolean, includeModules: Boolean) -> Unit,
    // 3. RENAME_SIDECARS (#37, #45)
    onPickRenameSourceIso: () -> Unit,
    previewWebmanRename: (title: String, titleId: String?, tags: Set<IsoWebmanTag>, allowExtendedAscii: Boolean) -> String,
    onApplyWebmanRename: (title: String, titleId: String?, tags: Set<IsoWebmanTag>, allowExtendedAscii: Boolean) -> Unit,
    onPickSidecarTargetImage: () -> Unit,
    onPickSidecarCandidateFile: () -> Unit,
    onPairSidecar: () -> Unit,
    // 4. CLASSIC_FORMATS (#35, #36, #38, #41, #42, #43)
    onPickClassicSourceFile: () -> Unit,
    onPickClassicSecondFile: () -> Unit,
    onClearClassicSecondFile: () -> Unit,
    onRunBinCueToIso: (splitFat32: Boolean) -> Unit,
    onRunMergeMultiTrackBinCue: () -> Unit,
    onRunCsoConversion: (compressToCso: Boolean, level: Int) -> Unit,
    onRunChdConversion: (compressToChd: Boolean, decompressAsIso: Boolean) -> Unit,
    onRunApplyPpf: (ignoreValidationBlock: Boolean) -> Unit,
    onRunLegacyConversion: (outputAsIso: Boolean) -> Unit,
    onPickM3uFile: () -> Unit,
    onAddM3uDiscEntry: (String) -> Unit,
    onRemoveM3uDiscEntry: (Int) -> Unit,
    onClearM3uEntries: () -> Unit,
    onSaveM3uPlaylist: (String) -> Unit,
    // 5. GAME_CONTAINERS (#39 PSARC, #40 MSELF)
    onPickContainerFile: (isMself: Boolean) -> Unit,
    onToggleContainerEntryPath: (String) -> Unit,
    onClearContainerSelection: () -> Unit,
    onExtractContainer: (isMself: Boolean, selectedOnly: Boolean, saveManifest: Boolean) -> Unit,
    onPickContainerPackDir: () -> Unit,
    onPickContainerManifestFile: () -> Unit,
    onClearContainerManifestFile: () -> Unit,
    onPackContainer: (isMself: Boolean, compression: PsarcCompression, alignment: Int) -> Unit,
    // 6. CLASSIC2_AND_PKG (#44 + Addendum #1 & #2)
    onPickClassic2Source: () -> Unit,
    onPickClassic2Config: () -> Unit,
    onClearClassic2Config: () -> Unit,
    onPickClassic2Icon: () -> Unit,
    onPickClassic2Pic1: () -> Unit,
    onClassic2KeyHexChange: (String) -> Unit,
    onPickClassic2KeyFile: () -> Unit,
    onPickClassic2SafOutTree: () -> Unit,
    onClearClassic2SafOutTree: () -> Unit,
    onRunClassic2EncTransform: (encrypt: Boolean, contentId: String) -> Unit,
    onRunBuildClassic2Pkg: (title: String, titleId: String, contentId: String) -> Unit,
    onPickDiscToPkgSourceIso: () -> Unit,
    onPickDiscToPkgSourceFolder: () -> Unit,
    onPickDiscToPkgUpdateFile: () -> Unit,
    onPickDiscToPkgUpdateFolder: () -> Unit,
    onClearDiscToPkgUpdate: () -> Unit,
    onResignDigitalEbootChange: (Boolean) -> Unit,
    onRunConvertDiscToDigitalPkg: (contentId: String, resignEboot: Boolean) -> Unit,
    // Resultado
    onInspectOutputFile: (File) -> Unit,
    onShareOutputFile: (File, Boolean) -> Unit,
    contentBottomPadding: Dp = 104.dp,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val targetScreen: IsoConvertTool? = if (showToolList) null else activeTool

    AnimatedContent(
        targetState = targetScreen,
        transitionSpec = { PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme) },
        label = "isoConvertScreenMode",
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
                item(key = "iso_convert_subtitle") {
                    Text(
                        text = stringResource(R.string.iso_convert_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                    )
                }
                ConvertMenuOptions.forEach { option ->
                    item(key = "iso_conv_opt_${option.tool.name}") {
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
            val activeMeta = ConvertMenuOptions.firstOrNull { it.tool == selectedTool }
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
                        Text(stringResource(R.string.action_back))
                    }
                    activeMeta?.let {
                        Text(
                            text = stringResource(it.titleRes),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(start = 6.dp),
                        )
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = MdSpacing.md,
                            top = MdSpacing.xs,
                            end = MdSpacing.md,
                            bottom = contentBottomPadding,
                        ),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                    ) {
                        when (selectedTool) {
                            IsoConvertTool.CRYPTO_HEADER -> item(key = "sub_crypto") {
                                CryptoAndHeaderSection(
                                    session = session,
                                    onPickLocalIso = onPickCryptoLocalIso,
                                    onPickSafIso = onPickCryptoSafIso,
                                    onKeyHexChange = onCryptoKeyHexChange,
                                    onPickKeyLocal = onPickCryptoKeyLocal,
                                    onPickKeySaf = onPickCryptoKeySaf,
                                    onPickSafOutTree = onPickCryptoSafOutTree,
                                    onClearSafOutTree = onClearCryptoSafOutTree,
                                    onRunTransformCrypto = onRunTransformCrypto,
                                    onDetectHeader = onDetectHeader,
                                    onStripHeader = onStripHeader,
                                )
                            }

                            IsoConvertTool.STREAMING_EDIT -> item(key = "sub_streaming") {
                                StreamingEditSection(
                                    session = session,
                                    keyVaultStatus = keyVaultStatus,
                                    onOpenKeysSettings = onOpenKeysSettings,
                                    onPickSourceIso = onPickStreamingSourceIso,
                                    onPickInjectFile = onPickStreamingInjectFile,
                                    onClearInjectFile = onClearStreamingInjectFile,
                                    onPickSafOutTree = onPickStreamingSafOutTree,
                                    onClearSafOutTree = onClearStreamingSafOutTree,
                                    onRunStreamingPatch = onRunStreamingPatch,
                                    onRunShrinkRemoveUpdate = onRunShrinkRemoveUpdate,
                                    onRunInjectOrExportLic = onRunInjectOrExportLic,
                                    onRunPatchMinFirmware = onRunPatchMinFirmware,
                                    onPickGamePatcherFolder = onPickGamePatcherFolder,
                                    onRunGamePatcher = onRunGamePatcher,
                                )
                            }

                            IsoConvertTool.RENAME_SIDECARS -> item(key = "sub_rename") {
                                RenameAndSidecarsSection(
                                    session = session,
                                    onPickRenameSourceIso = onPickRenameSourceIso,
                                    previewWebmanRename = previewWebmanRename,
                                    onApplyWebmanRename = onApplyWebmanRename,
                                    onPickSidecarTargetImage = onPickSidecarTargetImage,
                                    onPickSidecarCandidateFile = onPickSidecarCandidateFile,
                                    onPairSidecar = onPairSidecar,
                                )
                            }

                            IsoConvertTool.CLASSIC_FORMATS -> item(key = "sub_classic") {
                                ClassicFormatsSection(
                                    session = session,
                                    onPickSourceFile = onPickClassicSourceFile,
                                    onPickSecondFile = onPickClassicSecondFile,
                                    onClearSecondFile = onClearClassicSecondFile,
                                    onRunBinCueToIso = onRunBinCueToIso,
                                    onRunMergeMultiTrackBinCue = onRunMergeMultiTrackBinCue,
                                    onRunCsoConversion = onRunCsoConversion,
                                    onRunChdConversion = onRunChdConversion,
                                    onRunApplyPpf = onRunApplyPpf,
                                    onRunLegacyConversion = onRunLegacyConversion,
                                    onPickM3uFile = onPickM3uFile,
                                    onAddM3uDiscEntry = onAddM3uDiscEntry,
                                    onRemoveM3uDiscEntry = onRemoveM3uDiscEntry,
                                    onClearM3uEntries = onClearM3uEntries,
                                    onSaveM3uPlaylist = onSaveM3uPlaylist,
                                )
                            }

                            IsoConvertTool.GAME_CONTAINERS -> item(key = "sub_containers") {
                                GameContainersSection(
                                    session = session,
                                    onPickContainerFile = onPickContainerFile,
                                    onToggleEntryPath = onToggleContainerEntryPath,
                                    onClearSelection = onClearContainerSelection,
                                    onExtractContainer = onExtractContainer,
                                    onPickPackDir = onPickContainerPackDir,
                                    onPickManifestFile = onPickContainerManifestFile,
                                    onClearManifestFile = onClearContainerManifestFile,
                                    onPackContainer = onPackContainer,
                                )
                            }

                            IsoConvertTool.CLASSIC2_AND_PKG -> item(key = "sub_pkg_bridge") {
                                Classic2AndPkgBridgeSection(
                                    session = session,
                                    keyVaultStatus = keyVaultStatus,
                                    onOpenKeysSettings = onOpenKeysSettings,
                                    onPickClassic2Source = onPickClassic2Source,
                                    onPickClassic2Config = onPickClassic2Config,
                                    onClearClassic2Config = onClearClassic2Config,
                                    onPickClassic2Icon = onPickClassic2Icon,
                                    onPickClassic2Pic1 = onPickClassic2Pic1,
                                    onClassic2KeyHexChange = onClassic2KeyHexChange,
                                    onPickClassic2KeyFile = onPickClassic2KeyFile,
                                    onPickClassic2SafOutTree = onPickClassic2SafOutTree,
                                    onClearClassic2SafOutTree = onClearClassic2SafOutTree,
                                    onRunClassic2EncTransform = onRunClassic2EncTransform,
                                    onRunBuildClassic2Pkg = onRunBuildClassic2Pkg,
                                    onPickDiscToPkgSourceIso = onPickDiscToPkgSourceIso,
                                    onPickDiscToPkgSourceFolder = onPickDiscToPkgSourceFolder,
                                    onPickDiscToPkgUpdateFile = onPickDiscToPkgUpdateFile,
                                    onPickDiscToPkgUpdateFolder = onPickDiscToPkgUpdateFolder,
                                    onClearDiscToPkgUpdate = onClearDiscToPkgUpdate,
                                    onResignDigitalEbootChange = onResignDigitalEbootChange,
                                    onRunConvertDiscToDigitalPkg = onRunConvertDiscToDigitalPkg,
                                )
                            }
                        }

                        session.convertSummariesByTool[selectedTool]?.let { summary ->
                            item(key = "iso_convert_summary") {
                                IsoOperationSummaryCard(
                                    outcome = summary,
                                    onInspect = summary.primaryFile?.takeIf { !summary.isPkgOutput }?.let { { f -> onInspectOutputFile(f) } },
                                    onShare = summary.primaryFile?.let { { f, isPkg -> onShareOutputFile(f, isPkg) } },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 1. Criptografia & Cabeçalho 3k3y (#29, #30)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CryptoAndHeaderSection(
    session: IsoToolsSessionState,
    onPickLocalIso: () -> Unit,
    onPickSafIso: () -> Unit,
    onKeyHexChange: (String) -> Unit,
    onPickKeyLocal: () -> Unit,
    onPickKeySaf: () -> Unit,
    onPickSafOutTree: () -> Unit,
    onClearSafOutTree: () -> Unit,
    onRunTransformCrypto: (encrypt: Boolean, splitFat32: Boolean) -> Unit,
    onDetectHeader: () -> Unit,
    onStripHeader: () -> Unit,
) {
    var encryptMode by rememberSaveable { mutableStateOf(false) }
    var splitFat32 by rememberSaveable { mutableStateOf(false) }
    val hasSource = session.cryptoSourceFile != null || session.cryptoSourceSafUri != null
    val hasKey = session.cryptoKeyHex.trim().length == 32 || session.cryptoKeyFile != null || session.cryptoKeyUri != null

    Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.md)) {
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
                    text = stringResource(R.string.iso_crypto_card_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    TonalToggleButton(
                        checked = !encryptMode,
                        onCheckedChange = { if (it) encryptMode = false },
                        shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                        modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_crypto_decrypt), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TonalToggleButton(
                        checked = encryptMode,
                        onCheckedChange = { if (it) encryptMode = true },
                        shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                        modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_crypto_encrypt), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                Text(
                    text = session.cryptoSourceFile?.name
                        ?: session.cryptoSourceSafName
                        ?: stringResource(R.string.iso_no_file_selected),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    FilledTonalButton(
                        onClick = onPickLocalIso,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.action_local), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = onPickSafIso,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.storage_pick_system_short), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                IsoKeyField(session.cryptoKeyHex, onKeyHexChange, session.cryptoKeyLabel)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    OutlinedButton(
                        onClick = onPickKeyLocal,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(".dkey", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onPickKeySaf,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.storage_pick_system_short), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                IsoSwitchRow(
                    label = stringResource(R.string.iso_opt_split_fat32),
                    checked = splitFat32,
                    onCheckedChange = { splitFat32 = it },
                )

                if (session.cryptoSafOutTreeLabel != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "SAF: ${session.cryptoSafOutTreeLabel}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onClearSafOutTree) { Text(stringResource(R.string.action_local)) }
                    }
                } else {
                    OutlinedButton(
                        onClick = onPickSafOutTree,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_pick_saf_output), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                Button(
                    onClick = { onRunTransformCrypto(encryptMode, splitFat32) },
                    enabled = hasSource && hasKey,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Text(
                        text = stringResource(
                            if (encryptMode) R.string.iso_crypto_encrypt_cta else R.string.iso_crypto_decrypt_cta,
                        ),
                    )
                }
            }
        }

        // #30 Detectar / remover cabeçalho 3k3y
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
                    text = stringResource(R.string.iso_header_3k3y_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = stringResource(R.string.iso_header_3k3y_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                session.detectedHeaderKind?.let { kind ->
                    Text(
                        text = stringResource(isoHeaderKindLabelRes(kind)),
                        style = MaterialTheme.typography.labelLarge,
                        color = if (kind == IsoHeaderKind.THREE_K3Y) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                    FilledTonalButton(
                        onClick = onDetectHeader,
                        enabled = session.cryptoSourceFile != null,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_header_detect_cta))
                    }
                    Button(
                        onClick = onStripHeader,
                        enabled = session.cryptoSourceFile != null && session.detectedHeaderKind == IsoHeaderKind.THREE_K3Y,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_header_strip_cta))
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 2. Edição Streaming & Game-Patcher (#31–#34)

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun StreamingEditSection(
    session: IsoToolsSessionState,
    keyVaultStatus: UserKeyVaultStatus,
    onOpenKeysSettings: () -> Unit,
    onPickSourceIso: () -> Unit,
    onPickInjectFile: () -> Unit,
    onClearInjectFile: () -> Unit,
    onPickSafOutTree: () -> Unit,
    onClearSafOutTree: () -> Unit,
    onRunStreamingPatch: (targetIsoPath: String?, removalPaths: Set<String>) -> Unit,
    onRunShrinkRemoveUpdate: () -> Unit,
    onRunInjectOrExportLic: (titleId: String, exportStandaloneOnly: Boolean) -> Unit,
    onRunPatchMinFirmware: (targetVersion: String, inPlace: Boolean) -> Unit,
    onPickGamePatcherFolder: () -> Unit,
    onRunGamePatcher: (targetVersion: String, resignExecutables: Boolean, includeModules: Boolean) -> Unit,
) {
    var subMode by rememberSaveable { mutableIntStateOf(0) }
    var targetIsoPath by rememberSaveable { mutableStateOf("") }
    var removePathInput by rememberSaveable { mutableStateOf("") }
    var licTitleId by rememberSaveable { mutableStateOf("BLUS00001") }
    var exportStandaloneLic by rememberSaveable { mutableStateOf(false) }
    var targetFwVersion by rememberSaveable { mutableStateOf(SfoTemplateFactory.DEFAULT_SYSTEM_VERSION) }
    var patchInPlace by rememberSaveable { mutableStateOf(false) }
    var resignExecs by rememberSaveable { mutableStateOf(false) }
    var includeSprx by rememberSaveable { mutableStateOf(true) }

    LaunchedEffect(session.streamingInjectFile) {
        val f = session.streamingInjectFile
        if (f != null && targetIsoPath.isBlank()) {
            targetIsoPath = IsoToolsController.suggestIsoVirtualPath(f)
        }
    }

    val canSignSelf = KeyCapability.SIGN_SELF in keyVaultStatus.capabilities

    Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.md)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
        ) {
            FilterChip(
                selected = subMode == 0,
                onClick = { subMode = 0 },
                label = { Text(stringResource(R.string.iso_stream_sub_patch)) },
            )
            FilterChip(
                selected = subMode == 1,
                onClick = { subMode = 1 },
                label = { Text("LIC.DAT") },
            )
            FilterChip(
                selected = subMode == 2,
                onClick = { subMode = 2 },
                label = { Text(stringResource(R.string.iso_stream_sub_fw)) },
            )
            FilterChip(
                selected = subMode == 3,
                onClick = { subMode = 3 },
                label = { Text(stringResource(R.string.iso_stream_sub_folder_patcher)) },
            )
        }

        if (subMode in 0..2) {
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
                    FilledTonalButton(
                        onClick = onPickSourceIso,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = session.streamingSourceIso?.name ?: stringResource(R.string.pick_iso_image),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    when (subMode) {
                        0 -> {
                            // #31 Patch/Inject/Remove + Shrink 1-tap
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedButton(
                                    onClick = onPickInjectFile,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(
                                        text = session.streamingInjectFile?.name ?: stringResource(R.string.iso_stream_pick_inject),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (session.streamingInjectFile != null) {
                                    IconButton(onClick = onClearInjectFile) {
                                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_clear))
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = targetIsoPath,
                                onValueChange = { targetIsoPath = it },
                                label = { Text(stringResource(R.string.iso_stream_target_path)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = removePathInput,
                                onValueChange = { removePathInput = it },
                                label = { Text(stringResource(R.string.iso_stream_remove_paths)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                Button(
                                    onClick = {
                                        val removals = removePathInput.split(',', ';')
                                            .map { it.trim().trim('/') }
                                            .filter { it.isNotEmpty() }
                                            .toSet()
                                        onRunStreamingPatch(targetIsoPath.takeIf { it.isNotBlank() }, removals)
                                    },
                                    enabled = session.streamingSourceIso != null &&
                                        (session.streamingInjectFile != null || removePathInput.isNotBlank()),
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(stringResource(R.string.iso_stream_apply_cta))
                                }
                                FilledTonalButton(
                                    onClick = onRunShrinkRemoveUpdate,
                                    enabled = session.streamingSourceIso != null,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(
                                        text = stringResource(R.string.iso_stream_shrink_cta),
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }

                        1 -> {
                            // #32 LIC.DAT 64 KB
                            OutlinedTextField(
                                value = licTitleId,
                                onValueChange = { licTitleId = it.uppercase().take(9) },
                                label = { Text("Title ID") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            IsoSwitchRow(
                                label = stringResource(R.string.iso_lic_standalone_toggle),
                                checked = exportStandaloneLic,
                                onCheckedChange = { exportStandaloneLic = it },
                            )
                            Button(
                                onClick = { onRunInjectOrExportLic(licTitleId, exportStandaloneLic) },
                                enabled = licTitleId.trim().length == 9 &&
                                    (exportStandaloneLic || session.streamingSourceIso != null),
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(
                                    stringResource(
                                        if (exportStandaloneLic) R.string.iso_lic_export_cta else R.string.iso_lic_inject_cta,
                                    ),
                                )
                            }
                        }

                        2 -> {
                            // #33 Patch Firmware Mínimo PARAM.SFO
                            OutlinedTextField(
                                value = targetFwVersion,
                                onValueChange = { targetFwVersion = it },
                                label = { Text(stringResource(R.string.iso_fw_target_label)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            IsoSwitchRow(
                                label = stringResource(R.string.iso_fw_inplace_toggle),
                                checked = patchInPlace,
                                onCheckedChange = { patchInPlace = it },
                            )
                            if (!patchInPlace) {
                                if (session.streamingSafOutTreeLabel != null) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "SAF: ${session.streamingSafOutTreeLabel}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TextButton(onClick = onClearSafOutTree) { Text(stringResource(R.string.action_local)) }
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = onPickSafOutTree,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Text(stringResource(R.string.iso_pick_saf_output))
                                    }
                                }
                            }
                            Button(
                                onClick = { onRunPatchMinFirmware(targetFwVersion, patchInPlace) },
                                enabled = session.streamingSourceIso != null && targetFwVersion.isNotBlank(),
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(stringResource(R.string.iso_fw_apply_cta))
                            }
                        }
                    }
                }
            }
        } else {
            // #34 Folder Game-Patcher com backup .zip + UserKeyVault opcional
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
                        text = stringResource(R.string.iso_game_patcher_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FilledTonalButton(
                        onClick = onPickGamePatcherFolder,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = session.gamePatcherFolder?.name ?: stringResource(R.string.iso_pick_game_folder),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    OutlinedTextField(
                        value = targetFwVersion,
                        onValueChange = { targetFwVersion = it },
                        label = { Text(stringResource(R.string.iso_fw_target_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    IsoSwitchRow(
                        label = stringResource(R.string.iso_game_patcher_resign_toggle),
                        checked = resignExecs,
                        onCheckedChange = { resignExecs = it },
                    )
                    if (resignExecs && !canSignSelf) {
                        OutlinedButton(
                            onClick = onOpenKeysSettings,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.iso_open_keys_cta))
                        }
                    }
                    if (resignExecs) {
                        IsoSwitchRow(
                            label = stringResource(R.string.iso_game_patcher_sprx_toggle),
                            checked = includeSprx,
                            onCheckedChange = { includeSprx = it },
                        )
                    }
                    Button(
                        onClick = { onRunGamePatcher(targetFwVersion, resignExecs, includeSprx) },
                        enabled = session.gamePatcherFolder != null && (!resignExecs || canSignSelf),
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_game_patcher_apply_cta))
                    }
                    session.lastGamePatcherResult?.let { res ->
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                        Text(
                            text = stringResource(
                                R.string.iso_game_patcher_done,
                                res.updatedSystemVersion,
                                res.backupZipFile.name,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 3. Renomeação webMAN & Sidecars (#37, #45)

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun RenameAndSidecarsSection(
    session: IsoToolsSessionState,
    onPickRenameSourceIso: () -> Unit,
    previewWebmanRename: (title: String, titleId: String?, tags: Set<IsoWebmanTag>, allowExtendedAscii: Boolean) -> String,
    onApplyWebmanRename: (title: String, titleId: String?, tags: Set<IsoWebmanTag>, allowExtendedAscii: Boolean) -> Unit,
    onPickSidecarTargetImage: () -> Unit,
    onPickSidecarCandidateFile: () -> Unit,
    onPairSidecar: () -> Unit,
) {
    var titleInput by rememberSaveable { mutableStateOf("") }
    var titleIdInput by rememberSaveable { mutableStateOf("") }
    var selectedTagsMask by rememberSaveable { mutableIntStateOf(0) }
    var allowExtendedAscii by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(session.renameSourceFile, session.renameDetectedTitle, session.renameDetectedTitleId) {
        if (session.renameSourceFile != null) {
            titleInput = session.renameDetectedTitle
            titleIdInput = session.renameDetectedTitleId
            var mask = 0
            val detected = IsoWebmanTag.parse(session.renameSourceFile.name)
            IsoWebmanTag.entries.forEachIndexed { idx, tag ->
                if (tag in detected) mask = mask or (1 shl idx)
            }
            selectedTagsMask = mask
        }
    }

    val activeTags = IsoWebmanTag.entries.filterIndexed { idx, _ ->
        (selectedTagsMask and (1 shl idx)) != 0
    }.toSet()
    val previewName = previewWebmanRename(titleInput, titleIdInput, activeTags, allowExtendedAscii)

    Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.md)) {
        // #37 Renomeação automática + tags webMAN MOD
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
                    text = stringResource(R.string.iso_rename_card_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                FilledTonalButton(
                    onClick = onPickRenameSourceIso,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = session.renameSourceFile?.name ?: stringResource(R.string.pick_iso_image),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedTextField(
                    value = titleInput,
                    onValueChange = { titleInput = it },
                    label = { Text(stringResource(R.string.iso_rename_title_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = titleIdInput,
                    onValueChange = { titleIdInput = it.uppercase().take(12) },
                    label = { Text("Title ID / Serial") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    IsoWebmanTag.entries.forEachIndexed { idx, tag ->
                        val selected = (selectedTagsMask and (1 shl idx)) != 0
                        FilterChip(
                            selected = selected,
                            onClick = { selectedTagsMask = selectedTagsMask xor (1 shl idx) },
                            label = { Text(tag.token, fontFamily = FontFamily.Monospace) },
                        )
                    }
                }
                IsoSwitchRow(
                    label = stringResource(R.string.iso_opt_extended_ascii),
                    checked = allowExtendedAscii,
                    onCheckedChange = { allowExtendedAscii = it },
                )
                Text(
                    text = previewName,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                )
                Button(
                    onClick = { onApplyWebmanRename(titleInput, titleIdInput, activeTags, allowExtendedAscii) },
                    enabled = session.renameSourceFile != null && titleInput.isNotBlank(),
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Text(stringResource(R.string.iso_rename_apply_cta))
                }
            }
        }

        // #45 Pareamento e validação de sidecars (.dkey, .CONFIG, .sbi, .ird)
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
                    text = stringResource(R.string.iso_sidecar_mgr_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                FilledTonalButton(
                    onClick = onPickSidecarTargetImage,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Text(
                        text = session.sidecarTargetImage?.name ?: stringResource(R.string.pick_disc_or_classic),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (session.detectedSidecars.isNotEmpty()) {
                    session.detectedSidecars.forEach { item ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = if (item.isValid) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                    contentDescription = null,
                                    tint = if (item.isValid) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = item.file.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = "${item.kindLabel} · ${item.detail}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                OutlinedButton(
                    onClick = onPickSidecarCandidateFile,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Text(
                        text = session.sidecarCandidateFile?.name ?: stringResource(R.string.iso_sidecar_pick_cta),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Button(
                    onClick = onPairSidecar,
                    enabled = session.sidecarTargetImage != null && session.sidecarCandidateFile != null,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Text(stringResource(R.string.iso_sidecar_pair_cta))
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 4. Formatos Clássicos (#35, #36, #38, #41, #42, #43)

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ClassicFormatsSection(
    session: IsoToolsSessionState,
    onPickSourceFile: () -> Unit,
    onPickSecondFile: () -> Unit,
    onClearSecondFile: () -> Unit,
    onRunBinCueToIso: (splitFat32: Boolean) -> Unit,
    onRunMergeMultiTrackBinCue: () -> Unit,
    onRunCsoConversion: (compressToCso: Boolean, level: Int) -> Unit,
    onRunChdConversion: (compressToChd: Boolean, decompressAsIso: Boolean) -> Unit,
    onRunApplyPpf: (ignoreValidationBlock: Boolean) -> Unit,
    onRunLegacyConversion: (outputAsIso: Boolean) -> Unit,
    onPickM3uFile: () -> Unit,
    onAddM3uDiscEntry: (String) -> Unit,
    onRemoveM3uDiscEntry: (Int) -> Unit,
    onClearM3uEntries: () -> Unit,
    onSaveM3uPlaylist: (String) -> Unit,
) {
    var subMode by rememberSaveable { mutableIntStateOf(0) }
    var splitFat32 by rememberSaveable { mutableStateOf(false) }
    var compressToCso by rememberSaveable { mutableStateOf(true) }
    var csoLevel by rememberSaveable { mutableIntStateOf(6) }
    var compressToChd by rememberSaveable { mutableStateOf(true) }
    var chdDecompressIso by rememberSaveable { mutableStateOf(false) }
    var ignorePpfValidation by rememberSaveable { mutableStateOf(false) }
    var legacyOutIso by rememberSaveable { mutableStateOf(false) }
    var m3uEntryInput by rememberSaveable { mutableStateOf("") }
    var m3uStemInput by rememberSaveable { mutableStateOf("MultiDisc") }

    Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.md)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
        ) {
            listOf(
                0 to "BIN/CUE → ISO",
                1 to stringResource(R.string.iso_classic_sub_merge_cue),
                2 to "ISO ↔ CSO",
                3 to "CHD v5",
                4 to "PPF Patch",
                5 to stringResource(R.string.iso_classic_sub_legacy_m3u),
            ).forEach { (idx, label) ->
                FilterChip(
                    selected = subMode == idx,
                    onClick = { subMode = idx },
                    label = { Text(label) },
                )
            }
        }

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
                if (subMode != 5) {
                    FilledTonalButton(
                        onClick = onPickSourceFile,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = session.classicConvertSourceFile?.name ?: stringResource(R.string.pick_disc_or_classic),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                when (subMode) {
                    0 -> {
                        // #35 BIN/CUE -> ISO
                        IsoSwitchRow(
                            label = stringResource(R.string.iso_opt_split_fat32),
                            checked = splitFat32,
                            onCheckedChange = { splitFat32 = it },
                        )
                        Button(
                            onClick = { onRunBinCueToIso(splitFat32) },
                            enabled = session.classicConvertSourceFile != null,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text("BIN/CUE → ISO")
                        }
                    }

                    1 -> {
                        // #36 Merge Multi-Track BIN/CUE
                        Text(
                            text = stringResource(R.string.iso_classic_merge_cue_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = onRunMergeMultiTrackBinCue,
                            enabled = session.classicConvertSourceFile != null,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.iso_classic_merge_cue_cta))
                        }
                    }

                    2 -> {
                        // #38 ISO <-> CSO
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            TonalToggleButton(
                                checked = compressToCso,
                                onCheckedChange = { if (it) compressToCso = true },
                                shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                                colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text("ISO → CSO", maxLines = 1)
                            }
                            TonalToggleButton(
                                checked = !compressToCso,
                                onCheckedChange = { if (it) compressToCso = false },
                                shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                                colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text("CSO → ISO", maxLines = 1)
                            }
                        }
                        if (compressToCso) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                listOf(1, 6, 9).forEach { lvl ->
                                    FilterChip(
                                        selected = csoLevel == lvl,
                                        onClick = { csoLevel = lvl },
                                        label = { Text("L$lvl") },
                                    )
                                }
                            }
                        }
                        Button(
                            onClick = { onRunCsoConversion(compressToCso, csoLevel) },
                            enabled = session.classicConvertSourceFile != null,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(if (compressToCso) "ISO → CSO" else "CSO → ISO")
                        }
                    }

                    3 -> {
                        // #42 CHD v5 bidirecional
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            TonalToggleButton(
                                checked = compressToChd,
                                onCheckedChange = { if (it) compressToChd = true },
                                shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                                colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text("→ CHD v5", maxLines = 1)
                            }
                            TonalToggleButton(
                                checked = !compressToChd,
                                onCheckedChange = { if (it) compressToChd = false },
                                shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                                colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text("CHD →", maxLines = 1)
                            }
                        }
                        session.inspectedChdInfo?.let { info ->
                            Text(
                                text = "CHD v${info.version} · ${info.compressors.joinToString("/")} · ${formatByteSize(info.logicalBytes)} · ${info.tracks.size} track(s)",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (compressToChd) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                OutlinedButton(
                                    onClick = onPickSecondFile,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(
                                        text = session.classicConvertSecondFile?.name ?: stringResource(R.string.iso_chd_optional_cue),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (session.classicConvertSecondFile != null) {
                                    IconButton(onClick = onClearSecondFile) {
                                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_clear))
                                    }
                                }
                            }
                        } else {
                            IsoSwitchRow(
                                label = stringResource(R.string.iso_chd_decompress_iso_toggle),
                                checked = chdDecompressIso,
                                onCheckedChange = { chdDecompressIso = it },
                            )
                        }
                        Button(
                            onClick = { onRunChdConversion(compressToChd, chdDecompressIso) },
                            enabled = session.classicConvertSourceFile != null,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.iso_chd_run_cta))
                        }
                    }

                    4 -> {
                        // #41 Patch .ppf v1/v2/v3
                        OutlinedButton(
                            onClick = onPickSecondFile,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(
                                text = session.classicConvertSecondFile?.name ?: stringResource(R.string.iso_ppf_pick_patch),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IsoSwitchRow(
                            label = stringResource(R.string.iso_ppf_ignore_validation),
                            checked = ignorePpfValidation,
                            onCheckedChange = { ignorePpfValidation = it },
                        )
                        Button(
                            onClick = { onRunApplyPpf(ignorePpfValidation) },
                            enabled = session.classicConvertSourceFile != null && session.classicConvertSecondFile != null,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.iso_ppf_apply_cta))
                        }
                    }

                    5 -> {
                        // #43 Legados (.ecm, .ccd, .mds/.mdf, .pbp) + Playlist .m3u
                        FilledTonalButton(
                            onClick = onPickSourceFile,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(
                                text = session.classicConvertSourceFile?.name ?: stringResource(R.string.iso_legacy_pick_cta),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IsoSwitchRow(
                            label = stringResource(R.string.iso_chd_decompress_iso_toggle),
                            checked = legacyOutIso,
                            onCheckedChange = { legacyOutIso = it },
                        )
                        Button(
                            onClick = { onRunLegacyConversion(legacyOutIso) },
                            enabled = session.classicConvertSourceFile != null,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.iso_legacy_convert_cta))
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                        Text(
                            text = stringResource(R.string.iso_m3u_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            OutlinedButton(
                                onClick = onPickM3uFile,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(stringResource(R.string.iso_m3u_load_cta), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (session.m3uEntries.isNotEmpty()) {
                                TextButton(onClick = onClearM3uEntries) {
                                    Text(stringResource(R.string.action_clear))
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            OutlinedTextField(
                                value = m3uEntryInput,
                                onValueChange = { m3uEntryInput = it },
                                label = { Text(stringResource(R.string.iso_m3u_entry_hint)) },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            FilledTonalButton(
                                onClick = {
                                    onAddM3uDiscEntry(m3uEntryInput)
                                    m3uEntryInput = ""
                                },
                                enabled = m3uEntryInput.isNotBlank(),
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = null)
                            }
                        }
                        session.m3uEntries.forEachIndexed { index, discName ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${index + 1}. $discName",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(onClick = { onRemoveM3uDiscEntry(index) }) {
                                    Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.action_remove))
                                }
                            }
                        }
                        OutlinedTextField(
                            value = m3uStemInput,
                            onValueChange = { m3uStemInput = it },
                            label = { Text(stringResource(R.string.iso_m3u_name_label)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = { onSaveM3uPlaylist(m3uStemInput) },
                            enabled = session.m3uEntries.isNotEmpty(),
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.iso_m3u_save_cta))
                        }
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 5. Contêineres PSARC & MSELF (#39, #40)

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun GameContainersSection(
    session: IsoToolsSessionState,
    onPickContainerFile: (isMself: Boolean) -> Unit,
    onToggleEntryPath: (String) -> Unit,
    onClearSelection: () -> Unit,
    onExtractContainer: (isMself: Boolean, selectedOnly: Boolean, saveManifest: Boolean) -> Unit,
    onPickPackDir: () -> Unit,
    onPickManifestFile: () -> Unit,
    onClearManifestFile: () -> Unit,
    onPackContainer: (isMself: Boolean, compression: PsarcCompression, alignment: Int) -> Unit,
) {
    var isMself by rememberSaveable { mutableStateOf(false) }
    var saveManifest by rememberSaveable { mutableStateOf(true) }
    var psarcComp by rememberSaveable { mutableStateOf(PsarcCompression.ZLIB) }
    var mselfAlign by rememberSaveable { mutableIntStateOf(MselfContainerTools.DEFAULT_ALIGNMENT) }

    Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.md)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
        ) {
            TonalToggleButton(
                checked = !isMself,
                onCheckedChange = { if (it) isMself = false },
                shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
            ) {
                Text("PSARC", maxLines = 1)
            }
            TonalToggleButton(
                checked = isMself,
                onCheckedChange = { if (it) isMself = true },
                shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
            ) {
                Text("MSELF", maxLines = 1)
            }
        }

        // Inspecionar & Extrair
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
                    text = stringResource(R.string.iso_container_inspect_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                FilledTonalButton(
                    onClick = { onPickContainerFile(isMself) },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Text(
                        text = session.containerSourceFile?.name ?: stringResource(R.string.action_pick_file),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                val entries: List<Pair<String, Long>> = if (isMself) {
                    session.mselfInfo?.entries?.map { it.path to it.size }.orEmpty()
                } else {
                    session.psarcInfo?.entries?.map { it.path to it.uncompressedSize }.orEmpty()
                }

                if (!isMself && session.psarcInfo != null) {
                    val info = session.psarcInfo
                    Text(
                        text = "PSARC v${info.versionMajor}.${info.versionMinor} · ${info.compression.tag.uppercase()} · ${info.fileCount} files · ${formatByteSize(info.totalUncompressedBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else if (isMself && session.mselfInfo != null) {
                    val info = session.mselfInfo
                    Text(
                        text = "MSELF v${info.formatVersion} · align ${info.defaultAlignment} B · ${info.entryCount} entries · ${formatByteSize(info.totalPayloadBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                if (entries.isNotEmpty()) {
                    if (session.containerSelectedPaths.isNotEmpty()) {
                        TextButton(onClick = onClearSelection) {
                            Text(stringResource(R.string.action_clear))
                        }
                    }
                    entries.take(40).forEach { (path, size) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onToggleEntryPath(path) }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Checkbox(
                                checked = path in session.containerSelectedPaths,
                                onCheckedChange = { onToggleEntryPath(path) },
                            )
                            Text(
                                text = path,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = formatByteSize(size),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                IsoSwitchRow(
                    label = stringResource(R.string.iso_container_save_manifest),
                    checked = saveManifest,
                    onCheckedChange = { saveManifest = it },
                )

                Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                    Button(
                        onClick = { onExtractContainer(isMself, false, saveManifest) },
                        enabled = entries.isNotEmpty(),
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_extract_all_cta))
                    }
                    if (session.containerSelectedPaths.isNotEmpty()) {
                        FilledTonalButton(
                            onClick = { onExtractContainer(isMself, true, saveManifest) },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.iso_extract_selected_cta, session.containerSelectedPaths.size))
                        }
                    }
                }
            }
        }

        // Empacotar pasta -> PSARC / MSELF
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
                    text = stringResource(R.string.iso_container_pack_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                FilledTonalButton(
                    onClick = onPickPackDir,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Text(
                        text = session.containerPackDir?.name ?: stringResource(R.string.iso_pick_game_folder),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    OutlinedButton(
                        onClick = onPickManifestFile,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(
                            text = session.containerManifestFile?.name ?: stringResource(R.string.iso_container_pick_manifest),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (session.containerManifestFile != null) {
                        IconButton(onClick = onClearManifestFile) {
                            Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_clear))
                        }
                    }
                }

                if (!isMself) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                        PsarcCompression.entries.forEach { comp ->
                            FilterChip(
                                selected = psarcComp == comp,
                                onClick = { psarcComp = comp },
                                label = { Text(stringResource(psarcCompressionLabelRes(comp))) },
                            )
                        }
                    }
                } else {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                        listOf(16, 64, 2048, 4096).forEach { align ->
                            FilterChip(
                                selected = mselfAlign == align,
                                onClick = { mselfAlign = align },
                                label = { Text("$align B") },
                            )
                        }
                    }
                }

                Button(
                    onClick = { onPackContainer(isMself, psarcComp, mselfAlign) },
                    enabled = session.containerPackDir != null,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Text(stringResource(R.string.iso_container_pack_cta))
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 6. Classic 2 ENC + Adendo ISO -> PKG (#44 + Addendum #1 & #2)

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun Classic2AndPkgBridgeSection(
    session: IsoToolsSessionState,
    keyVaultStatus: UserKeyVaultStatus,
    onOpenKeysSettings: () -> Unit,
    onPickClassic2Source: () -> Unit,
    onPickClassic2Config: () -> Unit,
    onClearClassic2Config: () -> Unit,
    onPickClassic2Icon: () -> Unit,
    onPickClassic2Pic1: () -> Unit,
    onClassic2KeyHexChange: (String) -> Unit,
    onPickClassic2KeyFile: () -> Unit,
    onPickClassic2SafOutTree: () -> Unit,
    onClearClassic2SafOutTree: () -> Unit,
    onRunClassic2EncTransform: (encrypt: Boolean, contentId: String) -> Unit,
    onRunBuildClassic2Pkg: (title: String, titleId: String, contentId: String) -> Unit,
    onPickDiscToPkgSourceIso: () -> Unit,
    onPickDiscToPkgSourceFolder: () -> Unit,
    onPickDiscToPkgUpdateFile: () -> Unit,
    onPickDiscToPkgUpdateFolder: () -> Unit,
    onClearDiscToPkgUpdate: () -> Unit,
    onResignDigitalEbootChange: (Boolean) -> Unit,
    onRunConvertDiscToDigitalPkg: (contentId: String, resignEboot: Boolean) -> Unit,
) {
    var subMode by rememberSaveable { mutableIntStateOf(0) }
    var encryptEnc by rememberSaveable { mutableStateOf(true) }
    var classicTitle by rememberSaveable { mutableStateOf("Classic Disc") }
    var classicTitleId by rememberSaveable { mutableStateOf("SLUS20001") }
    var classicContentId by rememberSaveable { mutableStateOf(suggestBridgeContentId("SLUS20001")) }
    var digitalContentId by rememberSaveable { mutableStateOf(suggestBridgeContentId("NPUB00001")) }
    val resignDigitalEboot = session.resignDigitalEboot

    LaunchedEffect(session.classic2EncHeader) {
        session.classic2EncHeader?.let { hdr ->
            if (hdr.contentId.length == 36) classicContentId = hdr.contentId
        }
    }

    LaunchedEffect(session.cfw2OfwAudit?.targetTitleId) {
        session.cfw2OfwAudit?.targetTitleId?.let { npId ->
            digitalContentId = suggestBridgeContentId(npId)
        }
    }

    val hasClassicKey = session.classic2KeyHex.trim().length == 32 || session.classic2KeyFile != null
    val contentIdValid = ContentIdValidator.validateContentId(classicContentId).isValid
    val digitalContentIdValid = ContentIdValidator.validateContentId(digitalContentId).isValid

    Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.md)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
        ) {
            FilterChip(
                selected = subMode == 0,
                onClick = { subMode = 0 },
                label = { Text("ISO ↔ ENC") },
            )
            FilterChip(
                selected = subMode == 1,
                onClick = { subMode = 1 },
                label = { Text(stringResource(R.string.iso_bridge_sub_classic_pkg)) },
            )
            FilterChip(
                selected = subMode == 2,
                onClick = { subMode = 2 },
                label = { Text(stringResource(R.string.iso_bridge_sub_cfw2ofw)) },
            )
        }

        if (subMode in 0..1) {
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
                    FilledTonalButton(
                        onClick = onPickClassic2Source,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.Rounded.Album, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = session.classic2SourceFile?.name ?: stringResource(R.string.pick_disc_or_classic),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    session.classic2EncHeader?.let { hdr ->
                        Text(
                            text = "ENC · ${hdr.contentId} · ${formatByteSize(hdr.imageSize)} · ${hdr.segmentCount} seg",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }

                    IsoKeyField(session.classic2KeyHex, onClassic2KeyHexChange, session.classic2KeyFile?.name)
                    OutlinedButton(
                        onClick = onPickClassic2KeyFile,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.iso_pick_external_key_cta))
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        OutlinedButton(
                            onClick = onPickClassic2Config,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(
                                text = session.classic2ConfigFile?.name ?: stringResource(R.string.iso_classic2_optional_config),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (session.classic2ConfigFile != null) {
                            IconButton(onClick = onClearClassic2Config) {
                                Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_clear))
                            }
                        }
                    }

                    if (subMode == 0) {
                        // #44 ISO <-> ISO.BIN.ENC
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            TonalToggleButton(
                                checked = encryptEnc,
                                onCheckedChange = { if (it) encryptEnc = true },
                                shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                                colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text("ISO → ENC", maxLines = 1)
                            }
                            TonalToggleButton(
                                checked = !encryptEnc,
                                onCheckedChange = { if (it) encryptEnc = false },
                                shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                                colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text("ENC → ISO", maxLines = 1)
                            }
                        }
                        if (encryptEnc) {
                            OutlinedTextField(
                                value = classicContentId,
                                onValueChange = { classicContentId = it.uppercase().take(36) },
                                label = { Text("Content ID (36 chars)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Button(
                            onClick = { onRunClassic2EncTransform(encryptEnc, classicContentId) },
                            enabled = session.classic2SourceFile != null && hasClassicKey && (!encryptEnc || classicContentId.isNotBlank()),
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(if (encryptEnc) "ISO → ISO.BIN.ENC" else "ISO.BIN.ENC → ISO")
                        }
                    } else {
                        // Adendo #1: Classic 2 ISO -> PKG instalável
                        OutlinedTextField(
                            value = classicTitle,
                            onValueChange = { classicTitle = it },
                            label = { Text(stringResource(R.string.iso_rename_title_label)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = classicTitleId,
                            onValueChange = {
                                val next = it.uppercase().take(9)
                                classicTitleId = next
                                if (next.length == 9) classicContentId = suggestBridgeContentId(next)
                            },
                            label = { Text("Title ID (9 chars)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = classicContentId,
                            onValueChange = { classicContentId = it.uppercase().take(36) },
                            label = { Text("Content ID (36 chars)") },
                            isError = !contentIdValid,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            OutlinedButton(
                                onClick = onPickClassic2Icon,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(session.classic2IconFile?.name ?: "ICON0.PNG", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            OutlinedButton(
                                onClick = onPickClassic2Pic1,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(session.classic2Pic1File?.name ?: "PIC1.PNG", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (session.classic2SafOutTreeLabel != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "SAF: ${session.classic2SafOutTreeLabel}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = onClearClassic2SafOutTree) { Text(stringResource(R.string.action_local)) }
                            }
                        } else {
                            OutlinedButton(
                                onClick = onPickClassic2SafOutTree,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(stringResource(R.string.iso_pick_saf_output))
                            }
                        }
                        Button(
                            onClick = { onRunBuildClassic2Pkg(classicTitle, classicTitleId, classicContentId) },
                            enabled = session.classic2SourceFile != null && (hasClassicKey || session.classic2SourceFile.extension.equals("enc", true)) && classicTitleId.length == 9 && contentIdValid,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.iso_bridge_build_pkg_cta))
                        }
                    }
                }
            }
        } else {
            // Adendo #2: Disc -> Digital PKG (CFW2OFW) com auditoria prévia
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
                        text = stringResource(R.string.iso_cfw2ofw_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = session.discToPkgSource?.name ?: stringResource(R.string.iso_no_file_selected),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        FilledTonalButton(
                            onClick = onPickDiscToPkgSourceIso,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.pick_iso_image), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = onPickDiscToPkgSourceFolder,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.iso_pick_game_folder), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        OutlinedButton(
                            onClick = onPickDiscToPkgUpdateFile,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f).heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(
                                text = session.discToPkgUpdate?.name ?: stringResource(R.string.iso_cfw2ofw_pick_update_pkg),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(
                            onClick = onPickDiscToPkgUpdateFolder,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = stringResource(R.string.iso_pick_game_folder))
                        }
                        if (session.discToPkgUpdate != null) {
                            IconButton(onClick = onClearDiscToPkgUpdate) {
                                Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_clear))
                            }
                        }
                    }

                    session.cfw2OfwAudit?.let { audit ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = "${audit.titleId ?: "—"} → ${audit.targetTitleId ?: "—"}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                )
                                audit.blockers.forEach { issue ->
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(
                                            Icons.Rounded.ErrorOutline,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = stringResource(cfw2OfwIssueLabelRes(issue)),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }
                                audit.warnings.forEach { issue ->
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(
                                            Icons.Rounded.WarningAmber,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.tertiary,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = stringResource(cfw2OfwIssueLabelRes(issue)),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.tertiary,
                                        )
                                    }
                                }
                                if (audit.canConvert) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(
                                            Icons.Rounded.CheckCircle,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = stringResource(R.string.iso_cfw2ofw_ready),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    val vaultMissingKeys = (resignDigitalEboot && KeyCapability.SIGN_SELF !in keyVaultStatus.capabilities) ||
                        KeyCapability.ENCRYPT_EDAT !in keyVaultStatus.capabilities
                    if (session.cfw2OfwAudit?.missingKeys == true || vaultMissingKeys) {
                        OutlinedButton(
                            onClick = onOpenKeysSettings,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.iso_open_keys_cta))
                        }
                    }

                    OutlinedTextField(
                        value = digitalContentId,
                        onValueChange = { digitalContentId = it.uppercase().take(36) },
                        label = { Text("Content ID (36 chars)") },
                        isError = !digitalContentIdValid,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    IsoSwitchRow(
                        label = stringResource(R.string.iso_game_patcher_resign_toggle),
                        checked = resignDigitalEboot,
                        onCheckedChange = onResignDigitalEbootChange,
                    )
                    Button(
                        onClick = { onRunConvertDiscToDigitalPkg(digitalContentId, resignDigitalEboot) },
                        enabled = session.discToPkgSource != null &&
                            digitalContentIdValid &&
                            (session.cfw2OfwAudit?.canConvert == true),
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.iso_cfw2ofw_convert_cta))
                    }
                }
            }
        }
    }
}

@Composable
private fun IsoSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MdSpacing.minTouchTarget)
            .clickable { onCheckedChange(!checked) },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f).padding(end = MdSpacing.sm),
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
internal fun IsoKeyField(value: String, onValueChange: (String) -> Unit, fileLabel: String? = null) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(stringResource(R.string.iso_key_hex_label)) },
        supportingText = fileLabel?.let { label -> { Text(label, fontFamily = FontFamily.Monospace) } },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    stringResource(if (visible) R.string.iso_hide_key else R.string.iso_show_key),
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}
