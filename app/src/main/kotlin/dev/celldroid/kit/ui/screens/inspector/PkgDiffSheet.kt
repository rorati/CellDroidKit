package dev.celldroid.kit.ui.screens.inspector

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.celldroid.core.service.PkgDiff
import dev.celldroid.core.service.PkgDiffReport
import dev.celldroid.core.service.PkgFieldChange
import dev.celldroid.kit.R
import dev.celldroid.kit.ui.components.safeSfoKey
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import java.io.File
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun PkgDiffSheet(first: File, second: File, report: PkgDiffReport?, onDismiss: () -> Unit) {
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
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            item {
                Text(stringResource(R.string.diff_title), style = MaterialTheme.typography.titleLarge)
                Text("${first.name} → ${second.name}")
                Text(stringResource(R.string.diff_description), style = MaterialTheme.typography.bodySmall)
            }
            if (report == null || changes == null) {
                item { ExpressiveWavyProgress(progress = null, modifier = Modifier.fillMaxWidth()) }
                return@LazyColumn
            }
            item(key = "header_title", contentType = "section_header") { Text(stringResource(R.string.diff_header), style = MaterialTheme.typography.titleMedium) }
            if (report.headerChanges.isEmpty()) item(key = "header_empty", contentType = "empty") { Text(stringResource(R.string.diff_no_changes)) }
            items(
                items = report.headerChanges,
                key = { "hdr:${it.field}" },
                contentType = { "field_change" },
            ) { FieldChange(it) }
            item(key = "sfo_title", contentType = "section_header") { Text(stringResource(R.string.param_sfo), style = MaterialTheme.typography.titleMedium) }
            val sfo = report.sfoChanges
            if (sfo.isEmpty) item(key = "sfo_empty", contentType = "empty") { Text(stringResource(R.string.diff_none_found)) }
            items(
                items = sfoAddedList,
                key = { "sfo_add:${it.first}" },
                contentType = { "field_change" },
            ) { (key, value) -> FieldChange(PkgFieldChange("+ $key", "—", value)) }
            items(
                items = sfoRemovedList,
                key = { "sfo_rem:${it.first}" },
                contentType = { "field_change" },
            ) { (key, value) -> FieldChange(PkgFieldChange("− $key", value, "—")) }
            items(
                items = sfo.modified,
                key = { "sfo_mod:${it.field}" },
                contentType = { "field_change" },
            ) { FieldChange(it) }
            item(key = "items_header", contentType = "items_header") {
                Text(stringResource(R.string.diff_count, visible.size), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.diff_unchanged, report.itemChanges.unchangedCount))
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    label = { Text(stringResource(R.string.diff_search)) }, modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                    listOf(R.string.filter_all, R.string.diff_added, R.string.diff_removed, R.string.diff_changed).forEach { option ->
                        FilterChip(selected = group == option, onClick = { group = option }, label = { Text(stringResource(option)) })
                    }
                }
            }
            items(
                items = visible,
                key = { "item:${it.group}:${it.path}" },
                contentType = { "diff_item" },
            ) { row ->
                Column {
                    Text(row.path, style = MaterialTheme.typography.titleSmall)
                    Text(row.detail, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@Composable
private fun FieldChange(change: PkgFieldChange) {
    val field = when (change.field) {
        PkgDiff.FIELD_MODE -> stringResource(R.string.diff_mode)
        PkgDiff.FIELD_TOTAL_SIZE -> stringResource(R.string.diff_size_total)
        PkgDiff.FIELD_ITEM_COUNT -> stringResource(R.string.diff_items)
        else -> {
            val prefix = change.field.take(2).takeIf { it == "+ " || it == "− " }.orEmpty()
            prefix + safeSfoKey(change.field.removePrefix(prefix))
        }
    }
    Text(field, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    if (change.field == PkgDiff.FIELD_MODE) {
        Text("${modeName(change.before)} → ${modeName(change.after)}")
    } else {
        Text("${change.before} → ${change.after}")
    }
}

@Composable
private fun modeName(value: String): String = when {
    value.endsWith("(0x8000)") -> stringResource(R.string.diff_finalized)
    value.endsWith("(0x0000)") -> stringResource(R.string.diff_standard)
    else -> stringResource(R.string.diff_revision, value.substringAfterLast(' '))
}
