package dev.celldroid.kit.ui.screens.isotools

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ManageSearch
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.celldroid.core.sfo.SfoEntry
import dev.celldroid.isokit.IsoDiffReport
import dev.celldroid.isokit.IsoPlatformHint
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.net.ConsoleFtpClient
import dev.celldroid.kit.net.ConsoleIsoFtpFolder
import dev.celldroid.kit.net.FtpUploadResult
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.isoFtpFolderLabelRes
import dev.celldroid.kit.ui.components.safeSfoKey
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import java.util.Locale

private const val DIFF_FILTER_ALL = 0
private const val DIFF_FILTER_ADDED = 1
private const val DIFF_FILTER_REMOVED = 2
private const val DIFF_FILTER_CHANGED = 3

private data class IsoDiffRowUi(
    val path: String,
    val filterKind: Int,
    val detail: String,
)

private fun formatSfoEntryValue(entry: SfoEntry): String =
    entry.stringValue ?: entry.intValue?.toString() ?: "${entry.length} B"

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun IsoOperationSummaryCard(
    outcome: IsoSummaryOutcomeUi,
    onInspect: ((File) -> Unit)? = null,
    onShare: ((File, Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val summary = outcome.summary
    val elapsedSec = String.format(Locale.US, "%.2fs", summary.elapsedMs / 1000.0)
    val deltaBytes = summary.outputBytes - summary.sourceBytes
    val deltaPrefix = if (deltaBytes >= 0L) "+" else "−"

    Surface(
        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
        color = CellDroidCardTokens.cardFill(),
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = CellDroidCardTokens.cardBorder(accent = true),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = outcome.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    if (outcome.subtitle.isNotBlank()) {
                        Text(
                            text = outcome.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(
                        R.string.iso_summary_source_line,
                        summary.sourceFiles,
                        formatByteSize(summary.sourceBytes),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(
                        R.string.iso_summary_output_line,
                        summary.outputFiles,
                        formatByteSize(summary.outputBytes),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = stringResource(
                        R.string.iso_summary_delta_elapsed,
                        "$deltaPrefix${formatByteSize(kotlin.math.abs(deltaBytes))}",
                        elapsedSec,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            val targetFile = outcome.primaryFile
            if (targetFile != null && (onInspect != null || onShare != null)) {
                Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                    if (onInspect != null && !outcome.isPkgOutput) {
                        FilledTonalButton(
                            onClick = { onInspect(targetFile) },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.ManageSearch, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.packer_inspect_result), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (onShare != null) {
                        OutlinedButton(
                            onClick = { onShare(targetFile, outcome.isPkgOutput) },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.packer_send_result), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun IsoDiffSheet(
    firstFile: File?,
    secondFile: File?,
    isComparing: Boolean,
    report: IsoDiffReport?,
    onPickFirstIso: () -> Unit,
    onPickSecondIso: () -> Unit,
    onRunCompare: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var filterKind by rememberSaveable { mutableIntStateOf(DIFF_FILTER_ALL) }

    val addedTag = stringResource(R.string.diff_added_item)
    val removedTag = stringResource(R.string.diff_removed_item)

    val allRows = remember(report, addedTag, removedTag) {
        if (report == null) {
            emptyList()
        } else {
            buildList {
                report.added.forEach { e ->
                    add(IsoDiffRowUi(e.path, DIFF_FILTER_ADDED, "$addedTag · ${formatByteSize(e.size)}"))
                }
                report.removed.forEach { e ->
                    add(IsoDiffRowUi(e.path, DIFF_FILTER_REMOVED, "$removedTag · ${formatByteSize(e.size)}"))
                }
                report.changed.forEach { c ->
                    val sign = if (c.byteDelta >= 0L) "+" else "−"
                    val delta = "$sign${formatByteSize(kotlin.math.abs(c.byteDelta))}"
                    add(
                        IsoDiffRowUi(
                            path = c.after.path,
                            filterKind = DIFF_FILTER_CHANGED,
                            detail = "${formatByteSize(c.before.size)} → ${formatByteSize(c.after.size)} ($delta)",
                        ),
                    )
                }
            }
        }
    }

    val visibleRows = remember(allRows, searchQuery, filterKind) {
        val term = searchQuery.trim()
        allRows.filter { row ->
            (filterKind == DIFF_FILTER_ALL || row.filterKind == filterKind) &&
                (term.isEmpty() || row.path.contains(term, ignoreCase = true))
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(
                start = MdSpacing.md,
                top = MdSpacing.xs,
                end = MdSpacing.md,
                bottom = MdSpacing.xl,
            ),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            item(key = "iso_diff_header") {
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
                            text = stringResource(R.string.iso_diff_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = stringResource(R.string.iso_diff_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        OutlinedButton(
                            onClick = onPickFirstIso,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = firstFile?.name ?: stringResource(R.string.iso_diff_pick_first),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        OutlinedButton(
                            onClick = onPickSecondIso,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = secondFile?.name ?: stringResource(R.string.iso_diff_pick_second),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        Button(
                            onClick = onRunCompare,
                            enabled = firstFile != null && secondFile != null && !isComparing,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.iso_diff_compare_cta))
                        }
                    }
                }
            }

            if (isComparing) {
                item(key = "iso_diff_progress") {
                    ExpressiveWavyProgress(progress = null, modifier = Modifier.fillMaxWidth())
                }
            }

            if (report != null) {
                item(key = "iso_diff_summary") {
                    val sign = if (report.byteDelta >= 0L) "+" else "−"
                    val contentSign = if (report.contentByteDelta >= 0L) "+" else "−"
                    Surface(
                        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                        color = CellDroidCardTokens.cardFill(),
                        border = CellDroidCardTokens.cardBorder(accent = true),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(MdSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.iso_diff_delta_line,
                                    "$sign${formatByteSize(kotlin.math.abs(report.byteDelta))}",
                                    "$contentSign${formatByteSize(kotlin.math.abs(report.contentByteDelta))}",
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = stringResource(R.string.diff_unchanged, report.unchanged.size),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (report.sfoDiffs.isNotEmpty()) {
                    item(key = "iso_diff_sfo_header") {
                        Text(
                            text = stringResource(R.string.param_sfo),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    items(
                        items = report.sfoDiffs,
                        key = { "sfo:${it.key}" },
                    ) { sfoDiff ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = CellDroidCardTokens.cardFill(),
                            border = CellDroidCardTokens.cardBorder(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = safeSfoKey(sfoDiff.key),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                val beforeVal = sfoDiff.before?.let(::formatSfoEntryValue) ?: "—"
                                val afterVal = sfoDiff.after?.let(::formatSfoEntryValue) ?: "—"
                                Text("$beforeVal → $afterVal", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }

                item(key = "iso_diff_filters") {
                    Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                        Text(
                            text = stringResource(R.string.diff_count, visibleRows.size),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                            label = { Text(stringResource(R.string.diff_search)) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            FilterChip(
                                selected = filterKind == DIFF_FILTER_ALL,
                                onClick = { filterKind = DIFF_FILTER_ALL },
                                label = { Text(stringResource(R.string.filter_all)) },
                            )
                            FilterChip(
                                selected = filterKind == DIFF_FILTER_ADDED,
                                onClick = { filterKind = DIFF_FILTER_ADDED },
                                label = { Text("${stringResource(R.string.diff_added)} (${report.added.size})") },
                            )
                            FilterChip(
                                selected = filterKind == DIFF_FILTER_REMOVED,
                                onClick = { filterKind = DIFF_FILTER_REMOVED },
                                label = { Text("${stringResource(R.string.diff_removed)} (${report.removed.size})") },
                            )
                            FilterChip(
                                selected = filterKind == DIFF_FILTER_CHANGED,
                                onClick = { filterKind = DIFF_FILTER_CHANGED },
                                label = { Text("${stringResource(R.string.diff_changed)} (${report.changed.size})") },
                            )
                        }
                    }
                }

                items(
                    items = visibleRows,
                    key = { "${it.filterKind}:${it.path}" },
                ) { row ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = CellDroidCardTokens.cardFill(),
                        border = CellDroidCardTokens.cardBorder(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = row.path,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            )
                            Text(
                                text = row.detail,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun IsoFtpUploadSheet(
    targetFile: File?,
    platformHint: IsoPlatformHint,
    consoleState: ConsoleConnectionState,
    isUploading: Boolean,
    lastResult: FtpUploadResult?,
    onConnectConsole: () -> Unit,
    onUpload: (folder: ConsoleIsoFtpFolder, includeSidecars: Boolean, port: Int, user: String, pass: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scrollState = rememberScrollState()
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    var selectedFolder by rememberSaveable(platformHint) {
        mutableStateOf(IsoToolsController.defaultFtpFolderForHint(platformHint))
    }
    var includeWmtmpSidecars by rememberSaveable { mutableStateOf(true) }
    var showCredentials by rememberSaveable { mutableStateOf(false) }
    var portText by rememberSaveable { mutableStateOf(ConsoleFtpClient.DEFAULT_FTP_PORT.toString()) }
    var username by rememberSaveable { mutableStateOf(ConsoleFtpClient.DEFAULT_ANONYMOUS_USER) }
    var password by remember { mutableStateOf(ConsoleFtpClient.DEFAULT_ANONYMOUS_PASS) }

    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { password = "" }
    }
    val dismiss = {
        password = ""
        onDismiss()
    }

    val connected = consoleState as? ConsoleConnectionState.Connected
    val parsedPort = portText.toIntOrNull()?.takeIf { it in 1..65535 }

    ModalBottomSheet(
        onDismissRequest = dismiss,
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
                text = stringResource(R.string.iso_ftp_sheet_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )

            if (targetFile != null) {
                Text(
                    text = targetFile.name,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Surface(
                shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                color = CellDroidCardTokens.cardFill(),
                border = CellDroidCardTokens.cardBorder(accent = connected != null),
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
                        Icon(
                            imageVector = Icons.Rounded.Router,
                            contentDescription = null,
                            tint = if (connected != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (connected != null) {
                                    "${connected.name.ifBlank { connected.host }} (${connected.host})"
                                } else {
                                    stringResource(R.string.iso_ftp_not_connected)
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (connected?.freeHddText != null) {
                                Text(
                                    text = connected.freeHddText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (connected == null) {
                        FilledTonalButton(
                            onClick = {
                                dismiss()
                                onConnectConsole()
                            },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.iso_ftp_connect_cta))
                        }
                    }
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
                    Text(
                        text = stringResource(R.string.iso_ftp_dest_label),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        ConsoleIsoFtpFolder.entries.forEach { folder ->
                            FilterChip(
                                selected = selectedFolder == folder,
                                onClick = { selectedFolder = folder },
                                label = { Text(stringResource(isoFtpFolderLabelRes(folder))) },
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.iso_ftp_sidecars_toggle),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = ConsoleIsoFtpFolder.WMTMP_DIR,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = includeWmtmpSidecars,
                            onCheckedChange = { includeWmtmpSidecars = it },
                        )
                    }

                    TextButton(
                        onClick = { showCredentials = !showCredentials },
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = if (showCredentials) {
                                "${stringResource(R.string.pkg_advanced_options)} ▲"
                            } else {
                                "${stringResource(R.string.pkg_advanced_options)} ▼"
                            },
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }

                    AnimatedVisibility(
                        visible = showCredentials,
                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                            OutlinedTextField(
                                value = portText,
                                onValueChange = { raw -> portText = raw.filter { it.isDigit() } },
                                label = { Text(stringResource(R.string.iso_ftp_port_label)) },
                                isError = parsedPort == null,
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = username,
                                onValueChange = { username = it },
                                label = { Text(stringResource(R.string.iso_ftp_user_label)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = password,
                                onValueChange = { password = it },
                                label = { Text(stringResource(R.string.iso_ftp_pass_label)) },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            if (isUploading) {
                ExpressiveWavyProgress(progress = null, modifier = Modifier.fillMaxWidth())
            }

            if (lastResult != null) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(
                            R.string.iso_msg_ftp_uploaded,
                            lastResult.uploadedFiles.size,
                            lastResult.remoteDir,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(MdSpacing.md),
                    )
                }
            }

            Button(
                onClick = {
                    if (parsedPort != null) {
                        onUpload(selectedFolder, includeWmtmpSidecars, parsedPort, username, password)
                    }
                },
                enabled = connected != null && targetFile != null && !isUploading && parsedPort != null,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = MdSpacing.minTouchTarget),
            ) {
                Icon(Icons.Rounded.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.iso_ftp_start_upload))
            }
        }
    }
}
