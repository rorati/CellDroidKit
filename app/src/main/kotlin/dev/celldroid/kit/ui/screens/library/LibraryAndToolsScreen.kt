package dev.celldroid.kit.ui.screens.library

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.util.LruCache
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TonalToggleButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.core.catalog.CatalogTabTarget
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.net.LanCatalogServerState
import dev.celldroid.core.service.LibraryDiagnosticSeverity
import dev.celldroid.core.service.LibraryItemKind
import dev.celldroid.core.service.LibraryScanReport
import dev.celldroid.core.service.LibraryScanner
import dev.celldroid.core.service.RenamePreviewItem
import dev.celldroid.core.service.ScannedLibraryItem
import dev.celldroid.core.zip.ZipInspectionResult
import dev.celldroid.kit.R
import dev.celldroid.kit.data.CatalogExportResult
import dev.celldroid.kit.data.UsbPrepItem
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.components.decodeImageBitmapSampledOrNull
import dev.celldroid.kit.ui.components.labelRes
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.ExpressiveTabContent
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

private object LibraryTabLabels {
    val titles = listOf(R.string.library_tab, R.string.library_tab_lan, R.string.library_tab_zip, R.string.library_tab_usb)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun LibraryAndToolsScreen(
    initialTab: Int,
    tabSwitchTick: Int = 0,
    defaultOutputDir: String,
    libraryScan: LibraryScanReport?,
    isScanningLibrary: Boolean,
    lastCatalogResult: CatalogExportResult?,
    renamePreviews: List<RenamePreviewItem>,
    lanSourceDirPath: String?,
    lanCatalogStateFlow: StateFlow<LanCatalogServerState>,
    isStartingLanServer: Boolean,
    zipInspection: ZipInspectionResult?,
    isInspectingZip: Boolean,
    zipFilePath: String?,
    zipSafUri: Uri?,
    zipSafLabel: String?,
    zipCompressSourceLabel: String?,
    zipCompressSourceFile: File?,
    zipCompressSafOutUri: Uri?,
    zipCompressSafOutLabel: String?,
    usbPrepItems: List<UsbPrepItem>,
    usbOutDirPath: String?,
    usbOutSafUri: Uri?,
    usbOutSafLabel: String?,
    onBack: () -> Unit,
    onScanLocalFolder: () -> Unit,
    onScanSafTree: () -> Unit,
    onOpenScannedItem: (ScannedLibraryItem) -> Unit,
    onAddScannedToUsbPrep: (ScannedLibraryItem, pkgFolder: String, isoFolder: String, otherFolder: String) -> Unit,
    onPreviewRenames: (template: String) -> Unit,
    onApplyRenames: (List<RenamePreviewItem>) -> Unit,
    onClearRenamePreview: () -> Unit,
    onExportInventory: (asJson: Boolean, toSaf: Boolean) -> Unit,
    onExportCatalog: (
        items: List<ScannedLibraryItem>,
        tab: CatalogTabTarget,
        baseUrl: String,
        includeSha256: Boolean,
        exportCovers: Boolean,
        toSaf: Boolean,
    ) -> Unit,
    onPickLanSourceDir: () -> Unit,
    onStartLanServer: (sourceDir: File, port: Int, tab: CatalogTabTarget, includeSha256: Boolean) -> Unit,
    onStopLanServer: () -> Unit,
    onSaveLanSources: (toSaf: Boolean) -> Unit,
    onPickZipLocal: () -> Unit,
    onPickZipSaf: () -> Unit,
    onExtractZip: (onlyPackagesAndIsos: Boolean, toSaf: Boolean) -> Unit,
    onPickZipCompressFolder: () -> Unit,
    onPickZipCompressFile: () -> Unit,
    onPickZipCompressSafOut: () -> Unit,
    onClearZipCompressSafOut: () -> Unit,
    onCompressToZip: (source: File, outputName: String, toSaf: Boolean) -> Unit,
    onAddUsbPrepFile: (pkgFolder: String, isoFolder: String, otherFolder: String) -> Unit,
    onRemoveUsbPrepItem: (String) -> Unit,
    onClearUsbPrep: () -> Unit,
    onPickUsbOutDirLocal: () -> Unit,
    onPickUsbOutDirSaf: () -> Unit,
    onClearUsbOutSaf: () -> Unit,
    onRunUsbPrep: (localDir: File?, safUri: Uri?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedTab by rememberSaveable { mutableIntStateOf(initialTab.coerceIn(0, 3)) }
    LaunchedEffect(initialTab, tabSwitchTick) {
        selectedTab = initialTab.coerceIn(0, 3)
    }
    val thumbCache = remember { object : LruCache<String, ImageBitmap>(64) {} }

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var kindFilter by rememberSaveable { mutableStateOf(R.string.filter_all) }
    var catalogTab by rememberSaveable { mutableStateOf(CatalogTabTarget.HOMEBREW) }
    var catalogBaseUrl by rememberSaveable { mutableStateOf("http://192.168.1.100:8088") }
    var catalogIncludeSha256 by rememberSaveable { mutableStateOf(true) }
    var catalogExportCovers by rememberSaveable { mutableStateOf(true) }
    var showRenameDialog by rememberSaveable { mutableStateOf(false) }
    var renameTemplate by rememberSaveable { mutableStateOf(LibraryScanner.DEFAULT_RENAME_TEMPLATE) }

    var lanPortInput by rememberSaveable { mutableStateOf("8088") }
    var lanTab by rememberSaveable { mutableStateOf(CatalogTabTarget.HOMEBREW) }
    var lanIncludeSha256 by rememberSaveable { mutableStateOf(true) }

    var zipOutName by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(zipCompressSourceLabel) {
        if (!zipCompressSourceLabel.isNullOrBlank()) {
            zipOutName = zipCompressSourceLabel.substringBeforeLast('.') + ".zip"
        }
    }

    var pkgSubfolder by rememberSaveable { mutableStateOf("packages") }
    var isoSubfolder by rememberSaveable { mutableStateOf("ISO") }
    var otherSubfolder by rememberSaveable { mutableStateOf("ROMS") }

    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.library_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = MdSpacing.md, vertical = MdSpacing.sm),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
            ) {
                LibraryTabLabels.titles.forEachIndexed { idx, label ->
                    val shapes = when (idx) {
                        0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                        LibraryTabLabels.titles.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                    }
                    TonalToggleButton(
                        checked = selectedTab == idx,
                        onCheckedChange = { selectedTab = idx },
                        shapes = shapes,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(stringResource(label), maxLines = 1)
                    }
                }
            }

