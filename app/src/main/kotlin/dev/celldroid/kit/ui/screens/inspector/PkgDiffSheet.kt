package dev.celldroid.kit.ui.screens.inspector

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.celldroid.core.service.PkgDiff
import dev.celldroid.core.service.PkgDiffReport
import dev.celldroid.core.service.PkgFieldChange
import dev.celldroid.kit.R
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.safeSfoKey
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class Change(val path: String, val group: Int, val detail: String)

private fun describeChanges(context: android.content.Context, report: PkgDiffReport) = buildList {
    val items = report.itemChanges
    val added = context.getString(R.string.diff_added_item)
    val removed = context.getString(R.string.diff_removed_item)
    items.added.forEach { add(Change(it, R.string.diff_added, added)) }
    items.removed.forEach { add(Change(it, R.string.diff_removed, removed)) }
    val flags = items.flagsChanged.associateBy { it.path }
    val sizes = items.sizeChanged.associateBy { it.path }
    for (path in sizes.keys + flags.keys) {
        val size = sizes[path]?.let { context.getString(R.string.diff_size, it.before, it.after) }
        val flag = flags[path]?.let { context.getString(R.string.diff_flags, it.before.toUInt().toString(16), it.after.toUInt().toString(16)) }
        add(Change(path, R.string.diff_changed, listOfNotNull(size, flag).joinToString(" · ")))
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun PkgDiffContent(
    firstLabel: String,
    secondLabel: String,
    isComparing: Boolean,
    report: PkgDiffReport?,
    onPickFirstLocal: () -> Unit,
    onPickFirstSaf: () -> Unit,
    onPickSecondLocal: () -> Unit,
    onPickSecondSaf: () -> Unit,
    onCancelCompare: () -> Unit,
    contentBottomPadding: Dp = 104.dp,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var group by remember { mutableStateOf(R.string.filter_all) }
    val changes by produceState<List<Change>?>(null, report, context) {
        if (report != null) value = withContext(Dispatchers.Default) { describeChanges(context, report) }
    }
    val visible by produceState<List<Change>>(emptyList(), changes, query, group) {
        val list = changes ?: return@produceState
        val term = query.trim()
        value = if (list.size > 400 && term.isNotEmpty()) {
            withContext(Dispatchers.Default) {
                list.filter { (group == R.string.filter_all || it.group == group) && it.path.contains(term, ignoreCase = true) }
            }
        } else {
            list.filter { (group == R.string.filter_all || it.group == group) && (term.isEmpty() || it.path.contains(term, ignoreCase = true)) }
        }
    }
    val sfoAddedList = remember(report) { report?.sfoChanges?.added?.toList().orEmpty() }
    val sfoRemovedList = remember(report) { report?.sfoChanges?.removed?.toList().orEmpty() }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = MdSpacing.md,
            top = MdSpacing.xs,
            end = MdSpacing.md,
            bottom = contentBottomPadding,
        ),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
    ) {
        item(key = "diff_hdr") {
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
                    Text(stringResource(R.string.diff_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(stringResource(R.string.diff_description), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.pick_first), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        if (firstLabel.isNotBlank()) {
                            Text(firstLabel, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                            OutlinedButton(
                                onClick = onPickFirstLocal,
                                shapes = ButtonDefaults.shapes(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.action_pick_file), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            OutlinedButton(
                                onClick = onPickFirstSaf,
                                shapes = ButtonDefaults.shapes(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.storage_pick_system_short), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.pick_second), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        if (secondLabel.isNotBlank()) {
                            Text(secondLabel, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                            OutlinedButton(
                                onClick = onPickSecondLocal,
                                shapes = ButtonDefaults.shapes(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.action_pick_file), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            OutlinedButton(
                                onClick = onPickSecondSaf,
                                shapes = ButtonDefaults.shapes(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.storage_pick_system_short), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }

                    if (firstLabel.isNotBlank() && secondLabel.isNotBlank()) {
                        Text("${firstLabel} → ${secondLabel}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        if (isComparing || (report != null && changes == null)) {
            item(key = "diff_loading") {
                Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                    ExpressiveWavyProgress(progress = null, modifier = Modifier.fillMaxWidth())
                    OutlinedButton(
                        onClick = onCancelCompare,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            }
            return@LazyColumn
        }
        if (report == null) return@LazyColumn
        item(key = "header_title", contentType = "section_header") {
            Text(stringResource(R.string.diff_header), style = MaterialTheme.typography.titleMedium)
        }
        if (report.headerChanges.isEmpty()) {
            item(key = "header_empty", contentType = "empty") {
                Text(stringResource(R.string.diff_no_changes), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        items(
            items = report.headerChanges,
            key = { "hdr:${it.field}" },
            contentType = { "field_change" },
        ) { FieldChangeCard(it) }
        item(key = "sfo_title", contentType = "section_header") {
            Text(stringResource(R.string.param_sfo), style = MaterialTheme.typography.titleMedium)
        }
        val sfo = report.sfoChanges
        if (sfo.isEmpty) {
            item(key = "sfo_empty", contentType = "empty") {
                Text(stringResource(R.string.diff_none_found), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        items(
            items = sfoAddedList,
            key = { "sfo_add:${it.first}" },
            contentType = { "field_change" },
        ) { (key, value) -> FieldChangeCard(PkgFieldChange("+ $key", "—", value)) }
        items(
            items = sfoRemovedList,
            key = { "sfo_rem:${it.first}" },
            contentType = { "field_change" },
        ) { (key, value) -> FieldChangeCard(PkgFieldChange("− $key", value, "—")) }
        items(
            items = sfo.modified,
            key = { "sfo_mod:${it.field}" },
            contentType = { "field_change" },
        ) { FieldChangeCard(it) }
        item(key = "items_header", contentType = "items_header") {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                Text(stringResource(R.string.diff_count, visible.size), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.diff_unchanged, report.itemChanges.unchangedCount), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.diff_search)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                    listOf(R.string.filter_all, R.string.diff_added, R.string.diff_removed, R.string.diff_changed).forEach { option ->
                        FilterChip(selected = group == option, onClick = { group = option }, label = { Text(stringResource(option)) })
                    }
                }
            }
        }
        items(
            items = visible,
            key = { "item:${it.group}:${it.path}" },
            contentType = { "diff_item" },
        ) { row ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = CellDroidCardTokens.cardFill(),
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = CellDroidCardTokens.cardBorder(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(row.path, style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace))
                    Text(row.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@Composable
private fun FieldChangeCard(change: PkgFieldChange) {
    val field = when (change.field) {
        PkgDiff.FIELD_MODE -> stringResource(R.string.diff_mode)
        PkgDiff.FIELD_TOTAL_SIZE -> stringResource(R.string.diff_size_total)
        PkgDiff.FIELD_ITEM_COUNT -> stringResource(R.string.diff_items)
        else -> {
            val prefix = change.field.take(2).takeIf { it == "+ " || it == "− " }.orEmpty()
            prefix + safeSfoKey(change.field.removePrefix(prefix))
        }
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = CellDroidCardTokens.cardFill(),
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = CellDroidCardTokens.cardBorder(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(field, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            val summary = if (change.field == PkgDiff.FIELD_MODE) {
                "${modeName(change.before)} → ${modeName(change.after)}"
            } else {
                "${change.before} → ${change.after}"
            }
            Text(summary, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun modeName(value: String): String = when {
    value.endsWith("(0x8000)") -> stringResource(R.string.diff_finalized)
    value.endsWith("(0x0000)") -> stringResource(R.string.diff_standard)
    else -> stringResource(R.string.diff_revision, value.substringAfterLast(' '))
}
