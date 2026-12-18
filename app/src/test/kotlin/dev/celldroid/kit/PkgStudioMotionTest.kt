package dev.celldroid.kit

import androidx.compose.animation.core.Spring
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MotionScheme
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
class PkgStudioMotionTest {
    private val expressiveScheme = MotionScheme.expressive()

    @Test
    fun tabAndDetailTransitionsProduceValidSpecsForFullAndReducedMotion() {
        val tabEnterFull = PkgStudioMotion.tabEnterTransition(reducedMotion = false, motionScheme = expressiveScheme)
        val tabEnterReduced = PkgStudioMotion.tabEnterTransition(reducedMotion = true, motionScheme = expressiveScheme)
        val tabExitFull = PkgStudioMotion.tabExitTransition(reducedMotion = false, motionScheme = expressiveScheme)
        val tabExitReduced = PkgStudioMotion.tabExitTransition(reducedMotion = true, motionScheme = expressiveScheme)

        assertNotNull(tabEnterFull)
        assertNotNull(tabEnterReduced)
        assertNotNull(tabExitFull)
        assertNotNull(tabExitReduced)
        assertNotEquals(tabEnterFull, tabEnterReduced)
        assertNotEquals(tabExitFull, tabExitReduced)

        val detailEnterFull = PkgStudioMotion.detailEnterTransition(reducedMotion = false, motionScheme = expressiveScheme)
        val detailEnterReduced = PkgStudioMotion.detailEnterTransition(reducedMotion = true, motionScheme = expressiveScheme)
        val detailExitFull = PkgStudioMotion.detailExitTransition(reducedMotion = false, motionScheme = expressiveScheme)
        val detailExitReduced = PkgStudioMotion.detailExitTransition(reducedMotion = true, motionScheme = expressiveScheme)
        val detailPopEnterFull = PkgStudioMotion.detailPopEnterTransition(reducedMotion = false, motionScheme = expressiveScheme)
        val detailPopEnterReduced = PkgStudioMotion.detailPopEnterTransition(reducedMotion = true, motionScheme = expressiveScheme)
        val detailPopExitFull = PkgStudioMotion.detailPopExitTransition(reducedMotion = false, motionScheme = expressiveScheme)
        val detailPopExitReduced = PkgStudioMotion.detailPopExitTransition(reducedMotion = true, motionScheme = expressiveScheme)

        assertNotEquals(detailEnterFull, detailEnterReduced)
        assertNotEquals(detailExitFull, detailExitReduced)
        assertNotEquals(detailPopEnterFull, detailPopEnterReduced)
        assertNotEquals(detailPopExitFull, detailPopExitReduced)
        assertNotEquals(detailEnterFull, detailPopEnterFull)
        assertNotEquals(detailExitFull, detailPopExitFull)
    }

    @Test
    fun sharedAxisXTransformHandlesForwardBackwardSameIndexAndReducedMotion() {
        val forward = PkgStudioMotion.sharedAxisXTransform(
            targetIndex = 1,
            initialIndex = 0,
            reducedMotion = false,
            motionScheme = expressiveScheme,
        )
        val backward = PkgStudioMotion.sharedAxisXTransform(
            targetIndex = 0,
            initialIndex = 1,
            reducedMotion = false,
            motionScheme = expressiveScheme,
        )
        val sameIndex = PkgStudioMotion.sharedAxisXTransform(
            targetIndex = 1,
            initialIndex = 1,
            reducedMotion = false,
            motionScheme = expressiveScheme,
        )
        val reducedForward = PkgStudioMotion.sharedAxisXTransform(
            targetIndex = 1,
            initialIndex = 0,
            reducedMotion = true,
            motionScheme = expressiveScheme,
        )

        assertNotEquals(forward.targetContentEnter, backward.targetContentEnter)
        assertNotEquals(forward.targetContentEnter, reducedForward.targetContentEnter)
        assertNotEquals(forward.initialContentExit, reducedForward.initialContentExit)
        assertEquals(sameIndex.targetContentEnter, reducedForward.targetContentEnter)
        assertEquals(sameIndex.initialContentExit, reducedForward.initialContentExit)
    }

