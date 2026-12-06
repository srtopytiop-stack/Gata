package com.example

import kotlin.math.hypot
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BallisticSolverTest {
    private val width = 1920f
    private val height = 1080f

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
    fun sampleTarget_groundMode_staysWithinGroundBounds() {
        val rng = Random(42)
        repeat(100) {
            val target = BallisticSolver.sampleTarget(width, height, TargetMode.GROUND, rng)
            assertFalse(target.isAirTarget)
            assertTrue(target.x in (0.55f * width)..(0.84f * width))
            assertEquals(0.80f * height, target.y, 0.01f)
        }
    }

    @Test
    fun sampleTarget_airMode_staysWithinFloatingAirBounds() {
        val rng = Random(99)
        repeat(100) {
            val target = BallisticSolver.sampleTarget(width, height, TargetMode.AIR, rng)
            assertTrue(target.isAirTarget)
            assertTrue(target.x in (0.56f * width)..(0.78f * width))
            assertTrue(target.y in (0.52f * height)..(0.60f * height))
        }
    }

    @Test
    fun solveFromTarget_staysWithinCalibratedPullNormEnvelope() {
        val sampleCoords = listOf(
            0.44f to 0.82f,
            0.58f to 0.78f,
            0.75f to 0.80f,
            0.90f to 0.80f,
            0.55f to 0.45f,
            0.88f to 0.30f,
        )
        for ((tx, ty) in sampleCoords) {
            val swipe = BallisticSolver.solveFromTarget(
                screenWidth = width,
                screenHeight = height,
                targetNormX = tx,
                targetNormY = ty,
                powerPercent = 100,
                adaptiveOffset = 1.0f,
                random = Random(1),
            )
            assertTrue(
                "basePullNormX ${swipe.basePullNormX} out of [0.13, 0.34]",
                swipe.basePullNormX in 0.13f..0.34f,
            )
            assertTrue(
                "basePullNormY ${swipe.basePullNormY} out of [0.05, 0.28]",
                swipe.basePullNormY in 0.05f..0.28f,
            )
            assertTrue(swipe.endX < swipe.startX)
            assertTrue(swipe.endY > swipe.startY)
            assertTrue(swipe.endX in 1f..(width - 1f))
            assertTrue(swipe.endY in 1f..(height - 1f))
        }
    }

    @Test
    fun solveFromTarget_distantAndHighPlatformsPullStrongerAndSteeperThanCloseLowTargets() {
        val closeLow = BallisticSolver.solveFromTarget(
            screenWidth = width,
            screenHeight = height,
            targetNormX = 0.45f,
            targetNormY = 0.82f,
            random = Random(10),
        )
        val farGround = BallisticSolver.solveFromTarget(
            screenWidth = width,
            screenHeight = height,
            targetNormX = 0.90f,
            targetNormY = 0.80f,
            random = Random(10),
        )
        val highPlatform = BallisticSolver.solveFromTarget(
            screenWidth = width,
            screenHeight = height,
            targetNormX = 0.85f,
            targetNormY = 0.32f,
            random = Random(10),
        )

        assertTrue(farGround.basePullNormX > closeLow.basePullNormX)
        assertTrue(farGround.basePullNormY > closeLow.basePullNormY)
        assertTrue(highPlatform.basePullNormY > farGround.basePullNormY)
        assertTrue(highPlatform.launchAngleRad > closeLow.launchAngleRad)
    }

    @Test
    fun computeSwipeVector_powerScaleAndAdaptiveOffsetMultiplyPullProportionally() {
        val target = TargetPoint(x = 0.72f * width, y = 0.76f * height, isAirTarget = false)
        val base = BallisticSolver.computeSwipeVector(width, height, target, powerScale = 1.00f, adaptiveOffset = 1.00f)
        val bracketedUp = BallisticSolver.computeSwipeVector(width, height, target, powerScale = 1.00f, adaptiveOffset = 1.05f)
        val scaledLow = BallisticSolver.computeSwipeVector(width, height, target, powerScale = 0.75f, adaptiveOffset = 1.00f)

        val basePull = hypot(base.startX - base.endX, base.endY - base.startY)
        val bracketPull = hypot(bracketedUp.startX - bracketedUp.endX, bracketedUp.endY - bracketedUp.startY)
        val lowPull = hypot(scaledLow.startX - scaledLow.endX, scaledLow.endY - scaledLow.startY)

        assertEquals(1.05f, bracketPull / basePull, 0.01f)
        assertEquals(0.75f, lowPull / basePull, 0.01f)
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
    fun skillTapCoordinates_matchExpectedScreenRatios() {
        val (repairX, repairY) = BallisticSolver.repairPoint(width, height)
        val (blueX, blueY) = BallisticSolver.blueSkillPoint(width, height)
        val (redX, redY) = BallisticSolver.redSkillPoint(width, height)

        assertEquals(0.955f * width, repairX, 0.001f)
        assertEquals(0.59f * height, repairY, 0.001f)
        assertEquals(0.955f * width, blueX, 0.001f)
        assertEquals(0.42f * height, blueY, 0.001f)
        assertEquals(0.085f * width, redX, 0.001f)
        assertEquals(0.87f * height, redY, 0.001f)
    }
}
