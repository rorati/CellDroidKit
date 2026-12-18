package dev.celldroid.kit.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class PinDirection { TOP, RIGHT, BOTTOM, LEFT }

private data class ChipPinSpec(
    val direction: PinDirection,
    val start: Float,
    val end: Float,
    val wallEdge: Float,
    val tipEdge: Float,
    val startDelayMs: Long,
)

private val CHIP_PINS = listOf(
    // Borda superior (esquerda -> direita)
    ChipPinSpec(PinDirection.TOP, start = 134f, end = 160f, wallEdge = 50f, tipEdge = 1f, startDelayMs = 20L),
    ChipPinSpec(PinDirection.TOP, start = 225f, end = 250f, wallEdge = 50f, tipEdge = 1f, startDelayMs = 46L),
    ChipPinSpec(PinDirection.TOP, start = 314f, end = 340f, wallEdge = 50f, tipEdge = 1f, startDelayMs = 70L),
    // Borda direita (cima -> baixo)
    ChipPinSpec(PinDirection.RIGHT, start = 151f, end = 178.5f, wallEdge = 427f, tipEdge = 477f, startDelayMs = 92L),
    ChipPinSpec(PinDirection.RIGHT, start = 236f, end = 263f, wallEdge = 427f, tipEdge = 477f, startDelayMs = 112L),
    ChipPinSpec(PinDirection.RIGHT, start = 321f, end = 349f, wallEdge = 427f, tipEdge = 477f, startDelayMs = 130L),
    // Borda inferior (direita -> esquerda)
    ChipPinSpec(PinDirection.BOTTOM, start = 313f, end = 339f, wallEdge = 448f, tipEdge = 498f, startDelayMs = 148L),
    ChipPinSpec(PinDirection.BOTTOM, start = 226f, end = 252f, wallEdge = 448f, tipEdge = 498f, startDelayMs = 164L),
    ChipPinSpec(PinDirection.BOTTOM, start = 139.5f, end = 165f, wallEdge = 448f, tipEdge = 498f, startDelayMs = 180L),
    // Borda esquerda (baixo -> cima)
    ChipPinSpec(PinDirection.LEFT, start = 321f, end = 349f, wallEdge = 49f, tipEdge = 1f, startDelayMs = 196L),
    ChipPinSpec(PinDirection.LEFT, start = 236f, end = 263f, wallEdge = 49f, tipEdge = 1f, startDelayMs = 212L),
    ChipPinSpec(PinDirection.LEFT, start = 151f, end = 178.5f, wallEdge = 49f, tipEdge = 1f, startDelayMs = 228L),
)

private const val WRENCH_PATH_DATA =
    "M202.785 446.000 L203.427 403.750 " +
        "C203.780 394.262 204.166 364.820 204.284 338.323 " +
        "L204.500 290.146 L188.000 273.323 " +
        "C178.284 263.417 170.121 254.148 168.145 250.779 " +
        "C159.684 236.348 156.087 221.108 157.813 207.000 " +
        "C160.627 183.998 169.239 169.230 190.864 150.324 " +
        "C199.063 143.156 202.063 141.735 203.691 144.250 " +
        "C204.136 144.938 204.725 159.875 205.000 177.445 " +
        "L205.500 209.391 L216.000 215.739 " +
        "C221.775 219.230 229.331 223.691 232.792 225.653 " +
        "L239.084 229.219 L256.042 219.062 L273.000 208.905 " +
        "L273.000 177.643 " +
        "C273.000 143.719 273.244 142.072 278.094 143.328 " +
        "C281.381 144.178 297.784 159.608 303.536 167.259 " +
        "C320.639 190.012 324.497 218.905 313.584 242.524 " +
        "C308.403 253.738 302.677 261.150 289.035 274.303 " +
        "C282.339 280.758 276.220 287.269 275.436 288.770 " +
        "C273.792 291.922 273.547 322.163 274.664 384.250 " +
        "L275.324 446.000 Z"

