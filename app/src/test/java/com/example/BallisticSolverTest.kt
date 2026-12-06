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
    fun anchorPoint_matchesExactNormalizedCoordinates() {
        val (ax, ay) = BallisticSolver.anchorPoint(width, height)
        assertEquals(0.28f * width, ax, 0.001f)
        assertEquals(0.48f * height, ay, 0.001f)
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
    fun sampleTarget_allMode_includesBothGroundAndAirTargets() {
        val rng = Random(7)
        val targets = List(40) { BallisticSolver.sampleTarget(width, height, TargetMode.ALL, rng) }
        assertTrue(targets.any { it.isAirTarget })
        assertTrue(targets.any { !it.isAirTarget })
    }

    @Test
    fun computeSwipeVector_pullsDownLeftFromAnchorAndStaysInBounds() {
        val groundFar = TargetPoint(x = 0.84f * width, y = 0.80f * height, isAirTarget = false)
        val swipe = BallisticSolver.computeSwipeVector(
            screenWidth = width,
            screenHeight = height,
            target = groundFar,
            powerScale = 1.30f,
            jitterFactor = 1.006f,
        )

        assertEquals(0.28f * width, swipe.startX, 0.001f)
        assertEquals(0.48f * height, swipe.startY, 0.001f)
        assertTrue("Swipe endX must be left of anchor", swipe.endX < swipe.startX)
        assertTrue("Swipe endY must be below anchor", swipe.endY > swipe.startY)
        assertTrue(swipe.endX in 1f..(width - 1f))
        assertTrue(swipe.endY in 1f..(height - 1f))
    }

    @Test
    fun computeSwipeVector_fartherTargetRequiresGreaterPullThanCloserTarget() {
        val nearTarget = TargetPoint(x = 0.55f * width, y = 0.80f * height, isAirTarget = false)
        val farTarget = TargetPoint(x = 0.84f * width, y = 0.80f * height, isAirTarget = false)

        val nearSwipe = BallisticSolver.computeSwipeVector(width, height, nearTarget)
        val farSwipe = BallisticSolver.computeSwipeVector(width, height, farTarget)

        val nearPull = hypot(nearSwipe.startX - nearSwipe.endX, nearSwipe.endY - nearSwipe.startY)
        val farPull = hypot(farSwipe.startX - farSwipe.endX, farSwipe.endY - farSwipe.startY)

        assertTrue(
            "Farther target pull ($farPull) must exceed nearer target pull ($nearPull)",
            farPull > nearPull,
        )
        assertTrue(farSwipe.initialVelocity > nearSwipe.initialVelocity)
    }

    @Test
    fun computeSwipeVector_powerScaleScalesPullMagnitudeProportionally() {
        val target = TargetPoint(x = 0.70f * width, y = 0.80f * height, isAirTarget = false)
        val lowPower = BallisticSolver.computeSwipeVector(width, height, target, powerScale = 0.75f)
        val basePower = BallisticSolver.computeSwipeVector(width, height, target, powerScale = 1.00f)
        val highPower = BallisticSolver.computeSwipeVector(width, height, target, powerScale = 1.30f)

        val lowPull = hypot(lowPower.startX - lowPower.endX, lowPower.endY - lowPower.startY)
        val basePull = hypot(basePower.startX - basePower.endX, basePower.endY - basePower.startY)
        val highPull = hypot(highPower.startX - highPower.endX, highPower.endY - highPower.startY)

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

        assertEquals(0.955f * width, repairX, 0.001f)
        assertEquals(0.59f * height, repairY, 0.001f)
        assertEquals(0.955f * width, blueX, 0.001f)
        assertEquals(0.42f * height, blueY, 0.001f)
    }
}
