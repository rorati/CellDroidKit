package dev.celldroid.kit.ui.screens.inspector

import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.ZoomIn
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.celldroid.core.crypto.FileDigestResult
import dev.celldroid.core.crypto.FileHashCalculator
import dev.celldroid.core.self.BinaryInspection
import dev.celldroid.core.self.BinaryKind
import dev.celldroid.core.service.AuditSeverity
import dev.celldroid.core.service.CheckStatus
import dev.celldroid.core.service.PkgCompatibilityAudit
import dev.celldroid.core.service.PkgVerificationReport
import dev.celldroid.kit.R
import dev.celldroid.kit.data.RealPkgInspectionState
import dev.celldroid.kit.model.PkgIntegrityState
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgTreeNodeUi
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.components.decodeImageBitmapOrNull
import dev.celldroid.kit.ui.components.decodeImageBitmapSampledOrNull
import dev.celldroid.kit.ui.components.decodeImageDimensionsOrNull
import dev.celldroid.kit.ui.components.labelRes
import dev.celldroid.kit.ui.screens.sdk.BinaryInspectionContent
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.expressiveContentSize
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class InspectorViewMode {
    LOADING,
    EMPTY,
    CONTENT,
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun InspectorScreen(
    inspectionState: RealPkgInspectionState?,
    isLoading: Boolean,
    selectedPaths: Set<String>,
    integrityState: PkgIntegrityState,
    verificationReport: PkgVerificationReport?,
    canOperateOnLocalFile: Boolean,
    inspectedBinaryEntry: Pair<String, BinaryInspection>?,
    isInspectingBinary: Boolean,
    compatibilityAudit: PkgCompatibilityAudit? = null,
    fileHashes: FileDigestResult? = null,
    isComputingHashes: Boolean = false,
    onComputeHashes: () -> Unit = {},
    onExtractBinaryToElf: (entryPath: String) -> Unit = {},
    isExtractingBinary: Boolean = false,
    extractedBinaryNotice: String? = null,
    onExportMedia: (bytes: ByteArray, fileName: String, toSaf: Boolean) -> Unit = { _, _, _ -> },
    onExtractToSaf: (selectedOnly: Boolean) -> Unit = {},
    onResignToSaf: (PkgOutputMode) -> Unit = {},
    onPickPkg: () -> Unit,
    onPickPkgViaSaf: () -> Unit,
    onTogglePath: (String) -> Unit,
    onSelectAllFiles: (Set<String>) -> Unit,
    onCompare: () -> Unit,
    onPatchFile: () -> Unit,
    onRemove: () -> Unit,
    onPatchSfo: () -> Unit,
    onClearSelection: () -> Unit,
    onVerifyIntegrity: () -> Unit,
    onExtractAll: () -> Unit,
    onExtractSelected: () -> Unit,
    onResignToggle: (PkgOutputMode) -> Unit,
    onShareOrInstall: () -> Unit,
    onInspectBinaryEntry: (PkgTreeNodeUi) -> Unit,
    onDismissBinaryInspection: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var searchQuery by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf("") }
    var filter by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf(R.string.filter_all) }
    var largestFirst by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf(false) }
    var showPic1Zoom by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf(false) }
    var expectedHashInput by rememberSaveable(inspectionState?.sourcePath) { mutableStateOf("") }
    val context = LocalContext.current
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    var retainedInspection by remember { mutableStateOf(inspectionState) }
    if (inspectionState != null) retainedInspection = inspectionState
    val viewMode = when {
        isLoading -> InspectorViewMode.LOADING
        inspectionState == null -> InspectorViewMode.EMPTY
        else -> InspectorViewMode.CONTENT
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.inspector_title)) },
                actions = {
                    IconButton(onClick = onPickPkg) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = stringResource(R.string.action_open_pkg))
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            AnimatedContent(
                targetState = viewMode,
                transitionSpec = {
                    PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme)
                },
                label = "inspectorViewMode",
            ) { mode ->
                when (mode) {
                    InspectorViewMode.LOADING -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                            ) {
                                ContainedLoadingIndicator(modifier = Modifier.size(64.dp))
                                Text(stringResource(R.string.inspector_reading), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }

                    InspectorViewMode.EMPTY -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(MdSpacing.lg),
                            contentAlignment = Alignment.Center,
                        ) {
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                ),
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
                                    Text(stringResource(R.string.inspector_empty), style = MaterialTheme.typography.titleLarge)
                                    Text(
                                        text = stringResource(R.string.inspector_hint),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Button(
                                        onClick = onPickPkg,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(stringResource(R.string.pick_pkg))
                                    }
                                    OutlinedButton(
                                        onClick = onPickPkgViaSaf,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(stringResource(R.string.inspector_pick_saf))
                                    }
                                }
                            }
                        }
                    }

                    InspectorViewMode.CONTENT -> {
                        val activeInspection = inspectionState ?: retainedInspection ?: return@AnimatedContent
                        val summary = activeInspection.summary
                        val iconMedia by produceState<Pair<ImageBitmap?, Pair<Int, Int>?>>(null to null, activeInspection.icon0Bytes) {
                            value = withContext(Dispatchers.Default) {
                                decodeImageBitmapOrNull(activeInspection.icon0Bytes) to
                                    decodeImageDimensionsOrNull(activeInspection.icon0Bytes)
                            }
                        }
                        val pic1Media by produceState<Pair<ImageBitmap?, Pair<Int, Int>?>>(null to null, activeInspection.pic1Bytes) {
                            value = withContext(Dispatchers.Default) {
                                decodeImageBitmapSampledOrNull(activeInspection.pic1Bytes, 960, 540) to
                                    decodeImageDimensionsOrNull(activeInspection.pic1Bytes)
                            }
                        }
                        val iconBitmap = iconMedia.first
                        val iconDims = iconMedia.second
                        val pic1BannerBitmap = pic1Media.first
                        val pic1Dims = pic1Media.second
                        var retainedBanner by remember(activeInspection.sourcePath) { mutableStateOf(pic1BannerBitmap) }
                        if (pic1BannerBitmap != null) retainedBanner = pic1BannerBitmap

                        var retainedReport by remember(activeInspection.sourcePath) { mutableStateOf(verificationReport) }
                        if (verificationReport != null) retainedReport = verificationReport

                        var retainedHashes by remember(activeInspection.sourcePath) { mutableStateOf(fileHashes) }
                        if (fileHashes != null) retainedHashes = fileHashes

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
                        val oppositeMode = if (summary.outputMode == PkgOutputMode.FINALIZED_HAN) {
                            PkgOutputMode.DEBUG_STANDARD
                        } else {
                            PkgOutputMode.FINALIZED_HAN
                        }

                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(MdSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                        ) {
                            item {
                                Card(
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    ),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(MdSpacing.md),
                                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    ) {
                                        AnimatedVisibility(
                                            visible = pic1BannerBitmap != null,
                                            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                        ) {
                                            val banner = retainedBanner
                                            if (banner != null) {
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
                                                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                                                        shape = RoundedCornerShape(8.dp),
                                                        modifier = Modifier
                                                            .align(Alignment.BottomEnd)
                                                            .padding(MdSpacing.xs),
                                                    ) {
                                                        Row(
                                                            modifier = Modifier.padding(horizontal = MdSpacing.xs, vertical = 2.dp),
                                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                            verticalAlignment = Alignment.CenterVertically,
                                                        ) {
                                                            Icon(Icons.Rounded.ZoomIn, contentDescription = null, modifier = Modifier.size(14.dp))
                                                            Text(
                                                                text = pic1Dims?.let { stringResource(R.string.inspector_banner_size, it.first, it.second) } ?: stringResource(R.string.inspector_zoom),
                                                                style = MaterialTheme.typography.labelSmall,
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }

                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.md),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            val decodedIcon = iconBitmap
                                            if (decodedIcon != null) {
                                                Surface(
                                                    shape = RoundedCornerShape(12.dp),
                                                    modifier = Modifier.size(width = 88.dp, height = 48.dp),
                                                ) {
                                                    Image(
                                                        bitmap = decodedIcon,
                                                        contentDescription = stringResource(R.string.inspector_icon),
                                                        contentScale = ContentScale.Crop,
                                                        modifier = Modifier
                                                            .fillMaxSize()
                                                            .clip(RoundedCornerShape(12.dp)),
                                                    )
                                                }
                                            } else {
                                                ExpressiveIconContainer(
                                                    icon = Icons.Rounded.Archive,
                                                    containerSize = 56.dp,
                                                    iconSize = 28.dp,
                                                )
                                            }
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = summary.title,
                                                    style = MaterialTheme.typography.titleLarge,
                                                )
                                                Text(
                                                    text = stringResource(R.string.inspector_summary, summary.titleId.ifBlank { stringResource(R.string.no_title_id) }, summary.categoryLabel),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                                Text(
                                                    text = summary.contentId,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }

                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        ) {
                                            AssistChip(onClick = {}, label = { Text(stringResource(summary.outputMode.labelRes)) })
                                            if (summary.appVersion.isNotBlank()) {
                                                AssistChip(onClick = {}, label = { Text(stringResource(R.string.inspector_version, summary.appVersion)) })
                                            }
                                            AssistChip(onClick = {}, label = { Text(formatByteSize(summary.totalSizeBytes)) })
                                            AssistChip(onClick = {}, label = { Text(stringResource(R.string.item_count, summary.itemCount)) })
                                            if (summary.isMultiPartFat32) {
                                                AssistChip(onClick = {}, label = { Text(stringResource(R.string.inspector_parts, summary.fat32PartsCount)) })
                                            }
                                            AssistChip(onClick = {}, label = { Text(activeInspection.engineLabel) })
                                        }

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

                                        if (!canOperateOnLocalFile) {
                                            Text(
                                                text = stringResource(R.string.inspector_saf),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }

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
                                            AnimatedContent(
                                                targetState = integrityState == PkgIntegrityState.CHECKING,
                                                transitionSpec = {
                                                    PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme)
                                                },
                                                label = "integrityIndicator",
                                            ) { checking ->
                                                if (checking) {
                                                    ContainedLoadingIndicator(modifier = Modifier.size(32.dp))
                                                } else {
                                                    Icon(
                                                        imageVector = Icons.Rounded.VerifiedUser,
                                                        contentDescription = null,
                                                        tint = integrityTint,
                                                    )
                                                }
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
                                            ) {
                                                Text(stringResource(R.string.action_verify))
                                            }
                                        }

                                        AnimatedVisibility(
                                            visible = verificationReport != null,
                                            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                        ) {
                                            val report = retainedReport
                                            if (report != null) {
                                                Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                                    report.checks.forEach { check ->
                                                        val icon = when (check.status) {
                                                            CheckStatus.PASSED -> Icons.Rounded.CheckCircle
                                                            CheckStatus.FAILED -> Icons.Rounded.ErrorOutline
                                                            CheckStatus.WARNING, CheckStatus.SKIPPED -> Icons.Rounded.WarningAmber
                                                        }
                                                        Row(
                                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                                            verticalAlignment = Alignment.CenterVertically,
                                                        ) {
                                                            Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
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
                                                onClick = onExtractAll,
                                                enabled = canOperateOnLocalFile,
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(stringResource(R.string.action_extract_all))
                                            }
                                            FilledTonalButton(
                                                onClick = onExtractSelected,
                                                enabled = canOperateOnLocalFile && selectedPaths.isNotEmpty(),
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(stringResource(R.string.inspector_selected, selectedPaths.size))
                                            }
                                        }

                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                        ) {
                                            OutlinedButton(
                                                onClick = { onResignToggle(oppositeMode) },
                                                enabled = canOperateOnLocalFile,
                                                shapes = ButtonDefaults.shapes(),
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                                modifier = Modifier.weight(1.45f),
                                            ) {
                                                Icon(Icons.Rounded.Autorenew, contentDescription = null, modifier = Modifier.size(18.dp))
                                                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                                Text(
                                                    text = if (oppositeMode == PkgOutputMode.FINALIZED_HAN) {
                                                        stringResource(R.string.inspector_han)
                                                    } else {
                                                        stringResource(R.string.inspector_standard)
                                                    },
                                                    maxLines = 2,
                                                    textAlign = TextAlign.Center,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            OutlinedButton(
                                                onClick = onShareOrInstall,
                                                enabled = canOperateOnLocalFile,
                                                shapes = ButtonDefaults.shapes(),
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                                modifier = Modifier.weight(0.85f),
                                            ) {
                                                Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                                                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                                Text(
                                                    text = stringResource(R.string.action_send),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }

                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                        ) {
                                            OutlinedButton(
                                                onClick = { onExtractToSaf(false) },
                                                shapes = ButtonDefaults.shapes(),
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.inspector_extract_saf),
                                                    maxLines = 2,
                                                    textAlign = TextAlign.Center,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            OutlinedButton(
                                                onClick = { onResignToSaf(oppositeMode) },
                                                shapes = ButtonDefaults.shapes(),
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.inspector_convert_saf),
                                                    maxLines = 2,
                                                    textAlign = TextAlign.Center,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            item {
                                Card(Modifier.fillMaxWidth()) {
                                    Column(
                                        modifier = Modifier.padding(MdSpacing.md),
                                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = stringResource(R.string.inspector_audit),
                                                style = MaterialTheme.typography.titleMedium,
                                                modifier = Modifier.weight(1f),
                                            )
                                            compatibilityAudit?.let { audit ->
                                                AssistChip(
                                                    onClick = {},
                                                    label = { Text(audit.headline, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                                )
                                            }
                                        }
                                        compatibilityAudit?.let { audit ->
                                            audit.checks.forEach { check ->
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
                                                        text = "${check.title}: ${check.detail}",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                                                Text(stringResource(R.string.inspector_hash))
                                            }
                                            AnimatedVisibility(
                                                visible = isComputingHashes,
                                                enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                                exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                            ) {
                                                ContainedLoadingIndicator(modifier = Modifier.size(28.dp))
                                            }
                                        }

                                        AnimatedVisibility(
                                            visible = fileHashes != null,
                                            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                        ) {
                                            val hashes = retainedHashes
                                            if (hashes != null) {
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
                                                    AnimatedVisibility(
                                                        visible = cmp != null || expectedHashInput.isNotBlank(),
                                                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                                    ) {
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
                                                        } else {
                                                            Text(
                                                                text = stringResource(R.string.inspector_hash_hint),
                                                                style = MaterialTheme.typography.labelSmall,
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

                            if (canOperateOnLocalFile) {
                                item {
                                    Card(Modifier.fillMaxWidth()) {
                                        Column(
                                            Modifier.padding(MdSpacing.md),
                                            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                        ) {
                                            Text(stringResource(R.string.inspector_tools), style = MaterialTheme.typography.titleMedium)
                                            Text(stringResource(R.string.inspector_preserve), style = MaterialTheme.typography.bodySmall)
                                            FilledTonalButton(onClick = onCompare, shapes = ButtonDefaults.shapes()) {
                                                Text(stringResource(R.string.inspector_compare))
                                            }
                                            OutlinedButton(onClick = onPatchFile, shapes = ButtonDefaults.shapes()) {
                                                Text(stringResource(R.string.inspector_patch))
                                            }
                                            if (activeInspection.sfo != null) {
                                                OutlinedButton(onClick = onPatchSfo, shapes = ButtonDefaults.shapes()) {
                                                    Text(stringResource(R.string.inspector_sfo))
                                                }
                                            }
                                            AnimatedVisibility(
                                                visible = selectedPaths.isNotEmpty(),
                                                enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                                exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                            ) {
                                                OutlinedButton(onClick = onRemove, shapes = ButtonDefaults.shapes()) {
                                                    Text(stringResource(R.string.inspector_remove), color = MaterialTheme.colorScheme.error)
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            item {
                                OutlinedTextField(
                                    value = searchQuery,
                                    onValueChange = { searchQuery = it },
                                    label = { Text(stringResource(R.string.inspector_search)) },
                                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                    listOf(R.string.filter_all, R.string.filter_files, R.string.filter_folders).forEach { choice ->
                                        FilterChip(selected = filter == choice, onClick = { filter = choice }, label = { Text(stringResource(choice)) })
                                    }
                                    FilterChip(
                                        selected = largestFirst, onClick = { largestFirst = !largestFirst },
                                        label = { Text(stringResource(R.string.inspector_largest)) },
                                    )
                                }
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = stringResource(R.string.inspector_counts, filteredEntries.size, selectedPaths.size),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Row {
                                        TextButton(onClick = {
                                            onSelectAllFiles(filteredEntries.filterNot { it.isDirectory }.map { it.path }.toSet())
                                        }) {
                                            Text(stringResource(R.string.inspector_select_files))
                                        }
                                        if (selectedPaths.isNotEmpty()) {
                                            TextButton(onClick = onClearSelection) {
                                                Text(stringResource(R.string.action_clear))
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
                                val rowContainerColor = if (isChecked) {
                                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainer
                                }
                                ListItem(
                                    headlineContent = {
                                        Text(node.path, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    },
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
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            if (!node.isDirectory && isInspectableBinaryEntry(node.name)) {
                                                IconButton(onClick = { onInspectBinaryEntry(node) }) {
                                                    Icon(Icons.Rounded.Memory, contentDescription = stringResource(R.string.inspector_executable))
                                                }
                                            }
                                            Checkbox(
                                                checked = isChecked,
                                                onCheckedChange = { onTogglePath(node.path) },
                                            )
                                        }
                                    },
                                    colors = ListItemDefaults.colors(
                                        containerColor = rowContainerColor,
                                    ),
                                    modifier = Modifier.clickable { onTogglePath(node.path) },
                                )
                            }
                        }
                    }
                }
            }

            if (isInspectingBinary || inspectedBinaryEntry != null) {
                ModalBottomSheet(
                    onDismissRequest = onDismissBinaryInspection,
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = MdSpacing.md)
                            .padding(bottom = MdSpacing.lg)
                            .expressiveContentSize(),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                    ) {
                        Text(stringResource(R.string.inspector_binary), style = MaterialTheme.typography.titleLarge)
                        AnimatedContent(
                            targetState = isInspectingBinary,
                            transitionSpec = {
                                PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme)
                            },
                            label = "binarySheetContent",
                        ) { inspecting ->
                            if (inspecting) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = MdSpacing.md),
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.md),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    ContainedLoadingIndicator(modifier = Modifier.size(36.dp))
                                    Text(stringResource(R.string.inspector_stream))
                                }
                            } else if (inspectedBinaryEntry != null) {
                                Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.md)) {
                                    BinaryInspectionContent(
                                        inspection = inspectedBinaryEntry.second,
                                        fileLabel = inspectedBinaryEntry.first,
                                    )
                                    if (inspectedBinaryEntry.second.isFself || inspectedBinaryEntry.second.kind == BinaryKind.SELF) {
                                        Button(
                                            onClick = { onExtractBinaryToElf(inspectedBinaryEntry.first) },
                                            enabled = !isExtractingBinary,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            if (isExtractingBinary) {
                                                ContainedLoadingIndicator(modifier = Modifier.size(18.dp))
                                                Spacer(Modifier.size(MdSpacing.xs))
                                            }
                                            Text(stringResource(R.string.action_extract_elf))
                                        }
                                    }
                                    AnimatedVisibility(
                                        visible = extractedBinaryNotice != null,
                                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                    ) {
                                        extractedBinaryNotice?.let { notice ->
                                            Text(
                                                text = notice,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        OutlinedButton(
                            onClick = onDismissBinaryInspection,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.action_close))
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
}

private fun isInspectableBinaryEntry(name: String): Boolean {
    val lower = name.lowercase()
    return name.equals("EBOOT.BIN", ignoreCase = true) ||
        lower.endsWith(".self") ||
        lower.endsWith(".sprx") ||
        lower.endsWith(".prx") ||
        lower.endsWith(".elf")
}
