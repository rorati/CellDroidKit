package dev.celldroid.kit.ui.modules

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CompareArrows
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AddComment
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.ImageSearch
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.ZoomIn
import androidx.compose.material.icons.rounded.ZoomOut
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TonalToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.widthIn
import dev.celldroid.api.AuditCheckItem
import dev.celldroid.api.DiffSlotEntry
import dev.celldroid.api.ParamSlotRow
import dev.celldroid.api.TreeSlotItem
import dev.celldroid.api.UiAction
import dev.celldroid.api.UiNode
import dev.celldroid.api.UiSeverity
import dev.celldroid.kit.R
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioExpressiveShapes
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.PkgStudioShapes
import dev.celldroid.kit.ui.theme.expressiveContentSize
import dev.celldroid.kit.ui.theme.expressiveItemModifier
import dev.celldroid.kit.ui.theme.expressivePressScale
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_MEDIA_BASE64_CHARS = 16 * 1024 * 1024
private const val MAX_DECODED_IMAGE_DIMENSION = 2048

internal data class SeverityPalette(
    val containerColor: Color,
    val onContainerColor: Color,
    val accentColor: Color,
    val icon: ImageVector,
)

@Composable
internal fun rememberSeverityPalette(severity: UiSeverity): SeverityPalette {
    val scheme = MaterialTheme.colorScheme
    return when (severity) {
        UiSeverity.INFO -> SeverityPalette(
            containerColor = scheme.secondaryContainer,
            onContainerColor = scheme.onSecondaryContainer,
            accentColor = scheme.secondary,
            icon = Icons.Rounded.Info,
        )
        UiSeverity.SUCCESS -> SeverityPalette(
            containerColor = scheme.primaryContainer,
            onContainerColor = scheme.onPrimaryContainer,
            accentColor = scheme.primary,
            icon = Icons.Rounded.CheckCircle,
        )
        UiSeverity.WARNING -> SeverityPalette(
            containerColor = scheme.tertiaryContainer,
            onContainerColor = scheme.onTertiaryContainer,
            accentColor = scheme.tertiary,
            icon = Icons.Rounded.WarningAmber,
        )
        UiSeverity.ERROR -> SeverityPalette(
            containerColor = scheme.errorContainer,
            onContainerColor = scheme.onErrorContainer,
            accentColor = scheme.error,
            icon = Icons.Rounded.ErrorOutline,
        )
    }
}

