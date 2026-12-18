package dev.celldroid.kit.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TonalToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import dev.celldroid.core.service.PkgVirtualEntry
import dev.celldroid.kit.R
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.expressiveContentSize
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class PatchDraft(
    val source: File,
    val replacement: PkgVirtualEntry? = null,
    val removals: Set<String> = emptySet(),
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun PatchDialog(
    draft: PatchDraft,
    outputDir: String,
    onDismiss: () -> Unit,
    onApply: (File, List<PkgVirtualEntry>) -> Unit,
) {
    val replacement = draft.replacement
    var target by rememberSaveable(draft) { mutableStateOf(replacement?.path.orEmpty()) }
    val suffix = stringResource(R.string.default_edited)
    var name by rememberSaveable(draft) { mutableStateOf(stripSplitOrPkgSuffix(draft.source.name) + suffix) }
    val validName = name.trim().endsWith(".pkg", true) && name.trim().length > 4 && '/' !in name && '\\' !in name
    val validPath = replacement == null || runCatching {
        PkgVirtualEntry.normalizePath(target) == target.trim()
    }.getOrDefault(false)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.patch_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                Text(stringResource(R.string.patch_source, draft.source.name))
                when (replacement) {
                    is PkgVirtualEntry.FromFile -> {
                        Text(stringResource(R.string.patch_local, replacement.file.name))
                        OutlinedTextField(
                            value = target, onValueChange = { target = it },
                            label = { Text(stringResource(R.string.patch_path)) }, singleLine = true,
                            isError = !validPath,
                            supportingText = { Text(stringResource(R.string.patch_hint)) },
                        )
                    }
                    is PkgVirtualEntry.FromBytes -> Text(stringResource(R.string.patch_replace, replacement.path))
                    else -> {
                        Text(stringResource(R.string.patch_remove, draft.removals.size))
                        draft.removals.take(5).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                        if (draft.removals.size > 5) Text(stringResource(R.string.patch_more, draft.removals.size - 5))
                    }
                }
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, isError = !validName, singleLine = true,
                    label = { Text(stringResource(R.string.patch_name)) },
                )
                Text(stringResource(R.string.patch_destination, outputDir), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val entry = if (replacement is PkgVirtualEntry.FromFile) replacement.copy(path = target.trim()) else replacement
                    onApply(File(outputDir, name.trim()), listOfNotNull(entry))
                },
                enabled = validName && validPath && outputDir.isNotBlank(),
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.patch_generate)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BatchDialog(
    source: File,
    output: File?,
    mode: PkgOutputMode?,
    onModeChange: (PkgOutputMode?) -> Unit,
    onPickOutput: () -> Unit,
    onDismiss: () -> Unit,
    onRun: () -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val isSamePhysicalDir by produceState(initialValue = false, source, output) {
        value = if (output == null) {
            false
        } else {
            withContext(Dispatchers.IO) {
                runCatching { source.canonicalFile == output.canonicalFile }
                    .getOrDefault(source.absoluteFile == output.absoluteFile)
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.batch_title)) },
        text = {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .expressiveContentSize(),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                Text(stringResource(R.string.batch_scope))
                Text(source.absolutePath, style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                    TonalToggleButton(
                        checked = mode == null, onCheckedChange = { onModeChange(null) },
                        shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(), modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.action_verify), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    TonalToggleButton(
                        checked = mode != null, onCheckedChange = { onModeChange(mode ?: PkgOutputMode.FINALIZED_HAN) },
                        shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(), modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.action_convert), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
                AnimatedVisibility(
                    visible = mode != null,
                    enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                    exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                        Text(stringResource(R.string.batch_mode))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                            PkgOutputMode.entries.forEachIndexed { i, option ->
                                TonalToggleButton(
                                    checked = mode == option, onCheckedChange = { onModeChange(option) },
                                    shapes = if (i == 0) ButtonGroupDefaults.connectedLeadingButtonShapes()
                                    else ButtonGroupDefaults.connectedTrailingButtonShapes(),
                                    modifier = Modifier.weight(1f),
                                ) { Text(stringResource(option.labelRes)) }
                            }
                        }
                        Text(stringResource(R.string.batch_warning))
                        OutlinedButton(onClick = onPickOutput, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.output_folder)) }
                        if (output != null) Text(output.absolutePath, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onRun, enabled = mode == null || (output != null && !isSamePhysicalDir),
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.batch_start)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
