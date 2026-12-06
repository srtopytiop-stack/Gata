package com.example

import android.content.Context
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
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
    val pullRadiusPx: Float,
)

object BallisticSolver {
    const val ANCHOR_X_RATIO = 0.38f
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

    const val RED_SKILL_X_RATIO = 0.085f
    const val RED_SKILL_Y_RATIO = 0.87f

    const val JITTER_AMPLITUDE = 0.006f
    const val MIN_POWER_PERCENT = 75
    const val MAX_POWER_PERCENT = 130
    const val POWER_STEP_PERCENT = 5
    const val DEFAULT_POWER_PERCENT = 100

    const val DEFAULT_LEARNED_POWER = 0.75f
    const val MIN_LEARNED_POWER = 0.35f
    const val MAX_LEARNED_POWER = 1.60f

    const val DEFAULT_ANGLE_BIAS = 0.0f
    const val MIN_ANGLE_BIAS = -12f
    const val MAX_ANGLE_BIAS = 12f

    private const val PREFS_NAME = "catapult_ballistic_calibration"
    private const val KEY_LEARNED_POWER = "learned_power_factor"
    private const val KEY_LEARNED_ANGLE_BIAS = "learned_angle_bias"

    @Volatile
    var learnedPowerFactor: Float = DEFAULT_LEARNED_POWER
        private set

    @Volatile
    var learnedAngleBias: Float = DEFAULT_ANGLE_BIAS
        private set

    fun loadCalibration(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        learnedPowerFactor = prefs.getFloat(KEY_LEARNED_POWER, DEFAULT_LEARNED_POWER)
            .coerceIn(MIN_LEARNED_POWER, MAX_LEARNED_POWER)
        learnedAngleBias = prefs.getFloat(KEY_LEARNED_ANGLE_BIAS, DEFAULT_ANGLE_BIAS)
            .coerceIn(MIN_ANGLE_BIAS, MAX_ANGLE_BIAS)
    }

    fun saveCalibration(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_LEARNED_POWER, learnedPowerFactor)
            .putFloat(KEY_LEARNED_ANGLE_BIAS, learnedAngleBias)
            .apply()
    }

    fun resetCalibration(context: Context? = null) {
        learnedPowerFactor = DEFAULT_LEARNED_POWER
        learnedAngleBias = DEFAULT_ANGLE_BIAS
        if (context != null) {
            saveCalibration(context)
        }
    }

    fun learnFromImpact(
        targetX: Float,
        targetY: Float,
        impactX: Float,
        impactY: Float,
        enemyDisappeared: Boolean,
        context: Context? = null,
    ) {
        if (!enemyDisappeared) {
            val errX = targetX - impactX
            val powerAdjustment = (errX * 0.65f).coerceIn(-0.18f, 0.18f)
            learnedPowerFactor = (learnedPowerFactor + powerAdjustment)
                .coerceIn(MIN_LEARNED_POWER, MAX_LEARNED_POWER)

            if (abs(errX) < 0.14f) {
                if (impactY < targetY - 0.045f) {
                    learnedAngleBias = (learnedAngleBias - 3f).coerceIn(MIN_ANGLE_BIAS, MAX_ANGLE_BIAS)
                } else if (impactY > targetY + 0.045f) {
                    learnedAngleBias = (learnedAngleBias + 3f).coerceIn(MIN_ANGLE_BIAS, MAX_ANGLE_BIAS)
                }
            }
        }

        if (context != null) {
            saveCalibration(context)
        }
    }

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
        // Unified single source of truth via SpatialMemorySolver
        val legacyMultiplier = learnedPowerFactor / DEFAULT_LEARNED_POWER
        val combinedAdaptive = adaptiveOffset * legacyMultiplier
        val baseSwipe = SpatialMemorySolver.solveFromTarget(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            targetNormX = targetNormX,
            targetNormY = targetNormY,
            powerPercent = powerPercent,
            adaptiveOffset = combinedAdaptive,
            random = random,
        )
        if (abs(learnedAngleBias) < 0.01f) {
            return baseSwipe
        }
        val (startX, startY) = anchorPoint(screenWidth, screenHeight)
        val adjustedAngleRad = (baseSwipe.launchAngleRad + (learnedAngleBias * PI / 180.0).toFloat())
            .coerceIn((25f * PI / 180.0).toFloat(), (68f * PI / 180.0).toFloat())
        val rPx = baseSwipe.pullRadiusPx
        return baseSwipe.copy(
            endX = (startX - rPx * cos(adjustedAngleRad)).coerceIn(1f, screenWidth - 1f),
            endY = (startY + rPx * sin(adjustedAngleRad)).coerceIn(1f, screenHeight - 1f),
            launchAngleRad = adjustedAngleRad,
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
        val userPowerScale = powerPercent.coerceIn(MIN_POWER_PERCENT, MAX_POWER_PERCENT) / 100f
        return computeSwipeVector(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            target = target,
            powerScale = userPowerScale,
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
        val targetNormY = (target.y / screenHeight).coerceIn(0.15f, 0.86f)

        // Isotropic polar coordinates scaled ONLY by screenHeight (H)
        val distH = ((target.x - startX) / screenHeight).coerceAtLeast(0.05f)
        val elevH = (GROUND_Y_RATIO - targetNormY).coerceIn(-0.15f, 0.75f)

        val radiusPx = screenHeight *
            (0.08f + distH * 0.10f) *
            learnedPowerFactor *
            powerScale *
            adaptiveOffset *
            jitterFactor

        val thetaDeg = (38f + elevH * 30f + learnedAngleBias).coerceIn(25f, 68f)
        val thetaRad = (thetaDeg * PI / 180.0).toFloat()

        val pullX = radiusPx * cos(thetaRad)
        val pullY = radiusPx * sin(thetaRad)

        val endX = (startX - pullX).coerceIn(1f, screenWidth - 1f)
        val endY = (startY + pullY).coerceIn(1f, screenHeight - 1f)
        val durationMs = (210L + ((radiusPx / screenHeight) * 280f).toLong()).coerceIn(210L, 380L)

        return SwipeVector(
            startX = startX,
            startY = startY,
            endX = endX,
            endY = endY,
            durationMs = durationMs,
            target = target,
            launchAngleRad = thetaRad,
            pullRadiusPx = radiusPx,
        )
    }

    private fun lerp(start: Float, stop: Float, fraction: Float): Float =
        start + (stop - start) * fraction
}