internal fun resolveModuleIcon(iconName: String?): ImageVector {
    val normalized = iconName?.trim()?.lowercase(Locale.ROOT).orEmpty()
    return when (normalized) {
        "tune", "settings", "params", "sfo", "sliders" -> Icons.Rounded.Tune
        "album", "disc", "iso_tools" -> Icons.Rounded.Album
        "inventory_2" -> Icons.Rounded.Inventory2
        "archive", "pkg", "package", "zip", "bundle" -> Icons.Rounded.Archive
        "folder" -> Icons.Rounded.Folder
        "folder_open", "open" -> Icons.Rounded.FolderOpen
        "file", "insert_drive_file", "document" -> Icons.AutoMirrored.Rounded.InsertDriveFile
        "description", "text", "notes" -> Icons.Rounded.Description
        "image", "photo", "media", "canvas", "wallpaper" -> Icons.Rounded.Image
        "memory", "binary", "chip", "cpu", "elf" -> Icons.Rounded.Memory
        "storage", "disk", "hdd", "usb", "drive" -> Icons.Rounded.Storage
        "verified", "verified_user", "shield", "security" -> Icons.Rounded.VerifiedUser
        "fingerprint", "hash", "key", "signature" -> Icons.Rounded.Fingerprint
        "science", "diagnostic", "lab", "experiment" -> Icons.Rounded.Science
        "language", "locale", "translate" -> Icons.Rounded.Language
        "link", "uri", "url" -> Icons.Rounded.Link
        "pause", "pause_circle" -> Icons.Rounded.Pause
        "image_search", "preview" -> Icons.Rounded.ImageSearch
        "add_comment", "comment", "note_add" -> Icons.Rounded.AddComment
        "delete_sweep", "clear_all", "sweep" -> Icons.Rounded.DeleteSweep
        "play", "play_arrow", "run", "start" -> Icons.Rounded.PlayArrow
        "stop" -> Icons.Rounded.Stop
        "refresh", "sync" -> Icons.Rounded.Refresh
        "autorenew" -> Icons.Rounded.Autorenew
        "search", "inspect", "find" -> Icons.Rounded.Search
        "save", "save_alt", "download", "export" -> Icons.Rounded.SaveAlt
        "share", "send" -> Icons.Rounded.Share
        "delete", "remove", "clear", "trash" -> Icons.Rounded.Delete
        "build", "tools", "wrench" -> Icons.Rounded.Build
        "autofix", "auto_fix_high", "fix" -> Icons.Rounded.AutoFixHigh
        "edit", "edit_note" -> Icons.Rounded.EditNote
        "terminal", "console", "code", "log" -> Icons.Rounded.Terminal
        "inbox", "empty" -> Icons.Rounded.Inbox
        "compare", "compare_arrows", "diff" -> Icons.AutoMirrored.Rounded.CompareArrows
        "check", "check_circle", "ok", "success" -> Icons.Rounded.CheckCircle
        "warning", "warning_amber", "alert" -> Icons.Rounded.WarningAmber
        "error", "error_outline" -> Icons.Rounded.ErrorOutline
        "info" -> Icons.Rounded.Info
        else -> Icons.Rounded.Extension
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ModuleUiActionButton(
    action: UiAction,
    onAction: (String, Map<String, String>) -> Unit,
    primary: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val scaledModifier = modifier.expressivePressScale(
        interactionSource = interactionSource,
        enabled = action.enabled,
    )
    val icon = action.iconName?.takeIf { it.isNotBlank() }?.let(::resolveModuleIcon)
    val scheme = MaterialTheme.colorScheme

    when {
        action.destructive -> {
            OutlinedButton(
                onClick = { onAction(action.id, action.payload) },
                enabled = action.enabled,
                shapes = ButtonDefaults.shapes(),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
                interactionSource = interactionSource,
                modifier = scaledModifier,
            ) {
                if (icon != null) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(MdSpacing.xs))
                }
                Text(action.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        primary -> {
            Button(
                onClick = { onAction(action.id, action.payload) },
                enabled = action.enabled,
                shapes = ButtonDefaults.shapes(),
                interactionSource = interactionSource,
                modifier = scaledModifier,
            ) {
                if (icon != null) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(MdSpacing.xs))
                }
                Text(action.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        else -> {
            FilledTonalButton(
                onClick = { onAction(action.id, action.payload) },
                enabled = action.enabled,
                shapes = ButtonDefaults.shapes(),
                interactionSource = interactionSource,
                modifier = scaledModifier,
            ) {
                if (icon != null) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(MdSpacing.xs))
                }
                Text(action.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

// ------------------------------------------------------------------ 1. VirtualTreeViewerSlot

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ExpressiveVirtualTreeViewer(
    slot: UiNode.VirtualTreeViewerSlot,
    onAction: (String, Map<String, String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    var query by rememberSaveable(slot.id, slot.searchQuery) { mutableStateOf(slot.searchQuery) }
    var selectedPaths by remember(slot.id, slot.selectedPaths) { mutableStateOf(slot.selectedPaths) }

    val filteredItems by produceState(
        initialValue = slot.items,
        key1 = slot.items,
        key2 = query,
    ) {
        val term = query.trim()
        value = if (term.isEmpty()) {
            slot.items
        } else if (slot.items.size > 400) {
            withContext(Dispatchers.Default) {
                slot.items.filter { item -> matchesTreeQuery(item, term) }
            }
        } else {
            slot.items.filter { item -> matchesTreeQuery(item, term) }
        }
    }

    fun emitTreeAction(targetPath: String, nextSelected: Set<String>, nextQuery: String = query) {
        onAction(
            slot.actionId,
            mapOf(
                "query" to nextQuery,
                "path" to targetPath,
                "selected" to nextSelected.joinToString(","),
            ),
        )
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .expressiveContentSize(),
        shape = PkgStudioShapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                ExpressiveIconContainer(
                    icon = Icons.Rounded.FolderOpen,
                    containerSize = 40.dp,
                    iconSize = 20.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(slot.title, style = MaterialTheme.typography.titleMedium)
                    val totalSummary = if (slot.items.size == 1) {
                        stringResource(R.string.rich_tree_count_one_total, filteredItems.size, slot.items.size)
                    } else {
                        stringResource(R.string.rich_tree_count_many_total, filteredItems.size, slot.items.size)
                    }
                    val selectedSummary = if (selectedPaths.isNotEmpty()) {
                        if (selectedPaths.size == 1) {
                            stringResource(R.string.rich_tree_selected_one, selectedPaths.size)
                        } else {
                            stringResource(R.string.rich_tree_selected_many, selectedPaths.size)
                        }
                    } else {
                        null
                    }
                    val summaryText = if (selectedSummary != null) {
                        "$totalSummary · $selectedSummary"
                    } else {
                        totalSummary
                    }
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            OutlinedTextField(
                value = query,
                onValueChange = { next ->
                    query = next
                    emitTreeAction(targetPath = "", nextSelected = selectedPaths, nextQuery = next)
                },
                singleLine = true,
                label = { Text(stringResource(R.string.rich_tree_filter_label)) },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        IconButton(
                            onClick = {
                                query = ""
                                emitTreeAction(targetPath = "", nextSelected = selectedPaths, nextQuery = "")
                            },
                        ) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.rich_tree_clear_filter),
                            )
                        }
                    }
                } else {
                    null
                },
                modifier = Modifier.fillMaxWidth(),
            )

            if (slot.multiSelect && slot.items.isNotEmpty()) {
                val allVisibleSelected = remember(filteredItems, selectedPaths) {
                    filteredItems.isNotEmpty() && filteredItems.all { it.path in selectedPaths }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                ) {
                    TonalToggleButton(
                        checked = allVisibleSelected,
                        onCheckedChange = {
                            val visibleSet = filteredItems.mapTo(LinkedHashSet(filteredItems.size)) { it.path }
                            val updated = if (allVisibleSelected) {
                                selectedPaths - visibleSet
                            } else {
                                selectedPaths + visibleSet
                            }
                            selectedPaths = updated
                            emitTreeAction(targetPath = "*", nextSelected = updated)
                        },
                        enabled = filteredItems.isNotEmpty(),
                        shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1.35f),
                    ) {
                        Icon(Icons.Rounded.DoneAll, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(MdSpacing.xs))
                        Text(
                            text = stringResource(R.string.rich_tree_select_visible),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TonalToggleButton(
                        checked = false,
                        onCheckedChange = {
                            if (selectedPaths.isNotEmpty()) {
                                selectedPaths = emptySet()
                                emitTreeAction(targetPath = "", nextSelected = emptySet())
                            }
                        },
                        enabled = selectedPaths.isNotEmpty(),
                        shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        modifier = Modifier.weight(0.85f),
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(MdSpacing.xs))
                        Text(
                            text = stringResource(R.string.rich_tree_clear),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (filteredItems.isEmpty()) {
                Surface(
                    shape = PkgStudioShapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (slot.items.isEmpty()) {
                            stringResource(R.string.rich_tree_empty)
                        } else {
                            stringResource(R.string.rich_tree_no_matches)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(MdSpacing.md),
                    )
                }
            } else {
                Surface(
                    shape = PkgStudioShapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 140.dp, max = 400.dp),
                        contentPadding = PaddingValues(vertical = MdSpacing.xs),
                    ) {
                        items(
                            items = filteredItems,
                            key = { it.path },
                            contentType = { if (it.isDirectory) "dir" else "file" },
                        ) { item ->
                            val isSelected = item.path in selectedPaths
                            TreeSlotRow(
                                item = item,
                                selected = isSelected,
                                showCheckbox = slot.multiSelect,
                                onToggle = {
                                    val updated = if (slot.multiSelect) {
                                        if (isSelected) selectedPaths - item.path else selectedPaths + item.path
                                    } else {
                                        if (isSelected) emptySet() else setOf(item.path)
                                    }
                                    selectedPaths = updated
                                    emitTreeAction(targetPath = item.path, nextSelected = updated)
                                },
                                modifier = expressiveItemModifier(),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun matchesTreeQuery(item: TreeSlotItem, term: String): Boolean =
    item.path.contains(term, ignoreCase = true) ||
        item.name.contains(term, ignoreCase = true) ||
        (item.meta?.contains(term, ignoreCase = true) == true)

@Composable
private fun TreeSlotRow(
    item: TreeSlotItem,
    selected: Boolean,
    showCheckbox: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val rowBg = if (selected) scheme.secondaryContainer.copy(alpha = 0.55f) else Color.Transparent
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(rowBg)
            .clickable(onClick = onToggle)
            .padding(horizontal = MdSpacing.sm, vertical = MdSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
    ) {
        if (showCheckbox) {
            Checkbox(
                checked = selected,
                onCheckedChange = { onToggle() },
            )
        }
        Icon(
            imageVector = if (item.isDirectory) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile,
            contentDescription = null,
            tint = if (item.isDirectory) scheme.primary else scheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.name.ifBlank { item.path },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.path != item.name && item.path.isNotBlank()) {
                Text(
                    text = item.path,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Column(modifier = Modifier.widthIn(max = 108.dp), horizontalAlignment = Alignment.End) {
            if (!item.isDirectory) {
                Text(
                    text = formatByteSize(item.sizeBytes),
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.primary,
                )
            }
            if (!item.meta.isNullOrBlank()) {
                Text(
                    text = item.meta.orEmpty(),
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

// ------------------------------------------------------------------ 2. ParamTableEditorSlot

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun ExpressiveParamTableEditor(
    slot: UiNode.ParamTableEditorSlot,
    onAction: (String, Map<String, String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    var guidedMode by remember(slot.id, slot.guidedMode) { mutableStateOf(slot.guidedMode) }
    var chipSelections by remember(slot.id, slot.bitflagChips) {
        mutableStateOf(slot.bitflagChips.associate { it.id to it.selected })
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .expressiveContentSize(),
        shape = PkgStudioShapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                ExpressiveIconContainer(
                    icon = Icons.Rounded.Tune,
                    containerSize = 40.dp,
                    iconSize = 20.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(slot.title, style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = if (slot.rows.size == 1) {
                            stringResource(R.string.rich_params_count_one, slot.rows.size)
                        } else {
                            stringResource(R.string.rich_params_count_many, slot.rows.size)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
            ) {
                TonalToggleButton(
                    checked = guidedMode,
                    onCheckedChange = { checked ->
                        if (checked && !guidedMode) {
                            guidedMode = true
                            onAction(slot.actionId, mapOf("op" to "mode", "guidedMode" to "true"))
                        }
                    },
                    shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.rich_params_guided), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                TonalToggleButton(
                    checked = !guidedMode,
                    onCheckedChange = { checked ->
                        if (checked && guidedMode) {
                            guidedMode = false
                            onAction(slot.actionId, mapOf("op" to "mode", "guidedMode" to "false"))
                        }
                    },
                    shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.rich_params_table), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }

            if (slot.bitflagChips.isNotEmpty()) {
                val combinedMask = remember(slot.bitflagChips, chipSelections) {
                    slot.bitflagChips.fold(0) { acc, chip ->
                        if (chipSelections[chip.id] == true) acc or chip.bitMask else acc
                    }
                }
                Surface(
                    shape = PkgStudioShapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.rich_params_bitflags),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = String.format(Locale.ROOT, "0x%08X", combinedMask),
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            slot.bitflagChips.forEach { chip ->
                                val isSelected = chipSelections[chip.id] ?: chip.selected
                                FilterChip(
                                    selected = isSelected,
                                    onClick = {
                                        val nextSelected = !isSelected
                                        val nextMap = chipSelections + (chip.id to nextSelected)
                                        chipSelections = nextMap
                                        val nextMask = slot.bitflagChips.fold(0) { acc, item ->
                                            if (nextMap[item.id] == true) acc or item.bitMask else acc
                                        }
                                        onAction(
                                            slot.actionId,
                                            mapOf(
                                                "op" to "bitflag",
                                                "chipId" to chip.id,
                                                "bitMask" to chip.bitMask.toString(),
                                                "selected" to nextSelected.toString(),
                                                "combinedMask" to nextMask.toString(),
                                            ),
                                        )
                                    },
                                    label = { Text(chip.label) },
                                )
                            }
                        }
                    }
                }
            }

            AnimatedContent(
                targetState = guidedMode,
                transitionSpec = { PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme) },
                label = "paramEditorModeSwap",
            ) { isGuided ->
                Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                    if (slot.rows.isEmpty()) {
                        Text(
                            text = stringResource(R.string.rich_params_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (isGuided) {
                        slot.rows.forEach { row ->
                            GuidedParamRowEditor(
                                slotId = slot.id,
                                row = row,
                                onValueEdited = { nextVal ->
                                    onAction(
                                        slot.actionId,
                                        mapOf(
                                            "op" to "edit",
                                            "key" to row.key,
                                            "value" to nextVal,
                                            "valueType" to row.valueType,
                                        ),
                                    )
                                },
                            )
                        }
                    } else {
                        Surface(
                            shape = PkgStudioShapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(MdSpacing.sm),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = MdSpacing.xs, vertical = MdSpacing.xs),
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    Text(
                                        text = stringResource(R.string.rich_params_col_key),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.weight(0.42f),
                                    )
                                    Text(
                                        text = stringResource(R.string.rich_params_col_value),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.weight(0.58f),
                                    )
                                }
                                slot.rows.forEachIndexed { idx, row ->
                                    if (idx > 0) {
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                    }
                                    TableParamRowEditor(
                                        slotId = slot.id,
                                        row = row,
                                        onValueEdited = { nextVal ->
                                            onAction(
                                                slot.actionId,
                                                mapOf(
                                                    "op" to "edit",
                                                    "key" to row.key,
                                                    "value" to nextVal,
                                                    "valueType" to row.valueType,
                                                ),
                                            )
                                        },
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

@Composable
private fun GuidedParamRowEditor(
    slotId: String,
    row: ParamSlotRow,
    onValueEdited: (String) -> Unit,
) {
    var text by remember(slotId, row.key, row.value) { mutableStateOf(row.value) }
    val hasError = !row.validationError.isNullOrBlank()
    OutlinedTextField(
        value = text,
        onValueChange = { next ->
            text = next
            onValueEdited(next)
        },
        enabled = row.editable,
        readOnly = !row.editable,
        singleLine = true,
        isError = hasError,
        label = {
            Text(if (row.label.isBlank() || row.label == row.key) row.key else "${row.label} (${row.key})")
        },
        supportingText = {
            if (hasError) {
                Text(row.validationError.orEmpty(), color = MaterialTheme.colorScheme.error)
            } else {
                val baseType = stringResource(R.string.rich_params_type, row.valueType)
                val suffix = if (!row.editable) {
                    " · ${stringResource(R.string.rich_params_readonly)}"
                } else {
                    ""
                }
                Text(baseType + suffix)
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun TableParamRowEditor(
    slotId: String,
    row: ParamSlotRow,
    onValueEdited: (String) -> Unit,
) {
    var text by remember(slotId, row.key, row.value) { mutableStateOf(row.value) }
    val hasError = !row.validationError.isNullOrBlank()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = MdSpacing.xs),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Column(modifier = Modifier.weight(0.42f)) {
                Text(
                    text = row.key,
                    style = MaterialTheme.typography.labelLarge,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (row.label.isBlank() || row.label == row.key) row.valueType
                    else "${row.valueType} · ${row.label}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OutlinedTextField(
                value = text,
                onValueChange = { next ->
                    text = next
                    onValueEdited(next)
                },
                enabled = row.editable,
                readOnly = !row.editable,
                singleLine = true,
                isError = hasError,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.weight(0.58f),
            )
        }
        if (hasError) {
            Text(
                text = row.validationError.orEmpty(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = MdSpacing.xs),
            )
        }
    }
}

// ------------------------------------------------------------------ 3. MediaCanvasCardSlot

private data class DecodedMediaCanvas(
    val bitmap: ImageBitmap? = null,
    val decodedWidth: Int? = null,
    val decodedHeight: Int? = null,
    val isDecoding: Boolean = false,
    val decodeFailed: Boolean = false,
)

private fun decodeBase64MediaSafely(rawBase64: String): DecodedMediaCanvas {
    val clean = rawBase64.substringAfter("base64,", rawBase64).trim()
    if (clean.isEmpty()) return DecodedMediaCanvas()
    if (clean.length > MAX_MEDIA_BASE64_CHARS) {
        return DecodedMediaCanvas(decodeFailed = true)
    }
    return runCatching {
        val bytes = Base64.decode(clean, Base64.DEFAULT)
        if (bytes.isEmpty()) return DecodedMediaCanvas(decodeFailed = true)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) {
            return DecodedMediaCanvas(decodeFailed = true)
        }
        var sample = 1
        while ((rawW / sample) > MAX_DECODED_IMAGE_DIMENSION || (rawH / sample) > MAX_DECODED_IMAGE_DIMENSION) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample.coerceAtLeast(1)
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?: return DecodedMediaCanvas(decodedWidth = rawW, decodedHeight = rawH, decodeFailed = true)
        DecodedMediaCanvas(
            bitmap = bmp.asImageBitmap(),
            decodedWidth = rawW,
            decodedHeight = rawH,
        )
    }.getOrElse {
        DecodedMediaCanvas(decodeFailed = true)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun ExpressiveMediaCanvasCard(
    slot: UiNode.MediaCanvasCardSlot,
    onAction: (String, Map<String, String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    val decodedState by produceState(
        initialValue = DecodedMediaCanvas(isDecoding = !slot.imageBase64.isNullOrBlank()),
        key1 = slot.imageBase64,
    ) {
        val encoded = slot.imageBase64
        if (encoded.isNullOrBlank()) {
            value = DecodedMediaCanvas()
        } else {
            value = DecodedMediaCanvas(isDecoding = true)
            value = withContext(Dispatchers.Default) {
                decodeBase64MediaSafely(encoded)
            }
        }
    }

    var isZoomed by rememberSaveable(slot.id) { mutableStateOf(false) }
    var gestureScale by remember(slot.id) { mutableFloatStateOf(1f) }
    var panOffset by remember(slot.id) { mutableStateOf(Offset.Zero) }

    val targetScale = when {
        !slot.zoomable -> 1f
        gestureScale > 1.01f -> gestureScale
        isZoomed -> 2f
        else -> 1f
    }
    val animatedScale by animateFloatAsState(
        targetValue = targetScale,
        animationSpec = if (reducedMotion) snap() else motionScheme.defaultSpatialSpec(),
        label = "mediaCanvasScale",
    )

    val resolvedWidth = slot.widthPx ?: decodedState.decodedWidth
    val resolvedHeight = slot.heightPx ?: decodedState.decodedHeight

    Card(
        modifier = modifier
            .fillMaxWidth()
            .expressiveContentSize(),
        shape = PkgStudioShapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                ExpressiveIconContainer(
                    icon = Icons.Rounded.Image,
                    shape = PkgStudioExpressiveShapes.slanted(),
                    containerSize = 40.dp,
                    iconSize = 20.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(slot.title, style = MaterialTheme.typography.titleMedium)
                    if (!slot.subtitle.isNullOrBlank()) {
                        Text(
                            text = slot.subtitle.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (slot.zoomable && decodedState.bitmap != null) {
                    TonalToggleButton(
                        checked = isZoomed || gestureScale > 1.05f,
                        onCheckedChange = { checked ->
                            isZoomed = checked
                            gestureScale = 1f
                            panOffset = Offset.Zero
                        },
                        shapes = ToggleButtonDefaults.shapes(),
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                    ) {
                        Icon(
                            imageVector = if (isZoomed || gestureScale > 1.05f) Icons.Rounded.ZoomOut else Icons.Rounded.ZoomIn,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(MdSpacing.xs))
                        Text(if (isZoomed || gestureScale > 1.05f) "1x" else "2x")
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                val chipScheme = MaterialTheme.colorScheme
                if (resolvedWidth != null && resolvedHeight != null) {
                    Surface(
                        shape = PkgStudioShapes.small,
                        color = chipScheme.surfaceContainerHighest,
                        contentColor = chipScheme.onSurface,
                        border = BorderStroke(1.dp, chipScheme.outlineVariant),
                    ) {
                        Text(
                            text = stringResource(R.string.rich_media_dimensions, resolvedWidth, resolvedHeight),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
                if (slot.formatLabel.isNotBlank()) {
                    Surface(
                        shape = PkgStudioShapes.small,
                        color = chipScheme.surfaceContainerHighest,
                        contentColor = chipScheme.onSurface,
                        border = BorderStroke(1.dp, chipScheme.outlineVariant),
                    ) {
                        Text(
                            text = slot.formatLabel,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            Surface(
                shape = PkgStudioShapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
                    .clip(PkgStudioShapes.medium),
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        decodedState.isDecoding -> {
                            ContainedLoadingIndicator(modifier = Modifier.size(40.dp))
                        }
                        decodedState.bitmap != null -> {
                            val bmp = decodedState.bitmap!!
                            val gestureModifier = if (slot.zoomable) {
                                Modifier
                                    .pointerInput(slot.id) {
                                        detectTapGestures(
                                            onDoubleTap = {
                                                isZoomed = !isZoomed
                                                gestureScale = 1f
                                                panOffset = Offset.Zero
                                            },
                                        )
                                    }
                                    .pointerInput(slot.id, slot.zoomable) {
                                        awaitEachGesture {
                                            awaitFirstDown(requireUnconsumed = false)
                                            do {
                                                val event = awaitPointerEvent()
                                                val pressedCount = event.changes.count { it.pressed }
                                                val zoomedNow = isZoomed || gestureScale > 1.02f
                                                if (pressedCount >= 2 || zoomedNow) {
                                                    val zoomChange = event.calculateZoom()
                                                    val panChange = event.calculatePan()
                                                    val base = if (gestureScale > 1.01f) {
                                                        gestureScale
                                                    } else if (isZoomed) {
                                                        2f
                                                    } else {
                                                        1f
                                                    }
                                                    val next = (base * zoomChange).coerceIn(1f, 3.5f)
                                                    gestureScale = next
                                                    if (next <= 1.02f) {
                                                        isZoomed = false
                                                        gestureScale = 1f
                                                        panOffset = Offset.Zero
                                                    } else {
                                                        panOffset += panChange
                                                    }
                                                    event.changes.forEach { change ->
                                                        if (change.positionChanged()) change.consume()
                                                    }
                                                }
                                            } while (event.changes.any { it.pressed })
                                        }
                                    }
                            } else {
                                Modifier
                            }

                            Image(
                                bitmap = bmp,
                                contentDescription = slot.title,
                                contentScale = ContentScale.Fit,
                                modifier = gestureModifier
                                    .fillMaxSize()
                                    .padding(MdSpacing.sm)
                                    .graphicsLayer {
                                        scaleX = animatedScale
                                        scaleY = animatedScale
                                        translationX = if (animatedScale > 1.01f) panOffset.x else 0f
                                        translationY = if (animatedScale > 1.01f) panOffset.y else 0f
                                    },
                            )
                        }
                        decodedState.decodeFailed -> {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                modifier = Modifier.padding(MdSpacing.md),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.WarningAmber,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                )
                                Text(
                                    text = stringResource(R.string.rich_media_decode_error),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        else -> {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                modifier = Modifier.padding(MdSpacing.md),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Image,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = stringResource(R.string.rich_media_empty),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            if (slot.actions.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    slot.actions.forEachIndexed { index, action ->
                        ModuleUiActionButton(
                            action = action,
                            onAction = onAction,
                            primary = index == 0 && !action.destructive,
                        )
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 4. AuditDiffViewSlot

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun ExpressiveAuditDiffView(
    slot: UiNode.AuditDiffViewSlot,
    modifier: Modifier = Modifier,
) {
    var severityFilter by rememberSaveable(slot.id) { mutableStateOf<UiSeverity?>(null) }
    val visibleChecks = remember(slot.checks, severityFilter) {
        if (severityFilter == null) slot.checks else slot.checks.filter { it.severity == severityFilter }
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .expressiveContentSize(),
        shape = PkgStudioShapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .padding(MdSpacing.md)
                .expressiveContentSize(),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                ExpressiveIconContainer(
                    icon = Icons.Rounded.VerifiedUser,
                    containerSize = 40.dp,
                    iconSize = 20.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(slot.title, style = MaterialTheme.typography.titleMedium)
                    val checksSummary = if (slot.checks.size == 1) {
                        stringResource(R.string.rich_audit_check_one, slot.checks.size)
                    } else {
                        stringResource(R.string.rich_audit_check_many, slot.checks.size)
                    }
                    val diffsSummary = if (slot.diffs.size == 1) {
                        stringResource(R.string.rich_audit_diff_one, slot.diffs.size)
                    } else {
                        stringResource(R.string.rich_audit_diff_many, slot.diffs.size)
                    }
                    Text(
                        text = "$checksSummary · $diffsSummary",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (slot.checks.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    FilterChip(
                        selected = severityFilter == null,
                        onClick = { severityFilter = null },
                        label = { Text(stringResource(R.string.rich_audit_all_count, slot.checks.size)) },
                    )
                    UiSeverity.entries.forEach { sev ->
                        val count = slot.checks.count { it.severity == sev }
                        if (count > 0) {
                            val sevLabel = stringResource(severityLabelRes(sev))
                            FilterChip(
                                selected = severityFilter == sev,
                                onClick = { severityFilter = if (severityFilter == sev) null else sev },
                                label = { Text("$sevLabel ($count)") },
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier.expressiveContentSize(),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    visibleChecks.forEach { check ->
                        AuditCheckCardRow(check = check)
                    }
                }
            }

            if (slot.diffs.isNotEmpty()) {
                if (slot.checks.isNotEmpty()) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = MdSpacing.xs))
                }
                Text(
                    text = stringResource(R.string.rich_audit_diff_header, slot.diffs.size),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Column(
                    modifier = Modifier.expressiveContentSize(),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    slot.diffs.forEach { diff ->
                        DiffEntryCardRow(diff = diff)
                    }
                }
            }

            if (slot.checks.isEmpty() && slot.diffs.isEmpty()) {
                Text(
                    text = stringResource(R.string.rich_audit_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@StringRes
internal fun severityLabelRes(severity: UiSeverity): Int = when (severity) {
    UiSeverity.INFO -> R.string.rich_audit_severity_info
    UiSeverity.SUCCESS -> R.string.rich_audit_severity_success
    UiSeverity.WARNING -> R.string.rich_audit_severity_warning
    UiSeverity.ERROR -> R.string.rich_audit_severity_error
}

@StringRes
internal fun diffStatusLabelRes(status: String): Int? = when (status.trim().uppercase(Locale.ROOT)) {
    "UNCHANGED", "INALTERADO" -> R.string.rich_diff_unchanged
    "ADDED", "ADICIONADO" -> R.string.rich_diff_added
    "REMOVED", "REMOVIDO" -> R.string.rich_diff_removed
    "MODIFIED", "MODIFICADO" -> R.string.rich_diff_modified
    else -> null
}

@Composable
private fun AuditCheckCardRow(check: AuditCheckItem) {
    val palette = rememberSeverityPalette(check.severity)
    Surface(
        shape = PkgStudioShapes.medium,
        color = palette.containerColor.copy(alpha = 0.65f),
        contentColor = palette.onContainerColor,
        modifier = Modifier
            .fillMaxWidth()
            .expressiveContentSize(),
    ) {
        Row(
            modifier = Modifier.padding(MdSpacing.sm),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Icon(
                imageVector = palette.icon,
                contentDescription = stringResource(severityLabelRes(check.severity)),
                tint = palette.onContainerColor,
                modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = check.label,
                    style = MaterialTheme.typography.labelLarge,
                    color = palette.onContainerColor,
                )
                if (check.detail.isNotBlank()) {
                    Text(
                        text = check.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.onContainerColor.copy(alpha = 0.9f),
                    )
                }
            }
        }
    }
}

@Composable
private fun DiffEntryCardRow(diff: DiffSlotEntry) {
    val scheme = MaterialTheme.colorScheme
    val statusUpper = diff.status.uppercase(Locale.ROOT)
    val badgeSeverity = when {
        "ADD" in statusUpper || "NOVO" in statusUpper || "+" in statusUpper -> UiSeverity.SUCCESS
        "REM" in statusUpper || "DEL" in statusUpper || "-" in statusUpper -> UiSeverity.ERROR
        "MOD" in statusUpper || "CHG" in statusUpper || "ALT" in statusUpper -> UiSeverity.WARNING
        else -> UiSeverity.INFO
    }
    val palette = rememberSeverityPalette(badgeSeverity)

    Surface(
        shape = PkgStudioShapes.medium,
        color = scheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .expressiveContentSize(),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                Text(
                    text = diff.path,
                    style = MaterialTheme.typography.labelLarge,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Surface(
                    shape = PkgStudioShapes.extraSmall,
                    color = palette.containerColor,
                    contentColor = palette.onContainerColor,
                ) {
                    val localizedStatus = diffStatusLabelRes(diff.status)?.let { stringResource(it) } ?: diff.status
                    Text(
                        text = localizedStatus,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = MdSpacing.sm, vertical = 2.dp),
                    )
                }
            }
            if (diff.leftSummary.isNotBlank() || diff.rightSummary.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Surface(
                        shape = PkgStudioShapes.small,
                        color = scheme.surfaceContainerHigh,
                        modifier = Modifier.weight(1f),
                    ) {
                        Column(modifier = Modifier.padding(MdSpacing.sm)) {
                            Text(
                                text = stringResource(R.string.rich_audit_source_a),
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                            )
                            Text(
                                text = diff.leftSummary.ifBlank { "—" },
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                    Surface(
                        shape = PkgStudioShapes.small,
                        color = scheme.surfaceContainerHigh,
                        modifier = Modifier.weight(1f),
                    ) {
                        Column(modifier = Modifier.padding(MdSpacing.sm)) {
                            Text(
                                text = stringResource(R.string.rich_audit_source_b),
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.primary,
                            )
                            Text(
                                text = diff.rightSummary.ifBlank { "—" },
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 5. LiveConsoleSlot

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun ExpressiveLiveConsole(
    slot: UiNode.LiveConsoleSlot,
    onAction: (String, Map<String, String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val listState = rememberLazyListState()
    var commandInput by rememberSaveable(slot.id) { mutableStateOf("") }
    var autoScroll by rememberSaveable(slot.id) { mutableStateOf(true) }

    LaunchedEffect(slot.lines.size, slot.isRunning, autoScroll) {
        if (autoScroll && slot.lines.isNotEmpty()) {
            listState.scrollToItem(slot.lines.lastIndex)
        }
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .expressiveContentSize(),
        shape = PkgStudioShapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                ExpressiveIconContainer(
                    icon = Icons.Rounded.Terminal,
                    containerSize = 36.dp,
                    iconSize = 18.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(slot.title, style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = if (slot.lines.size == 1) {
                            stringResource(R.string.rich_console_line_one, slot.lines.size)
                        } else {
                            stringResource(R.string.rich_console_line_many, slot.lines.size)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val badgeContainer = if (slot.isRunning) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                }
                val badgeContent = if (slot.isRunning) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
                Surface(
                    shape = PkgStudioShapes.small,
                    color = badgeContainer,
                    contentColor = badgeContent,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = MdSpacing.sm, vertical = MdSpacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        AnimatedVisibility(
                            visible = slot.isRunning,
                            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                        ) {
                            ContainedLoadingIndicator(modifier = Modifier.size(16.dp))
                        }
                        Text(
                            text = slot.statusLabel,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }

            Surface(
                shape = PkgStudioShapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (slot.lines.isEmpty()) {
                    Text(
                        text = stringResource(R.string.rich_console_waiting),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(MdSpacing.md),
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 140.dp, max = 320.dp),
                        contentPadding = PaddingValues(MdSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        itemsIndexed(
                            items = slot.lines,
                            key = { idx, line -> "$idx:${line.timestamp}:${line.level}" },
                            contentType = { _, _ -> "console_line" },
                        ) { _, line ->
                            val lineColor = when (line.level) {
                                UiSeverity.INFO -> MaterialTheme.colorScheme.onSurface
                                UiSeverity.SUCCESS -> MaterialTheme.colorScheme.primary
                                UiSeverity.WARNING -> MaterialTheme.colorScheme.tertiary
                                UiSeverity.ERROR -> MaterialTheme.colorScheme.error
                            }
                            val formatted = if (line.timestamp.isNotBlank()) {
                                "[${line.timestamp}] ${line.message}"
                            } else {
                                line.message
                            }
                            Text(
                                text = formatted,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = lineColor,
                            )
                        }
                    }
                }
            }

            if (slot.actionId.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    OutlinedTextField(
                        value = commandInput,
                        onValueChange = { commandInput = it },
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.rich_console_cmd_placeholder)) },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalButton(
                        onClick = {
                            val trimmed = commandInput.trim()
                            if (trimmed.isNotEmpty()) {
                                onAction(
                                    slot.actionId,
                                    mapOf("command" to trimmed, "value" to trimmed),
                                )
                                commandInput = ""
                            }
                        },
                        enabled = commandInput.isNotBlank(),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.Send,
                            contentDescription = stringResource(R.string.rich_console_send_cmd),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    modifier = Modifier.weight(1f),
                ) {
                    slot.actions.forEachIndexed { index, action ->
                        ModuleUiActionButton(
                            action = action,
                            onAction = onAction,
                            primary = index == 0 && !action.destructive,
                        )
                    }
                }
                if (slot.lines.size > 5) {
                    FilterChip(
                        selected = autoScroll,
                        onClick = { autoScroll = !autoScroll },
                        label = { Text(stringResource(R.string.rich_console_autoscroll)) },
                    )
                }
            }
        }
    }
}
