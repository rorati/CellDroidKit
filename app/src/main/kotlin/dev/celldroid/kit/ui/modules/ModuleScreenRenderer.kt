package dev.celldroid.kit.ui.modules

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TonalToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.celldroid.api.ModuleScreenSpec
import dev.celldroid.api.UiAction
import dev.celldroid.api.UiBanner
import dev.celldroid.api.UiChipOption
import dev.celldroid.api.UiNode
import dev.celldroid.kit.R
import dev.celldroid.kit.ui.components.ActiveInputSource
import dev.celldroid.kit.ui.components.FileOrUrlInput
import dev.celldroid.kit.ui.components.FileOrUrlSourceInput
import dev.celldroid.kit.ui.components.isLocalFileReference
import dev.celldroid.kit.ui.components.rememberResolvedLocalFileDisplayName
import dev.celldroid.kit.ui.components.sanitizeInlineLocalUris
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioExpressiveShapes
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.PkgStudioShapes
import dev.celldroid.kit.ui.theme.expressiveContentSize
import dev.celldroid.kit.ui.theme.expressiveItemModifier
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.util.Locale

internal class FileOrUrlInputSessionStore {
    private data class SessionEntry(
        val input: FileOrUrlInput,
        val lastSyncedModuleValue: String,
    )

    private val entries = mutableStateMapOf<String, SessionEntry>()

    fun readResolved(nodeId: String, moduleValue: String): FileOrUrlInput {
        val current = entries[nodeId] ?: return FileOrUrlInput().withExternalValue(moduleValue)
        if (moduleValue != current.lastSyncedModuleValue && moduleValue != current.input.effectiveValue) {
            return current.input.withExternalValue(moduleValue)
        }
        return current.input
    }

    fun syncFromModule(nodeId: String, moduleValue: String): FileOrUrlInput {
        val current = entries[nodeId]
        if (current == null) {
            val initial = FileOrUrlInput().withExternalValue(moduleValue)
            entries[nodeId] = SessionEntry(initial, moduleValue)
            return initial
        }
        if (moduleValue != current.lastSyncedModuleValue) {
            val nextInput = if (moduleValue != current.input.effectiveValue) {
                current.input.withExternalValue(moduleValue)
            } else {
                current.input
            }
            entries[nodeId] = SessionEntry(nextInput, moduleValue)
            return nextInput
        }
        return current.input
    }

    fun onUrlEdited(nodeId: String, moduleValue: String, nextUrl: String): FileOrUrlInput {
        val next = readResolved(nodeId, moduleValue).onUrlEdited(nextUrl)
        entries[nodeId] = SessionEntry(next, next.effectiveValue)
        return next
    }

    fun onLocalFileRemoved(nodeId: String, moduleValue: String): FileOrUrlInput {
        val next = readResolved(nodeId, moduleValue).onLocalFileRemoved()
        entries[nodeId] = SessionEntry(next, next.effectiveValue)
        return next
    }

    fun onActiveSourceSelected(
        nodeId: String,
        moduleValue: String,
        source: ActiveInputSource,
    ): FileOrUrlInput {
        val next = readResolved(nodeId, moduleValue).onActiveSourceSelected(source)
        entries[nodeId] = SessionEntry(next, next.effectiveValue)
        return next
    }

