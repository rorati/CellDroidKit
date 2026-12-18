package dev.celldroid.kit.ui.screens.inspector

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.ZoomIn
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.celldroid.core.crypto.FileDigestResult
import dev.celldroid.core.crypto.FileHashCalculator
import dev.celldroid.core.format.PkgLicenseRequirement
import dev.celldroid.core.service.AuditSeverity
import dev.celldroid.core.service.CheckStatus
import dev.celldroid.core.service.PkgCompatibilityAudit
import dev.celldroid.core.service.PkgVerificationReport
import dev.celldroid.core.service.UnpackFolderNaming
import dev.celldroid.core.service.UnpackPreset
import dev.celldroid.kit.R
import dev.celldroid.kit.data.RealPkgInspectionState
import dev.celldroid.kit.model.PkgIntegrityState
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.decodeImageBitmapOrNull
import dev.celldroid.kit.ui.components.decodeImageBitmapSampledOrNull
import dev.celldroid.kit.ui.components.decodeImageDimensionsOrNull
import dev.celldroid.kit.ui.components.labelRes
import dev.celldroid.kit.ui.components.localizedAuditTitle
import dev.celldroid.kit.ui.components.pkgInstallDestinationDescRes
import dev.celldroid.kit.ui.components.pkgLicenseReqDescRes
import dev.celldroid.kit.ui.components.pkgPlatformChipLabelRes
import dev.celldroid.kit.ui.components.pkgRegionFlag
import dev.celldroid.kit.ui.components.pkgRegionLabelRes
import dev.celldroid.kit.ui.components.pkgTypeLabelRes
import dev.celldroid.kit.ui.screens.pkgstudio.unpackNamingLabelRes
import dev.celldroid.kit.ui.screens.pkgstudio.unpackPresetLabelRes
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class InspectorViewMode {
    LOADING,
    EMPTY,
    CONTENT,
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun InspectorScreen(
    inspectionState: RealPkgInspectionState?,
    isLoading: Boolean,
    selectedPaths: Set<String>,
    integrityState: PkgIntegrityState,
    verificationReport: PkgVerificationReport?,
    canOperateOnLocalFile: Boolean,
    compatibilityAudit: PkgCompatibilityAudit? = null,
    fileHashes: FileDigestResult? = null,
    isComputingHashes: Boolean = false,
    recentPackages: List<String> = emptyList(),
    wmanInstalled: Boolean = false,
    consoleConnectedLabel: String? = null,
    onComputeHashes: () -> Unit = {},
    onExportMedia: (bytes: ByteArray, fileName: String, toSaf: Boolean) -> Unit = { _, _, _ -> },
    onExtractLocal: (selectedOnly: Boolean, UnpackPreset, UnpackFolderNaming) -> Unit = { _, _, _ -> },
    onExtractToSaf: (selectedOnly: Boolean, UnpackPreset, UnpackFolderNaming) -> Unit = { _, _, _ -> },
    onPickPkg: () -> Unit,
    onPickPkgViaSaf: () -> Unit,
    onOpenRecentEntry: (String) -> Unit = {},
    onClosePackage: () -> Unit = {},
    onTogglePath: (String) -> Unit,
    onSelectAllFiles: (Set<String>) -> Unit,
    onClearSelection: () -> Unit,
    onVerifyIntegrity: () -> Unit,
    onOpenConvertMode: () -> Unit = {},
    onEditSfo: () -> Unit = {},
    onShareOrInstall: () -> Unit,
    contentBottomPadding: Dp = 104.dp,
    modifier: Modifier = Modifier,
) {
    var searchQuery by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf("") }
    var filter by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf(R.string.filter_all) }
    var largestFirst by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf(false) }
    var showPic1Zoom by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf(false) }
    var showMoreDetails by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf(false) }
    var showExtractOptions by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf(false) }
    var unpackPreset by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf(UnpackPreset.ALL) }
    var unpackNaming by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf(UnpackFolderNaming.PACKAGE_NAME) }
    var expectedHashInput by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf("") }

    val context = LocalContext.current
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    var retainedInspection by remember { mutableStateOf(inspectionState) }
    retainedInspection = inspectionState

    val viewMode = when {
        isLoading -> InspectorViewMode.LOADING
        inspectionState == null -> InspectorViewMode.EMPTY
        else -> InspectorViewMode.CONTENT
    }

    Box(modifier = modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = viewMode,
            transitionSpec = { PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme) },
            label = "inspectorViewMode",
            modifier = Modifier.fillMaxSize(),
        ) { mode ->
            when (mode) {
                InspectorViewMode.LOADING -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                        ) {
                            ContainedLoadingIndicator(modifier = Modifier.size(48.dp))
                            Text(
                                text = stringResource(R.string.inspector_reading),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                InspectorViewMode.EMPTY -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = MdSpacing.md,
                            top = MdSpacing.sm,
                            end = MdSpacing.md,
                            bottom = contentBottomPadding,
                        ),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                    ) {
                        item(key = "inspector_empty_card") {
                            Surface(
                                shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                                color = CellDroidCardTokens.cardFill(),
                                contentColor = MaterialTheme.colorScheme.onSurface,
                                border = CellDroidCardTokens.cardBorder(accent = true),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(MdSpacing.lg),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                                ) {
                                    ExpressiveIconContainer(
                                        icon = Icons.Rounded.Archive,
                                        containerSize = 64.dp,
                                        iconSize = 32.dp,
                                    )
                                    Text(
                                        text = stringResource(R.string.inspector_empty),
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.Bold,
                                        textAlign = TextAlign.Center,
                                    )
                                    Text(
                                        text = stringResource(R.string.inspector_recent_subtitle),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                    )
                                    Button(
                                        onClick = onPickPkg,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(stringResource(R.string.inspector_open_file_cta))
                                    }
                                    OutlinedButton(
                                        onClick = onPickPkgViaSaf,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Text(stringResource(R.string.storage_ondemand_use_saf))
                                    }
                                }
                            }
                        }

                        if (recentPackages.isNotEmpty()) {
                            item(key = "inspector_recent_card") {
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
                                            text = stringResource(R.string.inspector_recent_title),
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        recentPackages.take(6).forEachIndexed { idx, entry ->
                                            if (idx > 0) {
                                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                            }
                                            val isSaf = entry.startsWith("content://")
                                            val titleText = if (isSaf) {
                                                Uri.parse(entry).lastPathSegment?.substringAfterLast('/')?.ifBlank { entry } ?: entry
                                            } else {
                                                File(entry).name
                                            }
                                            val subText = if (isSaf) {
                                                stringResource(R.string.storage_ondemand_use_saf)
                                            } else {
                                                File(entry).parent ?: entry
                                            }
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(min = MdSpacing.minTouchTarget)
                                                    .clip(RoundedCornerShape(12.dp))
                                                    .clickable { onOpenRecentEntry(entry) }
                                                    .padding(vertical = 8.dp, horizontal = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Archive,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(20.dp),
                                                )
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = titleText,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.Medium,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Text(
                                                        text = subText,
                                                        style = MaterialTheme.typography.bodySmall,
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
                }

                InspectorViewMode.CONTENT -> {
                    val activeInspection = retainedInspection ?: return@AnimatedContent
                    val summary = activeInspection.summary
                    val classification = activeInspection.inspection.classification

                    val iconBitmap by produceState<ImageBitmap?>(null, activeInspection.sourcePath, activeInspection.icon0Bytes) {
                        value = activeInspection.icon0Bytes?.let { bytes ->
                            withContext(Dispatchers.Default) { decodeImageBitmapSampledOrNull(bytes, 320, 176) }
                        }
                    }
                    val iconDims by produceState<Pair<Int, Int>?>(null, activeInspection.sourcePath, activeInspection.icon0Bytes) {
                        value = activeInspection.icon0Bytes?.let { bytes ->
                            withContext(Dispatchers.Default) { decodeImageDimensionsOrNull(bytes) }
                        }
                    }
                    val pic1BannerBitmap by produceState<ImageBitmap?>(null, activeInspection.sourcePath, activeInspection.pic1Bytes) {
                        value = activeInspection.pic1Bytes?.let { bytes ->
                            withContext(Dispatchers.Default) { decodeImageBitmapSampledOrNull(bytes, 960, 540) }
                        }
                    }

                    var retainedReport by remember(activeInspection.sourcePath) { mutableStateOf(verificationReport) }
                    retainedReport = verificationReport

                    var retainedHashes by remember(activeInspection.sourcePath) { mutableStateOf(fileHashes) }
                    retainedHashes = fileHashes

                    val filteredEntries by produceState(summary.entries, activeInspection, searchQuery, filter, largestFirst) {
                        val entries = summary.entries
                        val query = searchQuery.trim()
                        value = if (entries.size > 400) {
                            withContext(Dispatchers.Default) {
                                val filtered = entries.filter { entry ->
                                    (filter == R.string.filter_all || entry.isDirectory == (filter == R.string.filter_folders)) &&
                                        (query.isEmpty() || entry.path.contains(query, ignoreCase = true))
                                }
                                if (largestFirst) filtered.sortedByDescending { it.sizeBytes } else filtered
                            }
                        } else {
                            val filtered = entries.filter { entry ->
                                (filter == R.string.filter_all || entry.isDirectory == (filter == R.string.filter_folders)) &&
                                    (query.isEmpty() || entry.path.contains(query, ignoreCase = true))
                            }
                            if (largestFirst) filtered.sortedByDescending { it.sizeBytes } else filtered
                        }
                    }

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
                        item(key = "inspector_quick_switcher") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                FilledTonalButton(
                                    onClick = onPickPkg,
                                    shapes = ButtonDefaults.shapes(),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.action_open_pkg), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                OutlinedButton(
                                    onClick = onPickPkgViaSaf,
                                    shapes = ButtonDefaults.shapes(),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(stringResource(R.string.storage_pick_system_short), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                IconButton(
                                    onClick = onClosePackage,
                                    modifier = Modifier.size(MdSpacing.minTouchTarget),
                                ) {
                                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.inspector_close_pkg))
                                }
                            }
                        }

                        // 1. Cabeçalho visual: PIC1 + ICON0 + Título + Tipo + Plataforma + Região
                        item(key = "inspector_header_card") {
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
                                    pic1BannerBitmap?.let { banner ->
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .aspectRatio(16f / 9f)
                                                .clip(RoundedCornerShape(14.dp))
                                                .clickable { showPic1Zoom = true },
                                        ) {
                                            Image(
                                                bitmap = banner,
                                                contentDescription = stringResource(R.string.inspector_banner),
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                            Surface(
                                                color = Color.Black.copy(alpha = 0.55f),
                                                shape = CircleShape,
                                                modifier = Modifier
                                                    .align(Alignment.BottomEnd)
                                                    .padding(8.dp),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.ZoomIn,
                                                    contentDescription = stringResource(R.string.inspector_zoom),
                                                    tint = Color.White,
                                                    modifier = Modifier.padding(6.dp).size(18.dp),
                                                )
                                            }
                                        }
                                    }

                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.md),
                                    ) {
                                        val icon = iconBitmap
                                        if (icon != null) {
                                            Image(
                                                bitmap = icon,
                                                contentDescription = stringResource(R.string.inspector_icon),
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier
                                                    .size(width = 76.dp, height = 46.dp)
                                                    .clip(RoundedCornerShape(12.dp)),
                                            )
                                        } else {
                                            ExpressiveIconContainer(
                                                icon = Icons.Rounded.Archive,
                                                containerSize = 52.dp,
                                                iconSize = 26.dp,
                                            )
                                        }
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = summary.title.ifBlank { summary.fileName },
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = summary.fileName,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }

                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = MaterialTheme.colorScheme.primaryContainer,
                                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        ) {
                                            Text(
                                                text = stringResource(pkgTypeLabelRes(classification)),
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                            )
                                        }
                                        pkgPlatformChipLabelRes(classification.platform)?.let { chipRes ->
                                            Surface(
                                                shape = RoundedCornerShape(10.dp),
                                                color = MaterialTheme.colorScheme.secondaryContainer,
                                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                            ) {
                                                Text(
                                                    text = stringResource(chipRes),
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                                )
                                            }
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                            contentColor = MaterialTheme.colorScheme.onSurface,
                                        ) {
                                            Text(
                                                text = "${pkgRegionFlag(classification.region)} ${stringResource(pkgRegionLabelRes(classification.region))}",
                                                style = MaterialTheme.typography.labelMedium,
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 2. Informações principais em linguagem clara
                        item(key = "inspector_main_info_card") {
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
                                        text = if (summary.outputMode == PkgOutputMode.FINALIZED_HAN) {
                                            stringResource(R.string.inspector_mode_finalized_explain)
                                        } else {
                                            stringResource(R.string.inspector_mode_standard_explain)
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = stringResource(pkgInstallDestinationDescRes(classification.installDestination)),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        if (summary.appVersion.isNotBlank()) {
                                            AssistChip(onClick = {}, label = { Text(stringResource(R.string.inspector_version, summary.appVersion)) })
                                        }
                                        activeInspection.inspection.sfo?.version?.takeIf { it.isNotBlank() && it != summary.appVersion }?.let { pkgVer ->
                                            AssistChip(onClick = {}, label = { Text("PKG $pkgVer") })
                                        }
                                        activeInspection.inspection.sfo?.systemVer?.takeIf { it.isNotBlank() }?.let { fw ->
                                            AssistChip(onClick = {}, label = { Text("FW $fw") })
                                        }
                                        AssistChip(onClick = {}, label = { Text(formatByteSize(summary.totalSizeBytes)) })
                                        AssistChip(onClick = {}, label = { Text(stringResource(R.string.file_count, activeInspection.inspection.fileCount)) })
                                        if (summary.isMultiPartFat32) {
                                            AssistChip(onClick = {}, label = { Text(stringResource(R.string.inspector_parts, summary.fat32PartsCount)) })
                                        }
                                    }
                                    if (!canOperateOnLocalFile) {
                                        Text(
                                            text = stringResource(R.string.inspector_saf),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }

                        // 3. Licença + correspondência O(1)
                        item(key = "inspector_license_card") {
                            val req = classification.licenseRequirement
                            val match = activeInspection.licenseMatch
                            Surface(
                                shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                                color = CellDroidCardTokens.cardFill(),
                                contentColor = MaterialTheme.colorScheme.onSurface,
                                border = CellDroidCardTokens.cardBorder(),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(MdSpacing.md),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Key,
                                        contentDescription = null,
                                        tint = if (req == PkgLicenseRequirement.FREE || match.found) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.tertiary
                                        },
                                    )
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = stringResource(pkgLicenseReqDescRes(req)),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        if (req == PkgLicenseRequirement.REQUIRES_RAP_RIF) {
                                            Text(
                                                text = if (match.found) {
                                                    stringResource(R.string.inspector_license_found, match.fileName.orEmpty())
                                                } else {
                                                    stringResource(R.string.inspector_license_missing)
                                                },
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (match.found) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 4. Ações diretas
                        item(key = "inspector_actions_card") {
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
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    ) {
                                        val integrityTint by animateColorAsState(
                                            targetValue = when (integrityState) {
                                                PkgIntegrityState.VALID -> MaterialTheme.colorScheme.primary
                                                PkgIntegrityState.INVALID -> MaterialTheme.colorScheme.error
                                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                            animationSpec = if (reducedMotion) snap() else motionScheme.fastEffectsSpec(),
                                            label = "integrityTint",
                                        )
                                        if (integrityState == PkgIntegrityState.CHECKING) {
                                            ContainedLoadingIndicator(modifier = Modifier.size(28.dp))
                                        } else {
                                            Icon(Icons.Rounded.VerifiedUser, contentDescription = null, tint = integrityTint)
                                        }
                                        Text(
                                            text = stringResource(integrityState.labelRes),
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.weight(1f),
                                        )
                                        OutlinedButton(
                                            onClick = onVerifyIntegrity,
                                            enabled = integrityState != PkgIntegrityState.CHECKING,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                                        ) {
                                            Text(stringResource(R.string.action_verify))
                                        }
                                    }

                                    AnimatedVisibility(
                                        visible = retainedReport != null,
                                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                    ) {
                                        retainedReport?.let { report ->
                                            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                                report.checks.forEach { check ->
                                                    val (icon, tint) = when (check.status) {
                                                        CheckStatus.PASSED -> Icons.Rounded.CheckCircle to MaterialTheme.colorScheme.primary
                                                        CheckStatus.FAILED -> Icons.Rounded.ErrorOutline to MaterialTheme.colorScheme.error
                                                        CheckStatus.WARNING, CheckStatus.SKIPPED -> Icons.Rounded.WarningAmber to MaterialTheme.colorScheme.tertiary
                                                    }
                                                    Row(
                                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                    ) {
                                                        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
                                                        Text(
                                                            text = "${check.label}: ${check.detail}",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    ) {
                                        Button(
                                            onClick = { onExtractLocal(false, unpackPreset, unpackNaming) },
                                            enabled = canOperateOnLocalFile,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = MdSpacing.minTouchTarget),
                                        ) {
                                            Text(stringResource(R.string.action_extract_all), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        FilledTonalButton(
                                            onClick = { onExtractLocal(true, unpackPreset, unpackNaming) },
                                            enabled = canOperateOnLocalFile && selectedPaths.isNotEmpty(),
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = MdSpacing.minTouchTarget),
                                        ) {
                                            Text(stringResource(R.string.inspector_selected, selectedPaths.size), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    ) {
                                        OutlinedButton(
                                            onClick = { onExtractToSaf(false, unpackPreset, unpackNaming) },
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = MdSpacing.minTouchTarget),
                                        ) {
                                            Text(stringResource(R.string.inspector_extract_saf), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        if (selectedPaths.isNotEmpty()) {
                                            OutlinedButton(
                                                onClick = { onExtractToSaf(true, unpackPreset, unpackNaming) },
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .heightIn(min = MdSpacing.minTouchTarget),
                                            ) {
                                                Text(stringResource(R.string.inspector_extract_selected_saf, selectedPaths.size), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                    }

                                    TextButton(
                                        onClick = { showExtractOptions = !showExtractOptions },
                                        shapes = ButtonDefaults.shapes(),
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = if (showExtractOptions) {
                                                "${stringResource(R.string.unpack_preset_label)} ▲"
                                            } else {
                                                "${stringResource(R.string.unpack_preset_label)} ▼"
                                            },
                                            style = MaterialTheme.typography.labelLarge,
                                        )
                                    }
                                    AnimatedVisibility(
                                        visible = showExtractOptions,
                                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                    ) {
                                        Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                            FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                                UnpackPreset.entries.forEach { preset ->
                                                    FilterChip(
                                                        selected = unpackPreset == preset,
                                                        onClick = { unpackPreset = preset },
                                                        label = { Text(stringResource(unpackPresetLabelRes(preset))) },
                                                    )
                                                }
                                            }
                                            Text(stringResource(R.string.unpack_naming_label), style = MaterialTheme.typography.labelMedium)
                                            FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                                UnpackFolderNaming.entries.forEach { naming ->
                                                    FilterChip(
                                                        selected = unpackNaming == naming,
                                                        onClick = { unpackNaming = naming },
                                                        label = { Text(stringResource(unpackNamingLabelRes(naming))) },
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        OutlinedButton(
                                            onClick = onOpenConvertMode,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = MdSpacing.minTouchTarget),
                                        ) {
                                            Icon(Icons.Rounded.Autorenew, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text(stringResource(R.string.inspector_convert_mode), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        OutlinedButton(
                                            onClick = onEditSfo,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = MdSpacing.minTouchTarget),
                                        ) {
                                            Icon(Icons.Rounded.EditNote, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text(stringResource(R.string.inspector_edit_sfo), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }

                                    Button(
                                        onClick = onShareOrInstall,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(stringResource(R.string.inspector_send_console))
                                    }

                                    if (wmanInstalled && consoleConnectedLabel != null) {
                                        Text(
                                            text = stringResource(R.string.pkg_studio_wman_ready, consoleConnectedLabel),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                            }
                        }

                        // 5. Auditoria pré-instalação localizada
                        if (compatibilityAudit != null) {
                            item(key = "inspector_audit_card") {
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
                                            text = stringResource(R.string.inspector_audit),
                                            style = MaterialTheme.typography.titleMedium,
                                        )
                                        compatibilityAudit.checks.forEach { check ->
                                            val (icon, tint) = when (check.severity) {
                                                AuditSeverity.OK -> Icons.Rounded.CheckCircle to MaterialTheme.colorScheme.primary
                                                AuditSeverity.WARNING -> Icons.Rounded.WarningAmber to MaterialTheme.colorScheme.tertiary
                                                AuditSeverity.ERROR -> Icons.Rounded.ErrorOutline to MaterialTheme.colorScheme.error
                                            }
                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
                                                Text(
                                                    text = "${localizedAuditTitle(check)}: ${check.detail}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // 6. Seção recolhida "Mais detalhes"
                        item(key = "inspector_more_details_toggle") {
                            Surface(
                                shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                                color = CellDroidCardTokens.cardFill(),
                                contentColor = MaterialTheme.colorScheme.onSurface,
                                border = CellDroidCardTokens.cardBorder(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(CellDroidCardTokens.OuterCorner))
                                    .clickable { showMoreDetails = !showMoreDetails },
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = MdSpacing.minTouchTarget)
                                        .padding(horizontal = MdSpacing.md, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = if (showMoreDetails) {
                                            stringResource(R.string.inspector_less_details)
                                        } else {
                                            stringResource(R.string.inspector_more_details)
                                        },
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Icon(
                                        imageVector = if (showMoreDetails) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }

                        if (showMoreDetails) {
                            item(key = "inspector_technical_details_card") {
                                val header = activeInspection.inspection.header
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
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = "Content ID: ${summary.contentId}",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                                Text(
                                                    text = "Title ID: ${summary.titleId.ifBlank { stringResource(R.string.no_title_id) }} · ${summary.categoryLabel}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            IconButton(
                                                onClick = {
                                                    context.getSystemService(ClipboardManager::class.java)
                                                        ?.setPrimaryClip(ClipData.newPlainText("Content ID", summary.contentId))
                                                },
                                            ) {
                                                Icon(Icons.Rounded.ContentCopy, contentDescription = null)
                                            }
                                        }
                                        activeInspection.inspection.installDirectory?.let { dir ->
                                            Text(
                                                text = stringResource(R.string.inspector_install_dir, dir),
                                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        Text(
                                            text = "Rev 0x${header.revision.toString(16)} · Tipo 0x${header.pkgType.toString(16)} · " +
                                                "Offset 0x${header.dataOffset.toString(16)} · Dados ${formatByteSize(header.dataSize)} · " +
                                                activeInspection.engineLabel,
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )

                                        if (activeInspection.icon0Bytes != null || activeInspection.pic1Bytes != null) {
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                            ) {
                                                activeInspection.icon0Bytes?.let { bytes ->
                                                    AssistChip(
                                                        onClick = { onExportMedia(bytes, "ICON0.PNG", false) },
                                                        leadingIcon = { Icon(Icons.Rounded.SaveAlt, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                                        label = { Text(iconDims?.let { stringResource(R.string.inspector_save_icon, it.first, it.second) } ?: stringResource(R.string.inspector_save_png)) },
                                                    )
                                                    AssistChip(
                                                        onClick = { onExportMedia(bytes, "ICON0.PNG", true) },
                                                        label = { Text(stringResource(R.string.inspector_export_icon0_saf)) },
                                                    )
                                                }
                                                activeInspection.pic1Bytes?.let { bytes ->
                                                    AssistChip(
                                                        onClick = { onExportMedia(bytes, "PIC1.PNG", false) },
                                                        leadingIcon = { Icon(Icons.Rounded.Image, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                                        label = { Text(stringResource(R.string.inspector_save_pic)) },
                                                    )
                                                    AssistChip(
                                                        onClick = { onExportMedia(bytes, "PIC1.PNG", true) },
                                                        label = { Text(stringResource(R.string.inspector_pic_saf)) },
                                                    )
                                                }
                                            }
                                        }

                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            FilledTonalButton(
                                                onClick = onComputeHashes,
                                                enabled = !isComputingHashes,
                                                shapes = ButtonDefaults.shapes(),
                                            ) {
                                                Icon(Icons.Rounded.Fingerprint, contentDescription = null, modifier = Modifier.size(18.dp))
                                                Spacer(Modifier.width(6.dp))
                                                Text(stringResource(R.string.inspector_hash))
                                            }
                                            if (isComputingHashes) {
                                                ContainedLoadingIndicator(modifier = Modifier.size(28.dp))
                                            }
                                        }

                                        retainedHashes?.let { hashes ->
                                            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.inspector_sha256, hashes.sha256Hex),
                                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.weight(1f),
                                                    )
                                                    IconButton(
                                                        onClick = {
                                                            context.getSystemService(ClipboardManager::class.java)
                                                                ?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.hash_sha256), hashes.sha256Hex))
                                                        },
                                                    ) {
                                                        Icon(Icons.Rounded.ContentCopy, contentDescription = stringResource(R.string.inspector_copy_hash))
                                                    }
                                                }
                                                Text(
                                                    text = stringResource(R.string.inspector_sha1, hashes.sha1Hex),
                                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                                Text(
                                                    text = stringResource(R.string.inspector_md5, hashes.md5Hex),
                                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                                OutlinedTextField(
                                                    value = expectedHashInput,
                                                    onValueChange = { expectedHashInput = it },
                                                    label = { Text(stringResource(R.string.inspector_compare_hash)) },
                                                    placeholder = { Text(stringResource(R.string.inspector_paste_hash)) },
                                                    singleLine = true,
                                                    modifier = Modifier.fillMaxWidth(),
                                                )
                                                val cmp = remember(hashes, expectedHashInput) {
                                                    FileHashCalculator.compareExpectedHash(hashes, expectedHashInput)
                                                }
                                                if (cmp != null) {
                                                    Text(
                                                        text = if (cmp.matched) {
                                                            stringResource(R.string.inspector_match, cmp.algorithm)
                                                        } else {
                                                            stringResource(R.string.inspector_mismatch, cmp.algorithm)
                                                        },
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = if (cmp.matched) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            item(key = "inspector_files_filter_card") {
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
                                            text = stringResource(R.string.inspector_counts, filteredEntries.size, selectedPaths.size),
                                            style = MaterialTheme.typography.titleMedium,
                                        )
                                        OutlinedTextField(
                                            value = searchQuery,
                                            onValueChange = { searchQuery = it },
                                            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                                            label = { Text(stringResource(R.string.inspector_search)) },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                            listOf(R.string.filter_all, R.string.filter_files, R.string.filter_folders).forEach { opt ->
                                                FilterChip(selected = filter == opt, onClick = { filter = opt }, label = { Text(stringResource(opt)) })
                                            }
                                            FilterChip(selected = largestFirst, onClick = { largestFirst = !largestFirst }, label = { Text(stringResource(R.string.inspector_largest)) })
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                                            TextButton(
                                                onClick = { onSelectAllFiles(filteredEntries.filterNot { it.isDirectory }.map { it.path }.toSet()) },
                                                modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                                            ) {
                                                Text(stringResource(R.string.inspector_select_files))
                                            }
                                            if (selectedPaths.isNotEmpty()) {
                                                TextButton(
                                                    onClick = onClearSelection,
                                                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                                                ) {
                                                    Text(stringResource(R.string.action_clear))
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            itemsIndexed(
                                items = filteredEntries,
                                key = { index, node -> "$index:${node.path}" },
                                contentType = { _, _ -> "pkg_entry" },
                            ) { _, node ->
                                val isChecked = node.path in selectedPaths
                                val rowColor = if (isChecked) {
                                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
                                } else {
                                    CellDroidCardTokens.cardFill()
                                }
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = rowColor,
                                    border = CellDroidCardTokens.cardBorder(accent = isChecked),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    ListItem(
                                        headlineContent = { Text(node.path, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        supportingContent = {
                                            val sizeText = if (node.isDirectory) stringResource(R.string.folder) else formatByteSize(node.sizeBytes)
                                            Text(stringResource(R.string.inspector_flags, sizeText, node.flagsHex))
                                        },
                                        leadingContent = {
                                            Icon(
                                                imageVector = if (node.isDirectory) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile,
                                                contentDescription = null,
                                            )
                                        },
                                        trailingContent = {
                                            Checkbox(checked = isChecked, onCheckedChange = { onTogglePath(node.path) })
                                        },
                                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                        modifier = Modifier
                                            .heightIn(min = MdSpacing.minTouchTarget)
                                            .clickable { onTogglePath(node.path) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val pic1ZoomBytes = inspectionState?.pic1Bytes
        if (showPic1Zoom && pic1ZoomBytes != null) {
            Dialog(
                onDismissRequest = { showPic1Zoom = false },
                properties = DialogProperties(usePlatformDefaultWidth = false),
            ) {
                val fullPic1 by produceState<ImageBitmap?>(null, pic1ZoomBytes) {
                    value = withContext(Dispatchers.Default) {
                        decodeImageBitmapSampledOrNull(pic1ZoomBytes, 1920, 1080)
                    }
                }
                Surface(
                    color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.92f),
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable { showPic1Zoom = false },
                ) {
                    Box(modifier = Modifier.fillMaxSize().padding(MdSpacing.md)) {
                        fullPic1?.let { img ->
                            Image(
                                bitmap = img,
                                contentDescription = stringResource(R.string.inspector_zoomed),
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize().align(Alignment.Center),
                            )
                        }
                        Surface(
                            color = Color.Black.copy(alpha = 0.55f),
                            shape = CircleShape,
                            modifier = Modifier.align(Alignment.TopEnd),
                        ) {
                            IconButton(onClick = { showPic1Zoom = false }) {
                                Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.inspector_close_preview), tint = Color.White)
                            }
                        }
                    }
                }
            }
        }
    }
}