            ExpressiveTabContent(
                selectedIndex = selectedTab,
                modifier = Modifier.weight(1f),
                label = "libraryHubTab",
            ) { tab ->
                when (tab) {
                    0 -> {
                    val itemsFiltered = remember(libraryScan, searchQuery, kindFilter) {
                        val all = libraryScan?.items.orEmpty()
                        val q = searchQuery.trim()
                        all.filter { item ->
                            val matchesKind = when (kindFilter) {
                                R.string.filter_pkg -> item.kind == LibraryItemKind.PKG
                                R.string.filter_iso -> item.kind == LibraryItemKind.ISO
                                R.string.filter_zip -> item.kind == LibraryItemKind.ZIP
                                else -> true
                            }
                            val matchesQuery = q.isEmpty() ||
                                item.title.contains(q, ignoreCase = true) ||
                                item.titleId.contains(q, ignoreCase = true) ||
                                item.contentId.contains(q, ignoreCase = true) ||
                                item.fileName.contains(q, ignoreCase = true)
                            matchesKind && matchesQuery
                        }
                    }

                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                    ) {
                        item {
                            Card(Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.padding(MdSpacing.md),
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    Text(stringResource(R.string.library_scanner), style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        text = stringResource(R.string.library_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    ) {
                                        Button(
                                            onClick = onScanLocalFolder,
                                            enabled = !isScanningLibrary,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                            Text(stringResource(R.string.local_folder))
                                        }
                                        OutlinedButton(
                                            onClick = onScanSafTree,
                                            enabled = !isScanningLibrary,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Icon(Icons.Rounded.Usb, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                            Text(stringResource(R.string.usb_saf))
                                        }
                                    }
                                    AnimatedVisibility(
                                        visible = isScanningLibrary,
                                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                        ) {
                                            ContainedLoadingIndicator(modifier = Modifier.size(32.dp))
                                            Text(stringResource(R.string.library_scanning), style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                            }
                        }

                        if (libraryScan != null) {
                            item {
                                val (pkgCount, isoCount, zipCount) = remember(libraryScan) {
                                    Triple(
                                        libraryScan.items.count { it.kind == LibraryItemKind.PKG },
                                        libraryScan.items.count { it.kind == LibraryItemKind.ISO },
                                        libraryScan.items.count { it.kind == LibraryItemKind.ZIP },
                                    )
                                }
                                Card(
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.padding(MdSpacing.md), verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                                        Text(
                                            text = stringResource(R.string.library_count, libraryScan.rootLabel, libraryScan.items.size),
                                            style = MaterialTheme.typography.titleMedium,
                                        )
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                            AssistChip(onClick = {}, label = { Text(stringResource(R.string.library_packages, pkgCount)) })
                                            AssistChip(onClick = {}, label = { Text(stringResource(R.string.library_images, isoCount)) })
                                            AssistChip(onClick = {}, label = { Text(stringResource(R.string.library_archives, zipCount)) })
                                            AssistChip(onClick = {}, label = { Text(formatByteSize(libraryScan.totalBytes)) })
                                            AssistChip(onClick = {}, label = { Text("${libraryScan.elapsedMs} ms") })
                                        }
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        ) {
                                            FilledTonalButton(
                                                onClick = {
                                                    onPreviewRenames(renameTemplate)
                                                    showRenameDialog = true
                                                },
                                                enabled = libraryScan.rootPath != null && libraryScan.items.isNotEmpty(),
                                                shapes = ButtonDefaults.shapes(),
                                            ) {
                                                Icon(Icons.Rounded.DriveFileRenameOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                                                Text(stringResource(R.string.library_rename))
                                            }
                                            OutlinedButton(
                                                onClick = { onExportInventory(false, false) },
                                                shapes = ButtonDefaults.shapes(),
                                            ) {
                                                Text(stringResource(R.string.library_csv))
                                            }
                                            OutlinedButton(
                                                onClick = { onExportInventory(true, false) },
                                                shapes = ButtonDefaults.shapes(),
                                            ) {
                                                Text(stringResource(R.string.library_json))
                                            }
                                            OutlinedButton(
                                                onClick = { onExportInventory(true, true) },
                                                shapes = ButtonDefaults.shapes(),
                                            ) {
                                                Text(stringResource(R.string.library_json_usb))
                                            }
                                        }
                                    }
                                }
                            }

                            item {
                                Card(Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(MdSpacing.md), verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                        Text(stringResource(R.string.library_diagnostics), style = MaterialTheme.typography.titleSmall)
                                        libraryScan.diagnostics.forEach { diag ->
                                            val (icon, tint) = when (diag.severity) {
                                                LibraryDiagnosticSeverity.ERROR -> Icons.Rounded.ErrorOutline to MaterialTheme.colorScheme.error
                                                LibraryDiagnosticSeverity.WARNING -> Icons.Rounded.WarningAmber to MaterialTheme.colorScheme.tertiary
                                                LibraryDiagnosticSeverity.INFO -> Icons.Rounded.CheckCircle to MaterialTheme.colorScheme.primary
                                            }
                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
                                                Text(
                                                    text = "${diag.title}: ${diag.detail}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            item {
                                Card(Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(MdSpacing.md), verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                                        Text(stringResource(R.string.library_catalog), style = MaterialTheme.typography.titleSmall)
                                        Text(
                                            text = stringResource(R.string.library_catalog_hint),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                            CatalogTabTarget.entries.forEach { target ->
                                                FilterChip(
                                                    selected = catalogTab == target,
                                                    onClick = { catalogTab = target },
                                                    label = { Text(stringResource(target.labelRes)) },
                                                )
                                            }
                                        }
                                        OutlinedTextField(
                                            value = catalogBaseUrl,
                                            onValueChange = { catalogBaseUrl = it },
                                            label = { Text(stringResource(R.string.library_base)) },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                stringResource(R.string.library_hash),
                                                style = MaterialTheme.typography.bodyMedium,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Switch(checked = catalogIncludeSha256, onCheckedChange = { catalogIncludeSha256 = it })
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                stringResource(R.string.library_covers),
                                                style = MaterialTheme.typography.bodyMedium,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Switch(checked = catalogExportCovers, onCheckedChange = { catalogExportCovers = it })
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                        ) {
                                            FilledTonalButton(
                                                onClick = {
                                                    onExportCatalog(
                                                        libraryScan.items,
                                                        catalogTab,
                                                        catalogBaseUrl,
                                                        catalogIncludeSha256,
                                                        catalogExportCovers,
                                                        false,
                                                    )
                                                },
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(stringResource(R.string.library_export))
                                            }
                                            OutlinedButton(
                                                onClick = {
                                                    onExportCatalog(
                                                        libraryScan.items,
                                                        catalogTab,
                                                        catalogBaseUrl,
                                                        catalogIncludeSha256,
                                                        catalogExportCovers,
                                                        true,
                                                    )
                                                },
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(stringResource(R.string.library_export_usb))
                                            }
                                        }
                                        lastCatalogResult?.let { res ->
                                            Text(
                                                text = stringResource(R.string.library_exported, res.entriesCount, res.coversExported, res.catalogLabel),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                }
                            }

                            item {
                                OutlinedTextField(
                                    value = searchQuery,
                                    onValueChange = { searchQuery = it },
                                    label = { Text(stringResource(R.string.library_filter)) },
                                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                    listOf(R.string.filter_all, R.string.filter_pkg, R.string.filter_iso, R.string.filter_zip).forEach { choice ->
                                        FilterChip(
                                            selected = kindFilter == choice,
                                            onClick = { kindFilter = choice },
                                            label = { Text(stringResource(choice)) },
                                        )
                                    }
                                }
                            }

                            items(
                                items = itemsFiltered,
                                key = { it.id },
                                contentType = { "library_item" },
                            ) { item ->
                                ScannedItemCard(
                                    item = item,
                                    thumbCache = thumbCache,
                                    onOpen = { onOpenScannedItem(item) },
                                    onAddToUsb = {
                                        onAddScannedToUsbPrep(item, pkgSubfolder, isoSubfolder, otherSubfolder)
                                    },
                                )
                            }
                        }
                    }
                }

                1 -> {
                    LibraryLanServerTab(
                        lanSourceDirPath = lanSourceDirPath,
                        defaultOutputDir = defaultOutputDir,
                        lanCatalogStateFlow = lanCatalogStateFlow,
                        isStartingLanServer = isStartingLanServer,
                        lanPortInput = lanPortInput,
                        onLanPortInputChange = { lanPortInput = it },
                        lanTab = lanTab,
                        onLanTabChange = { lanTab = it },
                        lanIncludeSha256 = lanIncludeSha256,
                        onLanIncludeSha256Change = { lanIncludeSha256 = it },
                        onPickLanSourceDir = onPickLanSourceDir,
                        onStartLanServer = onStartLanServer,
                        onStopLanServer = onStopLanServer,
                        onSaveLanSources = onSaveLanSources,
                    )
                }

                2 -> {
                    val zipDisplayed = remember(zipInspection) { zipInspection?.entries?.take(80).orEmpty() }
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                    ) {
                        item {
                            Card(Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.padding(MdSpacing.md),
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    Text(stringResource(R.string.zip_title), style = MaterialTheme.typography.titleMedium)
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    ) {
                                        Button(
                                            onClick = onPickZipLocal,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(stringResource(R.string.zip_local))
                                        }
                                        OutlinedButton(
                                            onClick = onPickZipSaf,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(stringResource(R.string.zip_saf))
                                        }
                                    }
                                    val srcLabel = zipSafLabel ?: zipFilePath?.substringAfterLast('/')
                                    if (!srcLabel.isNullOrBlank()) {
                                        Text(stringResource(R.string.zip_selected, srcLabel), style = MaterialTheme.typography.labelMedium)
                                    }
                                    AnimatedVisibility(
                                        visible = isInspectingZip,
                                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                        ) {
                                            ContainedLoadingIndicator(modifier = Modifier.size(28.dp))
                                            Text(stringResource(R.string.zip_reading), style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                    zipInspection?.let { zip ->
                                        HorizontalDivider()
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                            AssistChip(onClick = {}, label = { Text(stringResource(R.string.item_count, zip.entries.size)) })
                                            AssistChip(onClick = {}, label = { Text(formatByteSize(zip.totalUncompressedBytes)) })
                                            if (zip.pkgCount > 0) AssistChip(onClick = {}, label = { Text(stringResource(R.string.library_packages, zip.pkgCount)) })
                                            if (zip.isoCount > 0) AssistChip(onClick = {}, label = { Text(stringResource(R.string.library_images, zip.isoCount)) })
                                            if (zip.romCount > 0) AssistChip(onClick = {}, label = { Text(stringResource(R.string.library_roms, zip.romCount)) })
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                        ) {
                                            FilledTonalButton(
                                                onClick = { onExtractZip(false, false) },
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(stringResource(R.string.action_extract_all), maxLines = 1)
                                            }
                                            OutlinedButton(
                                                onClick = { onExtractZip(false, true) },
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(stringResource(R.string.zip_all), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                        if (zip.pkgCount > 0 || zip.isoCount > 0) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                            ) {
                                                OutlinedButton(
                                                    onClick = { onExtractZip(true, false) },
                                                    shapes = ButtonDefaults.shapes(),
                                                    modifier = Modifier.weight(1f),
                                                ) {
                                                    Text(stringResource(R.string.zip_only), maxLines = 1)
                                                }
                                                OutlinedButton(
                                                    onClick = { onExtractZip(true, true) },
                                                    shapes = ButtonDefaults.shapes(),
                                                    modifier = Modifier.weight(1f),
                                                ) {
                                                    Text(stringResource(R.string.zip_only_saf), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (zipInspection != null) {
                            itemsIndexed(
                                items = zipDisplayed,
                                key = { index, entry -> "$index:${entry.path}" },
                                contentType = { _, _ -> "zip_entry" },
                            ) { _, entry ->
                                Card(
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(MdSpacing.sm),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(entry.path, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(
                                                text = if (entry.isDirectory) stringResource(R.string.folder) else "${entry.kind.label} · ${formatByteSize(entry.uncompressedSize)}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                            if (zipInspection.entries.size > zipDisplayed.size) {
                                item(key = "zip_entries_truncated", contentType = "zip_notice") {
                                    Text(
                                        text = stringResource(R.string.zip_count, zipDisplayed.size, zipInspection.entries.size),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }

                        item {
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(MdSpacing.md), verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                                    Text(stringResource(R.string.zip_compress), style = MaterialTheme.typography.titleMedium)
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    ) {
                                        OutlinedButton(
                                            onClick = onPickZipCompressFolder,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(stringResource(R.string.action_pick_folder))
                                        }
                                        OutlinedButton(
                                            onClick = onPickZipCompressFile,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(stringResource(R.string.action_pick_file))
                                        }
                                    }
                                    zipCompressSourceFile?.let { src ->
                                        Text(stringResource(R.string.zip_source, src.absolutePath), style = MaterialTheme.typography.bodySmall)
                                    }
                                    OutlinedTextField(
                                        value = zipOutName,
                                        onValueChange = { zipOutName = it },
                                        label = { Text(stringResource(R.string.zip_name)) },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        OutlinedButton(onClick = onPickZipCompressSafOut, shapes = ButtonDefaults.shapes()) {
                                            Text(if (zipCompressSafOutLabel != null) stringResource(R.string.zip_usb, zipCompressSafOutLabel) else stringResource(R.string.zip_destination))
                                        }
                                        if (zipCompressSafOutUri != null) {
                                            TextButton(onClick = onClearZipCompressSafOut) { Text(stringResource(R.string.action_local)) }
                                        }
                                    }
                                    Button(
                                        onClick = {
                                            val src = zipCompressSourceFile ?: return@Button
                                            onCompressToZip(src, zipOutName, zipCompressSafOutUri != null)
                                        },
                                        enabled = zipCompressSourceFile != null,
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(stringResource(R.string.zip_create))
                                    }
                                }
                            }
                        }
                    }
                }

                3 -> {
                    val totalUsbBytes = remember(usbPrepItems) { usbPrepItems.sumOf { it.sizeBytes } }
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                    ) {
                        item {
                            Card(Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.padding(MdSpacing.md),
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    Text(stringResource(R.string.usb_title), style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        text = stringResource(R.string.usb_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    ) {
                                        OutlinedTextField(
                                            value = pkgSubfolder,
                                            onValueChange = { pkgSubfolder = it },
                                            label = { Text(stringResource(R.string.usb_packages)) },
                                            singleLine = true,
                                            modifier = Modifier.weight(1f),
                                        )
                                        OutlinedTextField(
                                            value = isoSubfolder,
                                            onValueChange = { isoSubfolder = it },
                                            label = { Text(stringResource(R.string.usb_iso)) },
                                            singleLine = true,
                                            modifier = Modifier.weight(1f),
                                        )
                                        OutlinedTextField(
                                            value = otherSubfolder,
                                            onValueChange = { otherSubfolder = it },
                                            label = { Text(stringResource(R.string.usb_zip)) },
                                            singleLine = true,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    ) {
                                        FilledTonalButton(
                                            onClick = { onAddUsbPrepFile(pkgSubfolder, isoSubfolder, otherSubfolder) },
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Text(stringResource(R.string.usb_add))
                                        }
                                        if (usbPrepItems.isNotEmpty()) {
                                            OutlinedButton(
                                                onClick = onClearUsbPrep,
                                                shapes = ButtonDefaults.shapes(),
                                            ) {
                                                Text(stringResource(R.string.action_clear))
                                            }
                                        }
                                    }
                                    HorizontalDivider()
                                    Text(
                                        text = if (usbOutSafUri != null) {
                                            stringResource(R.string.saf_destination, usbOutSafLabel ?: stringResource(R.string.usb_authorized))
                                        } else {
                                            stringResource(R.string.usb_local, usbOutDirPath ?: defaultOutputDir)
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    ) {
                                        OutlinedButton(
                                            onClick = onPickUsbOutDirSaf,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(stringResource(R.string.usb_drive), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        OutlinedButton(
                                            onClick = onPickUsbOutDirLocal,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(stringResource(R.string.local_folder), maxLines = 1)
                                        }
                                        if (usbOutSafUri != null) {
                                            TextButton(onClick = onClearUsbOutSaf) { Text(stringResource(R.string.action_clear)) }
                                        }
                                    }
                                    Button(
                                        onClick = {
                                            val localDir = if (usbOutSafUri == null) File(usbOutDirPath ?: defaultOutputDir) else null
                                            onRunUsbPrep(localDir, usbOutSafUri)
                                        },
                                        enabled = usbPrepItems.isNotEmpty(),
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Icon(Icons.Rounded.Usb, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Text(stringResource(R.string.usb_prepare, usbPrepItems.size, formatByteSize(totalUsbBytes)))
                                    }
                                }
                            }
                        }

                        items(
                            items = usbPrepItems,
                            key = { it.id },
                            contentType = { "usb_prep_item" },
                        ) { prep ->
                            val willSplit = prep.autoSplitFat32 && prep.sizeBytes > PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(MdSpacing.sm),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(prep.sourceFile.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            text = "${formatByteSize(prep.sizeBytes)} → ${prep.subfolder.ifBlank { "/" }} · " +
                                                if (willSplit) stringResource(R.string.usb_split) else stringResource(R.string.usb_copy),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    IconButton(onClick = { onRemoveUsbPrepItem(prep.id) }) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = stringResource(R.string.action_remove))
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

    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = {
                showRenameDialog = false
                onClearRenamePreview()
            },
            title = { Text(stringResource(R.string.library_batch)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                    OutlinedTextField(
                        value = renameTemplate,
                        onValueChange = {
                            if (renameTemplate != it) {
                                renameTemplate = it
                                onClearRenamePreview()
                            }
                        },
                        label = { Text(stringResource(R.string.library_pattern)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        onClick = { onPreviewRenames(renameTemplate) },
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Text(stringResource(R.string.library_preview))
                    }
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        items(renamePreviews, key = { it.itemId }) { preview ->
                            Column {
                                Text(
                                    text = "${preview.oldName} → ${preview.newName}",
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                preview.conflictReason?.let { conflict ->
                                    Text(conflict, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showRenameDialog = false
                        onApplyRenames(renamePreviews)
                    },
                    enabled = renamePreviews.any { it.willChange && it.conflictReason == null },
                ) {
                    Text(stringResource(R.string.action_rename))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showRenameDialog = false
                        onClearRenamePreview()
                    },
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun LibraryLanServerTab(
    lanSourceDirPath: String?,
    defaultOutputDir: String,
    lanCatalogStateFlow: StateFlow<LanCatalogServerState>,
    isStartingLanServer: Boolean,
    lanPortInput: String,
    onLanPortInputChange: (String) -> Unit,
    lanTab: CatalogTabTarget,
    onLanTabChange: (CatalogTabTarget) -> Unit,
    lanIncludeSha256: Boolean,
    onLanIncludeSha256Change: (Boolean) -> Unit,
    onPickLanSourceDir: () -> Unit,
    onStartLanServer: (sourceDir: File, port: Int, tab: CatalogTabTarget, includeSha256: Boolean) -> Unit,
    onStopLanServer: () -> Unit,
    onSaveLanSources: (toSaf: Boolean) -> Unit,
) {
    val lanCatalogState by lanCatalogStateFlow.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val activeDir = remember(lanSourceDirPath, defaultOutputDir) {
        File(lanSourceDirPath ?: defaultOutputDir)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(MdSpacing.md),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        item(key = "lan_server_main") {
            Column(modifier = Modifier.fillMaxWidth()) {
                Card(Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Text(stringResource(R.string.lan_title), style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = stringResource(R.string.lan_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.lan_folder), style = MaterialTheme.typography.labelMedium)
                                Text(
                                    text = activeDir.absolutePath,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            OutlinedButton(
                                onClick = onPickLanSourceDir,
                                enabled = !lanCatalogState.isRunning && !isStartingLanServer,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(stringResource(R.string.action_choose))
                            }
                        }
                        OutlinedTextField(
                            value = lanPortInput,
                            onValueChange = { v -> onLanPortInputChange(v.filter { it.isDigit() }.take(5)) },
                            label = { Text(stringResource(R.string.lan_port)) },
                            enabled = !lanCatalogState.isRunning && !isStartingLanServer,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                            CatalogTabTarget.entries.forEach { target ->
                                FilterChip(
                                    selected = lanTab == target,
                                    onClick = { if (!lanCatalogState.isRunning) onLanTabChange(target) },
                                    label = { Text(stringResource(target.labelRes)) },
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(R.string.lan_hash),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = lanIncludeSha256,
                                onCheckedChange = { if (!lanCatalogState.isRunning) onLanIncludeSha256Change(it) },
                            )
                        }
                        if (!lanCatalogState.isRunning) {
                            Button(
                                onClick = {
                                    val port = lanPortInput.toIntOrNull() ?: 8088
                                    onStartLanServer(activeDir, port, lanTab, lanIncludeSha256)
                                },
                                enabled = !isStartingLanServer,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Rounded.Dns, contentDescription = null, modifier = Modifier.size(18.dp))
                                Text(if (isStartingLanServer) stringResource(R.string.lan_indexing) else stringResource(R.string.lan_start))
                            }
                        } else {
                            Button(
                                onClick = onStopLanServer,
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Rounded.StopCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                                Text(stringResource(R.string.lan_stop))
                            }
                        }
                        lanCatalogState.errorMessage?.let { err ->
                            Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }

                AnimatedVisibility(
                    visible = lanCatalogState.isRunning,
                    enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                    exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Spacer(Modifier.height(MdSpacing.md))
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(MdSpacing.md), verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                                Text(stringResource(R.string.lan_active), style = MaterialTheme.typography.titleMedium)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(stringResource(R.string.lan_url, stringResource(lanCatalogState.tab.labelRes)), style = MaterialTheme.typography.labelMedium)
                                        Text(
                                            text = lanCatalogState.catalogUrl,
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            context.getSystemService(ClipboardManager::class.java)
                                                ?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.lan_clipboard), lanCatalogState.catalogUrl))
                                        },
                                    ) {
                                        Icon(Icons.Rounded.ContentCopy, contentDescription = stringResource(R.string.lan_copy))
                                    }
                                }
                                Text(
                                    text = stringResource(R.string.lan_sources, lanCatalogState.sourcesUrl),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                )
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                    AssistChip(onClick = {}, label = { Text(stringResource(R.string.lan_count, lanCatalogState.servedCount)) })
                                    AssistChip(onClick = {}, label = { Text(stringResource(R.string.lan_connections, lanCatalogState.activeConnections)) })
                                    AssistChip(onClick = {}, label = { Text(stringResource(R.string.lan_sent, formatByteSize(lanCatalogState.bytesServed))) })
                                }
                                if (lanCatalogState.lastRequest.isNotBlank()) {
                                    Text(
                                        text = stringResource(R.string.lan_request, lanCatalogState.lastRequest),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    FilledTonalButton(
                                        onClick = { onSaveLanSources(true) },
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text(stringResource(R.string.lan_save_usb), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    OutlinedButton(
                                        onClick = { onSaveLanSources(false) },
                                        shapes = ButtonDefaults.shapes(),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text(stringResource(R.string.lan_save), maxLines = 1)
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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ScannedItemCard(
    item: ScannedLibraryItem,
    thumbCache: LruCache<String, ImageBitmap>,
    onOpen: () -> Unit,
    onAddToUsb: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cached = remember(item.id, item.icon0Bytes) {
        if (item.icon0Bytes == null) null else thumbCache.get(item.id)
    }
    val thumb by produceState<ImageBitmap?>(cached, item.id, item.icon0Bytes) {
        val bytes = item.icon0Bytes
        if (bytes == null) {
            value = null
            return@produceState
        }
        if (cached != null) {
            value = cached
            return@produceState
        }
        val decoded = withContext(Dispatchers.Default) {
            decodeImageBitmapSampledOrNull(bytes, 128, 72)
        }
        if (decoded != null) thumbCache.put(item.id, decoded)
        value = decoded
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val bmp = thumb
                if (bmp != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.size(width = 72.dp, height = 40.dp),
                    ) {
                        Image(
                            bitmap = bmp,
                            contentDescription = stringResource(R.string.library_cover),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(10.dp)),
                        )
                    }
                } else {
                    ExpressiveIconContainer(
                        icon = when (item.kind) {
                            LibraryItemKind.PKG -> Icons.Rounded.Archive
                            LibraryItemKind.ISO -> Icons.Rounded.Album
                            LibraryItemKind.ZIP -> Icons.Rounded.Info
                        },
                        containerSize = 44.dp,
                        iconSize = 22.dp,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(item.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        text = buildString {
                            append(item.kind.label)
                            if (item.titleId.isNotBlank()) append(" · ${item.titleId}")
                            if (item.appVersion.isNotBlank()) append(" · v${item.appVersion}")
                            append(" · ${formatByteSize(item.sizeBytes)}")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                AssistChip(onClick = {}, label = { Text(item.categoryLabel) })
                if (item.hasMissingParts) {
                    AssistChip(onClick = {}, label = { Text(stringResource(R.string.library_missing)) })
                } else if (item.exceedsFat32Limit) {
                    AssistChip(onClick = {}, label = { Text(stringResource(R.string.library_large)) })
                }
                if (item.isEncrypted && item.kind == LibraryItemKind.ISO) {
                    AssistChip(onClick = {}, label = { Text(stringResource(R.string.library_encrypted)) })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                FilledTonalButton(onClick = onOpen, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.action_open))
                }
                if (item.file != null && item.partCount == 1 && !item.hasMissingParts) {
                    OutlinedButton(onClick = onAddToUsb, shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(R.string.library_add_usb))
                    }
                }
            }
        }
    }
}
