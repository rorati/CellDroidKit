package dev.celldroid.kit.ui.components

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Air
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.celldroid.core.net.ConsoleFanMode
import dev.celldroid.core.net.ConsoleProbeResult
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.expressivePressScale
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class ConsoleVisualKind {
    IDLE,
    BUSY,
    CONNECTED,
    ERROR,
}

private const val CONSOLE_ICON_REVERT_MS = 5_000L
private const val CONSOLE_CONFIRMATION_EXIT_MS = 220
private val nextConsoleAnchorId = AtomicLong(1L)

internal data class ConsoleVisualKey(
    val kind: ConsoleVisualKind,
    val identity: String,
)

internal data class ConsoleBalloonSnapshot(
    val key: ConsoleVisualKey,
    val consoleName: String,
    val host: String,
)

internal data class ConsoleChipAnchorRecord(
    val scopeKey: String,
    val centerXInRoot: Float,
    val bottomYInRoot: Float,
)

@Stable
class ConsoleBalloonAnchorScope(
    val key: String = "default",
    val pageOffsetXInContainer: () -> Float = { 0f },
)

val LocalConsoleBalloonAnchorScope = compositionLocalOf { ConsoleBalloonAnchorScope() }

private fun ConsoleConnectionState.toVisualKey(): ConsoleVisualKey = when (this) {
    is ConsoleConnectionState.Disconnected -> ConsoleVisualKey(ConsoleVisualKind.IDLE, "idle")
    is ConsoleConnectionState.Scanning -> ConsoleVisualKey(ConsoleVisualKind.BUSY, "busy")
    is ConsoleConnectionState.Connecting -> ConsoleVisualKey(ConsoleVisualKind.BUSY, "busy")
    is ConsoleConnectionState.Connected -> ConsoleVisualKey(
        ConsoleVisualKind.CONNECTED,
        "$confirmationEpoch|$profileId|$host:$port",
    )
    is ConsoleConnectionState.Offline -> ConsoleVisualKey(
        ConsoleVisualKind.ERROR,
        host,
    )
}

/**
 * Estado compartilhado de animação do botão de conexão e do balão de confirmação entre todas as telas.
 * Permite que a varredura de 360°, o pulso laranja e o balão de 5s continuem do ponto exato ao alternar
 * abas ou abrir ferramentas e módulos, sem reiniciar por recomposição ou polling.
 */
@Stable
class ConsoleSelectorVisualState {
    var currentKind by mutableStateOf(ConsoleVisualKind.IDLE)
        internal set

    // Só o ícone é temporário. O anel e a acessibilidade seguem o estado real.
    var iconKind by mutableStateOf(ConsoleVisualKind.IDLE)
        internal set

    internal var balloonSnapshot by mutableStateOf<ConsoleBalloonSnapshot?>(null)

    var isBalloonMounted by mutableStateOf(false)
        internal set

    val sweepProgress = Animatable(0f)
    val pulseProgress = Animatable(0f)
    val balloonWipeProgress = Animatable(0f)
    val balloonTextAlpha = Animatable(0f)
    val balloonStripeProgress = Animatable(0f)
    val balloonStripeAlpha = Animatable(0f)
    val balloonDiffuseGlowAlpha = Animatable(0f)
    val balloonExitAlpha = Animatable(1f)

    private val anchors = mutableStateMapOf<Long, ConsoleChipAnchorRecord>()

    internal var initialized: Boolean = false
    internal var lastSeenKey: ConsoleVisualKey? = null
    internal var lastCompletedKey: Any? = null
    internal var activeIconKey: ConsoleVisualKey? = null
    internal var activeBalloonKey: ConsoleVisualKey? = null
    internal var settledIconKey: ConsoleVisualKey? = null
    internal var iconStartedMark: TimeMark? = null
    internal var balloonStartedMark: TimeMark? = null

    internal fun updateAnchor(
        id: Long,
        scopeKey: String,
        centerXInRoot: Float,
        bottomYInRoot: Float,
    ) {
        val prev = anchors[id]
        if (
            prev == null ||
            prev.scopeKey != scopeKey ||
            kotlin.math.abs(prev.centerXInRoot - centerXInRoot) > 0.5f ||
            kotlin.math.abs(prev.bottomYInRoot - bottomYInRoot) > 0.5f
        ) {
            anchors[id] = ConsoleChipAnchorRecord(
                scopeKey = scopeKey,
                centerXInRoot = centerXInRoot,
                bottomYInRoot = bottomYInRoot,
            )
        }
    }

    internal fun removeAnchor(id: Long) {
        anchors.remove(id)
    }

    fun latestAnchorForScope(scopeKey: String): Offset? {
        var bestId = Long.MIN_VALUE
        var best: ConsoleChipAnchorRecord? = null
        for ((id, record) in anchors.entries) {
            if (record.scopeKey == scopeKey && id >= bestId) {
                bestId = id
                best = record
            }
        }
        return best?.let { Offset(it.centerXInRoot, it.bottomYInRoot) }
    }

    fun anyTabAnchor(): Offset? {
        var bestId = Long.MIN_VALUE
        var best: ConsoleChipAnchorRecord? = null
        for ((id, record) in anchors.entries) {
            if ((record.scopeKey.startsWith("tab_") || record.scopeKey == "default") && id >= bestId) {
                bestId = id
                best = record
            }
        }
        return best?.let { Offset(it.centerXInRoot, it.bottomYInRoot) }
    }
}

val LocalConsoleSelectorVisualState = compositionLocalOf<ConsoleSelectorVisualState?> { null }

