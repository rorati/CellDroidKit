package dev.celldroid.kit.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import kotlin.math.abs
import kotlin.math.sign
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * Contêiner de notificação dispensável com gesto 1:1 sem quique (horizontal e, opcionalmente,
 * arrastar para cima). Preserva cliques em botões internos e pausa temporizadores durante o toque.
 */
@Composable
fun SwipeDismissNotificationContainer(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    dismissKey: Any? = Unit,
    enabled: Boolean = true,
    allowSwipeUp: Boolean = false,
    reducedMotion: Boolean = false,
    onInteractionChange: (Boolean) -> Unit = {},
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val currentOnInteractionChange by rememberUpdatedState(onInteractionChange)
    val dismissLabel = stringResource(R.string.action_dismiss)
    val minFlingVelocityPx = with(density) { 520.dp.toPx() }
    val minHorizontalThresholdPx = with(density) { 96.dp.toPx() }
    val minVerticalThresholdPx = with(density) { 44.dp.toPx() }

    val offsetX = remember(dismissKey) { Animatable(0f) }
    val offsetY = remember(dismissKey) { Animatable(0f) }
    var widthPx by remember { mutableIntStateOf(0) }
    var heightPx by remember { mutableIntStateOf(0) }

    val gestureModifier = if (!enabled) {
        Modifier
    } else {
        Modifier.pointerInput(dismissKey, allowSwipeUp, reducedMotion) {
            val touchSlop = viewConfiguration.touchSlop
            val velocityTracker = VelocityTracker()
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                currentOnInteractionChange(true)
                velocityTracker.resetTracking()
                velocityTracker.addPosition(down.uptimeMillis, down.position)

                var axisLocked: Int = 0 // 0 = undecided, 1 = horizontal, 2 = vertical up, -1 = ignored
                try {
                    val pointerId = down.id
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                        if (!change.pressed) {
                            break
                        }
                        if (axisLocked == -1) {
                            continue
                        }
                        velocityTracker.addPosition(change.uptimeMillis, change.position)
                        val totalDx = change.position.x - down.position.x
                        val totalDy = change.position.y - down.position.y

                        if (axisLocked == 0) {
                            if (abs(totalDx) > touchSlop && abs(totalDx) >= abs(totalDy)) {
                                axisLocked = 1
                                change.consume()
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    offsetY.snapTo(0f)
                                    offsetX.snapTo(totalDx)
                                }
                            } else if (allowSwipeUp && totalDy < -touchSlop && abs(totalDy) > abs(totalDx)) {
                                axisLocked = 2
                                change.consume()
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    offsetX.snapTo(0f)
                                    offsetY.snapTo(totalDy.coerceAtMost(0f))
                                }
                            } else if (abs(totalDy) > touchSlop && abs(totalDy) > abs(totalDx)) {
                                axisLocked = -1
                            }
                        } else if (axisLocked == 1) {
                            val delta = change.positionChange()
                            if (delta.x != 0f || delta.y != 0f) {
                                change.consume()
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    offsetX.snapTo((offsetX.value + delta.x))
                                }
                            }
                        } else if (axisLocked == 2) {
                            val delta = change.positionChange()
                            if (delta.y != 0f || delta.x != 0f) {
                                change.consume()
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    offsetY.snapTo((offsetY.value + delta.y).coerceAtMost(0f))
                                }
                            }
                        }
                    }

                    if (axisLocked == 1) {
                        val velocity = velocityTracker.calculateVelocity()
                        val currentX = offsetX.value
                        val thresholdX = (widthPx * 0.35f).coerceAtLeast(minHorizontalThresholdPx)
                        val shouldDismiss = abs(currentX) >= thresholdX ||
                            (abs(velocity.x) >= minFlingVelocityPx && currentX * velocity.x > 0f)
                        if (shouldDismiss) {
                            val direction = if (currentX != 0f) currentX.sign else velocity.x.sign
                            val targetX = direction * widthPx.coerceAtLeast(480).toFloat() * 1.15f
                            scope.launch {
                                if (reducedMotion) {
                                    offsetX.snapTo(targetX)
                                } else {
                                    offsetX.animateTo(
                                        targetValue = targetX,
                                        animationSpec = tween(durationMillis = 180, easing = FastOutLinearInEasing),
                                    )
                                }
                                currentOnDismiss()
                            }
                        } else {
                            scope.launch {
                                if (reducedMotion) {
                                    offsetX.snapTo(0f)
                                } else {
                                    offsetX.animateTo(
                                        targetValue = 0f,
                                        animationSpec = spring(
                                            dampingRatio = Spring.DampingRatioNoBouncy,
                                            stiffness = Spring.StiffnessMedium,
                                        ),
                                    )
                                }
                            }
                        }
                    } else if (axisLocked == 2) {
                        val velocity = velocityTracker.calculateVelocity()
                        val currentY = offsetY.value
                        val thresholdY = (heightPx * 0.35f).coerceAtLeast(minVerticalThresholdPx)
                        val shouldDismiss = currentY <= -thresholdY ||
                            (velocity.y <= -minFlingVelocityPx && currentY < 0f)
                        if (shouldDismiss) {
                            val targetY = -heightPx.coerceAtLeast(180).toFloat() * 1.25f
                            scope.launch {
                                if (reducedMotion) {
                                    offsetY.snapTo(targetY)
                                } else {
                                    offsetY.animateTo(
                                        targetValue = targetY,
                                        animationSpec = tween(durationMillis = 180, easing = FastOutLinearInEasing),
                                    )
                                }
                                currentOnDismiss()
                            }
                        } else {
                            scope.launch {
                                if (reducedMotion) {
                                    offsetY.snapTo(0f)
                                } else {
                                    offsetY.animateTo(
                                        targetValue = 0f,
                                        animationSpec = spring(
                                            dampingRatio = Spring.DampingRatioNoBouncy,
                                            stiffness = Spring.StiffnessMedium,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                } finally {
                    currentOnInteractionChange(false)
                }
            }
        }
    }

    Box(
        modifier = modifier
            .onSizeChanged {
                widthPx = it.width
                heightPx = it.height
            }
            .semantics {
                if (enabled) {
                    customActions = listOf(
                        CustomAccessibilityAction(dismissLabel) {
                            currentOnDismiss()
                            true
                        },
                    )
                }
            }
            .graphicsLayer {
                val tx = offsetX.value
                val ty = offsetY.value
                translationX = tx
                translationY = ty
                val progressX = if (widthPx > 0) (abs(tx) / widthPx.toFloat()).coerceIn(0f, 1f) else 0f
                val progressY = if (heightPx > 0) (abs(ty) / heightPx.toFloat()).coerceIn(0f, 1f) else 0f
                alpha = 1f - maxOf(progressX, progressY) * 0.72f
            }
            .then(gestureModifier),
    ) {
        content()
    }
}
