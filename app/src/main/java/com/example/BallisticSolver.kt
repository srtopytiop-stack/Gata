package com.example

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.random.Random

enum class TargetMode {
    ALL,
    GROUND,
    AIR;

    fun next(): TargetMode = when (this) {
        ALL -> GROUND
        GROUND -> AIR
        AIR -> ALL
    }
}

data class TargetPoint(
    val x: Float,
    val y: Float,
    val isAirTarget: Boolean,
)

data class SwipeVector(
    val startX: Float,
    val startY: Float,
    val endX: Float,
    val endY: Float,
    val durationMs: Long,
    val target: TargetPoint,
    val launchAngleRad: Float,
    val initialVelocity: Float,
)

object BallisticSolver {
    const val ANCHOR_X_RATIO = 0.28f
    const val ANCHOR_Y_RATIO = 0.48f

    const val GROUND_X_MIN_RATIO = 0.55f
    const val GROUND_X_MAX_RATIO = 0.84f
    const val GROUND_Y_RATIO = 0.80f

    const val AIR_X_MIN_RATIO = 0.56f
    const val AIR_X_MAX_RATIO = 0.78f
    const val AIR_Y_MIN_RATIO = 0.52f
    const val AIR_Y_MAX_RATIO = 0.60f

    const val REPAIR_X_RATIO = 0.955f
    const val REPAIR_Y_RATIO = 0.59f

    const val BLUE_SKILL_X_RATIO = 0.955f
    const val BLUE_SKILL_Y_RATIO = 0.42f

    const val JITTER_AMPLITUDE = 0.006f
    const val MIN_POWER_PERCENT = 75
    const val MAX_POWER_PERCENT = 130
    const val POWER_STEP_PERCENT = 5
    const val DEFAULT_POWER_PERCENT = 100

    private const val GRAVITY_HEIGHT_MULTIPLIER = 1.85f
    private const val PULL_SENSITIVITY = 0.22f

    fun anchorPoint(screenWidth: Float, screenHeight: Float): Pair<Float, Float> {
        require(screenWidth > 0f && screenHeight > 0f) {
            "Screen dimensions must be positive: ${screenWidth}x$screenHeight"
        }
        return (ANCHOR_X_RATIO * screenWidth) to (ANCHOR_Y_RATIO * screenHeight)
    }

    fun repairPoint(screenWidth: Float, screenHeight: Float): Pair<Float, Float> =
        (REPAIR_X_RATIO * screenWidth) to (REPAIR_Y_RATIO * screenHeight)

    fun blueSkillPoint(screenWidth: Float, screenHeight: Float): Pair<Float, Float> =
        (BLUE_SKILL_X_RATIO * screenWidth) to (BLUE_SKILL_Y_RATIO * screenHeight)

    fun sampleTarget(
        screenWidth: Float,
        screenHeight: Float,
        mode: TargetMode,
        random: Random = Random.Default,
    ): TargetPoint {
        require(screenWidth > 0f && screenHeight > 0f) {
            "Screen dimensions must be positive: ${screenWidth}x$screenHeight"
        }
        val pickAir = when (mode) {
            TargetMode.GROUND -> false
            TargetMode.AIR -> true
            TargetMode.ALL -> random.nextBoolean()
        }
        return if (pickAir) {
            val xRatio = lerp(AIR_X_MIN_RATIO, AIR_X_MAX_RATIO, random.nextFloat())
            val yRatio = lerp(AIR_Y_MIN_RATIO, AIR_Y_MAX_RATIO, random.nextFloat())
            TargetPoint(
                x = xRatio * screenWidth,
                y = yRatio * screenHeight,
                isAirTarget = true,
            )
        } else {
            val xRatio = lerp(GROUND_X_MIN_RATIO, GROUND_X_MAX_RATIO, random.nextFloat())
            TargetPoint(
                x = xRatio * screenWidth,
                y = GROUND_Y_RATIO * screenHeight,
                isAirTarget = false,
            )
        }
    }

    fun solveShot(
        screenWidth: Float,
        screenHeight: Float,
        mode: TargetMode,
        powerPercent: Int = DEFAULT_POWER_PERCENT,
        random: Random = Random.Default,
    ): SwipeVector {
        val target = sampleTarget(screenWidth, screenHeight, mode, random)
        val jitterFactor = 1f + (random.nextFloat() * 2f - 1f) * JITTER_AMPLITUDE
        return computeSwipeVector(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            target = target,
            powerScale = powerPercent.coerceIn(MIN_POWER_PERCENT, MAX_POWER_PERCENT) / 100f,
            jitterFactor = jitterFactor,
        )
    }

    fun computeSwipeVector(
        screenWidth: Float,
        screenHeight: Float,
        target: TargetPoint,
        powerScale: Float = 1.0f,
        jitterFactor: Float = 1.0f,
    ): SwipeVector {
        val (startX, startY) = anchorPoint(screenWidth, screenHeight)
        val dx = (target.x - startX).coerceAtLeast(1f)
        // Screen Y increases downward, so upward vertical displacement is (startY - target.y).
        val dyUp = startY - target.y
        val gravity = GRAVITY_HEIGHT_MULTIPLIER * screenHeight

        // Interpolate launch angle based on horizontal target progress for realistic arcs.
        val rangeFraction = ((target.x / screenWidth) - GROUND_X_MIN_RATIO) /
            (GROUND_X_MAX_RATIO - GROUND_X_MIN_RATIO)
        val clampedRange = rangeFraction.coerceIn(0f, 1f)
        val angleDegrees = if (target.isAirTarget) {
            lerp(30f, 37f, clampedRange)
        } else {
            lerp(42f, 49f, clampedRange)
        }
        val theta = (angleDegrees * PI / 180.0).toFloat()

        val cosTheta = cos(theta)
        val sinTheta = sin(theta)
        val tanTheta = tan(theta)

        // Projectile motion equation:
        // dyUp = dx * tan(theta) - (g * dx^2) / (2 * v0^2 * cos^2(theta))
        // => v0 = sqrt((g * dx^2) / (2 * cos^2(theta) * (dx * tan(theta) - dyUp)))
        val trajectoryDrop = (dx * tanTheta - dyUp).coerceAtLeast(1f)
        val v0Squared = (gravity * dx * dx) / (2f * cosTheta * cosTheta * trajectoryDrop)
        val v0 = sqrt(v0Squared)

        // Slingshot pulls down-left (opposite the up-right launch vector).
        val basePullDistance = v0 * PULL_SENSITIVITY
        val effectivePullDistance = basePullDistance * powerScale * jitterFactor

        val rawEndX = startX - effectivePullDistance * cosTheta
        val rawEndY = startY + effectivePullDistance * sinTheta

        val endX = rawEndX.coerceIn(1f, screenWidth - 1f)
        val endY = rawEndY.coerceIn(1f, screenHeight - 1f)
        val durationMs = (220L + ((effectivePullDistance / screenWidth) * 280f).toLong())
            .coerceIn(220L, 380L)

        return SwipeVector(
            startX = startX,
            startY = startY,
            endX = endX,
            endY = endY,
            durationMs = durationMs,
            target = target,
            launchAngleRad = theta,
            initialVelocity = v0,
        )
    }

    private fun lerp(start: Float, stop: Float, fraction: Float): Float =
        start + (stop - start) * fraction
}
