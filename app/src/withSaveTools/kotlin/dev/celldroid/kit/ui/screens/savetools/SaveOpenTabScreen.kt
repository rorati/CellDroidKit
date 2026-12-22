package dev.celldroid.kit.ui.screens.savetools

import android.graphics.Bitmap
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Warning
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.net.RemoteSaveCategory
import dev.celldroid.kit.net.RemoteSaveEntry
import dev.celldroid.kit.save.SaveSecretMasker
import dev.celldroid.kit.save.SaveVaultStatus
import dev.celldroid.kit.ui.components.CellDroidAnimatedDialog
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.save.SaveFormatKind
import dev.celldroid.save.SavePathSafety
import dev.celldroid.save.SavePlatform
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun SaveOpenTabScreen(
    session: SaveToolsSessionState,
    vaultStatus: SaveVaultStatus,
    recentSaves: List<String>,
    activeConsole: ConsoleProfile?,
    consoleOnline: Boolean,
    onOpenFolder: () -> Unit,
    onOpenFile: () -> Unit,
    onOpenSafFolder: () -> Unit,
    onOpenSafFile: () -> Unit,
    onPickTemplateSfo: () -> Unit,
    onOpenRecent: (String) -> Unit,
    onRemoveRecent: (String) -> Unit,
    onClearRecents: () -> Unit,
    onCloseSave: () -> Unit,
    onOpenKeysSettings: () -> Unit,
    onOpenConsoleConnect: () -> Unit,
    onExtractProfileFromOpenSfo: () -> Unit,
    onOpenSfoEditor: () -> Unit,
    onManualTitleKeyChange: (String) -> Unit,
    onVerifyPfd: () -> Unit,
    onDecryptPfd: () -> Unit,
    onEncryptPfd: () -> Unit,
    onUnlockCopyLock: () -> Unit,
    onRebuildPfd: (version: Int, alreadyEncrypted: Boolean, protectedFiles: Set<String>) -> Unit,
    onPickElfForKey: () -> Unit,
    onToggleResignUnlock: (Boolean) -> Unit,
    onResignSave: () -> Unit,
    onReRegionSave: (newDir: String, newTitle: String?) -> Unit,
    onSelectPortableMode: (Int) -> Unit,
    onDecryptPortable: () -> Unit,
    onEncryptPortable: () -> Unit,
    onRebindFuseId: () -> Unit,
    onPickFuseIdBin: () -> Unit,
    onVerifyOpenZip: (File) -> Unit,
    onRestoreOpenZip: (File) -> Unit,
    onExtractOpenPsvVmp: (File) -> Unit,
    onDecryptOpenVme: (File) -> Unit,
    onOpenEntryInHex: (File) -> Unit,
    onToggleXRegistryOptIn: (Boolean) -> Unit,
    onLoadRemoteUsers: () -> Unit,
    onSelectRemoteUser: (String) -> Unit,
    onCaptureRemoteProfile: () -> Unit,
    onDownloadAndOpenRemoteSave: (RemoteSaveEntry) -> Unit,
    onPickLibraryLocalFolder: () -> Unit = {},
    onPickLibrarySafFolder: () -> Unit = {},
    onRefreshLibrary: () -> Unit = {},
    onCancelLibraryScan: () -> Unit = {},
    onClearLibrary: () -> Unit = {},
    onLibrarySearchQueryChange: (String) -> Unit = {},
    onSelectLibraryFilter: (SaveLibraryFilter) -> Unit = {},
    onSelectLibrarySort: (SaveLibrarySort) -> Unit = {},
    onToggleLibrarySelection: (itemId: String, expectedRootKey: String, expectedScanGeneration: Long) -> Unit = { _, _, _ -> },
    onSelectVisibleLibraryItems: () -> Unit = {},
    onClearLibrarySelection: () -> Unit = {},
    onOpenLibrarySave: (SaveLibraryItemUi) -> Unit = {},
    loadLibraryThumbnail: suspend (SaveLibraryItemUi) -> Bitmap? = { null },
    onBatchResignSelected: () -> Unit = {},
    onBatchUnlockSelected: () -> Unit = {},
    onBatchVerifySelected: () -> Unit = {},
    onBatchBackupSelected: () -> Unit = {},
    contentBottomPadding: Dp = 160.dp,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val configuration = LocalConfiguration.current
    val openSave = session.openSave
    val library = session.library
    val noneText = stringResource(R.string.save_keys_none_value)

    val libraryListState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    val inspectorListState = remember(openSave?.sourcePathLabel) { LazyListState() }

    val visibleLibraryItems = remember(
        library.items,
        library.searchQuery,
        library.filter,
        library.sort,
    ) {
        library.visibleItems()
    }
    val dateFormatter = remember(configuration) {
        DateFormat.getDateInstance(DateFormat.SHORT)
    }

    var showRebuildDialog by rememberSaveable { mutableStateOf(false) }
    var rebuildVersion by rememberSaveable { mutableIntStateOf(4) }
    var rebuildAlreadyEncrypted by rememberSaveable { mutableStateOf(true) }

    var showReRegionDialog by rememberSaveable { mutableStateOf(false) }
    var reRegionTargetDir by rememberSaveable { mutableStateOf("") }
    var reRegionNewTitle by rememberSaveable { mutableStateOf("") }

    LazyColumn(
        state = if (openSave == null) libraryListState else inspectorListState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = MdSpacing.md,
            end = MdSpacing.md,
            top = MdSpacing.sm,
            bottom = maxOf(contentBottomPadding, 160.dp),
        ),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        if (session.isInspecting) {
            item(key = "open_loading") {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = CellDroidCardTokens.cardFill(),
                    border = CellDroidCardTokens.cardBorder(accent = true),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(MdSpacing.lg),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.md),
                    ) {
                        ContainedLoadingIndicator(modifier = Modifier.size(36.dp))
                        Text(
                            text = stringResource(R.string.save_open_reading),
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                }
            }
        }

        if (openSave == null) {
            // Biblioteca de pastas SAVEDATA (Seção 5.12)
            item(key = "save_lib_header_card") {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = CellDroidCardTokens.cardFill(),
                    border = CellDroidCardTokens.cardBorder(accent = library.isLoaded),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(R.string.save_lib_card_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            if (library.isLoaded) {
                                IconButton(
                                    onClick = onRefreshLibrary,
                                    enabled = !library.isScanning && !session.isBusy,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = stringResource(R.string.save_lib_refresh_cd),
                                    )
                                }
                                IconButton(
                                    onClick = onClearLibrary,
                                    enabled = !session.isBusy,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = stringResource(R.string.action_close),
                                    )
                                }
                            }
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            Button(
                                onClick = onPickLibraryLocalFolder,
                                enabled = !library.isScanning && !session.isBusy,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.save_lib_pick_local_cta))
                            }
                            FilledTonalButton(
                                onClick = onPickLibrarySafFolder,
                                enabled = !library.isScanning && !session.isBusy,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Icon(Icons.Rounded.Usb, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.save_lib_pick_saf_cta))
                            }
                        }

                        if (library.isScanning) {
                            Surface(
                                shape = RoundedCornerShape(MdSpacing.md),
                                color = scheme.secondaryContainer,
                                contentColor = scheme.onSecondaryContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(MdSpacing.md),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    ContainedLoadingIndicator(modifier = Modifier.size(28.dp))
                                    Text(
                                        text = stringResource(R.string.save_lib_scanning),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(
                                        onClick = onCancelLibraryScan,
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Text(stringResource(R.string.save_lib_cancel_scan_cta))
                                    }
                                }
                            }
                        }

                        if (library.isLoaded) {
                            val formattedLibRoot = remember(library.sourceDisplayLabel) {
                                formatSavePathForDisplay(library.sourceDisplayLabel, showLeafFirst = true)
                            }
                            if (formattedLibRoot.isNotBlank()) {
                                Text(
                                    text = formattedLibRoot,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = scheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }

                            val savesSegment = if (library.summary.totalSaves == 0) {
                                stringResource(R.string.save_lib_summary_saves_zero)
                            } else {
                                pluralStringResource(
                                    R.plurals.save_lib_summary_saves,
                                    library.summary.totalSaves,
                                    library.summary.totalSaves,
                                )
                            }
                            val withKeySegment = stringResource(
                                R.string.save_lib_summary_with_key,
                                library.summary.keyAvailableCount,
                            )
                            val withoutKeySegment = stringResource(
                                R.string.save_lib_summary_without_key,
                                library.summary.missingKeyCount,
                            )
                            val unlockedSegment = if (library.summary.unprotectedCount == 0) {
                                stringResource(R.string.save_lib_summary_unlocked_zero)
                            } else {
                                pluralStringResource(
                                    R.plurals.save_lib_summary_unlocked,
                                    library.summary.unprotectedCount,
                                    library.summary.unprotectedCount,
                                )
                            }
                            val lockedSegment = if (library.summary.copyProtectedCount == 0) {
                                stringResource(R.string.save_lib_summary_locked_zero)
                            } else {
                                pluralStringResource(
                                    R.plurals.save_lib_summary_locked,
                                    library.summary.copyProtectedCount,
                                    library.summary.copyProtectedCount,
                                )
                            }
                            val summaryLineText = composeLibrarySummarySegments(
                                savesSegment = savesSegment,
                                withKeySegment = withKeySegment,
                                withoutKeySegment = withoutKeySegment,
                                unlockedSegment = unlockedSegment,
                                lockedSegment = lockedSegment,
                            )
                            Text(
                                text = summaryLineText,
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )

                            if (library.truncatedAtLimit) {
                                Surface(
                                    shape = RoundedCornerShape(MdSpacing.sm),
                                    color = scheme.secondaryContainer,
                                    contentColor = scheme.onSecondaryContainer,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(MdSpacing.sm),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Warning,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = stringResource(
                                                R.string.save_lib_truncated_note,
                                                SaveToolsController.MAX_LIBRARY_SAVES,
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }

                            OutlinedTextField(
                                value = library.searchQuery,
                                onValueChange = onLibrarySearchQueryChange,
                                singleLine = true,
                                leadingIcon = {
                                    Icon(Icons.Rounded.Search, contentDescription = null)
                                },
                                trailingIcon = if (library.searchQuery.isNotEmpty()) {
                                    {
                                        IconButton(onClick = { onLibrarySearchQueryChange("") }) {
                                            Icon(
                                                imageVector = Icons.Rounded.Close,
                                                contentDescription = stringResource(R.string.action_clear),
                                            )
                                        }
                                    }
                                } else {
                                    null
                                },
                                label = { Text(stringResource(R.string.save_lib_search_hint)) },
                                modifier = Modifier.fillMaxWidth(),
                            )

                            val filterOptions = listOf(
                                SaveLibraryFilter.ALL to R.string.save_lib_filter_all,
                                SaveLibraryFilter.KEY_AVAILABLE to R.string.save_lib_filter_decryptable,
                                SaveLibraryFilter.MISSING_KEY to R.string.save_lib_filter_missing_key,
                                SaveLibraryFilter.UNPROTECTED to R.string.save_lib_filter_unprotected,
                                SaveLibraryFilter.COPY_PROTECTED to R.string.save_lib_filter_copy_protected,
                            )
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                items(
                                    items = filterOptions,
                                    key = { (filter, _) -> "filter_${filter.name}" },
                                ) { (filterOption, labelRes) ->
                                    FilterChip(
                                        selected = library.filter == filterOption,
                                        onClick = { onSelectLibraryFilter(filterOption) },
                                        label = { Text(stringResource(labelRes)) },
                                    )
                                }
                            }

                            val sortOptions = listOf(
                                SaveLibrarySort.TITLE to R.string.save_lib_sort_title,
                                SaveLibrarySort.TITLE_ID to R.string.save_lib_sort_title_id,
                                SaveLibrarySort.LAST_MODIFIED to R.string.save_lib_sort_date,
                            )
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                items(
                                    items = sortOptions,
                                    key = { (sort, _) -> "sort_${sort.name}" },
                                ) { (sortOption, labelRes) ->
                                    FilterChip(
                                        selected = library.sort == sortOption,
                                        onClick = { onSelectLibrarySort(sortOption) },
                                        label = { Text(stringResource(labelRes)) },
                                    )
                                }
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                itemVerticalAlignment = Alignment.CenterVertically,
                            ) {
                                AssistChip(
                                    onClick = onSelectVisibleLibraryItems,
                                    enabled = visibleLibraryItems.isNotEmpty() && !session.isBusy && !library.isScanning,
                                    label = { Text(stringResource(R.string.save_lib_select_visible)) },
                                )
                                if (library.selectedIds.isNotEmpty()) {
                                    AssistChip(
                                        onClick = onClearLibrarySelection,
                                        enabled = !session.isBusy && !library.isScanning,
                                        label = { Text(stringResource(R.string.save_lib_clear_selection)) },
                                    )
                                    val selectedCount = library.selectedIds.size
                                    SaveNeutralBadge(
                                        text = if (selectedCount == 0) {
                                            stringResource(R.string.save_lib_selected_count_zero)
                                        } else {
                                            pluralStringResource(
                                                R.plurals.save_lib_selected_count,
                                                selectedCount,
                                                selectedCount,
                                            )
                                        },
                                        accent = true,
                                    )
                                }
                            }

                            if (library.selectedIds.isNotEmpty()) {
                                val selectedItems = remember(library.items, library.selectedIds) {
                                    library.items.filter { it.id in library.selectedIds }
                                }
                                val anySelectedHasPfd = remember(selectedItems) {
                                    selectedItems.any { it.hasPfd }
                                }
                                val hasActiveProfile = vaultStatus.activeProfile != null
                                val pfdReadyIfNeeded = !anySelectedHasPfd || vaultStatus.hasCorePfdKeys

                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                ) {
                                    Button(
                                        onClick = onBatchResignSelected,
                                        enabled = !session.isBusy && !library.isScanning && hasActiveProfile && pfdReadyIfNeeded,
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Icon(Icons.Rounded.Person, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.save_lib_batch_resign))
                                    }
                                    FilledTonalButton(
                                        onClick = onBatchUnlockSelected,
                                        enabled = !session.isBusy && !library.isScanning && pfdReadyIfNeeded,
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Icon(Icons.Rounded.LockOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.save_lib_batch_unlock))
                                    }
                                    FilledTonalButton(
                                        onClick = onBatchVerifySelected,
                                        enabled = !session.isBusy && !library.isScanning && pfdReadyIfNeeded,
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Icon(Icons.Rounded.Security, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.save_lib_batch_verify))
                                    }
                                    FilledTonalButton(
                                        onClick = onBatchBackupSelected,
                                        enabled = !session.isBusy && !library.isScanning,
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Icon(Icons.Rounded.Archive, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.save_lib_batch_backup))
                                    }
                                    if (!hasActiveProfile || !pfdReadyIfNeeded) {
                                        OutlinedButton(
                                            onClick = onOpenKeysSettings,
                                            shapes = ButtonDefaults.shapes(),
                                        ) {
                                            Text(stringResource(R.string.save_cta_open_keys))
                                        }
                                    }
                                }
                            }

                            library.lastBatchVerifyResult?.let { ver ->
                                val hasFailures = ver.failedCount > 0
                                val fullyVerifiedOk = !hasFailures &&
                                    ver.incompleteMissingKeyCount == 0 &&
                                    ver.verifiedOkCount > 0
                                Surface(
                                    shape = RoundedCornerShape(MdSpacing.sm),
                                    color = if (hasFailures) scheme.errorContainer else scheme.secondaryContainer,
                                    contentColor = if (hasFailures) scheme.onErrorContainer else scheme.onSecondaryContainer,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(MdSpacing.sm),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        Icon(
                                            imageVector = if (fullyVerifiedOk) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Text(
                                            text = stringResource(
                                                R.string.save_lib_verify_summary,
                                                ver.verifiedOkCount,
                                                ver.failedCount,
                                                ver.incompleteOrSkippedCount,
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (library.isLoaded && !library.isScanning) {
                if (visibleLibraryItems.isEmpty()) {
                    item(key = "save_lib_empty_filtered") {
                        Surface(
                            shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                            color = CellDroidCardTokens.cardFill(),
                            border = CellDroidCardTokens.cardBorder(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(R.string.save_lib_empty_filtered),
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.padding(MdSpacing.md),
                            )
                        }
                    }
                } else {
                    items(
                        items = visibleLibraryItems,
                        key = { "${it.sourceRootKey}:${it.id}:${it.documentUriString.orEmpty()}" },
                    ) { item ->
                        SaveLibraryRowCard(
                            item = item,
                            isSelected = item.id in library.selectedIds,
                            enabled = !session.isInspecting && !library.isScanning && !session.isBusy,
                            dateFormatter = dateFormatter,
                            loadLibraryThumbnail = loadLibraryThumbnail,
                            onToggleSelection = {
                                if (!library.isScanning) {
                                    onToggleLibrarySelection(
                                        item.id,
                                        library.sourceRootKey,
                                        library.committedScanGeneration,
                                    )
                                }
                            },
                            onOpenSave = { onOpenLibrarySave(item) },
                        )
                    }
                }
            }

            // Card de abertura inicial (Função #1 + #4 Template SFO)
            item(key = "open_empty_card") {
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
                            text = stringResource(R.string.save_open_empty_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = stringResource(R.string.save_open_empty_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            Button(
                                onClick = onOpenFolder,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.save_open_folder_cta))
                            }
                            FilledTonalButton(
                                onClick = onOpenFile,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.save_open_file_cta))
                            }
                            OutlinedButton(
                                onClick = onOpenSafFolder,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Icon(Icons.Rounded.Usb, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.save_open_saf_folder_cta))
                            }
                            OutlinedButton(
                                onClick = onOpenSafFile,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Text(stringResource(R.string.save_open_saf_file_cta))
                            }
                            AssistChip(
                                onClick = onPickTemplateSfo,
                                leadingIcon = { Icon(Icons.Rounded.Person, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                label = { Text(stringResource(R.string.save_sfo_pick_template_cta)) },
                            )
                        }
                    }
                }
            }

            if (recentSaves.isNotEmpty()) {
                item(key = "open_recents_card") {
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
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = stringResource(R.string.save_open_recent_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                TextButton(onClick = onClearRecents, shapes = ButtonDefaults.shapes()) {
                                    Text(stringResource(R.string.action_clear))
                                }
                            }
                            recentSaves.forEach { path ->
                                val name = remember(path) { File(path).name.ifBlank { path } }
                                val displaySubpath = remember(path) { formatSavePathForDisplay(path, showLeafFirst = false) }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(MdSpacing.sm))
                                        .clickable { onOpenRecent(path) }
                                        .padding(horizontal = MdSpacing.xs, vertical = 6.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = displaySubpath,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = scheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    IconButton(onClick = { onRemoveRecent(path) }) {
                                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_remove), modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            // Cabeçalho do save aberto + miniaturas ICON0.PNG / PIC1.PNG (Funções #1 e #2)
            item(key = "open_summary_header") {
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
                        Row(
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            openSave.icon0Bitmap?.let { bmp ->
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = "ICON0",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(width = 92.dp, height = 52.dp)
                                        .clip(RoundedCornerShape(10.dp)),
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = openSave.displayName,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val formattedSourcePath = remember(openSave.sourcePathLabel) {
                                    formatSavePathForDisplay(openSave.sourcePathLabel, showLeafFirst = true)
                                }
                                Text(
                                    text = formattedSourcePath,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(onClick = onCloseSave) {
                                Icon(
                                    Icons.Rounded.Close,
                                    contentDescription = stringResource(R.string.save_open_close_cd),
                                )
                            }
                        }

                        openSave.pic1Bitmap?.let { pic ->
                            Image(
                                bitmap = pic.asImageBitmap(),
                                contentDescription = "PIC1",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(110.dp)
                                    .clip(RoundedCornerShape(12.dp)),
                            )
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            SaveNeutralBadge(text = platformLabel(openSave.platform), accent = true)
                            SaveNeutralBadge(text = saveFormatKindLabel(openSave.formatKind))
                            openSave.sfoSummary?.let { sfo ->
                                SaveNeutralBadge(
                                    text = stringResource(
                                        if (sfo.isCopyProtected) R.string.save_badge_copy_protected
                                        else R.string.save_badge_copy_allowed,
                                    ),
                                )
                                SaveNeutralBadge(
                                    text = stringResource(
                                        if (sfo.isAccountBound) R.string.save_badge_account_bound
                                        else R.string.save_badge_account_unbound,
                                    ),
                                )
                            }
                        }

                        openSave.formatNotice?.takeIf { it.isNotBlank() }?.let { notice ->
                            Text(
                                text = notice,
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }

                        // Atalhos rápidos se o arquivo aberto for ZIP, PSV/VMP ou VME
                        val srcFile = openSave.sourceFile
                        if (srcFile != null) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                if (openSave.formatKind == SaveFormatKind.SAVE_ZIP_BACKUP) {
                                    Button(onClick = { onVerifyOpenZip(srcFile) }, shapes = ButtonDefaults.shapes()) {
                                        Text(stringResource(R.string.save_backup_verify_zip_cta))
                                    }
                                    FilledTonalButton(onClick = { onRestoreOpenZip(srcFile) }, shapes = ButtonDefaults.shapes()) {
                                        Text(stringResource(R.string.save_backup_restore_zip_cta))
                                    }
                                } else if (
                                    openSave.formatKind == SaveFormatKind.PSV_TYPE1 ||
                                    openSave.formatKind == SaveFormatKind.PSV_TYPE2 ||
                                    openSave.formatKind == SaveFormatKind.VMP_CARD
                                ) {
                                    Button(onClick = { onExtractOpenPsvVmp(srcFile) }, shapes = ButtonDefaults.shapes()) {
                                        Text(stringResource(R.string.save_cont_extract_psv_vmp_cta))
                                    }
                                } else if (openSave.formatKind == SaveFormatKind.VME_CARD) {
                                    Button(
                                        onClick = { onDecryptOpenVme(srcFile) },
                                        enabled = vaultStatus.hasVmeKey,
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Text(stringResource(R.string.save_cont_vme_decrypt_cta))
                                    }
                                    if (!vaultStatus.hasVmeKey) {
                                        OutlinedButton(onClick = onOpenKeysSettings, shapes = ButtonDefaults.shapes()) {
                                            Text(stringResource(R.string.save_cta_open_keys))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Card PARAM.SFO (Funções #2 e #4)
            openSave.sfoSummary?.let { sfo ->
                item(key = "open_sfo_card") {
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
                                text = stringResource(R.string.save_sfo_card_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (sfo.subTitle.isNotBlank()) {
                                Text(text = sfo.subTitle, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            }
                            if (sfo.detail.isNotBlank()) {
                                Text(
                                    text = sfo.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = stringResource(
                                    R.string.save_sfo_dir_line,
                                    sfo.savedataDirectory.ifBlank { "-" },
                                    sfo.category.ifBlank { "-" },
                                    if (sfo.parentalLevel >= 0) sfo.parentalLevel.toString() else "-",
                                ),
                                style = MaterialTheme.typography.labelMedium,
                            )
                            Text(
                                text = stringResource(
                                    R.string.save_sfo_owner_line,
                                    sfo.maskedUserId ?: noneText,
                                    sfo.maskedAccountId ?: noneText,
                                    sfo.maskedPsid ?: noneText,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                FilledTonalButton(
                                    onClick = onExtractProfileFromOpenSfo,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Icon(Icons.Rounded.Person, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.save_sfo_extract_profile_cta))
                                }
                                OutlinedButton(
                                    onClick = onOpenSfoEditor,
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                                ) {
                                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.save_edit_sfo_cta))
                                }
                            }
                        }
                    }
                }
            }

            // Card PARAM.PFD + Resign & Re-region (Funções #3, #5–#10, #12, #13)
            if (openSave.pfdInspection != null || openSave.formatKind == SaveFormatKind.CONSOLE_FOLDER) {
                item(key = "open_pfd_card") {
                    val pfd = openSave.pfdInspection
                    val hasPfdKeys = vaultStatus.hasCorePfdKeys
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
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = stringResource(R.string.save_pfd_card_title, pfd?.version ?: 4),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                SaveNeutralBadge(
                                    text = stringResource(
                                        if (hasPfdKeys) R.string.save_req_keys_ready else R.string.save_req_user_key,
                                    ),
                                    accent = hasPfdKeys,
                                )
                            }
                            if (pfd != null) {
                                Text(
                                    text = stringResource(
                                        R.string.save_pfd_summary,
                                        pfd.numUsed,
                                        pfd.numReserved,
                                        pfd.capacity,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                )
                            }

                            openSave.pfdVerification?.let { ver ->
                                val bg = if (ver.isValid && !ver.suspectedUnlockSavedataMutation) {
                                    scheme.secondaryContainer
                                } else {
                                    scheme.errorContainer
                                }
                                val fg = if (ver.isValid && !ver.suspectedUnlockSavedataMutation) {
                                    scheme.onSecondaryContainer
                                } else {
                                    scheme.onErrorContainer
                                }
                                Surface(
                                    shape = RoundedCornerShape(MdSpacing.sm),
                                    color = bg,
                                    contentColor = fg,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(MdSpacing.sm),
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(
                                            imageVector = if (ver.isValid) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Text(
                                            text = when {
                                                ver.suspectedUnlockSavedataMutation -> stringResource(R.string.save_pfd_unlock_mutation_warn)
                                                ver.isValid -> stringResource(R.string.save_pfd_verified_ok)
                                                else -> stringResource(
                                                    R.string.save_pfd_verified_fail,
                                                    stringResource(
                                                        if (ver.topHashValid) R.string.save_status_ok
                                                        else R.string.save_status_invalid,
                                                    ),
                                                    stringResource(
                                                        if (ver.bottomHashValid) R.string.save_status_ok
                                                        else R.string.save_status_invalid,
                                                    ),
                                                    ver.invalidBuckets.size,
                                                )
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }

                            var transientManualKey by remember(openSave.sourcePathLabel) { mutableStateOf("") }
                            LaunchedEffect(session.hasManualTitleKey) {
                                if (!session.hasManualTitleKey) {
                                    transientManualKey = ""
                                }
                            }
                            OutlinedTextField(
                                value = transientManualKey,
                                onValueChange = { next ->
                                    transientManualKey = next
                                    onManualTitleKeyChange(next)
                                },
                                label = { Text(stringResource(R.string.save_pfd_manual_key_label)) },
                                supportingText = session.maskedManualTitleKey?.let { masked ->
                                    { Text(masked, fontFamily = FontFamily.Monospace) }
                                },
                                trailingIcon = if (session.hasManualTitleKey || transientManualKey.isNotEmpty()) {
                                    {
                                        IconButton(
                                            onClick = {
                                                transientManualKey = ""
                                                onManualTitleKeyChange("")
                                            },
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Close,
                                                contentDescription = stringResource(R.string.save_pfd_manual_key_clear_cd),
                                            )
                                        }
                                    }
                                } else {
                                    null
                                },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )

                            if (!hasPfdKeys) {
                                MissingRequirementCallout(
                                    hint = stringResource(R.string.save_missing_keys_hint),
                                    ctaLabel = stringResource(R.string.save_cta_open_keys),
                                    onCta = onOpenKeysSettings,
                                )
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                Button(
                                    onClick = onVerifyPfd,
                                    enabled = hasPfdKeys && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Icon(Icons.Rounded.Security, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.save_pfd_verify_cta))
                                }
                                FilledTonalButton(
                                    onClick = onDecryptPfd,
                                    enabled = hasPfdKeys && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Icon(Icons.Rounded.LockOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.save_pfd_decrypt_cta))
                                }
                                FilledTonalButton(
                                    onClick = onEncryptPfd,
                                    enabled = hasPfdKeys && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Icon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.save_pfd_encrypt_cta))
                                }
                                FilledTonalButton(
                                    onClick = onUnlockCopyLock,
                                    enabled = hasPfdKeys && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_pfd_unlock_cta))
                                }
                                FilledTonalButton(
                                    onClick = {
                                        rebuildVersion = pfd?.version ?: 4
                                        showRebuildDialog = true
                                    },
                                    enabled = hasPfdKeys && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_pfd_rebuild_cta))
                                }
                                FilledTonalButton(
                                    onClick = onPickElfForKey,
                                    enabled = hasPfdKeys && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.save_pfd_elf_scan_cta))
                                }
                            }

                            HorizontalDivider()

                            // Resign & Re-region (Funções #12 e #13)
                            Text(
                                text = stringResource(R.string.save_resign_card_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            val activeProf = vaultStatus.activeProfile
                            Text(
                                text = stringResource(
                                    R.string.save_resign_profile_label,
                                    activeProf?.let { "${it.label} (${it.userId8})" } ?: noneText,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = stringResource(R.string.save_resign_unlock_toggle),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(
                                    checked = session.resignUnlockCopyLock,
                                    onCheckedChange = onToggleResignUnlock,
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                Button(
                                    onClick = onResignSave,
                                    enabled = hasPfdKeys && activeProf != null && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_resign_apply_cta))
                                }
                                FilledTonalButton(
                                    onClick = {
                                        reRegionTargetDir = openSave.sfoSummary?.savedataDirectory.orEmpty()
                                        reRegionNewTitle = openSave.sfoSummary?.title.orEmpty()
                                        showReRegionDialog = true
                                    },
                                    enabled = hasPfdKeys && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_reregion_cta))
                                }
                                if (activeProf == null) {
                                    OutlinedButton(onClick = onOpenKeysSettings, shapes = ButtonDefaults.shapes()) {
                                        Text(stringResource(R.string.save_cta_open_keys))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Card Portátil (Funções #11 e #14a)
            if (openSave.formatKind == SaveFormatKind.PORTABLE_FOLDER) {
                item(key = "open_portable_card") {
                    val port = openSave.portableInspection
                    val hasKirk = vaultStatus.hasPortableKirkKeys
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
                                text = stringResource(R.string.save_portable_card_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (port != null) {
                                Text(
                                    text = stringResource(
                                        R.string.save_portable_summary,
                                        port.dataMode,
                                        port.sfoMacSubMode,
                                        stringResource(
                                            if (port.isConsoleFuseBound) R.string.save_bool_yes
                                            else R.string.save_bool_no,
                                        ),
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                )
                                if (port.hasPgdFiles) {
                                    Surface(
                                        shape = RoundedCornerShape(MdSpacing.sm),
                                        color = scheme.secondaryContainer,
                                        contentColor = scheme.onSecondaryContainer,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            text = stringResource(
                                                R.string.save_portable_pgd_warn,
                                                port.pgdFileNames.joinToString(", "),
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.padding(MdSpacing.sm),
                                        )
                                    }
                                }
                            }

                            if (!hasKirk) {
                                MissingRequirementCallout(
                                    hint = stringResource(R.string.save_missing_keys_hint),
                                    ctaLabel = stringResource(R.string.save_cta_open_keys),
                                    onCta = onOpenKeysSettings,
                                )
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                listOf(0, 1, 3, 5).forEach { m ->
                                    FilterChip(
                                        selected = session.portableEncryptMode == m,
                                        onClick = { onSelectPortableMode(m) },
                                        label = { Text("${stringResource(R.string.save_portable_mode_label)} $m") },
                                    )
                                }
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                Button(
                                    onClick = onDecryptPortable,
                                    enabled = hasKirk && port?.hasPgdFiles != true && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_portable_decrypt_cta))
                                }
                                FilledTonalButton(
                                    onClick = onEncryptPortable,
                                    enabled = hasKirk && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_portable_encrypt_cta))
                                }
                                OutlinedButton(
                                    onClick = onRebindFuseId,
                                    enabled = hasKirk && vaultStatus.activeProfile?.hasFuseId == true && !session.isBusy,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_portable_rebind_fuse_cta))
                                }
                                OutlinedButton(
                                    onClick = onPickFuseIdBin,
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.save_portable_import_fuse_cta))
                                }
                            }
                        }
                    }
                }
            }

            // Lista de arquivos internos do save aberto (toque abre no Hex Editor)
            if (openSave.entries.isNotEmpty()) {
                items(
                    items = openSave.entries,
                    key = { "entry_${it.relativePath}" },
                ) { entry ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = scheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !entry.isDirectory && openSave.workingDir != null) {
                                val root = openSave.workingDir ?: return@clickable
                                val resolved = runCatching { SavePathSafety.resolve(root, entry.relativePath) }.getOrNull()
                                if (resolved != null && resolved.isFile) {
                                    onOpenEntryInHex(resolved)
                                }
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = MdSpacing.md, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            Icon(
                                imageVector = if (entry.isProtected) Icons.Rounded.Lock else Icons.Rounded.FileOpen,
                                contentDescription = null,
                                tint = if (entry.isProtected) scheme.primary else scheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.relativePath,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = formatByteSize(entry.sizeBytes),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                            SaveNeutralBadge(
                                text = stringResource(
                                    if (entry.isProtected) R.string.save_badge_protected_file
                                    else R.string.save_badge_plain_file,
                                ),
                            )
                        }
                    }
                }
            }
        }

        // Card Conexão com o PS3 via FTP / HTTP (Funções #14b e #14c)
        item(key = "open_remote_console_card") {
            val hasConfiguredHost = activeConsole != null && activeConsole.host.isNotBlank()
            val statusBadgeText = when {
                consoleOnline && hasConfiguredHost -> activeConsole!!.host
                hasConfiguredHost ->
                    "${activeConsole!!.host} · ${stringResource(R.string.console_chip_status_disconnected)}"
                else -> stringResource(R.string.console_status_disconnected)
            }
            Surface(
                shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                color = CellDroidCardTokens.cardFill(),
                border = CellDroidCardTokens.cardBorder(accent = consoleOnline && hasConfiguredHost),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.save_remote_card_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        SaveNeutralBadge(
                            text = statusBadgeText,
                            accent = consoleOnline && hasConfiguredHost,
                        )
                    }

                    if (!consoleOnline || !hasConfiguredHost) {
                        MissingRequirementCallout(
                            hint = stringResource(R.string.save_missing_console_hint),
                            ctaLabel = stringResource(R.string.save_cta_connect_console),
                            onCta = onOpenConsoleConnect,
                        )
                    } else {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Checkbox(
                                checked = session.remoteXRegistryOptIn,
                                onCheckedChange = onToggleXRegistryOptIn,
                            )
                            Text(
                                text = stringResource(R.string.save_remote_xregistry_optin),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            Button(
                                onClick = onLoadRemoteUsers,
                                enabled = !session.isLoadingRemote && !session.isBusy,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.save_remote_list_users_cta))
                            }
                            FilledTonalButton(
                                onClick = onCaptureRemoteProfile,
                                enabled = !session.isBusy,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(Icons.Rounded.Person, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.save_remote_capture_profile_cta))
                            }
                        }

                        if (session.remoteUsers.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                session.remoteUsers.forEach { u ->
                                    FilterChip(
                                        selected = session.selectedRemoteUserId8 == u.userId8,
                                        onClick = { onSelectRemoteUser(u.userId8) },
                                        label = { Text("${u.localUsername} (${u.userId8})") },
                                    )
                                }
                            }
                        }

                        if (session.remoteSaves.isNotEmpty()) {
                            Text(
                                text = stringResource(
                                    R.string.save_remote_saves_count,
                                    session.remoteSaves.size,
                                    session.selectedRemoteUserId8.orEmpty(),
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                session.remoteSaves.take(60).forEach { remoteEntry ->
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = scheme.surfaceContainerLow,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = MdSpacing.sm, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = remoteEntry.folderName,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                Text(
                                                    text = remoteCategoryLabel(remoteEntry.category),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = scheme.onSurfaceVariant,
                                                )
                                            }
                                            FilledTonalButton(
                                                onClick = { onDownloadAndOpenRemoteSave(remoteEntry) },
                                                enabled = !session.isBusy,
                                                shapes = ButtonDefaults.shapes(),
                                            ) {
                                                Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text(stringResource(R.string.save_remote_download_open_cta))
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
    }

    // Diálogo Rebuild PARAM.PFD (Função #9)
    CellDroidAnimatedDialog(
        visible = showRebuildDialog,
        onDismissRequest = { showRebuildDialog = false },
        title = { Text(stringResource(R.string.save_pfd_rebuild_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                Text(stringResource(R.string.save_pfd_rebuild_version_label), style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                    listOf(3, 4).forEach { v ->
                        FilterChip(
                            selected = rebuildVersion == v,
                            onClick = { rebuildVersion = v },
                            label = { Text("v$v") },
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.save_pfd_rebuild_already_enc),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = rebuildAlreadyEncrypted,
                        onCheckedChange = { rebuildAlreadyEncrypted = it },
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val protectedNames = openSave?.pfdInspection?.activeEntries
                        ?.filter { it.isProtected }
                        ?.mapTo(LinkedHashSet()) { it.fileName }
                        .orEmpty()
                    showRebuildDialog = false
                    onRebuildPfd(rebuildVersion, rebuildAlreadyEncrypted, protectedNames)
                },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.save_pfd_rebuild_cta))
            }
        },
        dismissButton = {
            TextButton(onClick = { showRebuildDialog = false }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    // Diálogo Re-region Assistido (Função #13)
    CellDroidAnimatedDialog(
        visible = showReRegionDialog,
        onDismissRequest = { showReRegionDialog = false },
        title = { Text(stringResource(R.string.save_reregion_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                OutlinedTextField(
                    value = reRegionTargetDir,
                    onValueChange = { reRegionTargetDir = it.take(64) },
                    label = { Text(stringResource(R.string.save_reregion_target_dir)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = reRegionNewTitle,
                    onValueChange = { reRegionNewTitle = it.take(120) },
                    label = { Text(stringResource(R.string.save_reregion_new_title)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Surface(
                    shape = RoundedCornerShape(MdSpacing.sm),
                    color = scheme.secondaryContainer,
                    contentColor = scheme.onSecondaryContainer,
                ) {
                    Text(
                        text = stringResource(R.string.save_reregion_dlc_warn),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(MdSpacing.sm),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    showReRegionDialog = false
                    onReRegionSave(reRegionTargetDir, reRegionNewTitle.ifBlank { null })
                },
                enabled = reRegionTargetDir.isNotBlank(),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.save_reregion_cta))
            }
        },
        dismissButton = {
            TextButton(onClick = { showReRegionDialog = false }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SaveLibraryRowCard(
    item: SaveLibraryItemUi,
    isSelected: Boolean,
    enabled: Boolean,
    dateFormatter: DateFormat,
    loadLibraryThumbnail: suspend (SaveLibraryItemUi) -> Bitmap?,
    onToggleSelection: () -> Unit,
    onOpenSave: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var thumbnail by remember(item.sourceRootKey, item.id) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(item.sourceRootKey, item.id, item.modifiedEpochMs) {
        thumbnail = loadLibraryThumbnail(item)
    }

    val formattedDate = remember(item.modifiedEpochMs, dateFormatter) {
        if (item.modifiedEpochMs > 0L) {
            runCatching { dateFormatter.format(Date(item.modifiedEpochMs)) }.getOrNull()
        } else {
            null
        }
    }
    val metaLine = remember(item.titleId, item.regionCode, formattedDate) {
        listOfNotNull(
            item.titleId.takeIf { it.isNotBlank() },
            item.regionCode.takeIf { it.isNotBlank() },
            formattedDate?.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
    }

    Surface(
        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
        color = if (isSelected) scheme.secondaryContainer.copy(alpha = 0.55f) else CellDroidCardTokens.cardFill(),
        border = CellDroidCardTokens.cardBorder(accent = isSelected),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CellDroidCardTokens.OuterCorner))
            .clickable(enabled = enabled, onClick = onOpenSave),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = scheme.surfaceContainerHighest,
                    modifier = Modifier.size(width = 84.dp, height = 48.dp),
                ) {
                    val bmp = thumbnail
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                            Icon(
                                imageVector = Icons.Rounded.FolderOpen,
                                contentDescription = null,
                                tint = scheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = item.title.ifBlank { item.folderName },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (item.subTitle.isNotBlank()) {
                        Text(
                            text = item.subTitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (metaLine.isNotBlank()) {
                        Text(
                            text = metaLine,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Checkbox(
                    checked = isSelected,
                    onCheckedChange = { if (enabled) onToggleSelection() },
                    enabled = enabled,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                SaveNeutralBadge(
                    text = stringResource(
                        if (item.isCopyProtected) R.string.save_badge_copy_protected
                        else R.string.save_badge_copy_allowed,
                    ),
                )
                val (keyBadgeRes, keyAccent) = when (item.keyStatus) {
                    SaveLibraryKeyStatus.KEY_AVAILABLE -> R.string.save_lib_badge_key_ok to true
                    SaveLibraryKeyStatus.MISSING_KEY -> R.string.save_lib_badge_key_missing to false
                    SaveLibraryKeyStatus.UNPROTECTED -> R.string.save_lib_badge_unprotected to false
                }
                SaveNeutralBadge(
                    text = stringResource(keyBadgeRes),
                    accent = keyAccent,
                )
                val ownerLabel = formatLibraryOwnerMaskOrNull(
                    maskedAccountId = item.maskedAccountId,
                    maskedUserId = item.maskedUserId,
                ) ?: stringResource(R.string.save_lib_no_account)
                SaveNeutralBadge(text = ownerLabel)
            }
        }
    }
}

internal fun composeLibrarySummarySegments(
    savesSegment: String,
    withKeySegment: String,
    withoutKeySegment: String,
    unlockedSegment: String,
    lockedSegment: String,
): String = listOf(
    savesSegment,
    withKeySegment,
    withoutKeySegment,
    unlockedSegment,
    lockedSegment,
).joinToString(" · ")

internal fun formatLibraryCounterText(
    count: Int,
    zeroText: String,
    onePattern: String,
    otherPattern: String,
    locale: Locale = Locale.ROOT,
): String = when (count) {
    0 -> zeroText
    1 -> String.format(locale, onePattern, count)
    else -> String.format(locale, otherPattern, count)
}

internal fun formatLibraryOwnerMaskOrNull(
    maskedAccountId: String?,
    maskedUserId: String?,
): String? {
    val candidate = maskedAccountId?.trim()?.takeIf { it.isNotEmpty() }
        ?: maskedUserId?.trim()?.takeIf { it.isNotEmpty() }
        ?: return null
    if (candidate.startsWith(SaveSecretMasker.MASK_PREFIX)) {
        return candidate
    }
    return SaveSecretMasker.maskHexOrNull(candidate)
}

@Composable
internal fun SaveNeutralBadge(
    text: String,
    accent: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = CircleShape,
        color = if (accent) scheme.primaryContainer else scheme.surfaceContainerHighest,
        contentColor = if (accent) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MissingRequirementCallout(
    hint: String,
    ctaLabel: String,
    onCta: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(MdSpacing.md),
        color = scheme.secondaryContainer,
        contentColor = scheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(MdSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Text(
                text = hint,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            FilledTonalButton(
                onClick = onCta,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(ctaLabel)
            }
        }
    }
}

@Composable
internal fun platformLabel(platform: SavePlatform): String = when (platform) {
    SavePlatform.CONSOLE -> stringResource(R.string.save_platform_console)
    SavePlatform.CLASSIC_1 -> stringResource(R.string.save_platform_classic1)
    SavePlatform.CLASSIC_2 -> stringResource(R.string.save_platform_classic2)
    SavePlatform.PORTABLE -> stringResource(R.string.save_platform_portable)
}

@Composable
internal fun remoteCategoryLabel(cat: RemoteSaveCategory): String = when (cat) {
    RemoteSaveCategory.CONSOLE -> stringResource(R.string.save_platform_console)
    RemoteSaveCategory.PORTABLE -> stringResource(R.string.save_platform_portable)
    RemoteSaveCategory.PORTABLE_MINIS -> stringResource(R.string.save_platform_minis)
    RemoteSaveCategory.CLASSIC_2 -> stringResource(R.string.save_platform_classic2)
}

@Composable
internal fun saveFormatKindLabel(kind: SaveFormatKind): String = when (kind) {
    SaveFormatKind.CONSOLE_FOLDER -> stringResource(R.string.save_fmt_console_folder)
    SaveFormatKind.PORTABLE_FOLDER -> stringResource(R.string.save_fmt_portable_folder)
    SaveFormatKind.CLASSIC1_CARD -> stringResource(R.string.save_fmt_classic1_card)
    SaveFormatKind.CLASSIC1_SINGLE -> stringResource(R.string.save_fmt_classic1_single)
    SaveFormatKind.CLASSIC2_CARD -> stringResource(R.string.save_fmt_classic2_card)
    SaveFormatKind.CLASSIC2_SINGLE -> stringResource(R.string.save_fmt_classic2_single)
    SaveFormatKind.PSV_TYPE1 -> stringResource(R.string.save_fmt_psv_type1)
    SaveFormatKind.PSV_TYPE2 -> stringResource(R.string.save_fmt_psv_type2)
    SaveFormatKind.VMP_CARD -> stringResource(R.string.save_fmt_vmp_card)
    SaveFormatKind.VME_CARD -> stringResource(R.string.save_fmt_vme_card)
    SaveFormatKind.SAVE_ZIP_BACKUP -> stringResource(R.string.save_fmt_zip_backup)
    SaveFormatKind.PATCH_FILE -> stringResource(R.string.save_fmt_patch_file)
    SaveFormatKind.UNKNOWN -> stringResource(R.string.save_fmt_unknown)
}

/**
 * Formata caminhos locais (`/storage/emulated/0/...`, `/sdcard/...`, `/storage/self/primary/...`)
 * destacando sempre o nome da pasta/arquivo de save e o caminho relativo abreviado
 * (ex.: `TESTSAVE0001 · Download/...`), sem jamais ocultar o nome do save nem expor `/data/...`.
 */
internal fun formatSavePathForDisplay(rawPath: String, showLeafFirst: Boolean = true): String {
    val sanitized = SaveToolsController.sanitizeInternalStoragePaths(rawPath.trim().replace('\\', '/'))
    if (sanitized.isEmpty()) return ""
    val normalized = when {
        sanitized == "/sdcard" -> "/storage/emulated/0"
        sanitized.startsWith("/sdcard/") -> "/storage/emulated/0/" + sanitized.removePrefix("/sdcard/")
        sanitized == "/storage/self/primary" -> "/storage/emulated/0"
        sanitized.startsWith("/storage/self/primary/") ->
            "/storage/emulated/0/" + sanitized.removePrefix("/storage/self/primary/")
        else -> sanitized
    }
    val relativePart = when {
        normalized == "/storage/emulated/0" -> ""
        normalized.startsWith("/storage/emulated/0/") -> normalized.removePrefix("/storage/emulated/0/")
        normalized.startsWith("/") -> normalized.trimStart('/')
        else -> return normalized
    }.trim('/')

    if (relativePart.isEmpty()) return normalized
    val segments = relativePart.split('/').filter { it.isNotEmpty() }
    if (segments.isEmpty()) return normalized
    val leaf = segments.last()
    if (segments.size == 1) return leaf

    val parentSegments = segments.dropLast(1)
    val abbreviatedParent = when {
        parentSegments.size == 1 -> "${parentSegments[0]}/…"
        parentSegments.size == 2 -> "${parentSegments[0]}/${parentSegments[1]}"
        else -> "${parentSegments.first()}/…/${parentSegments.last()}"
    }
    return if (showLeafFirst) {
        "$leaf · $abbreviatedParent"
    } else {
        abbreviatedParent
    }
}
