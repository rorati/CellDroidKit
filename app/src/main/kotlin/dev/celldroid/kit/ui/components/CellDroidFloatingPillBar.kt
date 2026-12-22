package dev.celldroid.kit.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import dev.celldroid.kit.R
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

@Immutable
data class FloatingPillTabItem(
    val id: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun CellDroidFloatingPillBar(
    tabs: List<FloatingPillTabItem>,
    selectedIndex: Int,
    pageOffsetProvider: (() -> Float)? = null,
    reducedMotion: Boolean,
    onSelectIndex: (Int) -> Unit,
    maxBarWidth: Dp = 360.dp,
    modifier: Modifier = Modifier,
) {
    if (tabs.isEmpty()) return
    val safeIndex = selectedIndex.coerceIn(0, tabs.lastIndex)
    val motionScheme = MaterialTheme.motionScheme
    val scheme = MaterialTheme.colorScheme
    val isDark = remember(scheme.background) { scheme.background.luminance() < 0.5f }
    val haptics = LocalHapticFeedback.current

    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = scheme.surfaceContainerHigh,
            contentColor = scheme.onSurface,
            border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.45f)),
            tonalElevation = 2.dp,
            shadowElevation = if (isDark) 4.dp else 6.dp,
            modifier = Modifier
                .widthIn(max = maxBarWidth)
                .fillMaxWidth()
                .height(64.dp),
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(4.dp),
            ) {
                val slotWidth = maxWidth / tabs.size
                val indicatorModifier = if (pageOffsetProvider != null) {
                    Modifier.offset {
                        val pos = pageOffsetProvider().coerceIn(0f, tabs.lastIndex.toFloat())
                        IntOffset((slotWidth.toPx() * pos).roundToInt(), 0)
                    }
                } else {
                    val indicatorOffset by animateDpAsState(
                        targetValue = slotWidth * safeIndex,
                        animationSpec = if (reducedMotion) {
                            snap()
                        } else {
                            spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMediumLow,
                            )
                        },
                        label = "pillIndicatorOffset",
                    )
                    Modifier.offset { IntOffset(indicatorOffset.toPx().roundToInt(), 0) }
                }

                Surface(
                    shape = CircleShape,
                    color = scheme.primaryContainer,
                    border = BorderStroke(1.dp, scheme.primary.copy(alpha = if (isDark) 0.48f else 0.30f)),
                    modifier = indicatorModifier
                        .width(slotWidth)
                        .fillMaxHeight(),
                ) {}

                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    tabs.forEachIndexed { index, item ->
                        val isSelected = index == safeIndex
                        val contentColor by animateColorAsState(
                            targetValue = if (isSelected) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
                            animationSpec = if (reducedMotion) snap() else motionScheme.fastEffectsSpec(),
                            label = "pillItemColor",
                        )
                        val interaction = remember(item.id) { MutableInteractionSource() }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(CircleShape)
                                .semantics { selected = isSelected }
                                .clickable(
                                    interactionSource = interaction,
                                    indication = null,
                                    role = Role.Tab,
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSelectIndex(index)
                                    },
                                )
                                .padding(horizontal = 2.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                        ) {
                            Icon(
                                imageVector = if (isSelected) item.selectedIcon else item.unselectedIcon,
                                contentDescription = null,
                                tint = contentColor,
                                modifier = Modifier.size(21.dp),
                            )
                            Text(
                                text = item.label,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = if (tabs.size >= 4) 11.sp else 12.sp,
                                    letterSpacing = 0.sp,
                                ),
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                color = contentColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

const val DEFAULT_COMPACT_PUSH_DURATION_MS = 2_600L

private val nextCompactPushId = AtomicLong(1L)

data class CompactPushState(
    val id: Long = nextCompactPushId.getAndIncrement(),
    val title: String,
    val body: String,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
    val dedupKey: String? = null,
    val remainingMs: Long = DEFAULT_COMPACT_PUSH_DURATION_MS,
)

/**
 * Fila estilo Morphe para banners compactos sobrepostos no topo da tela (testável em JVM pura).
 *
 * Convenção de ordem: o índice `0` ([front]) é SEMPRE o banner da frente (topo visível da pilha,
 * interativo e único com contagem regressiva ativa). Os índices `1..lastIndex` são os banners
 * cobertos logo atrás, mantendo seu `remainingMs` congelado até serem promovidos à frente.
 */
class CompactPushBannerQueue(
    val maxSize: Int = DEFAULT_MAX_SIZE,
    private val onChanged: ((List<CompactPushState>) -> Unit)? = null,
) {
    init {
        require(maxSize >= 1) { "maxSize deve ser >= 1" }
    }

    private val lock = Any()
    private var _items: List<CompactPushState> = emptyList()

    val items: List<CompactPushState>
        get() = synchronized(lock) { _items }

    val front: CompactPushState?
        get() = synchronized(lock) { _items.firstOrNull() }

    val size: Int
        get() = synchronized(lock) { _items.size }

    val isEmpty: Boolean
        get() = synchronized(lock) { _items.isEmpty() }

    /**
     * Insere [push] imediatamente na frente (índice `0`), sem esperar o banner anterior sumir.
     * Se já houver banner com o mesmo `dedupKey` não vazio (ou mesmo `title + body`), substitui
     * e promove para a frente renovando seu tempo, sem duplicar entradas na pilha.
     */
    fun enqueue(push: CompactPushState): List<CompactPushState> {
        val normalized = if (push.remainingMs <= 0L) {
            push.copy(remainingMs = DEFAULT_COMPACT_PUSH_DURATION_MS)
        } else {
            push
        }
        val next = synchronized(lock) {
            val remaining = _items.filterNot { existing -> matchesForDedup(existing, normalized) }
            (listOf(normalized) + remaining).take(maxSize).also { _items = it }
        }
        onChanged?.invoke(next)
        return next
    }

    /**
     * Avança o tempo em [elapsedMs] SOMENTE no banner da frente (índice `0`), exceto quando
     * [frontPaused] for `true`. Todos os banners cobertos mantêm `remainingMs` congelado.
     */
    fun tick(elapsedMs: Long, frontPaused: Boolean = false): List<CompactPushState> {
        var changed = false
        val next = synchronized(lock) {
            if (elapsedMs <= 0L || frontPaused || _items.isEmpty()) {
                return@synchronized _items
            }
            changed = true
            val currentFront = _items.first()
            val updatedRemaining = currentFront.remainingMs - elapsedMs
            val updatedList = if (updatedRemaining <= 0L) {
                _items.drop(1)
            } else {
                listOf(currentFront.copy(remainingMs = updatedRemaining)) + _items.drop(1)
            }
            _items = updatedList
            updatedList
        }
        if (changed) {
            onChanged?.invoke(next)
        }
        return next
    }

    fun dismiss(id: Long): List<CompactPushState> {
        var changed = false
        val next = synchronized(lock) {
            val filtered = _items.filterNot { it.id == id }
            if (filtered.size != _items.size) {
                changed = true
                _items = filtered
            }
            _items
        }
        if (changed) {
            onChanged?.invoke(next)
        }
        return next
    }

    fun clearAll(): List<CompactPushState> {
        var changed = false
        synchronized(lock) {
            if (_items.isNotEmpty()) {
                changed = true
                _items = emptyList()
            }
        }
        if (changed) {
            onChanged?.invoke(emptyList())
        }
        return emptyList()
    }

    private fun matchesForDedup(existing: CompactPushState, incoming: CompactPushState): Boolean {
        if (existing.id == incoming.id) return true
        val inKey = incoming.dedupKey?.trim()?.takeIf { it.isNotEmpty() }
        val exKey = existing.dedupKey?.trim()?.takeIf { it.isNotEmpty() }
        if (inKey != null && inKey == exKey) return true
        if (inKey != null && exKey != null) return false
        return existing.title == incoming.title && existing.body == incoming.body
    }

    companion object {
        const val DEFAULT_MAX_SIZE = 5
        const val MAX_VISIBLE_BANNERS = 3
    }
}

internal val REAR_BANNER_COMPACT_HEIGHT_DP = 78.dp

internal fun computeStackedBannerOffsetDp(
    frontHeightDp: Dp,
    rearHeightDp: Dp = REAR_BANNER_COMPACT_HEIGHT_DP,
    depth: Int,
): Dp {
    if (depth <= 0) return 0.dp
    val peekStepDp = when (depth) {
        1 -> 8.dp
        else -> 15.dp
    }
    val effectiveFront = frontHeightDp.coerceAtLeast(rearHeightDp)
    return (effectiveFront - rearHeightDp + peekStepDp).coerceAtLeast(peekStepDp)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun CompactPushBannerStack(
    banners: List<CompactPushState>,
    reducedMotion: Boolean,
    onDismiss: (Long) -> Unit,
    onInteractionChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val motionScheme = MaterialTheme.motionScheme
    val density = LocalDensity.current
    var retainedVisible by remember { mutableStateOf<List<CompactPushState>>(emptyList()) }
    var frontSurfaceHeightPx by remember { mutableIntStateOf(0) }
    if (banners.isNotEmpty()) {
        retainedVisible = banners.take(CompactPushBannerQueue.MAX_VISIBLE_BANNERS)
    }

    AnimatedVisibility(
        visible = banners.isNotEmpty(),
        enter = if (reducedMotion) {
            fadeIn(snap())
        } else {
            slideInVertically(
                animationSpec = PkgStudioMotion.pagerSnapSpec(),
                initialOffsetY = { -it },
            ) + fadeIn(motionScheme.fastEffectsSpec())
        },
        exit = if (reducedMotion) {
            fadeOut(snap())
        } else {
            slideOutVertically(
                animationSpec = PkgStudioMotion.pagerSnapSpec(),
                targetOffsetY = { -it },
            ) + fadeOut(motionScheme.fastEffectsSpec())
        },
        modifier = modifier,
    ) {
        val visibleSlice = if (banners.isNotEmpty()) {
            banners.take(CompactPushBannerQueue.MAX_VISIBLE_BANNERS)
        } else {
            retainedVisible
        }
        val frontHeightDp = if (frontSurfaceHeightPx > 0) {
            with(density) { frontSurfaceHeightPx.toDp() }
        } else {
            REAR_BANNER_COMPACT_HEIGHT_DP
        }
        val extraBottomPeek = when {
            visibleSlice.size >= 3 -> 16.dp
            visibleSlice.size == 2 -> 9.dp
            else -> 0.dp
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = extraBottomPeek),
            contentAlignment = Alignment.TopCenter,
        ) {
            visibleSlice.forEachIndexed { depth, item ->
                key(item.id) {
                    val isFront = depth == 0 && banners.isNotEmpty()
                    val targetOffsetDp = computeStackedBannerOffsetDp(
                        frontHeightDp = frontHeightDp,
                        rearHeightDp = REAR_BANNER_COMPACT_HEIGHT_DP,
                        depth = depth,
                    )
                    val targetScale = when (depth) {
                        0 -> 1f
                        1 -> 0.95f
                        else -> 0.90f
                    }
                    val targetAlpha = when (depth) {
                        0 -> 1f
                        1 -> 0.88f
                        else -> 0.74f
                    }
                    val animatedOffsetDp by animateDpAsState(
                        targetValue = targetOffsetDp,
                        animationSpec = if (reducedMotion) snap() else motionScheme.fastSpatialSpec(),
                        label = "morpheStackOffsetY",
                    )
                    val animatedScale by animateFloatAsState(
                        targetValue = targetScale,
                        animationSpec = if (reducedMotion) snap() else motionScheme.fastSpatialSpec(),
                        label = "morpheStackScale",
                    )
                    val animatedAlpha by animateFloatAsState(
                        targetValue = targetAlpha,
                        animationSpec = if (reducedMotion) snap() else motionScheme.fastEffectsSpec(),
                        label = "morpheStackAlpha",
                    )
                    val layerModifier = Modifier
                        .fillMaxWidth()
                        .zIndex((CompactPushBannerQueue.MAX_VISIBLE_BANNERS - depth).toFloat())
                        .graphicsLayer {
                            transformOrigin = if (depth == 0) TransformOrigin.Center else TransformOrigin(0.5f, 1f)
                            translationY = animatedOffsetDp.toPx()
                            scaleX = animatedScale
                            scaleY = animatedScale
                            alpha = animatedAlpha
                        }

                    if (isFront) {
                        SwipeDismissNotificationContainer(
                            onDismiss = { onDismiss(item.id) },
                            dismissKey = item.id,
                            enabled = true,
                            allowSwipeUp = true,
                            reducedMotion = reducedMotion,
                            onInteractionChange = onInteractionChange,
                            modifier = layerModifier,
                        ) {
                            CompactPushBannerCard(
                                current = item,
                                isFront = true,
                                onDismiss = { onDismiss(item.id) },
                                onFrontHeightMeasured = { heightPx ->
                                    if (heightPx > 0 && heightPx != frontSurfaceHeightPx) {
                                        frontSurfaceHeightPx = heightPx
                                    }
                                },
                            )
                        }
                    } else {
                        Box(
                            modifier = layerModifier.clearAndSetSemantics {},
                        ) {
                            CompactPushBannerCard(
                                current = item,
                                isFront = false,
                                onDismiss = {},
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CompactPushBannerCard(
    current: CompactPushState,
    isFront: Boolean,
    onDismiss: () -> Unit,
    onFrontHeightMeasured: (Int) -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val hasAction = isFront && !current.actionLabel.isNullOrBlank() && current.onAction != null
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = scheme.surfaceContainerHighest,
        contentColor = scheme.onSurface,
        border = BorderStroke(1.dp, scheme.primary.copy(alpha = if (isFront) 0.35f else 0.24f)),
        shadowElevation = if (isFront) 10.dp else 6.dp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .then(
                if (isFront) {
                    Modifier
                        .heightIn(min = REAR_BANNER_COMPACT_HEIGHT_DP)
                        .onSizeChanged { size -> onFrontHeightMeasured(size.height) }
                } else {
                    Modifier.height(REAR_BANNER_COMPACT_HEIGHT_DP)
                },
            ),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            val stackActionBelow = hasAction && (
                maxWidth < 420.dp ||
                    (current.actionLabel?.length ?: 0) > 10 ||
                    density.fontScale > 1.1f
                )
            if (stackActionBelow) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_celldroidkit_logo),
                            contentDescription = null,
                            tint = scheme.primary,
                            modifier = Modifier
                                .padding(top = 2.dp)
                                .size(36.dp),
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(
                                text = current.title,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = current.body,
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.action_close),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        FilledTonalButton(
                            onClick = {
                                val cb = current.onAction ?: return@FilledTonalButton
                                onDismiss()
                                cb()
                            },
                            shapes = ButtonDefaults.shapes(),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            modifier = Modifier.heightIn(min = 40.dp),
                        ) {
                            Text(
                                text = current.actionLabel.orEmpty(),
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_celldroidkit_logo),
                        contentDescription = null,
                        tint = scheme.primary,
                        modifier = Modifier.size(36.dp),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = current.title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = if (isFront) Int.MAX_VALUE else 1,
                            overflow = if (isFront) TextOverflow.Clip else TextOverflow.Ellipsis,
                        )
                        Text(
                            text = current.body,
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                            maxLines = if (isFront) Int.MAX_VALUE else 1,
                            overflow = if (isFront) TextOverflow.Clip else TextOverflow.Ellipsis,
                        )
                    }
                    if (hasAction) {
                        FilledTonalButton(
                            onClick = {
                                val cb = current.onAction ?: return@FilledTonalButton
                                onDismiss()
                                cb()
                            },
                            shapes = ButtonDefaults.shapes(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(
                                text = current.actionLabel.orEmpty(),
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                            )
                        }
                    }
                    if (isFront) {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.action_close),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun CompactPushBanner(
    push: CompactPushState?,
    reducedMotion: Boolean,
    onDismiss: () -> Unit,
    onInteractionChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    CompactPushBannerStack(
        banners = listOfNotNull(push),
        reducedMotion = reducedMotion,
        onDismiss = { onDismiss() },
        onInteractionChange = onInteractionChange,
        modifier = modifier,
    )
}
