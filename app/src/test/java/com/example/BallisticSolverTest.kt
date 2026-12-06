package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlin.math.hypot
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BallisticSolverTest {
    private val width = 1920f
    private val height = 1080f

    @Before
    fun resetSolverState() {
        BallisticSolver.resetCalibration()
    }

    @Test
    fun anchorPoint_matchesUpdatedNormalizedCoordinates() {
        val (ax, ay) = BallisticSolver.anchorPoint(width, height)
        assertEquals(0.38f * width, ax, 0.001f)
        assertEquals(0.48f * height, ay, 0.001f)
    }

    @Test
    fun targetMode_defaultsToSmartAndCyclesAllModes() {
        assertEquals("ذكي", TargetMode.SMART.arabicLabel)
        assertEquals(TargetMode.ALL, TargetMode.SMART.next())
        assertEquals(TargetMode.GROUND, TargetMode.ALL.next())
        assertEquals(TargetMode.AIR, TargetMode.GROUND.next())
        assertEquals(TargetMode.SMART, TargetMode.AIR.next())
    }

    @Test
    fun isotropicPolarPhysics_increasesRadiusForFartherTargetsAndAngleForHigherTargets() {
        val closeLow = BallisticSolver.solveFromTarget(
            screenWidth = width,
            screenHeight = height,
            targetNormX = 0.48f,
            targetNormY = 0.80f,
            random = Random(1),
        )
        val farGround = BallisticSolver.solveFromTarget(
            screenWidth = width,
            screenHeight = height,
            targetNormX = 0.88f,
            targetNormY = 0.80f,
            random = Random(1),
        )
        val highPlatform = BallisticSolver.solveFromTarget(
            screenWidth = width,
            screenHeight = height,
            targetNormX = 0.72f,
            targetNormY = 0.35f,
            random = Random(1),
        )

        assertTrue(farGround.pullRadiusPx > closeLow.pullRadiusPx)
        assertTrue(highPlatform.launchAngleRad > farGround.launchAngleRad)
        assertTrue(farGround.endX < farGround.startX)
        assertTrue(farGround.endY > farGround.startY)
        assertTrue(farGround.endX in 1f..(width - 1f))
        assertTrue(farGround.endY in 1f..(height - 1f))
    }

    @Test
    fun learnFromImpact_decreasesPowerWhenOvershotAndIncreasesWhenShort() {
        val initial = BallisticSolver.learnedPowerFactor
        assertEquals(0.75f, initial, 0.001f)

        // Overshot: impactX > targetX -> learnedPowerFactor decreases
        BallisticSolver.learnFromImpact(
            targetX = 0.65f,
            targetY = 0.78f,
            impactX = 0.80f,
            impactY = 0.78f,
            enemyDisappeared = false,
        )
        val afterOvershoot = BallisticSolver.learnedPowerFactor
        assertTrue("Expected power < $initial after overshoot, got $afterOvershoot", afterOvershoot < initial)

        BallisticSolver.resetCalibration()

        // Short: impactX < targetX -> learnedPowerFactor increases
        BallisticSolver.learnFromImpact(
            targetX = 0.75f,
            targetY = 0.78f,
            impactX = 0.55f,
            impactY = 0.78f,
            enemyDisappeared = false,
        )
        val afterShort = BallisticSolver.learnedPowerFactor
        assertTrue("Expected power > $initial after short shot, got $afterShort", afterShort > initial)
    }

    @Test
    fun learnFromImpact_keepsPowerOnDirectHitAndPersistsToSharedPreferences() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        BallisticSolver.learnFromImpact(
            targetX = 0.70f,
            targetY = 0.78f,
            impactX = 0.50f,
            impactY = 0.78f,
            enemyDisappeared = false,
            context = context,
        )
        val adjusted = BallisticSolver.learnedPowerFactor

        // Direct hit preserves current learnedPowerFactor
        BallisticSolver.learnFromImpact(
            targetX = 0.70f,
            targetY = 0.78f,
            impactX = 0.70f,
            impactY = 0.78f,
            enemyDisappeared = true,
            context = context,
        )
        assertEquals(adjusted, BallisticSolver.learnedPowerFactor, 0.0001f)

        // Reset in-memory only, then reload from SharedPreferences
        BallisticSolver.resetCalibration(context = null)
        assertEquals(0.75f, BallisticSolver.learnedPowerFactor, 0.0001f)
        BallisticSolver.loadCalibration(context)
        assertEquals(adjusted, BallisticSolver.learnedPowerFactor, 0.0001f)
    }

    @Test
    fun learnFromImpact_adjustsAngleBiasWhenHighOrLowAtTarget() {
        BallisticSolver.learnFromImpact(
            targetX = 0.70f,
            targetY = 0.75f,
            impactX = 0.71f,
            impactY = 0.60f,
            enemyDisappeared = false,
        )
        assertEquals(-3f, BallisticSolver.learnedAngleBias, 0.001f)

        BallisticSolver.learnFromImpact(
            targetX = 0.70f,
            targetY = 0.55f,
            impactX = 0.71f,
            impactY = 0.70f,
            enemyDisappeared = false,
        )
        assertEquals(0f, BallisticSolver.learnedAngleBias, 0.001f)
    }

    @Test
    fun computeSwipeVector_powerScaleScalesPullProportionally() {
        val target = TargetPoint(x = 0.72f * width, y = 0.76f * height, isAirTarget = false)
        val base = BallisticSolver.computeSwipeVector(width, height, target, powerScale = 1.00f)
        val scaledLow = BallisticSolver.computeSwipeVector(width, height, target, powerScale = 0.75f)
        val scaledHigh = BallisticSolver.computeSwipeVector(width, height, target, powerScale = 1.30f)

        val basePull = hypot(base.startX - base.endX, base.endY - base.startY)
        val lowPull = hypot(scaledLow.startX - scaledLow.endX, scaledLow.endY - scaledLow.startY)
        val highPull = hypot(scaledHigh.startX - scaledHigh.endX, scaledHigh.endY - scaledHigh.startY)

        assertEquals(0.75f, lowPull / basePull, 0.01f)
        assertEquals(1.30f, highPull / basePull, 0.01f)
    }

    @Test
    fun solveShot_appliesMicroJitterWithinPlusMinusZeroPointSixPercent() {
        val rng = Random(12345)
        repeat(100) {
            val shot = BallisticSolver.solveShot(
                screenWidth = width,
                screenHeight = height,
                mode = TargetMode.GROUND,
                powerPercent = 100,
                random = rng,
            )
            val unjittered = BallisticSolver.computeSwipeVector(
                screenWidth = width,
                screenHeight = height,
                target = shot.target,
                powerScale = 1.0f,
                adaptiveOffset = 1.0f,
                jitterFactor = 1.0f,
            )
            val actualPull = hypot(shot.startX - shot.endX, shot.endY - shot.startY)
            val basePull = hypot(unjittered.startX - unjittered.endX, unjittered.endY - unjittered.startY)
            val ratio = actualPull / basePull
            assertTrue(
                "Jitter ratio $ratio out of [0.994, 1.006]",
                ratio in 0.9939f..1.0061f,
            )
        }
    }

    @Test
    fun sampleTarget_groundAndAirModesRespectBounds() {
        val rng = Random(42)
        repeat(50) {
            val g = BallisticSolver.sampleTarget(width, height, TargetMode.GROUND, rng)
            assertFalse(g.isAirTarget)
            assertTrue(g.x in (0.55f * width)..(0.84f * width))
            assertEquals(0.80f * height, g.y, 0.01f)

            val a = BallisticSolver.sampleTarget(width, height, TargetMode.AIR, rng)
            assertTrue(a.isAirTarget)
            assertTrue(a.x in (0.56f * width)..(0.78f * width))
            assertTrue(a.y in (0.52f * height)..(0.60f * height))
        }
    }
}