@Composable
fun rememberConsoleSelectorVisualState(
    connectionState: ConsoleConnectionState,
    isHeaderObscured: Boolean = false,
    isBalloonSuppressed: Boolean = false,
): ConsoleSelectorVisualState {
    val reducedMotion = rememberReducedMotion()
    val visualState = remember { ConsoleSelectorVisualState() }
    val visualKey = remember(connectionState) { connectionState.toVisualKey() }

    if (connectionState is ConsoleConnectionState.Connected) {
        val currentSnap = visualState.balloonSnapshot
        if (currentSnap == null || currentSnap.key == visualKey || visualState.settledIconKey != visualKey) {
            visualState.balloonSnapshot = ConsoleBalloonSnapshot(
                key = visualKey,
                consoleName = connectionState.name,
                host = connectionState.host,
            )
        }
    } else {
        visualState.isBalloonMounted = false
        visualState.balloonSnapshot = null
        visualState.activeBalloonKey = null
        visualState.balloonStartedMark = null
    }

    if (visualState.lastSeenKey != visualKey) {
        visualState.lastSeenKey = visualKey
        visualState.currentKind = visualKey.kind
        when (visualKey.kind) {
            ConsoleVisualKind.CONNECTED -> {
                if (visualState.settledIconKey == visualKey || isBalloonSuppressed) {
                    visualState.settledIconKey = visualKey
                    visualState.iconKind = ConsoleVisualKind.IDLE
                    visualState.isBalloonMounted = false
                } else {
                    visualState.iconKind = ConsoleVisualKind.CONNECTED
                }
            }

            ConsoleVisualKind.ERROR -> {
                visualState.isBalloonMounted = false
                visualState.activeBalloonKey = null
                visualState.balloonStartedMark = null
                if (visualState.settledIconKey == visualKey) {
                    visualState.iconKind = ConsoleVisualKind.IDLE
                } else {
                    visualState.iconKind = ConsoleVisualKind.ERROR
                    if (visualState.activeIconKey != visualKey) {
                        visualState.activeIconKey = visualKey
                        visualState.iconStartedMark = TimeSource.Monotonic.markNow()
                    }
                }
            }

            ConsoleVisualKind.IDLE, ConsoleVisualKind.BUSY -> {
                visualState.activeIconKey = visualKey
                visualState.activeBalloonKey = null
                visualState.settledIconKey = null
                visualState.iconStartedMark = null
                visualState.balloonStartedMark = null
                visualState.isBalloonMounted = false
                visualState.iconKind = visualKey.kind
            }
        }
    }

    LaunchedEffect(visualKey, isHeaderObscured, isBalloonSuppressed, reducedMotion) {
        when (visualKey.kind) {
            ConsoleVisualKind.CONNECTED -> {
                if (visualState.settledIconKey == visualKey || isBalloonSuppressed) {
                    visualState.settledIconKey = visualKey
                    visualState.iconKind = ConsoleVisualKind.IDLE
                    visualState.isBalloonMounted = false
                } else if (isHeaderObscured && visualState.activeBalloonKey != visualKey) {
                    visualState.iconKind = ConsoleVisualKind.CONNECTED
                    visualState.isBalloonMounted = false
                } else {
                    val isFreshStart = visualState.activeBalloonKey != visualKey
                    if (isFreshStart) {
                        val nowMark = TimeSource.Monotonic.markNow()
                        visualState.activeBalloonKey = visualKey
                        visualState.activeIconKey = visualKey
                        visualState.iconStartedMark = nowMark
                        visualState.balloonStartedMark = nowMark
                        visualState.iconKind = ConsoleVisualKind.CONNECTED
                        visualState.balloonExitAlpha.snapTo(1f)
                        if (reducedMotion) {
                            visualState.balloonWipeProgress.snapTo(1f)
                            visualState.balloonTextAlpha.snapTo(1f)
                            visualState.balloonStripeProgress.snapTo(1f)
                            visualState.balloonStripeAlpha.snapTo(0f)
                            visualState.balloonDiffuseGlowAlpha.snapTo(0f)
                            visualState.isBalloonMounted = true
                        } else {
                            visualState.balloonWipeProgress.snapTo(0f)
                            visualState.balloonTextAlpha.snapTo(0f)
                            visualState.balloonStripeProgress.snapTo(0f)
                            visualState.balloonStripeAlpha.snapTo(0f)
                            visualState.balloonDiffuseGlowAlpha.snapTo(0f)
                            visualState.isBalloonMounted = true
                            launch {
                                visualState.balloonWipeProgress.animateTo(
                                    targetValue = 1f,
                                    animationSpec = tween(
                                        durationMillis = 400,
                                        easing = PkgStudioMotion.EmphasizedDecelerate,
                                    ),
                                )
                            }
                            launch {
                                visualState.balloonTextAlpha.animateTo(
                                    targetValue = 1f,
                                    animationSpec = tween(
                                        durationMillis = 360,
                                        delayMillis = 40,
                                        easing = LinearOutSlowInEasing,
                                    ),
                                )
                            }
                            launch {
                                visualState.balloonStripeProgress.animateTo(
                                    targetValue = 1f,
                                    animationSpec = tween(
                                        durationMillis = 760,
                                        easing = FastOutSlowInEasing,
                                    ),
                                )
                            }
                            launch {
                                visualState.balloonStripeAlpha.animateTo(
                                    targetValue = 1f,
                                    animationSpec = tween(
                                        durationMillis = 160,
                                        easing = LinearOutSlowInEasing,
                                    ),
                                )
                                delay(260L)
                                visualState.balloonStripeAlpha.animateTo(
                                    targetValue = 0f,
                                    animationSpec = tween(
                                        durationMillis = 340,
                                        easing = FastOutSlowInEasing,
                                    ),
                                )
                            }
                            launch {
                                delay(290L)
                                visualState.balloonDiffuseGlowAlpha.animateTo(
                                    targetValue = 1f,
                                    animationSpec = tween(
                                        durationMillis = 140,
                                        easing = LinearOutSlowInEasing,
                                    ),
                                )
                                visualState.balloonDiffuseGlowAlpha.animateTo(
                                    targetValue = 0f,
                                    animationSpec = tween(
                                        durationMillis = 420,
                                        easing = FastOutSlowInEasing,
                                    ),
                                )
                            }
                        }
                    } else {
                        visualState.iconKind = ConsoleVisualKind.CONNECTED
                        visualState.isBalloonMounted = true
                        if (reducedMotion) {
                            visualState.balloonWipeProgress.snapTo(1f)
                            visualState.balloonTextAlpha.snapTo(1f)
                            visualState.balloonStripeAlpha.snapTo(0f)
                            visualState.balloonDiffuseGlowAlpha.snapTo(0f)
                        }
                    }

                    val elapsedMs = visualState.balloonStartedMark?.elapsedNow()?.inWholeMilliseconds ?: 0L
                    val remainingMs = (CONSOLE_ICON_REVERT_MS - elapsedMs).coerceAtLeast(0L)
                    if (remainingMs > 0L) {
                        delay(remainingMs)
                    }
                    visualState.iconKind = ConsoleVisualKind.IDLE
                    if (reducedMotion) {
                        visualState.balloonExitAlpha.snapTo(0f)
                    } else {
                        visualState.balloonExitAlpha.animateTo(
                            targetValue = 0f,
                            animationSpec = tween(
                                durationMillis = CONSOLE_CONFIRMATION_EXIT_MS,
                                easing = FastOutLinearInEasing,
                            ),
                        )
                    }
                    visualState.isBalloonMounted = false
                    visualState.settledIconKey = visualKey
                }
            }

            ConsoleVisualKind.ERROR -> {
                visualState.isBalloonMounted = false
                if (visualState.settledIconKey == visualKey) {
                    visualState.iconKind = ConsoleVisualKind.IDLE
                } else {
                    visualState.iconKind = ConsoleVisualKind.ERROR
                    val elapsedMs = visualState.iconStartedMark?.elapsedNow()?.inWholeMilliseconds ?: 0L
                    val remainingMs = (CONSOLE_ICON_REVERT_MS - elapsedMs).coerceAtLeast(0L)
                    if (remainingMs > 0L) {
                        delay(remainingMs)
                    }
                    visualState.iconKind = ConsoleVisualKind.IDLE
                    visualState.settledIconKey = visualKey
                }
            }

            ConsoleVisualKind.IDLE, ConsoleVisualKind.BUSY -> {
                visualState.isBalloonMounted = false
                visualState.iconKind = visualKey.kind
            }
        }
    }

    LaunchedEffect(visualKey, isHeaderObscured, reducedMotion) {
        val wasInitialized = visualState.initialized
        visualState.initialized = true
        visualState.currentKind = visualKey.kind

        when (visualKey.kind) {
            ConsoleVisualKind.IDLE -> {
                visualState.lastCompletedKey = null
                visualState.pulseProgress.snapTo(0f)
                visualState.sweepProgress.snapTo(0f)
            }

            ConsoleVisualKind.BUSY -> {
                visualState.lastCompletedKey = null
                visualState.sweepProgress.snapTo(0f)
                if (reducedMotion) {
                    visualState.pulseProgress.snapTo(1f)
                } else {
                    visualState.pulseProgress.snapTo(0f)
                    visualState.pulseProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(durationMillis = 850, easing = FastOutSlowInEasing),
                            repeatMode = RepeatMode.Reverse,
                        ),
                    )
                }
            }

            ConsoleVisualKind.CONNECTED, ConsoleVisualKind.ERROR -> {
                visualState.pulseProgress.snapTo(0f)
                val alreadyCompleted = visualState.lastCompletedKey == visualKey
                val isStaticUnconfirmedConnected = visualKey.kind == ConsoleVisualKind.CONNECTED &&
                    visualKey.identity.startsWith("0|") &&
                    !wasInitialized
                if (visualKey.kind == ConsoleVisualKind.CONNECTED && isHeaderObscured && !alreadyCompleted) {
                    visualState.sweepProgress.snapTo(0f)
                } else if (reducedMotion || alreadyCompleted || isStaticUnconfirmedConnected) {
                    visualState.sweepProgress.snapTo(1f)
                    visualState.lastCompletedKey = visualKey
                } else {
                    visualState.sweepProgress.snapTo(0f)
                    visualState.sweepProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = 650, easing = FastOutSlowInEasing),
                    )
                    visualState.lastCompletedKey = visualKey
                }
            }
        }
    }

    return visualState
}

