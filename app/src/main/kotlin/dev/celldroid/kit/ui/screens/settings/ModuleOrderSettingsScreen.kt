package dev.celldroid.kit.ui.screens.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.celldroid.kit.R
import dev.celldroid.kit.ui.components.CellDroidAnimatedDialog
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.CellDroidHeaderIconButton
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioExpressiveShapes
import dev.celldroid.kit.ui.theme.expressiveItemModifier
import dev.celldroid.kit.ui.theme.rememberReducedMotion

data class ModuleOrderEntry(
    val id: String,
    val title: String,
    val icon: ImageVector,
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ModuleOrderSettingsScreen(
    entries: List<ModuleOrderEntry>,
    isCustomized: Boolean,
    onSaveOrder: (List<String>) -> Unit,
    onRestoreDefault: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val listState = rememberLazyListState()

    val localItems = remember { mutableStateListOf<ModuleOrderEntry>() }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var autoScrollVelocity by remember { mutableFloatStateOf(0f) }
    var showRestoreDialog by rememberSaveable { mutableStateOf(false) }

    val latestOnSaveOrder by rememberUpdatedState(onSaveOrder)

    LaunchedEffect(entries, draggingId) {
        if (draggingId == null) {
            val currentIds = localItems.map { it.id }
            val nextIds = entries.map { it.id }
            if (currentIds != nextIds || localItems.size != entries.size || localItems.zip(entries).any { (a, b) -> a.title != b.title }) {
                localItems.clear()
                localItems.addAll(entries)
            }
        }
    }

    LaunchedEffect(draggingId, autoScrollVelocity) {
        if (draggingId == null || autoScrollVelocity == 0f) return@LaunchedEffect
        while (draggingId != null && autoScrollVelocity != 0f) {
            withFrameNanos {}
            val scrolled = listState.scrollBy(autoScrollVelocity)
            if (scrolled == 0f) break
        }
    }

    fun moveItem(fromIndex: Int, toIndex: Int, persistImmediately: Boolean) {
        if (fromIndex !in localItems.indices || toIndex !in localItems.indices || fromIndex == toIndex) return
        val moved = localItems.removeAt(fromIndex)
        localItems.add(toIndex, moved)
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        if (persistImmediately) {
            latestOnSaveOrder(localItems.map { it.id })
        }
    }

    val moveUpLabel = stringResource(R.string.module_order_move_up)
    val moveDownLabel = stringResource(R.string.module_order_move_down)
    val edgeThresholdPx = with(density) { 72.dp.toPx() }
    val maxAutoScrollPx = with(density) { 14.dp.toPx() }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = scheme.background,
        contentColor = scheme.onBackground,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = scheme.surfaceContainer,
                ),
                title = {
                    Text(
                        text = stringResource(R.string.settings_module_order_title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    CellDroidHeaderIconButton(
                        onClick = onBack,
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        modifier = Modifier.padding(start = 8.dp, end = 4.dp),
                    )
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(
                start = MdSpacing.md,
                top = MdSpacing.xs,
                end = MdSpacing.md,
                bottom = 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "module_order_intro", contentType = "intro") {
                Text(
                    text = stringResource(R.string.module_order_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }

            itemsIndexed(
                items = localItems,
                key = { _, item -> item.id },
                contentType = { _, _ -> "order_entry" },
            ) { index, item ->
                val isDragging = draggingId == item.id
                val itemModifier = if (isDragging) {
                    Modifier
                        .fillMaxWidth()
                        .zIndex(1f)
                        .graphicsLayer {
                            translationY = dragOffsetY
                            val scale = if (reducedMotion) 1f else 1.025f
                            scaleX = scale
                            scaleY = scale
                            shadowElevation = 12.dp.toPx()
                        }
                } else {
                    expressiveItemModifier(Modifier.fillMaxWidth())
                }

                val dragHandleCd = stringResource(R.string.module_order_drag_handle_cd, item.title)

                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = if (isDragging) {
                        scheme.secondaryContainer
                    } else {
                        CellDroidCardTokens.cardFill()
                    },
                    contentColor = if (isDragging) scheme.onSecondaryContainer else scheme.onSurface,
                    border = if (isDragging) {
                        BorderStroke(2.dp, scheme.primary)
                    } else {
                        CellDroidCardTokens.cardBorder()
                    },
                    modifier = itemModifier.semantics(mergeDescendants = false) {
                        customActions = buildList {
                            if (index > 0) {
                                add(
                                    CustomAccessibilityAction(moveUpLabel) {
                                        val currentIdx = localItems.indexOfFirst { it.id == item.id }
                                        if (currentIdx > 0) {
                                            moveItem(currentIdx, currentIdx - 1, persistImmediately = true)
                                            true
                                        } else {
                                            false
                                        }
                                    },
                                )
                            }
                            if (index < localItems.lastIndex) {
                                add(
                                    CustomAccessibilityAction(moveDownLabel) {
                                        val currentIdx = localItems.indexOfFirst { it.id == item.id }
                                        if (currentIdx >= 0 && currentIdx < localItems.lastIndex) {
                                            moveItem(currentIdx, currentIdx + 1, persistImmediately = true)
                                            true
                                        } else {
                                            false
                                        }
                                    },
                                )
                            }
                        }
                    },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 68.dp)
                            .padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ExpressiveIconContainer(
                            icon = item.icon,
                            shape = PkgStudioExpressiveShapes.cookie6Sided(),
                            containerColor = if (isDragging) {
                                scheme.primary
                            } else {
                                scheme.primaryContainer
                            },
                            contentColor = if (isDragging) {
                                scheme.onPrimary
                            } else {
                                scheme.onPrimaryContainer
                            },
                            containerSize = 44.dp,
                            iconSize = 22.dp,
                        )

                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )

                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .semantics { contentDescription = dragHandleCd }
                                .pointerInput(item.id) {
                                    detectDragGestures(
                                        onDragStart = {
                                            draggingId = item.id
                                            dragOffsetY = 0f
                                            autoScrollVelocity = 0f
                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        },
                                        onDragEnd = {
                                            val committed = localItems.map { it.id }
                                            draggingId = null
                                            dragOffsetY = 0f
                                            autoScrollVelocity = 0f
                                            latestOnSaveOrder(committed)
                                        },
                                        onDragCancel = {
                                            val committed = localItems.map { it.id }
                                            draggingId = null
                                            dragOffsetY = 0f
                                            autoScrollVelocity = 0f
                                            latestOnSaveOrder(committed)
                                        },
                                        onDrag = { change, dragAmount ->
                                            change.consume()
                                            dragOffsetY += dragAmount.y

                                            val layoutInfo = listState.layoutInfo
                                            val currentInfo = layoutInfo.visibleItemsInfo.firstOrNull { it.key == item.id }
                                                ?: return@detectDragGestures
                                            val currentCenter = currentInfo.offset + dragOffsetY + currentInfo.size / 2f
                                            val currentIndex = localItems.indexOfFirst { it.id == item.id }
                                            if (currentIndex < 0) return@detectDragGestures

                                            val targetInfo = layoutInfo.visibleItemsInfo.firstOrNull { candidate ->
                                                candidate.key != item.id &&
                                                    candidate.contentType == "order_entry" &&
                                                    currentCenter in candidate.offset.toFloat()..(candidate.offset + candidate.size).toFloat()
                                            }
                                            if (targetInfo != null) {
                                                val targetIndex = localItems.indexOfFirst { it.id == targetInfo.key }
                                                if (targetIndex >= 0 && targetIndex != currentIndex) {
                                                    val offsetDelta = targetInfo.offset - currentInfo.offset
                                                    moveItem(currentIndex, targetIndex, persistImmediately = false)
                                                    dragOffsetY -= offsetDelta.toFloat()
                                                }
                                            }

                                            val itemTop = currentInfo.offset + dragOffsetY
                                            val itemBottom = itemTop + currentInfo.size
                                            val viewportStart = layoutInfo.viewportStartOffset.toFloat()
                                            val viewportEnd = layoutInfo.viewportEndOffset.toFloat()
                                            autoScrollVelocity = when {
                                                itemTop < viewportStart + edgeThresholdPx -> {
                                                    val ratio = ((viewportStart + edgeThresholdPx - itemTop) / edgeThresholdPx)
                                                        .coerceIn(0f, 1f)
                                                    -maxAutoScrollPx * ratio
                                                }
                                                itemBottom > viewportEnd - edgeThresholdPx -> {
                                                    val ratio = ((itemBottom - (viewportEnd - edgeThresholdPx)) / edgeThresholdPx)
                                                        .coerceIn(0f, 1f)
                                                    maxAutoScrollPx * ratio
                                                }
                                                else -> 0f
                                            }
                                        },
                                    )
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DragHandle,
                                contentDescription = null,
                                tint = if (isDragging) scheme.primary else scheme.onSurfaceVariant,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                }
            }

            item(key = "module_order_restore", contentType = "footer") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = MdSpacing.sm),
                ) {
                    OutlinedButton(
                        onClick = { showRestoreDialog = true },
                        enabled = isCustomized,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.RestartAlt,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(MdSpacing.xs))
                        Text(stringResource(R.string.module_order_restore_default))
                    }
                }
            }
        }
    }

    CellDroidAnimatedDialog(
        visible = showRestoreDialog,
        onDismissRequest = { showRestoreDialog = false },
        icon = {
            Icon(
                imageVector = Icons.Rounded.RestartAlt,
                contentDescription = null,
                tint = scheme.primary,
            )
        },
        title = { Text(stringResource(R.string.module_order_restore_confirm_title)) },
        text = { Text(stringResource(R.string.module_order_restore_confirm_body)) },
        confirmButton = {
            Button(
                onClick = {
                    showRestoreDialog = false
                    onRestoreDefault()
                },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.module_order_restore_default))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { showRestoreDialog = false },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}