    fun cacheResolvedDisplayName(nodeId: String, localRef: String, displayName: String) {
        val current = entries[nodeId] ?: return
        if (current.input.localRef == localRef && current.input.localDisplayName != displayName) {
            entries[nodeId] = current.copy(input = current.input.copy(localDisplayName = displayName))
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun ModuleScreenRenderer(
    spec: ModuleScreenSpec,
    onAction: (String, Map<String, String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val fileOrUrlSessionStore = remember { FileOrUrlInputSessionStore() }

    LazyColumn(
        modifier = modifier.fillMaxSize().navigationBarsPadding().imePadding(),
        contentPadding = PaddingValues(top = MdSpacing.md, bottom = 36.dp),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        if (!spec.subtitle.isNullOrBlank()) {
            item(key = "__header_subtitle__", contentType = "subtitle") {
                Text(
                    text = spec.subtitle.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = expressiveItemModifier().padding(horizontal = MdSpacing.md),
                )
            }
        }

        if (spec.isBusy || !spec.statusMessage.isNullOrBlank()) {
            item(key = "__busy_status__", contentType = "busy_status") {
                AnimatedVisibility(
                    visible = spec.isBusy || !spec.statusMessage.isNullOrBlank(),
                    enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                    exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                ) {
                    ModuleStatusStrip(
                        isBusy = spec.isBusy,
                        statusMessage = spec.statusMessage,
                        modifier = Modifier.padding(horizontal = MdSpacing.md),
                    )
                }
            }
        }

        spec.banner?.let { banner ->
            item(key = "__banner__", contentType = "banner") {
                ModuleBannerCard(
                    banner = banner,
                    onAction = onAction,
                    modifier = expressiveItemModifier().padding(horizontal = MdSpacing.md),
                )
            }
        }

        if (spec.primaryActions.isNotEmpty()) {
            item(key = "__primary_actions__", contentType = "primary_actions") {
                ModulePrimaryActionsRow(
                    actions = spec.primaryActions,
                    onAction = onAction,
                    modifier = expressiveItemModifier().padding(horizontal = MdSpacing.md),
                )
            }
        }

        itemsIndexed(
            items = spec.nodes,
            key = { index, node -> nodeStableKey(index, node) },
            contentType = { _, node -> node::class.simpleName ?: "ui_node" },
        ) { index, node ->
            val edgeToEdgeChipRow = node is UiNode.ChipSelectorRow && !node.multiSelect && node.options.size >= 4
            ModuleUiNodeContent(
                node = node,
                onAction = onAction,
                edgeToEdgeChips = edgeToEdgeChipRow,
                nextSibling = spec.nodes.getOrNull(index + 1),
                primaryActions = spec.primaryActions,
                fileOrUrlSessionStore = fileOrUrlSessionStore,
                modifier = if (edgeToEdgeChipRow) {
                    expressiveItemModifier()
                } else {
                    expressiveItemModifier().padding(horizontal = MdSpacing.md)
                },
            )
        }
    }
}

private fun nodeStableKey(index: Int, node: UiNode): String = when (node) {
    is UiNode.SectionHeader -> "sec:$index:${node.title}"
    is UiNode.CardGroup -> "card:${node.id}:$index"
    is UiNode.TextBlock -> "txt:$index:${node.text.hashCode()}"
    is UiNode.MetricRow -> "metric:$index:${node.label}"
    is UiNode.ActionButtonRow -> "actions:$index:${node.actions.joinToString { it.id }}"
    is UiNode.ToggleRow -> "toggle:${node.id}:$index"
    is UiNode.TextFieldRow -> "field:${node.id}:$index"
    is UiNode.ChipSelectorRow -> "chips:${node.id}:$index"
    is UiNode.ProgressRow -> "progress:$index:${node.label}"
    is UiNode.EmptyState -> "empty:$index:${node.title}"
    is UiNode.VirtualTreeViewerSlot -> "tree:${node.id}:$index"
    is UiNode.ParamTableEditorSlot -> "param:${node.id}:$index"
    is UiNode.MediaCanvasCardSlot -> "media:${node.id}:$index"
    is UiNode.AuditDiffViewSlot -> "audit:${node.id}:$index"
    is UiNode.LiveConsoleSlot -> "console:${node.id}:$index"
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ModuleStatusStrip(
    isBusy: Boolean,
    statusMessage: String?,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = PkgStudioShapes.medium,
        color = if (isBusy) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = modifier
            .fillMaxWidth()
            .expressiveContentSize(),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                if (isBusy) {
                    ContainedLoadingIndicator(modifier = Modifier.size(28.dp))
                }
                val fallbackFileLabel = stringResource(R.string.file_source_selected_fallback)
                val cleanStatusText = statusMessage?.takeIf { it.isNotBlank() }
                    ?.let { sanitizeInlineLocalUris(it, fallbackFileLabel) }
                    ?: stringResource(R.string.module_processing)
                Text(
                    text = cleanStatusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isBusy) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )
            }
            if (isBusy) {
                ExpressiveWavyProgress(
                    progress = null,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun ModuleBannerCard(
    banner: UiBanner,
    onAction: (String, Map<String, String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = rememberSeverityPalette(banner.severity)
    Card(
        modifier = modifier
            .fillMaxWidth()
            .expressiveContentSize(),
        shape = PkgStudioShapes.large,
        colors = CardDefaults.cardColors(
            containerColor = palette.containerColor,
            contentColor = palette.onContainerColor,
        ),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                ExpressiveIconContainer(
                    icon = palette.icon,
                    containerColor = palette.onContainerColor.copy(alpha = 0.14f),
                    contentColor = palette.onContainerColor,
                    containerSize = 40.dp,
                    iconSize = 20.dp,
                )
                val fallbackFileLabel = stringResource(R.string.file_source_selected_fallback)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = sanitizeInlineLocalUris(banner.title, fallbackFileLabel),
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.onContainerColor,
                    )
                    if (banner.body.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = sanitizeInlineLocalUris(banner.body, fallbackFileLabel),
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.onContainerColor.copy(alpha = 0.92f),
                        )
                    }
                }
            }
            banner.action?.let { action ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    ModuleUiActionButton(
                        action = action,
                        onAction = onAction,
                        primary = !action.destructive,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModulePrimaryActionsRow(
    actions: List<UiAction>,
    onAction: (String, Map<String, String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
    ) {
        actions.forEachIndexed { index, action ->
            ModuleUiActionButton(
                action = action,
                onAction = onAction,
                primary = index == 0 && !action.destructive,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun ModuleUiNodeContent(
    node: UiNode,
    onAction: (String, Map<String, String>) -> Unit,
    modifier: Modifier = Modifier,
    edgeToEdgeChips: Boolean = false,
    nextSibling: UiNode? = null,
    primaryActions: List<UiAction> = emptyList(),
    fileOrUrlSessionStore: FileOrUrlInputSessionStore? = null,
) {
    when (node) {
        is UiNode.SectionHeader -> {
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(top = MdSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = node.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (!node.subtitle.isNullOrBlank()) {
                    Text(
                        text = node.subtitle.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        is UiNode.CardGroup -> {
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
                    if (!node.title.isNullOrBlank()) {
                        Text(
                            text = node.title.orEmpty(),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    node.children.forEachIndexed { childIndex, child ->
                        ModuleUiNodeContent(
                            node = child,
                            onAction = onAction,
                            nextSibling = node.children.getOrNull(childIndex + 1),
                            primaryActions = primaryActions,
                            fileOrUrlSessionStore = fileOrUrlSessionStore,
                        )
                    }
                }
            }
        }

        is UiNode.TextBlock -> {
            val fallbackFileLabel = stringResource(R.string.file_source_selected_fallback)
            val displayText = sanitizeInlineLocalUris(node.text, fallbackFileLabel)
            val baseStyle = when (node.style.lowercase(Locale.ROOT)) {
                "headline" -> MaterialTheme.typography.headlineSmall
                "title" -> MaterialTheme.typography.titleMedium
                "subtitle" -> MaterialTheme.typography.titleSmall
                "label" -> MaterialTheme.typography.labelLarge
                "caption", "small" -> MaterialTheme.typography.bodySmall
                else -> MaterialTheme.typography.bodyMedium
            }
            val textStyle = if (node.monospace) baseStyle.copy(fontFamily = FontFamily.Monospace) else baseStyle
            val severity = node.severity
            if (severity != null) {
                val palette = rememberSeverityPalette(severity)
                Surface(
                    shape = PkgStudioShapes.medium,
                    color = palette.containerColor.copy(alpha = 0.55f),
                    contentColor = palette.onContainerColor,
                    modifier = modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = displayText,
                        style = textStyle,
                        modifier = Modifier.padding(MdSpacing.sm),
                    )
                }
            } else {
                Text(
                    text = displayText,
                    style = textStyle,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = modifier.fillMaxWidth(),
                )
            }
        }

        is UiNode.MetricRow -> {
            val palette = rememberSeverityPalette(node.severity)
            val fallbackFileLabel = stringResource(R.string.file_source_selected_fallback)
            val displayValue = sanitizeInlineLocalUris(node.value, fallbackFileLabel)
            Surface(
                shape = PkgStudioShapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MdSpacing.md, vertical = MdSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    if (!node.iconName.isNullOrBlank()) {
                        Icon(
                            imageVector = resolveModuleIcon(node.iconName),
                            contentDescription = null,
                            tint = palette.accentColor,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    val stackMetric = displayValue.length > 24 || "://" in displayValue || "/" in displayValue
                    if (stackMetric) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = node.label,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = displayValue,
                                style = MaterialTheme.typography.labelLarge,
                                fontFamily = if ("://" in displayValue) FontFamily.Monospace else null,
                                color = palette.accentColor,
                            )
                        }
                    } else {
                        Text(
                            text = node.label,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = displayValue,
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.accentColor,
                        )
                    }
                }
            }
        }

        is UiNode.ActionButtonRow -> {
            FlowRow(
                modifier = modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                node.actions.forEachIndexed { index, action ->
                    ModuleUiActionButton(
                        action = action,
                        onAction = onAction,
                        primary = index == 0 && !action.destructive && action.payload["style"] != "secondary",
                    )
                }
            }
        }

        is UiNode.ToggleRow -> {
            Surface(
                shape = PkgStudioShapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = modifier
                    .fillMaxWidth()
                    .clickable(enabled = node.enabled) {
                        val next = !node.checked
                        onAction(
                            node.actionId,
                            mapOf(
                                "id" to node.id,
                                "checked" to next.toString(),
                                "value" to next.toString(),
                            ),
                        )
                    },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MdSpacing.md, vertical = MdSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = node.label,
                            style = MaterialTheme.typography.titleSmall,
                        )
                        if (!node.description.isNullOrBlank()) {
                            Text(
                                text = node.description.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Switch(
                        checked = node.checked,
                        onCheckedChange = { next ->
                            onAction(
                                node.actionId,
                                mapOf(
                                    "id" to node.id,
                                    "checked" to next.toString(),
                                    "value" to next.toString(),
                                ),
                            )
                        },
                        enabled = node.enabled,
                    )
                }
            }
        }

        is UiNode.TextFieldRow -> {
            val fallbackFileLabel = stringResource(R.string.file_source_selected_fallback)
            val pairedPickAction = remember(node.id, nextSibling, primaryActions) {
                findPairedPickAction(node, nextSibling, primaryActions)
            }
            val localSessionStore = fileOrUrlSessionStore ?: remember { FileOrUrlInputSessionStore() }
            val currentSessionInput = localSessionStore.readResolved(node.id, node.value)
            val combinedUrlAndFile = remember(
                node.id,
                node.actionId,
                node.label,
                node.placeholder,
                node.value,
                pairedPickAction,
                currentSessionInput.localRef,
                currentSessionInput.url,
            ) {
                isCombinedUrlAndFileField(node, pairedPickAction) ||
                    !currentSessionInput.localRef.isNullOrBlank() && currentSessionInput.url.isNotBlank()
            }
            val sanitizedPlaceholder = node.placeholder?.takeIf { it.isNotBlank() }
                ?.let { sanitizeInlineLocalUris(it, fallbackFileLabel) }
            val sanitizedError = node.errorText?.takeIf { it.isNotBlank() }
                ?.let { sanitizeInlineLocalUris(it, fallbackFileLabel) }

            if (combinedUrlAndFile) {
                SideEffect {
                    localSessionStore.syncFromModule(node.id, node.value)
                }
                val resolvedLocalLabel = if (!currentSessionInput.localRef.isNullOrBlank()) {
                    rememberResolvedLocalFileDisplayName(
                        raw = currentSessionInput.localRef,
                        explicitDisplayName = currentSessionInput.localDisplayName,
                        fallback = fallbackFileLabel,
                    ).also { resolved ->
                        val ref = currentSessionInput.localRef
                        if (resolved.isNotBlank() && resolved != fallbackFileLabel) {
                            SideEffect {
                                localSessionStore.cacheResolvedDisplayName(node.id, ref, resolved)
                            }
                        }
                    }
                } else {
                    currentSessionInput.localDisplayName
                }
                FileOrUrlSourceInput(
                    urlValue = currentSessionInput.url,
                    onUrlValueChange = { nextUrl ->
                        val next = localSessionStore.onUrlEdited(node.id, node.value, nextUrl)
                        onAction(
                            node.actionId,
                            mapOf(
                                "id" to node.id,
                                "value" to next.effectiveValue,
                                "activeSource" to next.activeSource.name,
                            ),
                        )
                    },
                    urlLabel = node.label,
                    urlPlaceholder = sanitizedPlaceholder,
                    selectedFileLabelOrUri = currentSessionInput.localRef,
                    selectedFileDisplayName = resolvedLocalLabel,
                    showReplaceButton = pairedPickAction != null,
                    pickFileEnabled = pairedPickAction?.enabled == true,
                    onPickOrReplaceFile = {
                        pairedPickAction?.takeIf { it.enabled }?.let { act -> onAction(act.id, act.payload) }
                    },
                    onRemoveFile = {
                        val next = localSessionStore.onLocalFileRemoved(node.id, node.value)
                        onAction(
                            node.actionId,
                            mapOf(
                                "id" to node.id,
                                "value" to next.effectiveValue,
                                "activeSource" to next.activeSource.name,
                            ),
                        )
                    },
                    activeSource = currentSessionInput.activeSource,
                    onSelectActiveSource = { src ->
                        val next = localSessionStore.onActiveSourceSelected(node.id, node.value, src)
                        onAction(
                            node.actionId,
                            mapOf(
                                "id" to node.id,
                                "value" to next.effectiveValue,
                                "activeSource" to next.activeSource.name,
                            ),
                        )
                    },
                    enabled = node.enabled,
                    urlErrorText = sanitizedError,
                    modifier = modifier,
                )
            } else if (isLocalFileReference(node.value)) {
                val resolvedName = rememberResolvedLocalFileDisplayName(
                    raw = node.value,
                    fallback = fallbackFileLabel,
                )
                val scheme = MaterialTheme.colorScheme
                Column(
                    modifier = modifier
                        .fillMaxWidth()
                        .expressiveContentSize(),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    if (node.label.isNotBlank()) {
                        Text(
                            text = node.label,
                            style = MaterialTheme.typography.labelLarge,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    Surface(
                        shape = PkgStudioShapes.medium,
                        color = scheme.surfaceContainer,
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (sanitizedError != null) scheme.error else scheme.outlineVariant.copy(alpha = 0.55f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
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
                                Icon(
                                    imageVector = Icons.Rounded.Description,
                                    contentDescription = null,
                                    tint = scheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    text = resolvedName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = scheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (node.enabled) {
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                ) {
                                    if (pairedPickAction != null) {
                                        FilledTonalButton(
                                            onClick = { onAction(pairedPickAction.id, pairedPickAction.payload) },
                                            enabled = pairedPickAction.enabled,
                                            shapes = ButtonDefaults.shapes(),
                                        ) {
                                            Icon(Icons.Rounded.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(MdSpacing.xs))
                                            Text(stringResource(R.string.file_source_replace))
                                        }
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            onAction(
                                                node.actionId,
                                                mapOf(
                                                    "id" to node.id,
                                                    "value" to "",
                                                ),
                                            )
                                        },
                                        shapes = ButtonDefaults.shapes(),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
                                    ) {
                                        Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(MdSpacing.xs))
                                        Text(stringResource(R.string.file_source_remove))
                                    }
                                }
                            }
                        }
                    }
                    if (sanitizedError != null) {
                        Text(
                            text = sanitizedError,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.error,
                        )
                    }
                }
            } else {
                val effectiveNodeValue = sanitizeInlineLocalUris(node.value, fallbackFileLabel)
                var localValue by remember(node.id, effectiveNodeValue) { mutableStateOf(effectiveNodeValue) }
                val hasError = sanitizedError != null
                OutlinedTextField(
                    value = localValue,
                    onValueChange = { next ->
                        localValue = next
                        onAction(
                            node.actionId,
                            mapOf(
                                "id" to node.id,
                                "value" to next,
                            ),
                        )
                    },
                    enabled = node.enabled,
                    singleLine = node.singleLine,
                    isError = hasError,
                    label = { Text(node.label) },
                    placeholder = sanitizedPlaceholder?.let { ph -> { Text(ph) } },
                    supportingText = if (hasError) {
                        { Text(sanitizedError.orEmpty(), color = MaterialTheme.colorScheme.error) }
                    } else {
                        null
                    },
                    modifier = modifier.fillMaxWidth(),
                )
            }
        }

        is UiNode.ChipSelectorRow -> {
            var localSelected by remember(node.id, node.selectedIds) { mutableStateOf(node.selectedIds) }
            Column(
                modifier = modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                if (node.label.isNotBlank()) {
                    Text(
                        text = node.label,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = if (edgeToEdgeChips) Modifier.padding(horizontal = MdSpacing.md) else Modifier,
                    )
                }
                if (!node.multiSelect && node.options.size in 2..3) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    ) {
                        node.options.forEachIndexed { index, option ->
                            val isSelected = option.id in localSelected
                            val shapes = when (index) {
                                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                node.options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                            }
                            TonalToggleButton(
                                checked = isSelected,
                                onCheckedChange = {
                                    val updated = setOf(option.id)
                                    localSelected = updated
                                    onAction(
                                        node.actionId,
                                        mapOf(
                                            "id" to node.id,
                                            "optionId" to option.id,
                                            "selected" to updated.joinToString(","),
                                        ),
                                    )
                                },
                                shapes = shapes,
                                colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(option.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                } else {
                    val chip: @Composable (UiChipOption) -> Unit = { option ->
                        val isSelected = option.id in localSelected
                        FilterChip(
                            selected = isSelected,
                            onClick = {
                                val updated = if (node.multiSelect) {
                                    if (isSelected) localSelected - option.id else localSelected + option.id
                                } else {
                                    setOf(option.id)
                                }
                                localSelected = updated
                                onAction(
                                    node.actionId,
                                    mapOf(
                                        "id" to node.id,
                                        "optionId" to option.id,
                                        "selected" to updated.joinToString(","),
                                    ),
                                )
                            },
                            label = { Text(option.label) },
                        )
                    }
                    if (!node.multiSelect && node.options.size >= 4) {
                        LazyRow(
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = if (edgeToEdgeChips) PaddingValues(horizontal = MdSpacing.md) else PaddingValues(),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            itemsIndexed(node.options) { _, option -> chip(option) }
                        }
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            node.options.forEach { chip(it) }
                        }
                    }
                }
            }
        }

        is UiNode.ProgressRow -> {
            Surface(
                shape = PkgStudioShapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = modifier
                    .fillMaxWidth()
                    .expressiveContentSize(),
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
                            text = node.label,
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f),
                        )
                        node.progress?.let { pct ->
                            Text(
                                text = String.format(Locale.ROOT, "%.0f%%", (pct.coerceIn(0f, 1f) * 100f)),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    ExpressiveWavyProgress(
                        progress = node.progress,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (!node.detail.isNullOrBlank()) {
                        val fallbackFileLabel = stringResource(R.string.file_source_selected_fallback)
                        Text(
                            text = sanitizeInlineLocalUris(node.detail.orEmpty(), fallbackFileLabel),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        is UiNode.EmptyState -> {
            Card(
                modifier = modifier
                    .fillMaxWidth()
                    .expressiveContentSize(),
                shape = PkgStudioShapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(MdSpacing.lg),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    ExpressiveIconContainer(
                        icon = resolveModuleIcon(node.iconName ?: "inbox"),
                        shape = PkgStudioExpressiveShapes.cookie6Sided(),
                        containerSize = 60.dp,
                        iconSize = 30.dp,
                    )
                    Text(
                        text = node.title,
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center,
                    )
                    if (node.body.isNotBlank()) {
                        Text(
                            text = node.body,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                    node.action?.let { action ->
                        Spacer(Modifier.height(MdSpacing.xs))
                        ModuleUiActionButton(
                            action = action,
                            onAction = onAction,
                            primary = !action.destructive,
                        )
                    }
                }
            }
        }

        is UiNode.VirtualTreeViewerSlot -> {
            ExpressiveVirtualTreeViewer(
                slot = node,
                onAction = onAction,
                modifier = modifier,
            )
        }

        is UiNode.ParamTableEditorSlot -> {
            ExpressiveParamTableEditor(
                slot = node,
                onAction = onAction,
                modifier = modifier,
            )
        }

        is UiNode.MediaCanvasCardSlot -> {
            ExpressiveMediaCanvasCard(
                slot = node,
                onAction = onAction,
                modifier = modifier,
            )
        }

        is UiNode.AuditDiffViewSlot -> {
            ExpressiveAuditDiffView(
                slot = node,
                modifier = modifier,
            )
        }

        is UiNode.LiveConsoleSlot -> {
            ExpressiveLiveConsole(
                slot = node,
                onAction = onAction,
                modifier = modifier,
            )
        }
    }
}

private fun findPairedPickAction(
    field: UiNode.TextFieldRow,
    nextSibling: UiNode?,
    primaryActions: List<UiAction>,
): UiAction? {
    val siblingActions = (nextSibling as? UiNode.ActionButtonRow)?.actions.orEmpty()
    siblingActions.firstOrNull { act ->
        act.id.contains("pick", ignoreCase = true) ||
            act.iconName.equals("folder_open", ignoreCase = true) ||
            act.iconName.equals("attach_file", ignoreCase = true)
    }?.let { return it }

    val prefix = field.id.substringBefore('.', missingDelimiterValue = "").lowercase(Locale.ROOT)
    if (prefix.isNotEmpty()) {
        primaryActions.firstOrNull { act ->
            act.id.lowercase(Locale.ROOT).startsWith("$prefix.") &&
                (act.id.contains("pick", ignoreCase = true) || act.iconName.equals("folder_open", ignoreCase = true))
        }?.let { return it }
    }
    return null
}

private fun isCombinedUrlAndFileField(
    field: UiNode.TextFieldRow,
    pairedPickAction: UiAction?,
): Boolean {
    val combinedMeta = "${field.id} ${field.actionId} ${field.label} ${field.placeholder.orEmpty()}".lowercase(Locale.ROOT)
    val mentionsUrl = "url" in combinedMeta || "http://" in combinedMeta || "https://" in combinedMeta || "https " in combinedMeta
    if (!mentionsUrl) return false
    val mentionsFileOrSource = pairedPickAction != null ||
        isLocalFileReference(field.value) ||
        "source" in combinedMeta ||
        "path" in combinedMeta ||
        "file" in combinedMeta ||
        "caminho" in combinedMeta ||
        "arquivo" in combinedMeta ||
        "lista" in combinedMeta ||
        "ruta" in combinedMeta ||
        "archivo" in combinedMeta
    return mentionsFileOrSource
}