    @Test
    fun revealStateSwapAndChromeTransitionsRespectReducedMotion() {
        val revealEnterFull = PkgStudioMotion.revealEnter(reducedMotion = false, motionScheme = expressiveScheme)
        val revealEnterReduced = PkgStudioMotion.revealEnter(reducedMotion = true, motionScheme = expressiveScheme)
        val revealExitFull = PkgStudioMotion.revealExit(reducedMotion = false, motionScheme = expressiveScheme)
        val revealExitReduced = PkgStudioMotion.revealExit(reducedMotion = true, motionScheme = expressiveScheme)

        assertNotEquals(revealEnterFull, revealEnterReduced)
        assertNotEquals(revealExitFull, revealExitReduced)

        val stateSwapFull = PkgStudioMotion.stateSwapTransform(reducedMotion = false, motionScheme = expressiveScheme)
        val stateSwapReduced = PkgStudioMotion.stateSwapTransform(reducedMotion = true, motionScheme = expressiveScheme)

        assertNotEquals(stateSwapFull.targetContentEnter, stateSwapReduced.targetContentEnter)
        assertNotEquals(stateSwapFull.initialContentExit, stateSwapReduced.initialContentExit)

        val bottomEnterFull = PkgStudioMotion.bottomBarEnter(reducedMotion = false, motionScheme = expressiveScheme)
        val bottomEnterReduced = PkgStudioMotion.bottomBarEnter(reducedMotion = true, motionScheme = expressiveScheme)
        val bottomExitFull = PkgStudioMotion.bottomBarExit(reducedMotion = false, motionScheme = expressiveScheme)
        val bottomExitReduced = PkgStudioMotion.bottomBarExit(reducedMotion = true, motionScheme = expressiveScheme)
        val railEnterFull = PkgStudioMotion.railEnter(reducedMotion = false, motionScheme = expressiveScheme)
        val railEnterReduced = PkgStudioMotion.railEnter(reducedMotion = true, motionScheme = expressiveScheme)
        val railExitFull = PkgStudioMotion.railExit(reducedMotion = false, motionScheme = expressiveScheme)
        val railExitReduced = PkgStudioMotion.railExit(reducedMotion = true, motionScheme = expressiveScheme)

        assertNotEquals(bottomEnterFull, bottomEnterReduced)
        assertNotEquals(bottomExitFull, bottomExitReduced)
        assertNotEquals(railEnterFull, railEnterReduced)
        assertNotEquals(railExitFull, railExitReduced)
    }

    @Test
    fun sharedAxisZTransitionsRespectReducedMotion() {
        val enterFull = PkgStudioMotion.sharedAxisZEnter(reducedMotion = false, motionScheme = expressiveScheme)
        val enterReduced = PkgStudioMotion.sharedAxisZEnter(reducedMotion = true, motionScheme = expressiveScheme)
        val exitFull = PkgStudioMotion.sharedAxisZExit(reducedMotion = false, motionScheme = expressiveScheme)
        val exitReduced = PkgStudioMotion.sharedAxisZExit(reducedMotion = true, motionScheme = expressiveScheme)
        val popEnterFull = PkgStudioMotion.sharedAxisZPopEnter(reducedMotion = false, motionScheme = expressiveScheme)
        val popEnterReduced = PkgStudioMotion.sharedAxisZPopEnter(reducedMotion = true, motionScheme = expressiveScheme)
        val popExitFull = PkgStudioMotion.sharedAxisZPopExit(reducedMotion = false, motionScheme = expressiveScheme)
        val popExitReduced = PkgStudioMotion.sharedAxisZPopExit(reducedMotion = true, motionScheme = expressiveScheme)
        val predictiveExitFull = PkgStudioMotion.sharedAxisZPredictivePopExit(reducedMotion = false)
        val predictiveExitReduced = PkgStudioMotion.sharedAxisZPredictivePopExit(reducedMotion = true)
        val pagerSnap = PkgStudioMotion.pagerSnapSpec<Float>()

        assertNotEquals(enterFull, enterReduced)
        assertNotEquals(exitFull, exitReduced)
        assertNotEquals(popEnterFull, popEnterReduced)
        assertNotEquals(popExitFull, popExitReduced)
        assertNotEquals(predictiveExitFull, predictiveExitReduced)
        assertEquals(Spring.DampingRatioNoBouncy, pagerSnap.dampingRatio)
    }

    @Test
    fun dialogTransitionsRespectReducedMotion() {
        val enterFull = PkgStudioMotion.dialogEnter(reducedMotion = false)
        val enterReduced = PkgStudioMotion.dialogEnter(reducedMotion = true)
        val exitFull = PkgStudioMotion.dialogExit(reducedMotion = false)
        val exitReduced = PkgStudioMotion.dialogExit(reducedMotion = true)
        val scrimEnterFull = PkgStudioMotion.dialogScrimEnter(reducedMotion = false)
        val scrimEnterReduced = PkgStudioMotion.dialogScrimEnter(reducedMotion = true)
        val scrimExitFull = PkgStudioMotion.dialogScrimExit(reducedMotion = false)
        val scrimExitReduced = PkgStudioMotion.dialogScrimExit(reducedMotion = true)

        assertNotNull(enterFull)
        assertNotNull(exitFull)
        assertNotEquals(enterFull, enterReduced)
        assertNotEquals(exitFull, exitReduced)
        assertNotEquals(scrimEnterFull, scrimEnterReduced)
        assertNotEquals(scrimExitFull, scrimExitReduced)
    }
}