private fun buildInnerCavityPath(): Path = Path().apply {
    moveTo(118.551f, 76f)
    lineTo(358.480f, 76f)
    lineTo(400.5f, 119.5f)
    lineTo(400.5f, 376f)
    lineTo(358.911f, 421f)
    lineTo(118.482f, 421f)
    lineTo(75f, 377f)
    lineTo(75f, 119.551f)
    close()
}

private fun buildChipFramePath(innerCavity: Path): Path = Path().apply {
    fillType = PathFillType.EvenOdd
    // Contorno externo chanfrado do chip
    moveTo(108f, 50f)
    lineTo(368f, 50f)
    lineTo(427f, 110f)
    lineTo(427f, 387f)
    lineTo(369f, 448f)
    lineTo(107f, 448f)
    lineTo(49f, 387f)
    lineTo(49f, 110f)
    close()
    // Cavidade interna vazada (subtraída por EvenOdd)
    addPath(innerCavity)
}

/**
 * Abertura animada curta (~940 ms) da logo vetorial do CellDroidKit:
 * os 12 pinos emergem em onda horária ao redor do chip enquanto a chave inglesa
 * gira suavemente até encaixar no centro e transiciona para a tela inicial.
 */
@Composable
fun CellDroidLaunchSplashOverlay(
    visible: Boolean,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!visible) return

    val reducedMotion = rememberReducedMotion()
    val scheme = MaterialTheme.colorScheme
    val bgColor = scheme.background
    val logoColor = scheme.onBackground

    val chipFrameAlpha = remember { Animatable(if (reducedMotion) 1f else 0.85f) }
    val chipFrameScale = remember { Animatable(if (reducedMotion) 1f else 0.94f) }
    val pinProgress = remember { CHIP_PINS.map { Animatable(if (reducedMotion) 1f else 0f) } }
    val wrenchAlpha = remember { Animatable(if (reducedMotion) 1f else 0f) }
    val wrenchRotation = remember { Animatable(if (reducedMotion) 0f else -26f) }
    val wrenchScale = remember { Animatable(if (reducedMotion) 1f else 0.88f) }
    val overlayAlpha = remember { Animatable(1f) }
    val overlayScale = remember { Animatable(1f) }

    val innerCavityPath = remember { buildInnerCavityPath() }
    val chipFramePath = remember { buildChipFramePath(innerCavityPath) }
    val wrenchPath = remember { PathParser().parsePathString(WRENCH_PATH_DATA).toPath() }

    LaunchedEffect(reducedMotion) {
        if (reducedMotion) {
            delay(180L)
            overlayAlpha.animateTo(0f, animationSpec = tween(140, easing = FastOutLinearInEasing))
            onFinished()
            return@LaunchedEffect
        }

        coroutineScope {
            // Âncora inicial do quadro do chip
            launch {
                chipFrameAlpha.animateTo(1f, tween(180, easing = FastOutSlowInEasing))
            }
            launch {
                chipFrameScale.animateTo(1f, tween(220, easing = FastOutSlowInEasing))
            }

            // Onda horária dos 12 pinos (concluída por volta de 370 ms)
            CHIP_PINS.forEachIndexed { index, spec ->
                launch {
                    delay(spec.startDelayMs)
                    pinProgress[index].animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing),
                    )
                }
            }

            // Chave inglesa surge e gira levemente até encaixar no centro (~250..680 ms)
            launch {
                delay(240L)
                launch {
                    wrenchAlpha.animateTo(1f, tween(120, easing = FastOutSlowInEasing))
                }
                launch {
                    wrenchScale.animateTo(1f, tween(240, easing = FastOutSlowInEasing))
                }
                wrenchRotation.animateTo(
                    targetValue = 0f,
                    animationSpec = spring(
                        dampingRatio = 0.68f,
                        stiffness = Spring.StiffnessMediumLow,
                    ),
                )
            }

            // Saída simultânea garantindo duração total <= 1 segundo (940 ms)
            delay(760L)
            launch {
                overlayScale.animateTo(1.04f, tween(180, easing = FastOutLinearInEasing))
            }
            overlayAlpha.animateTo(0f, tween(180, easing = FastOutLinearInEasing))
        }
        onFinished()
    }

    val curtainAlpha = overlayAlpha.value.coerceIn(0f, 1f)
    if (curtainAlpha <= 0f) return

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(bgColor.copy(alpha = curtainAlpha)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(width = 160.dp, height = 166.dp)) {
            val sx = size.width / 480f
            val sy = size.height / 500f
            val combinedScale = chipFrameScale.value * overlayScale.value

            scale(scaleX = combinedScale, scaleY = combinedScale, pivot = center) {
                scale(scaleX = sx, scaleY = sy, pivot = Offset.Zero) {
                    val frameColor = Color(
                        red = logoColor.red,
                        green = logoColor.green,
                        blue = logoColor.blue,
                        alpha = logoColor.alpha * chipFrameAlpha.value * curtainAlpha,
                    )

                    // 1. Quadro chanfrado do chip
                    drawPath(path = chipFramePath, color = frameColor)

                    // 2. Pinos arredondados emergindo ao redor do chip
                    CHIP_PINS.forEachIndexed { index, spec ->
                        val p = pinProgress[index].value.coerceIn(0f, 1f)
                        if (p > 0.01f) {
                            val pinAlpha = (p * 1.4f).coerceIn(0f, 1f) * curtainAlpha
                            val pinColor = logoColor.copy(alpha = logoColor.alpha * pinAlpha)
                            val pinSpan = 50f * p
                            when (spec.direction) {
                                PinDirection.TOP -> {
                                    val topY = spec.wallEdge - pinSpan
                                    drawRoundRect(
                                        color = pinColor,
                                        topLeft = Offset(spec.start, topY),
                                        size = Size(spec.end - spec.start, (spec.wallEdge + 6f) - topY),
                                        cornerRadius = CornerRadius(13f, 13f),
                                    )
                                }
                                PinDirection.RIGHT -> {
                                    drawRoundRect(
                                        color = pinColor,
                                        topLeft = Offset(spec.wallEdge - 6f, spec.start),
                                        size = Size(pinSpan + 6f, spec.end - spec.start),
                                        cornerRadius = CornerRadius(13f, 13f),
                                    )
                                }
                                PinDirection.BOTTOM -> {
                                    drawRoundRect(
                                        color = pinColor,
                                        topLeft = Offset(spec.start, spec.wallEdge - 6f),
                                        size = Size(spec.end - spec.start, pinSpan + 6f),
                                        cornerRadius = CornerRadius(13f, 13f),
                                    )
                                }
                                PinDirection.LEFT -> {
                                    val leftX = spec.wallEdge - pinSpan
                                    drawRoundRect(
                                        color = pinColor,
                                        topLeft = Offset(leftX, spec.start),
                                        size = Size((spec.wallEdge + 6f) - leftX, spec.end - spec.start),
                                        cornerRadius = CornerRadius(13f, 13f),
                                    )
                                }
                            }
                        }
                    }

                    // 3. Chave inglesa central girando suavemente e encaixada na cavidade interna
                    val wAlpha = wrenchAlpha.value.coerceIn(0f, 1f) * curtainAlpha
                    if (wAlpha > 0.01f) {
                        clipPath(innerCavityPath) {
                            withTransform({
                                val pivot = Offset(239f, 350f)
                                scale(scaleX = wrenchScale.value, scaleY = wrenchScale.value, pivot = pivot)
                                rotate(degrees = wrenchRotation.value, pivot = pivot)
                            }) {
                                drawPath(
                                    path = wrenchPath,
                                    color = logoColor.copy(alpha = logoColor.alpha * wAlpha),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
