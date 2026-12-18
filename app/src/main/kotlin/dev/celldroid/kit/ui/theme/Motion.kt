package dev.celldroid.kit.ui.theme

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Surface
import androidx.compose.material3.WavyProgressIndicatorDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

fun readReducedMotionPreference(context: Context): Boolean = runCatching {
    Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    ) == 0f
}.getOrDefault(false)

val LocalReducedMotion = staticCompositionLocalOf { false }

@Composable
fun rememberReducedMotion(): Boolean = LocalReducedMotion.current

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
object PkgStudioMotion {
    val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)
    val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0.0f, 0.8f, 0.15f)

    // Especificação Material Motion Shared Axis Z (380 ms, fade suave com zoom 0.8x ↔ 1.1x)
    private const val Z_AXIS_TOTAL_MS = 380
    private const val Z_AXIS_FADE_OUT_MS = 120
    private const val Z_AXIS_FADE_IN_DELAY_MS = 40
    private const val Z_AXIS_FADE_IN_MS = 280
    private const val Z_AXIS_ZOOM_IN_START = 0.8f
    private const val Z_AXIS_ZOOM_OUT_END = 1.1f
    private const val Z_AXIS_PREDICTIVE_END = 0.9f

    const val SHARED_AXIS_Z_EXIT_SCALE = Z_AXIS_ZOOM_OUT_END

    private const val DIALOG_ENTER_MS = 300
    private const val DIALOG_FADE_IN_MS = 220
    private const val DIALOG_EXIT_MS = 220
    private const val DIALOG_FADE_OUT_MS = 200
    private const val DIALOG_ENTER_SCALE = 0.82f
    private const val DIALOG_EXIT_SCALE = 0.88f

    fun sharedAxisZScaleSpec(): FiniteAnimationSpec<Float> =
        tween(durationMillis = Z_AXIS_TOTAL_MS, easing = FastOutSlowInEasing)

    fun sharedAxisZFadeInSpec(): FiniteAnimationSpec<Float> = tween(
        durationMillis = Z_AXIS_FADE_IN_MS,
        delayMillis = Z_AXIS_FADE_IN_DELAY_MS,
        easing = LinearOutSlowInEasing,
    )

    fun sharedAxisZFadeOutSpec(): FiniteAnimationSpec<Float> = tween(
        durationMillis = Z_AXIS_FADE_OUT_MS,
        easing = FastOutLinearInEasing,
    )

    private fun zScaleTween() = sharedAxisZScaleSpec()

    private fun zFadeEnter(): EnterTransition = fadeIn(
        animationSpec = sharedAxisZFadeInSpec(),
    )

    private fun zFadeExit(): ExitTransition = fadeOut(
        animationSpec = sharedAxisZFadeOutSpec(),
    )

    fun <T> pagerSnapSpec(): SpringSpec<T> =
        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)

    fun tabEnterTransition(
        reducedMotion: Boolean,
        motionScheme: MotionScheme = MotionScheme.expressive(),
    ): EnterTransition =
        if (reducedMotion) {
            fadeIn(animationSpec = tween(durationMillis = 80))
        } else {
            fadeIn(animationSpec = motionScheme.defaultEffectsSpec()) +
                scaleIn(
                    initialScale = 0.96f,
                    animationSpec = motionScheme.defaultSpatialSpec(),
                )
        }

    fun tabExitTransition(
        reducedMotion: Boolean,
        motionScheme: MotionScheme = MotionScheme.expressive(),
    ): ExitTransition =
        if (reducedMotion) {
            fadeOut(animationSpec = tween(durationMillis = 80))
        } else {
            fadeOut(animationSpec = motionScheme.fastEffectsSpec())
        }

    fun detailEnterTransition(
        reducedMotion: Boolean,
        motionScheme: MotionScheme = MotionScheme.expressive(),
    ): EnterTransition =
        if (reducedMotion) {
            fadeIn(animationSpec = tween(durationMillis = 80))
        } else {
            slideInHorizontally(
                animationSpec = motionScheme.defaultSpatialSpec(),
                initialOffsetX = { fullWidth -> fullWidth / 7 },
            ) + fadeIn(animationSpec = motionScheme.defaultEffectsSpec())
        }

    fun detailExitTransition(
        reducedMotion: Boolean,
        motionScheme: MotionScheme = MotionScheme.expressive(),
    ): ExitTransition =
        if (reducedMotion) {
            fadeOut(animationSpec = tween(durationMillis = 80))
        } else {
            slideOutHorizontally(
                animationSpec = motionScheme.defaultSpatialSpec(),
                targetOffsetX = { fullWidth -> -fullWidth / 12 },
            ) + fadeOut(animationSpec = motionScheme.fastEffectsSpec())
        }

    fun detailPopEnterTransition(
        reducedMotion: Boolean,
        motionScheme: MotionScheme = MotionScheme.expressive(),
    ): EnterTransition =
        if (reducedMotion) {
            fadeIn(animationSpec = tween(durationMillis = 80))
        } else {
            slideInHorizontally(
                animationSpec = motionScheme.defaultSpatialSpec(),
                initialOffsetX = { fullWidth -> -fullWidth / 12 },
            ) + fadeIn(animationSpec = motionScheme.defaultEffectsSpec())
        }

    fun detailPopExitTransition(
        reducedMotion: Boolean,
        motionScheme: MotionScheme = MotionScheme.expressive(),
    ): ExitTransition =
        if (reducedMotion) {
            fadeOut(animationSpec = tween(durationMillis = 80))
        } else {
            slideOutHorizontally(
                animationSpec = motionScheme.defaultSpatialSpec(),
                targetOffsetX = { fullWidth -> fullWidth / 7 },
            ) + fadeOut(animationSpec = motionScheme.fastEffectsSpec())
        }

    fun sharedAxisZEnter(
        reducedMotion: Boolean,
        @Suppress("UNUSED_PARAMETER") motionScheme: MotionScheme = MotionScheme.expressive(),
    ): EnterTransition =
        if (reducedMotion) {
            fadeIn(animationSpec = tween(durationMillis = 80))
        } else {
            scaleIn(zScaleTween(), initialScale = Z_AXIS_ZOOM_IN_START) + zFadeEnter()
        }

    fun sharedAxisZExit(
        reducedMotion: Boolean,
        @Suppress("UNUSED_PARAMETER") motionScheme: MotionScheme = MotionScheme.expressive(),
    ): ExitTransition =
        if (reducedMotion) {
            fadeOut(animationSpec = tween(durationMillis = 80))
        } else {
            scaleOut(zScaleTween(), targetScale = Z_AXIS_ZOOM_OUT_END) + zFadeExit()
        }

    fun sharedAxisZPopEnter(
        reducedMotion: Boolean,
        @Suppress("UNUSED_PARAMETER") motionScheme: MotionScheme = MotionScheme.expressive(),
    ): EnterTransition =
        if (reducedMotion) {
            fadeIn(animationSpec = tween(durationMillis = 80))
        } else {
            scaleIn(zScaleTween(), initialScale = Z_AXIS_ZOOM_OUT_END) + zFadeEnter()
        }

    fun sharedAxisZPopExit(
        reducedMotion: Boolean,
        @Suppress("UNUSED_PARAMETER") motionScheme: MotionScheme = MotionScheme.expressive(),
    ): ExitTransition =
        if (reducedMotion) {
            fadeOut(animationSpec = tween(durationMillis = 80))
        } else {
            scaleOut(zScaleTween(), targetScale = Z_AXIS_ZOOM_IN_START) +
                fadeOut(tween(durationMillis = Z_AXIS_TOTAL_MS, easing = FastOutLinearInEasing))
        }

    fun sharedAxisZPredictivePopExit(
        reducedMotion: Boolean,
    ): ExitTransition =
        if (reducedMotion) {
            fadeOut(animationSpec = tween(durationMillis = 80))
        } else {
            scaleOut(tween(Z_AXIS_TOTAL_MS, easing = FastOutSlowInEasing), targetScale = Z_AXIS_PREDICTIVE_END) +
                fadeOut(tween(Z_AXIS_TOTAL_MS, easing = FastOutLinearInEasing))
        }

    fun sharedAxisXTransform(
        targetIndex: Int,
        initialIndex: Int,
        reducedMotion: Boolean,
        motionScheme: MotionScheme = MotionScheme.expressive(),
    ): ContentTransform {
        if (reducedMotion || targetIndex == initialIndex) {
            return ContentTransform(
                targetContentEnter = fadeIn(animationSpec = tween(durationMillis = 80)),
                initialContentExit = fadeOut(animationSpec = tween(durationMillis = 80)),
                sizeTransform = SizeTransform(clip = false),
            )
        }
        val direction = if (targetIndex > initialIndex) 1 else -1
        val enter = slideInHorizontally(
            animationSpec = pagerSnapSpec(),
            initialOffsetX = { fullWidth -> direction * (fullWidth / 8) },
        ) + fadeIn(animationSpec = motionScheme.fastEffectsSpec())
        val exit = slideOutHorizontally(
            animationSpec = pagerSnapSpec(),
            targetOffsetX = { fullWidth -> -direction * (fullWidth / 12) },
        ) + fadeOut(animationSpec = motionScheme.fastEffectsSpec())
        return ContentTransform(
            targetContentEnter = enter,
            initialContentExit = exit,
            sizeTransform = SizeTransform(clip = false),
        )
    }

    fun revealEnter(
        reducedMotion: Boolean,
        motionScheme: MotionScheme = MotionScheme.expressive(),
    ): EnterTransition =
        if (reducedMotion) {
            fadeIn(animationSpec = tween(durationMillis = 80))
        } else {
            expandVertically(
                animationSpec = motionScheme.defaultSpatialSpec(),
                expandFrom = Alignment.Top,
            ) + fadeIn(animationSpec = motionScheme.defaultEffectsSpec())
        }

    fun revealExit(
        reducedMotion: Boolean,
        motionScheme: MotionScheme = MotionScheme.expressive(),
    ): ExitTransition =
        if (reducedMotion) {
            fadeOut(animationSpec = tween(durationMillis = 80))
        } else {
            shrinkVertically(
                animationSpec = pagerSnapSpec(),
                shrinkTowards = Alignment.Top,
            ) + fadeOut(animationSpec = motionScheme.fastEffectsSpec())
        }

    fun stateSwapTransform(
        reducedMotion: Boolean,
        motionScheme: MotionScheme = MotionScheme.expressive(),
    ): ContentTransform =
        if (reducedMotion) {
            ContentTransform(
                targetContentEnter = fadeIn(animationSpec = tween(durationMillis = 80)),
                initialContentExit = fadeOut(animationSpec = tween(durationMillis = 80)),
                sizeTransform = SizeTransform(clip = false),
            )
        } else {
            val enter = fadeIn(animationSpec = motionScheme.defaultEffectsSpec()) +
                scaleIn(
                    initialScale = 0.97f,
                    animationSpec = motionScheme.defaultSpatialSpec(),
                )
            val exit = fadeOut(animationSpec = motionScheme.fastEffectsSpec())
            ContentTransform(
                targetContentEnter = enter,
                initialContentExit = exit,
                sizeTransform = SizeTransform(clip = false),
            )
        }

    fun bottomBarEnter(
        reducedMotion: Boolean,
        motionScheme: MotionScheme = MotionScheme.expressive(),
    ): EnterTransition =
        if (reducedMotion) {
            fadeIn(animationSpec = tween(durationMillis = 80))
        } else {
            slideInVertically(
                animationSpec = pagerSnapSpec(),
                initialOffsetY = { fullHeight -> fullHeight },
            ) + fadeIn(animationSpec = motionScheme.fastEffectsSpec())
        }

    fun bottomBarExit(
        reducedMotion: Boolean,
        motionScheme: MotionScheme = MotionScheme.expressive(),
    ): ExitTransition =
        if (reducedMotion) {
            fadeOut(animationSpec = tween(durationMillis = 80))
        } else {
            slideOutVertically(
                animationSpec = pagerSnapSpec(),
                targetOffsetY = { fullHeight -> fullHeight },
            ) + fadeOut(animationSpec = motionScheme.fastEffectsSpec())
        }

    fun railEnter(
        reducedMotion: Boolean,
        motionScheme: MotionScheme = MotionScheme.expressive(),
    ): EnterTransition =
        if (reducedMotion) {
            fadeIn(animationSpec = tween(durationMillis = 80))
        } else {
            slideInHorizontally(
                animationSpec = pagerSnapSpec(),
                initialOffsetX = { fullWidth -> -fullWidth },
            ) + fadeIn(animationSpec = motionScheme.fastEffectsSpec())
        }

    fun railExit(
        reducedMotion: Boolean,
        motionScheme: MotionScheme = MotionScheme.expressive(),
    ): ExitTransition =
        if (reducedMotion) {
            fadeOut(animationSpec = tween(durationMillis = 80))
        } else {
            slideOutHorizontally(
                animationSpec = pagerSnapSpec(),
                targetOffsetX = { fullWidth -> -fullWidth },
            ) + fadeOut(animationSpec = motionScheme.fastEffectsSpec())
        }

    fun dialogEnter(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) {
            fadeIn(animationSpec = tween(durationMillis = 80))
        } else {
            scaleIn(
                animationSpec = tween(durationMillis = DIALOG_ENTER_MS, easing = FastOutSlowInEasing),
                initialScale = DIALOG_ENTER_SCALE,
            ) + fadeIn(
                animationSpec = tween(durationMillis = DIALOG_FADE_IN_MS, easing = LinearOutSlowInEasing),
            )
        }

    fun dialogExit(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) {
            fadeOut(animationSpec = tween(durationMillis = 80))
        } else {
            scaleOut(
                animationSpec = tween(durationMillis = DIALOG_EXIT_MS, easing = FastOutLinearInEasing),
                targetScale = DIALOG_EXIT_SCALE,
            ) + fadeOut(
                animationSpec = tween(durationMillis = DIALOG_FADE_OUT_MS, easing = FastOutLinearInEasing),
            )
        }

    fun dialogScrimEnter(reducedMotion: Boolean): EnterTransition =
        fadeIn(
            animationSpec = tween(
                durationMillis = if (reducedMotion) 80 else 240,
                easing = LinearOutSlowInEasing,
            ),
        )

    fun dialogScrimExit(reducedMotion: Boolean): ExitTransition =
        fadeOut(
            animationSpec = tween(
                durationMillis = if (reducedMotion) 80 else 200,
                easing = FastOutLinearInEasing,
            ),
        )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
