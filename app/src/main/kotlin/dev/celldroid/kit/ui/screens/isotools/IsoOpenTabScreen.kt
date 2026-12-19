package dev.celldroid.kit.ui.screens.isotools

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CompareArrows
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Refresh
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.platform.LocalConfiguration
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
import dev.celldroid.isokit.IrdFileStatus
import dev.celldroid.isokit.IsoAuditSeverity
import dev.celldroid.isokit.IsoHashes
import dev.celldroid.isokit.IsoSplitFiles
import dev.celldroid.kit.R
import dev.celldroid.kit.data.ClassicImageKind
import dev.celldroid.kit.data.ClassicImageReport
import dev.celldroid.kit.data.RealIsoInspectionState
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.storage.SafSourceOpener
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.classicImageKindLabelRes
import dev.celldroid.kit.ui.components.decodeImageBitmapSampledOrNull
import dev.celldroid.kit.ui.components.inferIsoPlatformChipLabelRes
import dev.celldroid.kit.ui.components.inferIsoRegion
import dev.celldroid.kit.ui.components.isoAuditCodeLabelRes
import dev.celldroid.kit.ui.components.pkgRegionFlag
import dev.celldroid.kit.ui.components.pkgRegionLabelRes
import dev.celldroid.kit.ui.components.safeSfoKey
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class IsoOpenViewMode {
    LOADING,
    EMPTY,
    CONTENT,
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun IsoOpenTabScreen(
    inspectionState: RealIsoInspectionState?,
    session: IsoToolsSessionState,
    recentIsos: List<String>,
    storageAccessManager: StorageAccessManager,
    wmanInstalled: Boolean,
    consoleConnectedLabel: String?,
    onPickLocalIso: () -> Unit,
    onPickSafIso: () -> Unit,
    onOpenRecentEntry: (String) -> Unit,
    onRemoveRecentEntry: (String) -> Unit,
    onClearRecentEntries: () -> Unit,
    onCloseIso: () -> Unit,
    onExternalKeyHexChange: (String) -> Unit,
    onPickKeyLocal: () -> Unit,
    onPickKeySaf: () -> Unit,
    onClearKey: () -> Unit,
    onReloadWithKey: () -> Unit,
    onRunAudit: (fat32Target: Boolean) -> Unit,
    onTogglePath: (String) -> Unit,
    onSelectAllFiles: (Set<String>) -> Unit,
    onClearSelection: () -> Unit,
    onExtractLocal: (selectedOnly: Boolean, splitBigFilesFat32: Boolean) -> Unit,
    onExtractToSaf: (selectedOnly: Boolean, splitBigFilesFat32: Boolean) -> Unit,
    onEditSfo: () -> Unit,
    onExportSidecars: (includePic1: Boolean, includeTitleCover: Boolean) -> Unit,
    onPickIrdToVerify: () -> Unit,
    onOpenDiffSheet: () -> Unit,
    onComputeIsoHashes: () -> Unit,
    onPickCueForHashes: () -> Unit,
    onPickRedumpDat: () -> Unit,
    onOpenClassicInspector: () -> Unit,
    onShareIso: () -> Unit,
    onOpenFtpSheet: () -> Unit,
    contentBottomPadding: Dp = 104.dp,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val isCompactHeight = LocalConfiguration.current.screenHeightDp < 500
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    var searchQuery by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf("") }
    var filter by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf(R.string.filter_all) }
    var largestFirst by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf(false) }
    var showPic1Zoom by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf(false) }
    var showMoreDetails by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf(false) }
    var splitBigFilesOnExtract by rememberSaveable { mutableStateOf(false) }
    var sidecarIncludePic1 by rememberSaveable { mutableStateOf(true) }
    var sidecarIncludeTitleCover by rememberSaveable { mutableStateOf(false) }
    var showSidecarOptions by rememberSaveable { mutableStateOf(false) }
    var expectedHashInput by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf("") }

    val availableRecentIsos by produceState(emptyList<String>(), recentIsos) {
        value = withContext(Dispatchers.IO) {
            recentIsos.filter { entry ->
                if (entry.startsWith("content://")) {
                    val uri = Uri.parse(entry)
                    storageAccessManager.isUriPersistedForRead(uri) ||
                        SafSourceOpener.sourceTreeUri(context, uri) != null
                } else {
                    val f = File(entry)
                    f.isFile || (IsoSplitFiles.isPartName(f.name) && runCatching { IsoSplitFiles.discoverParts(f).isNotEmpty() }.getOrDefault(false))
                }
            }
        }
    }

    var retainedInspection by remember { mutableStateOf(inspectionState) }
    retainedInspection = inspectionState

    val viewMode = when {
        session.isInspectingIso -> IsoOpenViewMode.LOADING
        inspectionState == null -> IsoOpenViewMode.EMPTY
        else -> IsoOpenViewMode.CONTENT
    }

    Box(modifier = modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = viewMode,
            transitionSpec = { PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme) },
            label = "isoOpenViewMode",
            modifier = Modifier.fillMaxSize(),
        ) { mode ->
            when (mode) {
                IsoOpenViewMode.LOADING -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                        ) {
                            ContainedLoadingIndicator(modifier = Modifier.size(48.dp))
                            Text(
                                text = stringResource(R.string.iso_open_reading),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                IsoOpenViewMode.EMPTY -> {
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
                        item(key = "iso_empty_card") {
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
                                        icon = Icons.Rounded.Album,
                                        containerSize = 64.dp,
                                        iconSize = 32.dp,
                                    )
                                    Text(
                                        text = stringResource(R.string.iso_open_empty_title),
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.Bold,
                                        textAlign = TextAlign.Center,
                                    )
                                    Text(
                                        text = stringResource(R.string.iso_open_empty_subtitle),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                    )
                                    Button(
                                        onClick = onPickLocalIso,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(stringResource(R.string.iso_open_file_cta))
                                    }
                                    OutlinedButton(
                                        onClick = onPickSafIso,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Text(stringResource(R.string.storage_ondemand_use_saf))
                                    }
                                    FilledTonalButton(
                                        onClick = onOpenClassicInspector,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        val fullLabel = stringResource(R.string.iso_classic_inspector_cta)
                                        val parenIdx = fullLabel.indexOf(" (")
                                        if (parenIdx > 0) {
                                            Column(
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                            ) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                ) {
                                                    Icon(Icons.Rounded.Album, contentDescription = null, modifier = Modifier.size(18.dp))
                                                    Text(
                                                        text = fullLabel.substring(0, parenIdx),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                                Text(
                                                    text = fullLabel.substring(parenIdx + 1),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    textAlign = TextAlign.Center,
                                                )
                                            }
                                        } else {
                                            Icon(Icons.Rounded.Album, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(8.dp))
                                            Text(text = fullLabel, textAlign = TextAlign.Center)
                                        }
                                    }
                                }
                            }
                        }

                        if (availableRecentIsos.isNotEmpty()) {
                            item(key = "iso_recent_card") {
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
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = stringResource(R.string.iso_recent_title),
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            TextButton(
                                                onClick = onClearRecentEntries,
                                                shapes = ButtonDefaults.shapes(),
                                            ) {
                                                Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text(stringResource(R.string.action_clear))
                                            }
                                        }
                                        availableRecentIsos.take(8).forEachIndexed { idx, entry ->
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
                                                    .padding(vertical = 6.dp, horizontal = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Album,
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
                                                IconButton(onClick = { onRemoveRecentEntry(entry) }) {
                                                    Icon(
                                                        imageVector = Icons.Rounded.Close,
                                                        contentDescription = stringResource(R.string.action_remove),
                                                        modifier = Modifier.size(18.dp),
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

                IsoOpenViewMode.CONTENT -> {
                    val active = retainedInspection ?: return@AnimatedContent
                    val info = active.inspection
                    val canOperateLocally = active.sourceUri == null && !active.sourcePath.startsWith("content://")
                    val title = info.sfo?.title?.takeIf { it.isNotBlank() } ?: active.sourceName
                    val titleId = info.sfo?.titleId?.takeIf { it.isNotBlank() }
                        ?: info.systemCnfSerial?.takeIf { it.isNotBlank() }
                        ?: info.discId.takeIf { it.isNotBlank() }
                    val region = inferIsoRegion(titleId)

                    val iconBitmap by produceState<ImageBitmap?>(null, active.sourcePath, info.icon0) {
                        value = info.icon0?.let { bytes ->
                            withContext(Dispatchers.Default) { decodeImageBitmapSampledOrNull(bytes, 320, 176) }
                        }
                    }
                    val pic1BannerBitmap by produceState<ImageBitmap?>(null, active.sourcePath, info.pic1) {
                        value = info.pic1?.let { bytes ->
                            withContext(Dispatchers.Default) { decodeImageBitmapSampledOrNull(bytes, 960, 540) }
                        }
                    }

                    val filteredEntries by produceState(info.entries, active.sourcePath, searchQuery, filter, largestFirst) {
                        val all = info.entries
                        val q = searchQuery.trim()
                        value = withContext(Dispatchers.Default) {
                            val matched = all.filter { entry ->
                                (filter == R.string.filter_all || entry.isDirectory == (filter == R.string.filter_folders)) &&
                                    (q.isEmpty() || entry.path.contains(q, ignoreCase = true))
                            }
                            if (largestFirst) matched.sortedByDescending { it.size } else matched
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
                        // Barra superior rápida
                        item(key = "iso_quick_switcher") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                FilledTonalButton(
                                    onClick = onPickLocalIso,
                                    shapes = ButtonDefaults.shapes(),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.iso_open_short_cta), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                OutlinedButton(
                                    onClick = onPickSafIso,
                                    shapes = ButtonDefaults.shapes(),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Text(stringResource(R.string.storage_pick_system_short), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                IconButton(
                                    onClick = onCloseIso,
                                    modifier = Modifier.size(MdSpacing.minTouchTarget),
                                ) {
                                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.iso_close_cd))
                                }
                            }
                        }

                        // 1. Cabeçalho visual: PIC1 + ICON0 + Título + Plataforma + Região + Badges (#5, #7)
                        item(key = "iso_header_card") {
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
                                        val bannerModifier = if (isCompactHeight) {
                                            Modifier
                                                .fillMaxWidth()
                                                .height(112.dp)
                                        } else {
                                            Modifier
                                                .fillMaxWidth()
                                                .aspectRatio(16f / 9f)
                                        }
                                        Box(
                                            modifier = bannerModifier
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
                                                icon = Icons.Rounded.Album,
                                                containerSize = 52.dp,
                                                iconSize = 26.dp,
                                            )
                                        }
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = title,
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = buildString {
                                                    if (!titleId.isNullOrBlank()) {
                                                        append(titleId)
                                                        append(" · ")
                                                    }
                                                    append(active.sourceName)
                                                },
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
                                        inferIsoPlatformChipLabelRes(info)?.let { chipRes ->
                                            IsoBadgeChip(
                                                text = stringResource(chipRes),
                                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                            )
                                        }
                                        IsoBadgeChip(
                                            text = "${pkgRegionFlag(region)} ${stringResource(pkgRegionLabelRes(region))}",
                                            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                            contentColor = MaterialTheme.colorScheme.onSurface,
                                        )
                                        IsoBadgeChip(
                                            text = if (info.isEncrypted) {
                                                stringResource(R.string.iso_badge_encrypted, info.encryptedRegionCount)
                                            } else {
                                                stringResource(R.string.iso_badge_unencrypted)
                                            },
                                            containerColor = if (info.isEncrypted) {
                                                MaterialTheme.colorScheme.tertiaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.secondaryContainer
                                            },
                                            contentColor = if (info.isEncrypted) {
                                                MaterialTheme.colorScheme.onTertiaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSecondaryContainer
                                            },
                                        )
                                        if (info.hasSfb) {
                                            IsoBadgeChip(
                                                text = "DISC.SFB",
                                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                            )
                                        }
                                        if (info.hasLicDat) {
                                            IsoBadgeChip(
                                                text = "LIC.DAT",
                                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                            )
                                        }
                                        if (info.hasUpdateDir) {
                                            IsoBadgeChip(
                                                text = stringResource(R.string.iso_badge_update_folder),
                                                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 2. Resumo rápido + Chave externa .dkey quando criptografada
                        item(key = "iso_summary_card") {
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
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        AssistChip(onClick = {}, label = { Text(formatByteSize(info.totalSize)) })
                                        AssistChip(onClick = {}, label = { Text(stringResource(R.string.file_count, info.fileCount)) })
                                        if (info.partCount > 1) {
                                            AssistChip(onClick = {}, label = { Text(stringResource(R.string.inspector_parts, info.partCount)) })
                                        }
                                        info.sfo?.appVer?.takeIf { it.isNotBlank() }?.let { ver ->
                                            AssistChip(onClick = {}, label = { Text(stringResource(R.string.inspector_version, ver)) })
                                        }
                                        info.sfo?.systemVer?.takeIf { it.isNotBlank() }?.let { fw ->
                                            AssistChip(onClick = {}, label = { Text("FW $fw") })
                                        }
                                    }

                                    if (info.isEncrypted || session.externalKeyHex.isNotBlank() || session.externalKeyLabel != null) {
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        ) {
                                            Icon(
                                                imageVector = if (session.externalKeyHex.isNotBlank() || session.externalKeyLabel != null) {
                                                    Icons.Rounded.LockOpen
                                                } else {
                                                    Icons.Rounded.Lock
                                                },
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Text(
                                                text = stringResource(R.string.iso_key_section_title),
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                        }
                                        if (session.externalKeyLabel != null) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    text = session.externalKeyLabel,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                TextButton(onClick = onClearKey) {
                                                    Text(stringResource(R.string.action_clear))
                                                }
                                            }
                                        } else {
                                            IsoKeyField(session.externalKeyHex, onExternalKeyHexChange)
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        ) {
                                            OutlinedButton(
                                                onClick = onPickKeyLocal,
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text(".dkey", maxLines = 1)
                                            }
                                            OutlinedButton(
                                                onClick = onPickKeySaf,
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(stringResource(R.string.storage_pick_system_short), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                            FilledTonalButton(
                                                onClick = onReloadWithKey,
                                                shapes = ButtonDefaults.shapes(),
                                            ) {
                                                Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.action_refresh))
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // 3. Auditoria Pré-Montagem em 1 toque (#4)
                        item(key = "iso_audit_card") {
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
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = stringResource(R.string.iso_audit_card_title),
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        FilterChip(
                                            selected = session.auditFat32Target,
                                            onClick = { onRunAudit(!session.auditFat32Target) },
                                            label = { Text("FAT32") },
                                        )
                                    }
                                    FilledTonalButton(
                                        onClick = { onRunAudit(session.auditFat32Target) },
                                        enabled = !session.isAuditing,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Icon(Icons.Rounded.VerifiedUser, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(stringResource(R.string.iso_audit_run_cta))
                                    }

                                    val report = session.auditReport
                                    if (report != null) {
                                        if (report.findings.isEmpty()) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                            ) {
                                                Icon(
                                                    Icons.Rounded.CheckCircle,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                                Text(
                                                    text = stringResource(R.string.iso_audit_all_ok),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                            }
                                        } else {
                                            report.findings.forEach { finding ->
                                                val (icon, tint) = when (finding.severity) {
                                                    IsoAuditSeverity.ERROR -> Icons.Rounded.ErrorOutline to MaterialTheme.colorScheme.error
                                                    IsoAuditSeverity.WARNING -> Icons.Rounded.WarningAmber to MaterialTheme.colorScheme.tertiary
                                                    IsoAuditSeverity.INFO -> Icons.Rounded.Info to MaterialTheme.colorScheme.primary
                                                }
                                                Row(
                                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
                                                    val baseLabel = stringResource(isoAuditCodeLabelRes(finding.code))
                                                    Text(
                                                        text = if (finding.detail.isNotBlank()) "$baseLabel: ${finding.detail}" else baseLabel,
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

                        // 4. Ações guiadas em coluna (sem truncar em 360dp!)
                        item(key = "iso_actions_card") {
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
                                        text = stringResource(R.string.iso_actions_section_title),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )

                                    // Extração (#9, #10)
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = stringResource(R.string.iso_extract_split_666_toggle),
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Switch(
                                            checked = splitBigFilesOnExtract,
                                            onCheckedChange = { splitBigFilesOnExtract = it },
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        FilledTonalButton(
                                            onClick = { onExtractLocal(false, splitBigFilesOnExtract) },
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = MdSpacing.minTouchTarget),
                                        ) {
                                            Text(stringResource(R.string.iso_extract_all_local), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        OutlinedButton(
                                            onClick = { onExtractToSaf(false, splitBigFilesOnExtract) },
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = MdSpacing.minTouchTarget),
                                        ) {
                                            Text(stringResource(R.string.iso_extract_all_saf), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    if (session.selectedTreePaths.isNotEmpty()) {
                                        Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                            FilledTonalButton(
                                                onClick = { onExtractLocal(true, splitBigFilesOnExtract) },
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(min = MdSpacing.minTouchTarget),
                                            ) {
                                                Text(stringResource(R.string.iso_extract_sel_local, session.selectedTreePaths.size))
                                            }
                                            OutlinedButton(
                                                onClick = { onExtractToSaf(true, splitBigFilesOnExtract) },
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(min = MdSpacing.minTouchTarget),
                                            ) {
                                                Text(stringResource(R.string.inspector_extract_selected_saf, session.selectedTreePaths.size))
                                            }
                                        }
                                    }
                                    session.lastExtractDirLabel?.let { destLabel ->
                                        Text(
                                            text = destLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }

                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                                    // Editar PARAM.SFO (#6) & Exportar Sidecars (#14)
                                    OutlinedButton(
                                        onClick = onEditSfo,
                                        enabled = info.sfo != null,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Icon(Icons.Rounded.EditNote, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(stringResource(R.string.inspector_edit_sfo))
                                    }

                                    OutlinedButton(
                                        onClick = { showSidecarOptions = !showSidecarOptions },
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Icon(Icons.Rounded.SaveAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(stringResource(R.string.iso_export_sidecars_cta))
                                    }
                                    AnimatedVisibility(
                                        visible = showSidecarOptions,
                                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                    ) {
                                        Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(stringResource(R.string.iso_sidecar_include_pic1), style = MaterialTheme.typography.bodySmall)
                                                Switch(checked = sidecarIncludePic1, onCheckedChange = { sidecarIncludePic1 = it })
                                            }
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(stringResource(R.string.iso_sidecar_include_tid_cover), style = MaterialTheme.typography.bodySmall)
                                                Switch(checked = sidecarIncludeTitleCover, onCheckedChange = { sidecarIncludeTitleCover = it })
                                            }
                                            FilledTonalButton(
                                                onClick = { onExportSidecars(sidecarIncludePic1, sidecarIncludeTitleCover) },
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Text(stringResource(R.string.iso_export_sidecars_confirm))
                                            }
                                        }
                                    }

                                    // Verificar .ird (#11), Diff (#12), Discos Clássicos (#15)
                                    OutlinedButton(
                                        onClick = onPickIrdToVerify,
                                        enabled = canOperateLocally && !session.isVerifyingIrd,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Icon(Icons.Rounded.VerifiedUser, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(stringResource(R.string.iso_verify_ird_cta))
                                    }

                                    session.irdParsedDescriptor?.let { desc ->
                                        Text(
                                            text = "IRD v${desc.version} · ${desc.gameId} · ${desc.gameName} (${desc.fileHashes.size})",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                    if (session.isVerifyingIrd) {
                                        ExpressiveWavyProgress(progress = null, modifier = Modifier.fillMaxWidth())
                                    }
                                    session.irdVerifyReport?.let { rep ->
                                        val extraCount = (info.fileCount - rep.totalExpectedFiles).coerceAtLeast(0)
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = if (rep.isValid) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer,
                                            contentColor = if (rep.isValid) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onErrorContainer,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Column(modifier = Modifier.padding(MdSpacing.sm), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                Text(
                                                    text = stringResource(
                                                        R.string.iso_ird_verify_summary,
                                                        rep.matchedFiles,
                                                        rep.mismatchedFiles,
                                                        rep.missingInIsoFiles,
                                                        extraCount,
                                                    ),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                )
                                                rep.results.filter { it.status != IrdFileStatus.MATCH }.take(5).forEach { bad ->
                                                    Text(
                                                        text = "${bad.status.name}: ${bad.isoPath ?: "LBA ${bad.startSector}"}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontFamily = FontFamily.Monospace,
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    OutlinedButton(
                                        onClick = onOpenDiffSheet,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Icon(Icons.AutoMirrored.Rounded.CompareArrows, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(stringResource(R.string.iso_diff_open_cta))
                                    }

                                    OutlinedButton(
                                        onClick = onOpenClassicInspector,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Icon(Icons.Rounded.Album, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(stringResource(R.string.iso_classic_inspector_cta))
                                    }

                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                                    // Hash & Redump (#13)
                                    Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                        FilledTonalButton(
                                            onClick = onComputeIsoHashes,
                                            enabled = !session.isComputingHashes,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = MdSpacing.minTouchTarget),
                                        ) {
                                            Icon(Icons.Rounded.Fingerprint, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(8.dp))
                                            Text(stringResource(R.string.iso_hash_compute_cta))
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        ) {
                                            OutlinedButton(
                                                onClick = onPickRedumpDat,
                                                enabled = !session.isComputingHashes,
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(stringResource(R.string.iso_hash_verify_dat_short), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                            OutlinedButton(
                                                onClick = onPickCueForHashes,
                                                enabled = !session.isComputingHashes,
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(stringResource(R.string.iso_hash_cue_short), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                        if (session.isComputingHashes) {
                                            ExpressiveWavyProgress(progress = null, modifier = Modifier.fillMaxWidth())
                                        }
                                        session.computedHashes.forEach { h ->
                                            IsoHashesDisplayBlock(
                                                hashes = h,
                                                expectedInput = expectedHashInput,
                                                onExpectedInputChange = { expectedHashInput = it },
                                            )
                                        }
                                        session.redumpMatches?.let { matches ->
                                            Text(
                                                text = if (matches.isNotEmpty()) {
                                                    stringResource(R.string.iso_msg_redump_matched, matches.first().name)
                                                } else {
                                                    stringResource(R.string.iso_msg_redump_no_match, session.redumpDatFile?.name.orEmpty())
                                                },
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (matches.isNotEmpty()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                            )
                                        }
                                    }

                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                                    // Compartilhar wMANdroid + FTP (#16)
                                    Button(
                                        onClick = onShareIso,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(stringResource(R.string.iso_send_wman_cta))
                                    }

                                    FilledTonalButton(
                                        onClick = onOpenFtpSheet,
                                        enabled = canOperateLocally,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Icon(Icons.Rounded.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(stringResource(R.string.iso_send_ftp_cta))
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

                        // 5. Mais detalhes recolhível (#3, #5, #7)
                        item(key = "iso_more_details_toggle") {
                            Surface(
                                shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                                color = CellDroidCardTokens.cardFill(),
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
                                        text = stringResource(if (showMoreDetails) R.string.inspector_less_details else R.string.inspector_more_details),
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
                            item(key = "iso_technical_details_card") {
                                Surface(
                                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                                    color = CellDroidCardTokens.cardFill(),
                                    border = CellDroidCardTokens.cardBorder(),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(MdSpacing.md),
                                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        Text(
                                            text = "Volume ID: ${info.volumeId.ifBlank { "—" }} · Disc ID: ${info.discId.ifBlank { "—" }}",
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        )
                                        Text(
                                            text = "Sectors: ${info.sectorCount} × 2048 B · Joliet: ${if (info.hasJoliet) "Yes" else "No"} · Parts: ${info.partCount}",
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        session.sector0Table?.let { table ->
                                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                            Text(
                                                text = stringResource(
                                                    R.string.iso_sector0_summary,
                                                    table.plainRegionCount,
                                                    table.encryptedRanges.size,
                                                ),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                            table.ranges.take(12).forEach { r ->
                                                val modeTag = if (r.encrypted) "AES-CBC" else "PLAIN"
                                                Text(
                                                    text = "[$modeTag] LBA ${r.startSector}..${r.endSector} (${r.sectorCount})",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                        info.sfbInfo?.let { sfb ->
                                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                            Text(
                                                text = "DISC.SFB v0x${sfb.version.toString(16)} · FLAGS=${sfb.hybridFlag.orEmpty()}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                        info.sfo?.let { sfoDoc ->
                                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                            Text(
                                                text = stringResource(R.string.param_sfo),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                            sfoDoc.entries.forEach { entry ->
                                                val valueStr = entry.stringValue ?: entry.intValue?.toString() ?: "${entry.length} B"
                                                Text(
                                                    text = "${safeSfoKey(entry.key)}: $valueStr",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // 6. Árvore virtual pesquisável e multisseleção (#8)
                        item(key = "iso_tree_filter_card") {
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
                                        text = stringResource(R.string.inspector_counts, filteredEntries.size, session.selectedTreePaths.size),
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
                                        FilterChip(
                                            selected = largestFirst,
                                            onClick = { largestFirst = !largestFirst },
                                            label = { Text(stringResource(R.string.inspector_largest)) },
                                        )
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                                        TextButton(
                                            onClick = { onSelectAllFiles(filteredEntries.filterNot { it.isDirectory }.map { it.path }.toSet()) },
                                            modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                                        ) {
                                            Text(stringResource(R.string.inspector_select_files))
                                        }
                                        if (session.selectedTreePaths.isNotEmpty()) {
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
                            key = { idx, entry -> "$idx:${entry.path}" },
                            contentType = { _, _ -> "iso_entry" },
                        ) { _, entry ->
                            val isChecked = entry.path in session.selectedTreePaths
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
                                    headlineContent = { Text(entry.path, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    supportingContent = {
                                        val sizeText = if (entry.isDirectory) stringResource(R.string.folder) else formatByteSize(entry.size)
                                        Text("$sizeText · LBA ${entry.startLba}")
                                    },
                                    leadingContent = {
                                        Icon(
                                            imageVector = if (entry.isDirectory) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile,
                                            contentDescription = null,
                                        )
                                    },
                                    trailingContent = {
                                        if (!entry.isDirectory) {
                                            Checkbox(checked = isChecked, onCheckedChange = { onTogglePath(entry.path) })
                                        }
                                    },
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    modifier = Modifier
                                        .heightIn(min = MdSpacing.minTouchTarget)
                                        .clickable(enabled = !entry.isDirectory) { onTogglePath(entry.path) },
                                )
                            }
                        }
                    }
                }
            }
        }

        val pic1Bytes = inspectionState?.inspection?.pic1
        if (showPic1Zoom && pic1Bytes != null) {
            Dialog(
                onDismissRequest = { showPic1Zoom = false },
                properties = DialogProperties(usePlatformDefaultWidth = false),
            ) {
                val fullPic1 by produceState<ImageBitmap?>(null, pic1Bytes) {
                    value = withContext(Dispatchers.Default) {
                        decodeImageBitmapSampledOrNull(pic1Bytes, 1920, 1080)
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

@Composable
private fun IsoBadgeChip(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun IsoHashesDisplayBlock(
    hashes: IsoHashes,
    expectedInput: String,
    onExpectedInputChange: (String) -> Unit,
) {
    val context = LocalContext.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "${hashes.name} (${formatByteSize(hashes.size)})",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
            )
            listOf(
                "CRC32" to hashes.crc32,
                "MD5" to hashes.md5,
                "SHA-1" to hashes.sha1,
                "SHA-256" to hashes.sha256,
            ).forEach { (algo, hex) ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "$algo: $hex",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = {
                            context.getSystemService(ClipboardManager::class.java)
                                ?.setPrimaryClip(ClipData.newPlainText(algo, hex))
                        },
                    ) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = algo, modifier = Modifier.size(16.dp))
                    }
                }
            }
            OutlinedTextField(
                value = expectedInput,
                onValueChange = onExpectedInputChange,
                label = { Text(stringResource(R.string.inspector_compare_hash)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            val cleanExpected = expectedInput.trim()
            if (cleanExpected.isNotEmpty()) {
                val matchedAlgo = when {
                    cleanExpected.equals(hashes.crc32, true) -> "CRC32"
                    cleanExpected.equals(hashes.md5, true) -> "MD5"
                    cleanExpected.equals(hashes.sha1, true) -> "SHA-1"
                    cleanExpected.equals(hashes.sha256, true) -> "SHA-256"
                    else -> null
                }
                Text(
                    text = if (matchedAlgo != null) {
                        stringResource(R.string.inspector_match, matchedAlgo)
                    } else {
                        stringResource(R.string.inspector_mismatch, "Hash")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (matchedAlgo != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun ClassicDiscInspectorSheet(
    file: File?,
    selectedKind: ClassicImageKind,
    isInspecting: Boolean,
    report: ClassicImageReport?,
    onPickClassicFile: () -> Unit,
    onSelectKind: (ClassicImageKind) -> Unit,
    onComputeCueHashes: (File) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scrollState = rememberScrollState()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(scrollState)
                .navigationBarsPadding()
                .padding(horizontal = MdSpacing.md)
                .padding(bottom = MdSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            Text(
                text = stringResource(R.string.iso_classic_sheet_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.iso_classic_sheet_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            FilledTonalButton(
                onClick = onPickClassicFile,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = MdSpacing.minTouchTarget),
            ) {
                Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = file?.name ?: stringResource(R.string.pick_disc_or_classic),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                ClassicImageKind.entries.forEach { kind ->
                    FilterChip(
                        selected = selectedKind == kind,
                        onClick = { onSelectKind(kind) },
                        label = { Text(stringResource(classicImageKindLabelRes(kind))) },
                    )
                }
            }

            if (isInspecting) {
                ExpressiveWavyProgress(progress = null, modifier = Modifier.fillMaxWidth())
            }

            if (report != null) {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = CellDroidCardTokens.cardFill(),
                    border = CellDroidCardTokens.cardBorder(accent = true),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        when (report) {
                            is ClassicImageReport.Disc -> {
                                val info = report.info
                                Text(
                                    text = stringResource(R.string.iso_classic_tracks_count, info.tracks.size),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                                if (info.xaForm2Warning) {
                                    Text(
                                        text = stringResource(R.string.iso_classic_xa_warning),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.tertiary,
                                    )
                                }
                                if (info.multiTrackUnmerged) {
                                    Text(
                                        text = stringResource(R.string.iso_classic_multitrack_unmerged),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Text(
                                    text = info.sbiFile?.let { "SBI: ${it.name}" }
                                        ?: stringResource(R.string.iso_audit_missing_sbi),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                info.tracks.forEach { track ->
                                    Text(
                                        text = "TRACK %02d · %s · LBA %d".format(
                                            track.number,
                                            track.mode.name,
                                            track.index01SectorOffset,
                                        ),
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    )
                                }
                                if (file?.extension.equals("cue", ignoreCase = true)) {
                                    OutlinedButton(
                                        onClick = {
                                            onDismiss()
                                            onComputeCueHashes(file!!)
                                        },
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(stringResource(R.string.iso_hash_cue_short))
                                    }
                                }
                            }

                            is ClassicImageReport.Dvd -> {
                                val info = report.info
                                Text(
                                    text = "SYSTEM.CNF · ${info.medium.name}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = "Serial: ${info.serial ?: "—"} · Region: ${info.regionHint ?: "—"}",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                )
                                Text(
                                    text = "VER: ${info.version ?: "—"} · VMODE: ${info.vmode ?: "—"}",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = info.configFile?.let { "CONFIG: ${it.name}" }
                                        ?: stringResource(R.string.iso_audit_missing_config),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (info.configFile != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            is ClassicImageReport.Portable -> {
                                val info = report.info
                                val portableIcon by produceState<ImageBitmap?>(null, info.icon0) {
                                    value = info.icon0?.let { bytes ->
                                        withContext(Dispatchers.Default) { decodeImageBitmapSampledOrNull(bytes, 240, 136) }
                                    }
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    portableIcon?.let { bmp ->
                                        Image(
                                            bitmap = bmp,
                                            contentDescription = null,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier
                                                .size(width = 68.dp, height = 40.dp)
                                                .clip(RoundedCornerShape(10.dp)),
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = info.sfo?.title ?: file?.name.orEmpty(),
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        Text(
                                            text = if (info.compressed) "CSO (CISO)" else "ISO 2048 B",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                                Text(
                                    text = "UMD_DATA.BIN: ${info.umdData ?: "—"}",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                )
                                info.sfo?.let { doc ->
                                    Text(
                                        text = "DISC_ID: ${doc.getString("DISC_ID") ?: "—"} · VER: ${doc.getString("DISC_VERSION") ?: "—"}",
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            is ClassicImageReport.Sbi -> {
                                Text(
                                    text = stringResource(R.string.iso_classic_sbi_records, report.info.recordCount),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
