package com.example

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.random.Random

enum class TargetMode(val arabicLabel: String) {
    SMART("ذكي"),
    ALL("شامل"),
    GROUND("أرضي"),
    AIR("طائر");

    fun next(): TargetMode = when (this) {
        SMART -> ALL
        ALL -> GROUND
        GROUND -> AIR
        AIR -> SMART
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
    val basePullNormX: Float,
    val basePullNormY: Float,
)

object BallisticSolver {
    const val ANCHOR_X_RATIO = 0.38f
    const val ANCHOR_Y_RATIO = 0.48f

    const val PULL_NORM_X_MIN = 0.13f
    const val PULL_NORM_X_MAX = 0.34f
    const val PULL_NORM_Y_MIN = 0.05f
    const val PULL_NORM_Y_MAX = 0.28f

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

    const val RED_SKILL_X_RATIO = 0.085f
    const val RED_SKILL_Y_RATIO = 0.87f

    const val JITTER_AMPLITUDE = 0.006f
    const val MIN_POWER_PERCENT = 75
    const val MAX_POWER_PERCENT = 130
    const val POWER_STEP_PERCENT = 5
    const val DEFAULT_POWER_PERCENT = 100

    private const val NORM_GRAVITY = 1.6f
    private const val VX_MIN = 0.09f
    private const val VX_MAX = 0.66f
    private const val VY_MIN = 0.04f
    private const val VY_MAX = 0.85f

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

    fun redSkillPoint(screenWidth: Float, screenHeight: Float): Pair<Float, Float> =
        (RED_SKILL_X_RATIO * screenWidth) to (RED_SKILL_Y_RATIO * screenHeight)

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
            TargetMode.ALL, TargetMode.SMART -> random.nextBoolean()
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

    fun solveFromTarget(
        screenWidth: Float,
        screenHeight: Float,
        targetNormX: Float,
        targetNormY: Float,
        powerPercent: Int = DEFAULT_POWER_PERCENT,
        adaptiveOffset: Float = 1.0f,
        random: Random = Random.Default,
    ): SwipeVector {
        val clampedNormX = targetNormX.coerceIn(0.40f, 0.94f)
        val clampedNormY = targetNormY.coerceIn(0.22f, 0.86f)
        val target = TargetPoint(
            x = clampedNormX * screenWidth,
            y = clampedNormY * screenHeight,
            isAirTarget = clampedNormY < 0.65f,
        )
        val jitterFactor = 1f + (random.nextFloat() * 2f - 1f) * JITTER_AMPLITUDE
        val powerScale = powerPercent.coerceIn(MIN_POWER_PERCENT, MAX_POWER_PERCENT) / 100f
        return computeSwipeVector(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            target = target,
            powerScale = powerScale,
            adaptiveOffset = adaptiveOffset,
            jitterFactor = jitterFactor,
        )
    }

    fun solveShot(
        screenWidth: Float,
        screenHeight: Float,
        mode: TargetMode,
        powerPercent: Int = DEFAULT_POWER_PERCENT,
        adaptiveOffset: Float = 1.0f,
        random: Random = Random.Default,
    ): SwipeVector {
        val target = sampleTarget(screenWidth, screenHeight, mode, random)
        val jitterFactor = 1f + (random.nextFloat() * 2f - 1f) * JITTER_AMPLITUDE
        val powerScale = powerPercent.coerceIn(MIN_POWER_PERCENT, MAX_POWER_PERCENT) / 100f
        return computeSwipeVector(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            target = target,
            powerScale = powerScale,
            adaptiveOffset = adaptiveOffset,
            jitterFactor = jitterFactor,
        )
    }

    fun computeSwipeVector(
        screenWidth: Float,
        screenHeight: Float,
        target: TargetPoint,
        powerScale: Float = 1.0f,
        adaptiveOffset: Float = 1.0f,
        jitterFactor: Float = 1.0f,
    ): SwipeVector {
        val (startX, startY) = anchorPoint(screenWidth, screenHeight)
        val targetNormX = (target.x / screenWidth).coerceIn(0.40f, 0.94f)
        val targetNormY = (target.y / screenHeight).coerceIn(0.22f, 0.86f)

        val dxNorm = (targetNormX - ANCHOR_X_RATIO).coerceIn(0.02f, 0.56f)
        val dyUpNorm = ANCHOR_Y_RATIO - targetNormY

        val rangeFactor = ((targetNormX - 0.40f) / (0.92f - 0.40f)).coerceIn(0f, 1f)
        val heightFactor = ((0.84f - targetNormY) / (0.84f - 0.26f)).coerceIn(0f, 1f)

        // Base trajectory angle: flatter/shorter for close/low targets, steeper for distant/high targets.
        val baseAngleDeg = 24f + rangeFactor * 14f + heightFactor * 14f
        val lineOfSightDeg = (atan2(dyUpNorm, dxNorm) * 180.0 / PI).toFloat()
        val angleDeg = max(baseAngleDeg, lineOfSightDeg + 12f).coerceIn(24f, 68f)
        val theta = (angleDeg * PI / 180.0).toFloat()

        val cosTheta = cos(theta)
        val sinTheta = sin(theta)
        val tanTheta = tan(theta)

        // Projectile motion kinematics:
        // dyUp = dx * tan(theta) - (g * dx^2) / (2 * v0^2 * cos^2(theta))
        val trajectoryDrop = (dxNorm * tanTheta - dyUpNorm).coerceAtLeast(0.06f)
        val v0Squared = (NORM_GRAVITY * dxNorm * dxNorm) / (2f * cosTheta * cosTheta * trajectoryDrop)
        val v0 = sqrt(v0Squared)

        val vx = v0 * cosTheta
        val vy = v0 * sinTheta

        val basePullNormX = lerp(
            PULL_NORM_X_MIN,
            PULL_NORM_X_MAX,
            ((vx - VX_MIN) / (VX_MAX - VX_MIN)).coerceIn(0f, 1f),
        ).coerceIn(PULL_NORM_X_MIN, PULL_NORM_X_MAX)

        val basePullNormY = lerp(
            PULL_NORM_Y_MIN,
            PULL_NORM_Y_MAX,
            ((vy - VY_MIN) / (VY_MAX - VY_MIN)).coerceIn(0f, 1f),
        ).coerceIn(PULL_NORM_Y_MIN, PULL_NORM_Y_MAX)

        val combinedScale = powerScale * adaptiveOffset * jitterFactor
        val pullX = basePullNormX * combinedScale * screenWidth
        val pullY = basePullNormY * combinedScale * screenHeight

        val endX = (startX - pullX).coerceIn(1f, screenWidth - 1f)
        val endY = (startY + pullY).coerceIn(1f, screenHeight - 1f)

        val totalPullNorm = (basePullNormX + basePullNormY) * combinedScale
        val durationMs = (210L + (totalPullNorm * 260f).toLong()).coerceIn(210L, 380L)

        return SwipeVector(
            startX = startX,
            startY = startY,
            endX = endX,
            endY = endY,
            durationMs = durationMs,
            target = target,
            launchAngleRad = theta,
            initialVelocity = v0,
            basePullNormX = basePullNormX,
            basePullNormY = basePullNormY,
        )
    }

    private fun lerp(start: Float, stop: Float, fraction: Float): Float =
        start + (stop - start) * fraction
}
