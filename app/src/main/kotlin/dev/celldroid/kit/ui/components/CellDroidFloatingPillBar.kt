package dev.celldroid.kit.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.celldroid.kit.R
import dev.celldroid.kit.ui.theme.PkgStudioMotion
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

data class CompactPushState(
    val id: Long = System.nanoTime(),
    val title: String,
    val body: String,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun CompactPushBanner(
    push: CompactPushState?,
    reducedMotion: Boolean,
    onDismiss: () -> Unit,
    onInteractionChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val motionScheme = MaterialTheme.motionScheme
    val scheme = MaterialTheme.colorScheme
    var retained by remember { androidx.compose.runtime.mutableStateOf(push) }
    if (push != null) retained = push

    AnimatedVisibility(
        visible = push != null,
        enter = if (reducedMotion) {
            fadeIn(tween(80))
        } else {
            slideInVertically(
                animationSpec = PkgStudioMotion.pagerSnapSpec(),
                initialOffsetY = { -it },
            ) + fadeIn(motionScheme.fastEffectsSpec())
        },
        exit = if (reducedMotion) {
            fadeOut(tween(80))
        } else {
            slideOutVertically(
                animationSpec = PkgStudioMotion.pagerSnapSpec(),
                targetOffsetY = { -it },
            ) + fadeOut(motionScheme.fastEffectsSpec())
        },
        modifier = modifier,
    ) {
        val current = retained ?: return@AnimatedVisibility
        SwipeDismissNotificationContainer(
            onDismiss = onDismiss,
            dismissKey = current.id,
            allowSwipeUp = true,
            reducedMotion = reducedMotion,
            onInteractionChange = onInteractionChange,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Surface(
            shape = RoundedCornerShape(22.dp),
            color = scheme.surfaceContainerHighest,
            contentColor = scheme.onSurface,
            border = BorderStroke(1.dp, scheme.primary.copy(alpha = 0.35f)),
            shadowElevation = 10.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 78.dp)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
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
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = current.body,
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!current.actionLabel.isNullOrBlank() && current.onAction != null) {
                    FilledTonalButton(
                        onClick = {
                            val cb = current.onAction
                            onDismiss()
                            cb()
                        },
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = current.actionLabel,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                        )
                    }
                }
                IconButton(
                    onClick = onDismiss,
                ) {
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