/**
 * Botão circular compacto e animado de conexão com o Console, usado em todas as larguras de tela
 * na tela inicial, ferramentas integradas e módulos opcionais.
 */
@Composable
fun ConsoleSelectorChip(
    activeConsole: ConsoleProfile?,
    connectionState: ConsoleConnectionState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") compact: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.surface.luminance() < 0.5f
    val reducedMotion = rememberReducedMotion()
    val visualState = LocalConsoleSelectorVisualState.current
        ?: rememberConsoleSelectorVisualState(connectionState)
    val anchorScope = LocalConsoleBalloonAnchorScope.current
    val chipAnchorId = remember { nextConsoleAnchorId.incrementAndGet() }
    val kind = visualState.currentKind
    val interaction = remember { MutableInteractionSource() }

    DisposableEffect(visualState, chipAnchorId) {
        onDispose {
            visualState.removeAnchor(chipAnchorId)
        }
    }

    val labelText = when {
        activeConsole != null -> activeConsole.name.ifBlank { activeConsole.host }
        connectionState is ConsoleConnectionState.Connected -> connectionState.name.ifBlank { connectionState.host }
        connectionState is ConsoleConnectionState.Scanning -> stringResource(R.string.console_chip_scanning)
        else -> stringResource(R.string.console_chip_connect)
    }

    val statusWord = when (kind) {
        ConsoleVisualKind.CONNECTED -> stringResource(R.string.console_chip_status_connected)
        ConsoleVisualKind.BUSY -> stringResource(R.string.console_chip_status_connecting)
        ConsoleVisualKind.ERROR -> stringResource(R.string.console_chip_status_failed)
        ConsoleVisualKind.IDLE -> stringResource(R.string.console_chip_status_idle)
    }

    val accessibilityStatus = if (activeConsole == null && kind == ConsoleVisualKind.IDLE) {
        stringResource(R.string.console_chip_none_cd)
    } else {
        stringResource(R.string.console_chip_active_cd, labelText, statusWord)
    }

    val neutralBorderColor = scheme.outlineVariant.copy(alpha = if (isDark) 0.32f else 0.26f)
    val neutralFillColor = scheme.onBackground.copy(alpha = if (isDark) 0.09f else 0.06f)
    val busyRingColor = if (isDark) Color(0xFFFB923C) else Color(0xFFEA580C)
    val busyIconTint = if (isDark) Color(0xFFFACC15) else Color(0xFFCA8A04)
    val connectedColor = if (isDark) Color(0xFF22C55E) else Color(0xFF16A34A)
    val errorColor = if (isDark) Color(0xFFEF4444) else Color(0xFFDC2626)

    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics(mergeDescendants = true) { contentDescription = accessibilityStatus },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .onGloballyPositioned { coords ->
                    if (coords.isAttached) {
                        val bounds = coords.boundsInRoot()
                        if (bounds.width > 0f && bounds.height > 0f) {
                            val stationaryX = bounds.center.x - anchorScope.pageOffsetXInContainer()
                            visualState.updateAnchor(
                                id = chipAnchorId,
                                scopeKey = anchorScope.key,
                                centerXInRoot = stationaryX,
                                bottomYInRoot = bounds.bottom,
                            )
                        }
                    }
                }
                .expressivePressScale(interactionSource = interaction, pressedScale = 0.92f)
                .clip(CircleShape)
                .background(neutralFillColor),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val baseStrokePx = 1.dp.toPx()
                val activeStrokePx = 2.dp.toPx()
                val glowStrokePx = 4.5.dp.toPx()

                fun drawRingArc(color: Color, sweepFraction: Float, ringAlpha: Float, glowAlpha: Float) {
                    val clampedSweep = sweepFraction.coerceIn(0f, 1f)
                    if (clampedSweep <= 0f) return
                    val sweepAngle = 360f * clampedSweep
                    val glowInset = glowStrokePx / 2f
                    val glowSize = Size(size.width - glowStrokePx, size.height - glowStrokePx)
                    drawArc(
                        color = color.copy(alpha = glowAlpha),
                        startAngle = -90f,
                        sweepAngle = sweepAngle,
                        useCenter = false,
                        topLeft = Offset(glowInset, glowInset),
                        size = glowSize,
                        style = Stroke(width = glowStrokePx, cap = StrokeCap.Round),
                    )
                    val ringInset = activeStrokePx / 2f
                    val ringSize = Size(size.width - activeStrokePx, size.height - activeStrokePx)
                    drawArc(
                        color = color.copy(alpha = ringAlpha),
                        startAngle = -90f,
                        sweepAngle = sweepAngle,
                        useCenter = false,
                        topLeft = Offset(ringInset, ringInset),
                        size = ringSize,
                        style = Stroke(width = activeStrokePx, cap = StrokeCap.Round),
                    )
                }

                // Borda base discreta e neutra sempre presente sem preencher o interior
                val baseInset = baseStrokePx / 2f
                drawOval(
                    color = neutralBorderColor,
                    topLeft = Offset(baseInset, baseInset),
                    size = Size(size.width - baseStrokePx, size.height - baseStrokePx),
                    style = Stroke(width = baseStrokePx),
                )

                when (kind) {
                    ConsoleVisualKind.IDLE -> Unit

                    ConsoleVisualKind.BUSY -> {
                        val pulse = if (reducedMotion) 0.75f else visualState.pulseProgress.value
                        val ringAlpha = 0.55f + 0.45f * pulse
                        val glowAlpha = 0.12f + 0.24f * pulse
                        drawRingArc(
                            color = busyRingColor,
                            sweepFraction = 1f,
                            ringAlpha = ringAlpha,
                            glowAlpha = glowAlpha,
                        )
                    }

                    ConsoleVisualKind.CONNECTED -> {
                        val sweep = if (reducedMotion) 1f else visualState.sweepProgress.value
                        drawRingArc(
                            color = connectedColor,
                            sweepFraction = sweep,
                            ringAlpha = 0.96f,
                            glowAlpha = 0.28f,
                        )
                    }

                    ConsoleVisualKind.ERROR -> {
                        val sweep = if (reducedMotion) 1f else visualState.sweepProgress.value
                        drawRingArc(
                            color = errorColor,
                            sweepFraction = sweep,
                            ringAlpha = 0.96f,
                            glowAlpha = 0.28f,
                        )
                    }
                }
            }

            Crossfade(
                targetState = visualState.iconKind,
                animationSpec = if (reducedMotion) snap() else tween(durationMillis = CONSOLE_CONFIRMATION_EXIT_MS),
                label = "consoleSelectorIconCrossfade",
            ) { targetKind ->
                val (iconVector, iconTint) = when (targetKind) {
                    ConsoleVisualKind.IDLE -> Icons.Rounded.SportsEsports to scheme.onSurface
                    ConsoleVisualKind.BUSY -> Icons.Rounded.Warning to busyIconTint
                    ConsoleVisualKind.CONNECTED -> Icons.Rounded.Check to connectedColor
                    ConsoleVisualKind.ERROR -> Icons.Rounded.Close to errorColor
                }
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = iconVector,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

/**
 * Balão interno Material 3 Expressive exibido por 5 segundos sob o botão circular de conexão
 * com ponta apontando para seu centro, sem deslocar layout.
 */
@Composable
fun ConsoleConfirmationBalloonOverlay(
    visualState: ConsoleSelectorVisualState,
    activeAnchorResolver: () -> Offset?,
    hiddenByModal: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val snapshot = visualState.balloonSnapshot
    if (!visualState.isBalloonMounted || snapshot == null || hiddenByModal) return

    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.surface.luminance() < 0.5f
    val reducedMotion = rememberReducedMotion()

    val connectedTitle = stringResource(R.string.console_balloon_connected)
    val defaultConsoleName = stringResource(R.string.console_balloon_default_name)
    val cleanHost = snapshot.host.trim()
    val rawName = snapshot.consoleName.trim()
    val displayConsoleName = if (rawName.isBlank() || rawName.equals(cleanHost, ignoreCase = true)) {
        defaultConsoleName
    } else {
        rawName
    }
    val accessibilityAnnouncement = stringResource(
        R.string.console_balloon_connected_cd,
        displayConsoleName,
        cleanHost,
    )

    val connectedGreen = if (isDark) Color(0xFF22C55E) else Color(0xFF16A34A)
    val luminousMintGreen = if (isDark) Color(0xFF86EFAC) else Color(0xFF4ADE80)
    val cardFillColor = scheme.surfaceContainerHigh
    val baseBorderColor = scheme.outlineVariant.copy(alpha = if (isDark) 0.52f else 0.44f)

    val glowPadDp = 14.dp
    val tipHeightDp = 7.dp
    val tipHalfWidthDp = 7.dp
    val cornerRadiusDp = 18.dp
    val anchorGapDp = 5.dp
    val screenMarginDp = 12.dp
    val maxCardWidthDp = 304.dp
    val minCardWidthDp = 148.dp

    val tipLocalXPxState = remember { mutableFloatStateOf(0f) }
    val contourPath = remember { Path() }
    val segmentPath = remember { Path() }
    val pathMeasure = remember { PathMeasure() }

    Layout(
        modifier = modifier.fillMaxSize(),
        content = {
            Box(
                modifier = Modifier
                    .semantics(mergeDescendants = true) {
                        contentDescription = accessibilityAnnouncement
                        liveRegion = LiveRegionMode.Polite
                    }
                    .graphicsLayer {
                        compositingStrategy = CompositingStrategy.Offscreen
                        alpha = if (reducedMotion) 1f else visualState.balloonExitAlpha.value.coerceIn(0f, 1f)
                    }
                    .drawWithContent {
                        val glowPadPx = glowPadDp.toPx()
                        val cardWidth = (size.width - glowPadPx * 2f).coerceAtLeast(1f)
                        val cardHeight = (size.height - glowPadPx * 2f).coerceAtLeast(1f)
                        val tipHeightPx = tipHeightDp.toPx()
                        val tipHalfWidthPx = tipHalfWidthDp.toPx()
                        val cornerRadiusPx = cornerRadiusDp.toPx()

                        buildBalloonWithPointerPath(
                            outPath = contourPath,
                            originX = glowPadPx,
                            originY = glowPadPx,
                            width = cardWidth,
                            height = cardHeight,
                            tipHeight = tipHeightPx,
                            tipHalfWidth = tipHalfWidthPx,
                            tipLocalX = tipLocalXPxState.floatValue,
                            cornerRadius = cornerRadiusPx,
                        )

                        // Sombra ambiente discreta
                        val shadowOffsetPx = 2.dp.toPx()
                        withTransform({ translate(top = shadowOffsetPx) }) {
                            drawPath(
                                path = contourPath,
                                color = Color.Black.copy(alpha = if (isDark) 0.28f else 0.10f),
                            )
                            drawPath(
                                path = contourPath,
                                color = Color.Black.copy(alpha = if (isDark) 0.14f else 0.05f),
                                style = Stroke(width = 4.dp.toPx(), join = StrokeJoin.Round),
                            )
                        }

                        // Brilho difuso ao concluir abertura em sincronia com as listras verdes
                        val diffuseAlpha = if (reducedMotion) {
                            0f
                        } else {
                            visualState.balloonDiffuseGlowAlpha.value.coerceIn(0f, 1f)
                        }
                        if (diffuseAlpha > 0.004f) {
                            drawPath(
                                path = contourPath,
                                color = connectedGreen.copy(alpha = 0.07f * diffuseAlpha),
                                style = Stroke(width = 14.dp.toPx(), join = StrokeJoin.Round),
                            )
                            drawPath(
                                path = contourPath,
                                color = connectedGreen.copy(alpha = 0.14f * diffuseAlpha),
                                style = Stroke(width = 9.dp.toPx(), join = StrokeJoin.Round),
                            )
                            drawPath(
                                path = contourPath,
                                color = connectedGreen.copy(alpha = 0.26f * diffuseAlpha),
                                style = Stroke(width = 5.dp.toPx(), join = StrokeJoin.Round),
                            )
                            drawPath(
                                path = contourPath,
                                color = luminousMintGreen.copy(alpha = 0.50f * diffuseAlpha),
                                style = Stroke(width = 2.2.dp.toPx(), join = StrokeJoin.Round),
                            )
                        }

                        // Superfície Material 3 Expressive sem alterar cores durante o wipe
                        drawPath(
                            path = contourPath,
                            color = cardFillColor,
                        )
                        drawPath(
                            path = contourPath,
                            color = baseBorderColor,
                            style = Stroke(width = 1.dp.toPx(), join = StrokeJoin.Round),
                        )

                        // Contorno motion glow de duas listras verdes luminosas em sincronia
                        val stripeAlpha = if (reducedMotion) {
                            0f
                        } else {
                            visualState.balloonStripeAlpha.value.coerceIn(0f, 1f)
                        }
                        if (stripeAlpha > 0.004f) {
                            pathMeasure.setPath(contourPath, false)
                            val totalLength = pathMeasure.length
                            if (totalLength > 0f) {
                                val progress = visualState.balloonStripeProgress.value.coerceIn(0f, 1f)
                                val outerGlowPx = 7.dp.toPx()
                                val midGlowPx = 3.6.dp.toPx()
                                val coreGlowPx = 1.6.dp.toPx()
                                val stripeSpanFrac = 0.22f
                                val slices = 5
                                for (stripeIdx in 0..1) {
                                    val headFrac = (stripeIdx * 0.5f) + progress * 0.72f
                                    for (slice in 0 until slices) {
                                        val s0 = headFrac - stripeSpanFrac * (1f - slice.toFloat() / slices)
                                        val s1 = headFrac - stripeSpanFrac * (1f - (slice + 1).toFloat() / slices)
                                        extractWrappedContourSegment(
                                            measure = pathMeasure,
                                            totalLength = totalLength,
                                            startFrac = s0,
                                            endFrac = s1,
                                            outPath = segmentPath,
                                        )
                                        val t = (slice + 1).toFloat() / slices
                                        val weight = t * t * stripeAlpha
                                        drawPath(
                                            path = segmentPath,
                                            color = connectedGreen.copy(alpha = 0.22f * weight),
                                            style = Stroke(
                                                width = outerGlowPx,
                                                cap = StrokeCap.Round,
                                                join = StrokeJoin.Round,
                                            ),
                                        )
                                        drawPath(
                                            path = segmentPath,
                                            color = connectedGreen.copy(alpha = 0.64f * weight),
                                            style = Stroke(
                                                width = midGlowPx,
                                                cap = StrokeCap.Round,
                                                join = StrokeJoin.Round,
                                            ),
                                        )
                                        drawPath(
                                            path = segmentPath,
                                            color = luminousMintGreen.copy(alpha = 0.96f * weight),
                                            style = Stroke(
                                                width = coreGlowPx,
                                                cap = StrokeCap.Round,
                                                join = StrokeJoin.Round,
                                            ),
                                        )
                                    }
                                }
                            }
                        }

                        drawContent()

                        // Wipe vertical de cima para baixo em degradê puro de opacidade (sem mudar cores)
                        val wipe = if (reducedMotion) {
                            1f
                        } else {
                            visualState.balloonWipeProgress.value.coerceIn(0f, 1f)
                        }
                        if (wipe < 0.999f) {
                            val feather = 0.36f
                            val lead = wipe * (1f + feather)
                            val startY = (lead - feather) * size.height
                            val endY = (lead * size.height).coerceAtLeast(startY + 0.5f)
                            drawRect(
                                brush = Brush.verticalGradient(
                                    colors = listOf(Color.Black, Color.Transparent),
                                    startY = startY,
                                    endY = endY,
                                ),
                                blendMode = BlendMode.DstIn,
                            )
                        }
                    }
                    .padding(glowPadDp),
            ) {
                val syncedTextAlpha = if (reducedMotion) {
                    1f
                } else {
                    visualState.balloonTextAlpha.value.coerceIn(0f, 1f)
                }
                Column(
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier
                        .padding(
                            start = 14.dp,
                            end = 14.dp,
                            top = tipHeightDp + 10.dp,
                            bottom = 11.dp,
                        )
                        .graphicsLayer { alpha = syncedTextAlpha },
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(connectedGreen),
                        )
                        Text(
                            text = connectedTitle,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    ConsoleNameAndIpRow(
                        consoleName = displayConsoleName,
                        ipAddress = cleanHost,
                    )
                }
            }
        },
    ) { measurables, constraints ->
        val anchor = activeAnchorResolver()
        if (anchor == null || measurables.isEmpty() || constraints.maxWidth <= 0 || constraints.maxHeight <= 0) {
            return@Layout layout(constraints.maxWidth.coerceAtLeast(0), constraints.maxHeight.coerceAtLeast(0)) {}
        }

        val glowPadPx = glowPadDp.roundToPx()
        val marginPx = screenMarginDp.toPx()
        val availableWidthPx = (constraints.maxWidth - marginPx.roundToInt() * 2).coerceAtLeast(1)
        val maxCardWidthPx = minOf(maxCardWidthDp.roundToPx(), availableWidthPx)
        val minCardWidthPx = minOf(minCardWidthDp.roundToPx(), maxCardWidthPx)

        val placeable = measurables[0].measure(
            Constraints(
                minWidth = minCardWidthPx + glowPadPx * 2,
                maxWidth = maxCardWidthPx + glowPadPx * 2,
                minHeight = 0,
                maxHeight = constraints.maxHeight,
            ),
        )

        val cardWidthPx = (placeable.width - glowPadPx * 2).coerceAtLeast(1).toFloat()
        val maxLeftPx = (constraints.maxWidth.toFloat() - marginPx - cardWidthPx).coerceAtLeast(marginPx)
        val cardLeftPx = (anchor.x - cardWidthPx / 2f).coerceIn(marginPx, maxLeftPx)
        val cardTopPx = anchor.y + anchorGapDp.toPx()

        val minTipInset = cornerRadiusDp.toPx() + tipHalfWidthDp.toPx() + 3.dp.toPx()
        val maxTipInset = (cardWidthPx - minTipInset).coerceAtLeast(minTipInset)
        tipLocalXPxState.floatValue = if (cardWidthPx <= minTipInset * 2f) {
            cardWidthPx / 2f
        } else {
            (anchor.x - cardLeftPx).coerceIn(minTipInset, maxTipInset)
        }

        layout(constraints.maxWidth, constraints.maxHeight) {
            placeable.place(
                x = (cardLeftPx - glowPadPx.toFloat()).roundToInt(),
                y = (cardTopPx - glowPadPx.toFloat()).roundToInt(),
            )
        }
    }
}

@Composable
private fun ConsoleNameAndIpRow(
    consoleName: String,
    ipAddress: String,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Layout(
        modifier = modifier,
        content = {
            Text(
                text = consoleName,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = " - $ipAddress",
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        },
    ) { measurables, constraints ->
        val maxW = constraints.maxWidth
        val ipPlaceable = measurables[1].measure(
            constraints.copy(minWidth = 0, maxWidth = maxW),
        )
        val remainingForName = (maxW - ipPlaceable.width).coerceAtLeast(0)
        val namePlaceable = measurables[0].measure(
            constraints.copy(minWidth = 0, maxWidth = remainingForName),
        )
        val rowWidth = (namePlaceable.width + ipPlaceable.width).coerceIn(constraints.minWidth, maxW)
        val rowHeight = maxOf(namePlaceable.height, ipPlaceable.height)
        layout(rowWidth, rowHeight) {
            namePlaceable.placeRelative(0, (rowHeight - namePlaceable.height) / 2)
            ipPlaceable.placeRelative(namePlaceable.width, (rowHeight - ipPlaceable.height) / 2)
        }
    }
}

private fun buildBalloonWithPointerPath(
    outPath: Path,
    originX: Float,
    originY: Float,
    width: Float,
    height: Float,
    tipHeight: Float,
    tipHalfWidth: Float,
    tipLocalX: Float,
    cornerRadius: Float,
) {
    outPath.reset()
    val bodyTop = originY + tipHeight
    val bodyBottom = originY + height
    val left = originX
    val right = originX + width
    val bodyHeight = (bodyBottom - bodyTop).coerceAtLeast(1f)
    val r = cornerRadius.coerceAtMost(bodyHeight / 2f).coerceAtMost(width / 2f)
    val fillet = 2.5f
    val minTip = left + r + tipHalfWidth + fillet + 0.5f
    val maxTip = (right - r - tipHalfWidth - fillet - 0.5f).coerceAtLeast(minTip)
    val apexX = if (width <= (r + tipHalfWidth + fillet) * 2f) {
        originX + width / 2f
    } else {
        (originX + tipLocalX).coerceIn(minTip, maxTip)
    }

    outPath.moveTo(apexX, originY)
    outPath.lineTo(apexX + tipHalfWidth * 0.82f, originY + tipHeight * 0.86f)
    outPath.cubicTo(
        apexX + tipHalfWidth * 0.94f,
        bodyTop,
        apexX + tipHalfWidth,
        bodyTop,
        apexX + tipHalfWidth + fillet,
        bodyTop,
    )
    outPath.lineTo(right - r, bodyTop)
    outPath.arcTo(
        rect = Rect(right - 2f * r, bodyTop, right, bodyTop + 2f * r),
        startAngleDegrees = -90f,
        sweepAngleDegrees = 90f,
        forceMoveTo = false,
    )
    outPath.lineTo(right, bodyBottom - r)
    outPath.arcTo(
        rect = Rect(right - 2f * r, bodyBottom - 2f * r, right, bodyBottom),
        startAngleDegrees = 0f,
        sweepAngleDegrees = 90f,
        forceMoveTo = false,
    )
    outPath.lineTo(left + r, bodyBottom)
    outPath.arcTo(
        rect = Rect(left, bodyBottom - 2f * r, left + 2f * r, bodyBottom),
        startAngleDegrees = 90f,
        sweepAngleDegrees = 90f,
        forceMoveTo = false,
    )
    outPath.lineTo(left, bodyTop + r)
    outPath.arcTo(
        rect = Rect(left, bodyTop, left + 2f * r, bodyTop + 2f * r),
        startAngleDegrees = 180f,
        sweepAngleDegrees = 90f,
        forceMoveTo = false,
    )
    outPath.lineTo(apexX - tipHalfWidth - fillet, bodyTop)
    outPath.cubicTo(
        apexX - tipHalfWidth,
        bodyTop,
        apexX - tipHalfWidth * 0.94f,
        bodyTop,
        apexX - tipHalfWidth * 0.82f,
        originY + tipHeight * 0.86f,
    )
    outPath.close()
}

private fun extractWrappedContourSegment(
    measure: PathMeasure,
    totalLength: Float,
    startFrac: Float,
    endFrac: Float,
    outPath: Path,
) {
    outPath.reset()
    if (totalLength <= 0f) return
    val span = (endFrac - startFrac).coerceIn(0f, 1f)
    if (span <= 0.0005f) return
    var s = startFrac % 1f
    if (s < 0f) s += 1f
    val e = s + span
    if (e <= 1f) {
        measure.getSegment(s * totalLength, e * totalLength, outPath, true)
    } else {
        measure.getSegment(s * totalLength, totalLength, outPath, true)
        measure.getSegment(0f, (e - 1f) * totalLength, outPath, true)
    }
}

/**
 * Folha modal Material 3 Expressive idêntica à `ConsoleSwitcherSheet` do wMANdroid
 * para alternar, editar, remover ou adicionar consoles salvos.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ConsoleSwitcherSheet(
    consoles: List<ConsoleProfile>,
    activeConsoleId: String?,
    onSelect: (ConsoleProfile) -> Unit,
    onAddNew: () -> Unit,
    onEdit: (ConsoleProfile) -> Unit,
    onDelete: (ConsoleProfile) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var consolePendingDeletion by remember { mutableStateOf<ConsoleProfile?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = MdSpacing.md)
                .padding(bottom = MdSpacing.lg),
        ) {
            Text(
                text = stringResource(R.string.console_sheet_title),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(MdSpacing.xs))
            Text(
                text = stringResource(R.string.console_sheet_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(MdSpacing.md))

            if (consoles.isEmpty()) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.console_sheet_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(MdSpacing.md),
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    items(consoles, key = { it.id }) { console ->
                        val isActive = console.id == activeConsoleId
                        val containerColor = if (isActive) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainer
                        }
                        val contentColor = if (isActive) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                        val displayName = console.name.ifBlank { console.host }

                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = containerColor,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .clickable {
                                    onSelect(console)
                                },
                        ) {
                            ListItem(
                                colors = ListItemDefaults.colors(
                                    containerColor = containerColor,
                                    headlineColor = contentColor,
                                    supportingColor = if (isActive) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                ),
                                leadingContent = {
                                    Icon(
                                        imageVector = if (isActive) Icons.Rounded.CheckCircle else Icons.Rounded.Router,
                                        contentDescription = if (isActive) {
                                            stringResource(R.string.console_sheet_active_cd)
                                        } else {
                                            stringResource(R.string.console_sheet_saved_cd)
                                        },
                                        tint = if (isActive) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                },
                                headlineContent = {
                                    Text(
                                        text = displayName,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                supportingContent = {
                                    val endpoint = if (console.port == ConsoleProfile.DEFAULT_PORT) {
                                        console.host
                                    } else {
                                        "${console.host}:${console.port}"
                                    }
                                    val suffix = if (console.adminPassword.isNotBlank()) " • Admin" else ""
                                    Text(
                                        text = "$endpoint$suffix",
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                trailingContent = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(
                                            onClick = { onEdit(console) },
                                            modifier = Modifier.size(MdSpacing.minTouchTarget),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Edit,
                                                contentDescription = stringResource(R.string.console_sheet_edit_cd, displayName),
                                                tint = contentColor,
                                            )
                                        }
                                        IconButton(
                                            onClick = { consolePendingDeletion = console },
                                            modifier = Modifier.size(MdSpacing.minTouchTarget),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Delete,
                                                contentDescription = stringResource(R.string.console_sheet_remove_cd, displayName),
                                                tint = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(MdSpacing.md))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(modifier = Modifier.height(MdSpacing.md))

            FilledTonalButton(
                onClick = {
                    onDismiss()
                    onAddNew()
                },
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = MdSpacing.minTouchTarget),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(MdSpacing.sm))
                Text(text = stringResource(R.string.console_sheet_add_another))
            }
        }
    }

    val heldDeleteTarget = rememberHeldValue(consolePendingDeletion != null, consolePendingDeletion)
    CellDroidAnimatedDialog(
        visible = consolePendingDeletion != null && heldDeleteTarget != null,
        onDismissRequest = { consolePendingDeletion = null },
        useWindowDialog = true,
        icon = {
            Icon(
                imageVector = Icons.Rounded.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = { Text(stringResource(R.string.console_sheet_remove_title)) },
        text = {
            val target = heldDeleteTarget ?: return@CellDroidAnimatedDialog
            val displayName = target.name.ifBlank { target.host }
            Text(stringResource(R.string.console_sheet_remove_message, displayName))
        },
        confirmButton = {
            Button(
                onClick = {
                    val target = heldDeleteTarget
                    if (target != null) {
                        onDelete(target)
                    }
                    consolePendingDeletion = null
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_remove))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { consolePendingDeletion = null },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

/**
 * Folha modal com status em tempo real do Console conectado (polling de 5s apenas aberta e RESUMED).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ConsoleStatusBottomSheet(
    connected: ConsoleConnectionState.Connected,
    wmanInstalled: Boolean,
    onRefresh: suspend () -> Result<ConsoleProbeResult>,
    onDisconnect: () -> Unit,
    onSwitchConsole: () -> Unit,
    onOpenInWman: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.surface.luminance() < 0.5f
    val lifecycleOwner = LocalLifecycleOwner.current
    var isRefreshing by remember { mutableStateOf(false) }
    var hasRefreshError by remember { mutableStateOf(false) }
    var retryNonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(lifecycleOwner, connected.host, connected.port, retryNonce) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                isRefreshing = true
                val res = onRefresh()
                isRefreshing = false
                hasRefreshError = res.isFailure
                delay(5_000L)
            }
        }
    }

    val endpoint = if (connected.port == ConsoleProfile.DEFAULT_PORT) {
        connected.host
    } else {
        "${connected.host}:${connected.port}"
    }
    val subtitle = buildString {
        append(endpoint)
        if (!connected.webmanVersion.isNullOrBlank()) {
            append(" · webMAN MOD ")
            append(connected.webmanVersion)
        }
        if (connected.isLiteEdition) {
            append(" (Lite)")
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = scheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = MdSpacing.md)
                .padding(bottom = MdSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(if (isDark) Color(0xFF22C55E) else Color(0xFF16A34A)),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = connected.name.ifBlank { connected.host },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (isRefreshing) {
                    LoadingIndicator(modifier = Modifier.size(24.dp))
                }
            }

            if (hasRefreshError) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = scheme.errorContainer,
                    contentColor = scheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = MdSpacing.md, vertical = MdSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Warning,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = stringResource(R.string.console_status_refresh_failed),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { retryNonce++ },
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(stringResource(R.string.console_status_retry))
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                ConsoleTempCard(
                    label = stringResource(R.string.console_status_cpu),
                    tempC = connected.cpuTempC,
                    isDark = isDark,
                    modifier = Modifier.weight(1f),
                )
                ConsoleTempCard(
                    label = stringResource(R.string.console_status_rsx),
                    tempC = connected.rsxTempC,
                    isDark = isDark,
                    modifier = Modifier.weight(1f),
                )
            }

            val fanText = formatFanSummary(connected.fanPercent, connected.fanMode, connected.fanTargetValue)
            val memText = connected.freeRamKb?.let(::formatRamKb)
            val hddDisplay = connected.freeHddText?.trim()?.let { raw ->
                if (raw.endsWith(" free", ignoreCase = true)) raw.dropLast(5).trim() else raw
            }?.takeIf { it.isNotEmpty() }
            val uptimeDisplay = connected.uptime?.trim()?.let { raw ->
                if (raw.startsWith("Up ", ignoreCase = true)) raw.drop(3).trim() else raw
            }?.takeIf { it.isNotEmpty() }
            val hasDetails = fanText != null ||
                hddDisplay != null ||
                memText != null ||
                uptimeDisplay != null ||
                !connected.firmware.isNullOrBlank()

            if (hasDetails) {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = scheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = MdSpacing.md, vertical = MdSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        if (fanText != null) {
                            ConsoleStatusDetailRow(
                                icon = Icons.Rounded.Air,
                                label = stringResource(R.string.console_status_fan),
                                value = fanText,
                            )
                        }
                        if (hddDisplay != null) {
                            ConsoleStatusDetailRow(
                                icon = Icons.Rounded.Storage,
                                label = stringResource(R.string.console_status_hdd),
                                value = hddDisplay,
                            )
                        }
                        if (memText != null) {
                            ConsoleStatusDetailRow(
                                icon = Icons.Rounded.Memory,
                                label = stringResource(R.string.console_status_ram),
                                value = memText,
                            )
                        }
                        if (uptimeDisplay != null) {
                            ConsoleStatusDetailRow(
                                icon = Icons.Rounded.Schedule,
                                label = stringResource(R.string.console_status_uptime),
                                value = uptimeDisplay,
                            )
                        }
                        if (!connected.firmware.isNullOrBlank()) {
                            ConsoleStatusDetailRow(
                                icon = Icons.Rounded.Verified,
                                label = stringResource(R.string.console_status_firmware),
                                value = connected.firmware,
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                FilledTonalButton(
                    onClick = {
                        onDismiss()
                        onSwitchConsole()
                    },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(MdSpacing.sm))
                    Text(stringResource(R.string.console_status_switch))
                }
                if (wmanInstalled) {
                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onOpenInWman()
                        },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(MdSpacing.sm))
                        Text(stringResource(R.string.console_status_open_wman))
                    }
                }
                TextButton(
                    onClick = {
                        onDismiss()
                        onDisconnect()
                    },
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.textButtonColors(contentColor = scheme.error),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(MdSpacing.sm))
                    Text(stringResource(R.string.console_status_disconnect))
                }
            }
        }
    }
}

@Composable
private fun ConsoleTempCard(
    label: String,
    tempC: Int?,
    isDark: Boolean,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val accentColor = when {
        tempC == null -> scheme.onSurfaceVariant
        tempC < 65 -> if (isDark) Color(0xFF4ADE80) else Color(0xFF166534)
        tempC <= 74 -> if (isDark) Color(0xFFFBBF24) else Color(0xFF92400E)
        else -> if (isDark) Color(0xFFFCA5A5) else Color(0xFFB91C1C)
    }
    val rangeLabel = when {
        tempC == null -> stringResource(R.string.console_status_unavailable)
        tempC < 65 -> stringResource(R.string.console_status_temp_normal)
        tempC <= 74 -> stringResource(R.string.console_status_temp_warm)
        else -> stringResource(R.string.console_status_temp_hot)
    }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = if (tempC != null) accentColor.copy(alpha = if (isDark) 0.14f else 0.10f) else scheme.surfaceContainer,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Thermostat,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.onSurfaceVariant,
                )
            }
            Text(
                text = if (tempC != null) "${tempC}°C" else "--",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = accentColor,
            )
            Text(
                text = rangeLabel,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = accentColor,
            )
        }
    }
}

@Composable
private fun ConsoleStatusDetailRow(
    icon: ImageVector,
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun formatFanSummary(
    fanPercent: Int?,
    fanMode: ConsoleFanMode?,
    fanTarget: Int?,
): String? {
    val modeLabel = when (fanMode) {
        ConsoleFanMode.DYNAMIC -> if (fanTarget != null) {
            stringResource(R.string.console_status_fan_dynamic_target, fanTarget)
        } else {
            stringResource(R.string.console_status_fan_dynamic)
        }
        ConsoleFanMode.MANUAL -> if (fanTarget != null) {
            stringResource(R.string.console_status_fan_manual_target, fanTarget)
        } else {
            stringResource(R.string.console_status_fan_manual)
        }
        ConsoleFanMode.AUTO -> stringResource(R.string.console_status_fan_auto)
        ConsoleFanMode.SYSCON -> stringResource(R.string.console_status_fan_syscon)
        ConsoleFanMode.LEGACY -> stringResource(R.string.console_status_fan_legacy)
        null -> null
    }
    return when {
        fanPercent != null && modeLabel != null -> "$fanPercent% · $modeLabel"
        fanPercent != null -> "$fanPercent%"
        modeLabel != null -> modeLabel
        else -> null
    }
}

private fun formatRamKb(kb: Long): String =
    if (kb >= 1024L) {
        String.format(Locale.US, "%.1f MB", kb / 1024.0)
    } else {
        "$kb KB"
    }