object PkgStudioExpressiveShapes {
    @Composable
    fun cookie6Sided(): Shape = MaterialShapes.Cookie6Sided.toShape()

    @Composable
    fun slanted(): Shape = MaterialShapes.Slanted.toShape()
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun Modifier.expressivePressScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = 0.975f,
): Modifier {
    val reducedMotion = rememberReducedMotion()
    if (reducedMotion || !enabled) return this
    val isPressed by interactionSource.collectIsPressedAsState()
    val scaleState = animateFloatAsState(
        targetValue = if (isPressed) pressedScale else 1f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "expressivePressScale",
    )
    return this.graphicsLayer {
        val s = scaleState.value
        scaleX = s
        scaleY = s
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun Modifier.expressiveContentSize(): Modifier {
    if (rememberReducedMotion()) return this
    return this.animateContentSize(animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec())
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LazyItemScope.expressiveItemModifier(modifier: Modifier = Modifier): Modifier {
    if (rememberReducedMotion()) return modifier
    val scheme = MaterialTheme.motionScheme
    return modifier.animateItem(
        fadeInSpec = scheme.fastEffectsSpec(),
        placementSpec = scheme.defaultSpatialSpec(),
        fadeOutSpec = scheme.fastEffectsSpec(),
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun rememberAnimatedProgressState(targetProgress: Float): State<Float> {
    val clamped = targetProgress.coerceIn(0f, 1f)
    if (rememberReducedMotion()) return rememberUpdatedState(clamped)
    return animateFloatAsState(
        targetValue = clamped,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "expressiveProgress",
    )
}

@Composable
fun rememberAnimatedProgress(targetProgress: Float): Float =
    rememberAnimatedProgressState(targetProgress).value

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ExpressiveWavyProgress(
    progress: Float?,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    if (progress != null) {
        val animatedState = rememberAnimatedProgressState(progress)
        LinearWavyProgressIndicator(
            progress = { animatedState.value },
            amplitude = if (reducedMotion) { { 0f } } else WavyProgressIndicatorDefaults.indicatorAmplitude,
            modifier = modifier,
        )
    } else if (reducedMotion) {
        LinearWavyProgressIndicator(
            amplitude = 0f,
            modifier = modifier,
        )
    } else {
        LinearWavyProgressIndicator(modifier = modifier)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ExpressiveTabContent(
    selectedIndex: Int,
    modifier: Modifier = Modifier,
    label: String = "expressiveTabContent",
    content: @Composable (Int) -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val stateHolder = rememberSaveableStateHolder()
    AnimatedContent(
        targetState = selectedIndex,
        transitionSpec = {
            PkgStudioMotion.sharedAxisXTransform(
                targetIndex = targetState,
                initialIndex = initialState,
                reducedMotion = reducedMotion,
                motionScheme = motionScheme,
            )
        },
        modifier = modifier,
        label = label,
    ) { index ->
        stateHolder.SaveableStateProvider(index) {
            content(index)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ExpressiveIconContainer(
    icon: ImageVector,
    contentDescription: String? = null,
    shape: Shape = PkgStudioExpressiveShapes.cookie6Sided(),
    containerColor: Color = MaterialTheme.colorScheme.primaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onPrimaryContainer,
    containerSize: Dp = 44.dp,
    iconSize: Dp = 22.dp,
    animated: Boolean = false,
    modifier: Modifier = Modifier,
) {
    if (!animated) {
        Surface(
            shape = shape,
            color = containerColor,
            contentColor = contentColor,
            modifier = modifier.size(containerSize),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    modifier = Modifier.size(iconSize),
                )
            }
        }
        return
    }
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val animatedContainerColor by animateColorAsState(
        targetValue = containerColor,
        animationSpec = if (reducedMotion) snap() else motionScheme.fastEffectsSpec(),
        label = "expressiveIconContainerColor",
    )
    val animatedContentColor by animateColorAsState(
        targetValue = contentColor,
        animationSpec = if (reducedMotion) snap() else motionScheme.fastEffectsSpec(),
        label = "expressiveIconContentColor",
    )
    Surface(
        shape = shape,
        color = animatedContainerColor,
        contentColor = animatedContentColor,
        modifier = modifier.size(containerSize),
    ) {
        Box(contentAlignment = Alignment.Center) {
            AnimatedContent(
                targetState = icon,
                transitionSpec = {
                    PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme)
                },
                label = "expressiveIconSymbol",
            ) { currentIcon ->
                Icon(
                    imageVector = currentIcon,
                    contentDescription = contentDescription,
                    modifier = Modifier.size(iconSize),
                )
            }
        }
    }
}
