package com.example

import android.content.Context
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

data class GridCell(
    var pullRadiusH: Float,
    var angleDeg: Float,
    var anchorPullRadiusH: Float = pullRadiusH,
    var anchorAngleDeg: Float = angleDeg,
    var durationFactor: Float = 1.0f,
    var sampleCount: Int = 0,
    var hitCount: Int = 0,
    var missCount: Int = 0,
    var confidence: Float = 0.45f,
)

data class OnlineRegressionState(
    var pullBias: Float = 0f,
    var pullSlopeDist: Float = 0f,
    var pullSlopeElev: Float = 0f,
    var angleBias: Float = 0f,
    var angleSlopeDist: Float = 0f,
    var angleSlopeElev: Float = 0f,
)

data class LearningOutcomeStats(
    val totalShots: Int = 0,
    val confirmedHits: Int = 0,
    val confirmedMisses: Int = 0,
    val unknownShots: Int = 0,
    val lastOutcome: ShotOutcome = ShotOutcome.UNKNOWN,
    val lastCalibrationDelta: Float = 0f,
    val lastErrorSummary: String = "-",
) {
    val hitRatePercent: Float
        get() {
            val decided = confirmedHits + confirmedMisses
            return if (decided > 0) (confirmedHits * 100f) / decided else 0f
        }
}

/**
 * Unified Ballistic + Online Learning Spatial Calibration Engine.
 * Combines:
 *  - Localized 8x5 bilinear spatial memory (short-term + long-term anchored cells)
 *  - Continuous online linear residual regression (dist, elev -> Δpull, Δangle)
 *  - Confidence-weighted bounded updates strictly gated against UNKNOWN / low-confidence data
 *  - Short-term experience history & SharedPreferences persistence
 */
object SpatialMemorySolver {
    const val GRID_COLS = 8
    const val GRID_ROWS = 5

    const val PLAYFIELD_X_MIN = 0.40f
    const val PLAYFIELD_X_MAX = 0.93f
    const val PLAYFIELD_Y_MIN = 0.22f
    const val PLAYFIELD_Y_MAX = 0.84f

    const val MIN_PULL_RADIUS_H = 0.035f
    const val MAX_PULL_RADIUS_H = 0.360f
    const val MIN_ANGLE_DEG = 25f
    const val MAX_ANGLE_DEG = 68f
    const val MIN_RELIABLE_LEARNING_CONFIDENCE = 0.50f
    private const val MAX_EXPERIENCE_HISTORY = 24

    private const val PREFS_NAME = "catapult_spatial_grid_prefs"
    private const val KEY_GRID_DATA = "grid_8x5_csv"
    private const val KEY_GRID_META = "grid_8x5_meta_csv"
    private const val KEY_REGRESSION = "online_regression_csv"
    private const val KEY_STATS = "learning_stats_csv"

    private val grid: Array<Array<GridCell>> = Array(GRID_COLS) { col ->
        Array(GRID_ROWS) { row ->
            defaultCellFor(col, row)
        }
    }

    private var regression = OnlineRegressionState()
    private var stats = LearningOutcomeStats()
    private val recentExperiences = ArrayDeque<ShotRecord>(MAX_EXPERIENCE_HISTORY)

    private fun defaultCellFor(col: Int, row: Int): GridCell {
        val normX = lerp(PLAYFIELD_X_MIN, PLAYFIELD_X_MAX, col / (GRID_COLS - 1).toFloat())
        val normY = lerp(PLAYFIELD_Y_MIN, PLAYFIELD_Y_MAX, row / (GRID_ROWS - 1).toFloat())
        val distFactor = ((normX - BallisticSolver.ANCHOR_X_RATIO) /
            (PLAYFIELD_X_MAX - BallisticSolver.ANCHOR_X_RATIO)).coerceIn(0f, 1f)
        val elevH = (BallisticSolver.GROUND_Y_RATIO - normY).coerceIn(-0.15f, 0.70f)

        val initPullRadiusH = (0.075f + distFactor * 0.135f).coerceIn(MIN_PULL_RADIUS_H, MAX_PULL_RADIUS_H)
        val initAngleDeg = (38f + elevH * 30f).coerceIn(MIN_ANGLE_DEG, MAX_ANGLE_DEG)
        return GridCell(
            pullRadiusH = initPullRadiusH,
            angleDeg = initAngleDeg,
            anchorPullRadiusH = initPullRadiusH,
            anchorAngleDeg = initAngleDeg,
        )
    }

    @Synchronized
    fun cellAt(col: Int, row: Int): GridCell =
        grid[col.coerceIn(0, GRID_COLS - 1)][row.coerceIn(0, GRID_ROWS - 1)].copy()

    @Synchronized
    fun currentStats(): LearningOutcomeStats = stats

    @Synchronized
    fun recentShotHistory(): List<ShotRecord> = recentExperiences.toList()

    @Synchronized
    fun regressionSnapshot(): OnlineRegressionState = regression.copy()

    @Synchronized
    fun resetGrid(context: Context? = null) {
        for (c in 0 until GRID_COLS) {
            for (r in 0 until GRID_ROWS) {
                grid[c][r] = defaultCellFor(c, r)
            }
        }
        regression = OnlineRegressionState()
        stats = LearningOutcomeStats()
        recentExperiences.clear()
        if (context != null) {
            saveGrid(context)
        }
    }

    @Synchronized
    fun loadGrid(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_GRID_DATA, null)
        if (raw != null) {
            val tokens = raw.split(';')
            if (tokens.size == GRID_COLS * GRID_ROWS) {
                var idx = 0
                for (c in 0 until GRID_COLS) {
                    for (r in 0 until GRID_ROWS) {
                        val parts = tokens[idx++].split(',')
                        if (parts.size >= 2) {
                            val pullH = parts[0].toFloatOrNull()
                            val angle = parts[1].toFloatOrNull()
                            if (pullH != null && angle != null) {
                                grid[c][r].pullRadiusH = pullH.coerceIn(MIN_PULL_RADIUS_H, MAX_PULL_RADIUS_H)
                                grid[c][r].angleDeg = angle.coerceIn(MIN_ANGLE_DEG, MAX_ANGLE_DEG)
                                grid[c][r].anchorPullRadiusH = parts.getOrNull(2)?.toFloatOrNull()
                                    ?.coerceIn(MIN_PULL_RADIUS_H, MAX_PULL_RADIUS_H) ?: grid[c][r].pullRadiusH
                                grid[c][r].anchorAngleDeg = parts.getOrNull(3)?.toFloatOrNull()
                                    ?.coerceIn(MIN_ANGLE_DEG, MAX_ANGLE_DEG) ?: grid[c][r].angleDeg
                            }
                        }
                    }
                }
            }
        }

        val metaRaw = prefs.getString(KEY_GRID_META, null)
        if (metaRaw != null) {
            val metaTokens = metaRaw.split(';')
            if (metaTokens.size == GRID_COLS * GRID_ROWS) {
                var idx = 0
                for (c in 0 until GRID_COLS) {
                    for (r in 0 until GRID_ROWS) {
                        val parts = metaTokens[idx++].split(',')
                        if (parts.size >= 4) {
                            grid[c][r].sampleCount = parts[0].toIntOrNull()?.coerceAtLeast(0) ?: 0
                            grid[c][r].hitCount = parts[1].toIntOrNull()?.coerceAtLeast(0) ?: 0
                            grid[c][r].missCount = parts[2].toIntOrNull()?.coerceAtLeast(0) ?: 0
                            grid[c][r].confidence = parts[3].toFloatOrNull()?.coerceIn(0.25f, 0.99f) ?: 0.45f
                            grid[c][r].durationFactor = parts.getOrNull(4)?.toFloatOrNull()?.coerceIn(0.85f, 1.20f) ?: 1.0f
                        }
                    }
                }
            }
        }

        val regRaw = prefs.getString(KEY_REGRESSION, null)
        if (regRaw != null) {
            val p = regRaw.split(',')
            if (p.size == 6) {
                regression = OnlineRegressionState(
                    pullBias = p[0].toFloatOrNull()?.coerceIn(-0.06f, 0.06f) ?: 0f,
                    pullSlopeDist = p[1].toFloatOrNull()?.coerceIn(-0.05f, 0.05f) ?: 0f,
                    pullSlopeElev = p[2].toFloatOrNull()?.coerceIn(-0.04f, 0.04f) ?: 0f,
                    angleBias = p[3].toFloatOrNull()?.coerceIn(-10f, 10f) ?: 0f,
                    angleSlopeDist = p[4].toFloatOrNull()?.coerceIn(-8f, 8f) ?: 0f,
                    angleSlopeElev = p[5].toFloatOrNull()?.coerceIn(-8f, 8f) ?: 0f,
                )
            }
        }

        val statsRaw = prefs.getString(KEY_STATS, null)
        if (statsRaw != null) {
            val p = statsRaw.split(',')
            if (p.size >= 4) {
                stats = LearningOutcomeStats(
                    totalShots = p[0].toIntOrNull()?.coerceAtLeast(0) ?: 0,
                    confirmedHits = p[1].toIntOrNull()?.coerceAtLeast(0) ?: 0,
                    confirmedMisses = p[2].toIntOrNull()?.coerceAtLeast(0) ?: 0,
                    unknownShots = p[3].toIntOrNull()?.coerceAtLeast(0) ?: 0,
                    lastOutcome = p.getOrNull(4)?.let { name ->
                        ShotOutcome.entries.firstOrNull { it.name == name }
                    } ?: ShotOutcome.UNKNOWN,
                )
            }
        }
    }

    @Synchronized
    fun saveGrid(context: Context) {
        val sbGrid = StringBuilder(GRID_COLS * GRID_ROWS * 24)
        val sbMeta = StringBuilder(GRID_COLS * GRID_ROWS * 20)
        for (c in 0 until GRID_COLS) {
            for (r in 0 until GRID_ROWS) {
                if (c > 0 || r > 0) {
                    sbGrid.append(';')
                    sbMeta.append(';')
                }
                val cell = grid[c][r]
                sbGrid.append(cell.pullRadiusH).append(',')
                    .append(cell.angleDeg).append(',')
                    .append(cell.anchorPullRadiusH).append(',')
                    .append(cell.anchorAngleDeg)

                sbMeta.append(cell.sampleCount).append(',')
                    .append(cell.hitCount).append(',')
                    .append(cell.missCount).append(',')
                    .append(cell.confidence).append(',')
                    .append(cell.durationFactor)
            }
        }

        val regStr = listOf(
            regression.pullBias,
            regression.pullSlopeDist,
            regression.pullSlopeElev,
            regression.angleBias,
            regression.angleSlopeDist,
            regression.angleSlopeElev,
        ).joinToString(",")

        val statsStr = "${stats.totalShots},${stats.confirmedHits},${stats.confirmedMisses}," +
            "${stats.unknownShots},${stats.lastOutcome.name}"

        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GRID_DATA, sbGrid.toString())
            .putString(KEY_GRID_META, sbMeta.toString())
            .putString(KEY_REGRESSION, regStr)
            .putString(KEY_STATS, statsStr)
            .apply()
    }

    @Synchronized
    fun interpolate(targetNormX: Float, targetNormY: Float): GridCell {
        val (c0, r0, fx, fy) = gridCoordinates(targetNormX, targetNormY)
        val c1 = c0 + 1
        val r1 = r0 + 1

        val c00 = grid[c0][r0]
        val c10 = grid[c1][r0]
        val c01 = grid[c0][r1]
        val c11 = grid[c1][r1]

        val topR = lerp(c00.pullRadiusH, c10.pullRadiusH, fx)
        val botR = lerp(c01.pullRadiusH, c11.pullRadiusH, fx)
        val basePullRadiusH = lerp(topR, botR, fy)

        val topA = lerp(c00.angleDeg, c10.angleDeg, fx)
        val botA = lerp(c01.angleDeg, c11.angleDeg, fx)
        val baseAngleDeg = lerp(topA, botA, fy)

        val topConf = lerp(c00.confidence, c10.confidence, fx)
        val botConf = lerp(c01.confidence, c11.confidence, fx)
        val cellConf = lerp(topConf, botConf, fy)

        val topDur = lerp(c00.durationFactor, c10.durationFactor, fx)
        val botDur = lerp(c01.durationFactor, c11.durationFactor, fx)
        val durFactor = lerp(topDur, botDur, fy)

        // Blend localized spatial cell with continuous online linear residual regression
        val (distFeat, elevFeat) = normalizedFeatures(targetNormX, targetNormY)
        val regPullDelta = regression.pullBias +
            regression.pullSlopeDist * distFeat +
            regression.pullSlopeElev * elevFeat
        val regAngleDelta = regression.angleBias +
            regression.angleSlopeDist * distFeat +
            regression.angleSlopeElev * elevFeat

        // Regression weight decreases once local cell has high direct experience
        val regWeight = (1.0f - (cellConf - 0.45f).coerceIn(0f, 0.55f)).coerceIn(0.35f, 1.0f)

        return GridCell(
            pullRadiusH = (basePullRadiusH + regPullDelta * regWeight)
                .coerceIn(MIN_PULL_RADIUS_H, MAX_PULL_RADIUS_H),
            angleDeg = (baseAngleDeg + regAngleDelta * regWeight)
                .coerceIn(MIN_ANGLE_DEG, MAX_ANGLE_DEG),
            durationFactor = durFactor.coerceIn(0.85f, 1.20f),
            confidence = cellConf.coerceIn(0.25f, 0.99f),
        )
    }

    @Synchronized
    fun estimateCellConfidence(targetNormX: Float, targetNormY: Float): Float =
        interpolate(targetNormX, targetNormY).confidence

    @Synchronized
    fun estimateTimeOfFlightSec(targetNormX: Float, targetNormY: Float): Float {
        val distX = (targetNormX - BallisticSolver.ANCHOR_X_RATIO).coerceAtLeast(0.05f)
        val cell = interpolate(targetNormX, targetNormY)
        val arcFactor = 1f + sin(cell.angleDeg * PI.toFloat() / 180f) * 0.35f
        return (0.28f + distX * 0.92f * arcFactor).coerceIn(0.35f, 1.15f)
    }

    @Synchronized
    fun solveFromTarget(
        screenWidth: Float,
        screenHeight: Float,
        targetNormX: Float,
        targetNormY: Float,
        powerPercent: Int = BallisticSolver.DEFAULT_POWER_PERCENT,
        adaptiveOffset: Float = 1.0f,
        random: Random = Random.Default,
    ): SwipeVector {
        val (startX, startY) = BallisticSolver.anchorPoint(screenWidth, screenHeight)
        val clampedX = targetNormX.coerceIn(PLAYFIELD_X_MIN, PLAYFIELD_X_MAX)
        val clampedY = targetNormY.coerceIn(PLAYFIELD_Y_MIN, PLAYFIELD_Y_MAX)

        val interpolated = interpolate(clampedX, clampedY)
        val userPowerScale = powerPercent.coerceIn(
            BallisticSolver.MIN_POWER_PERCENT,
            BallisticSolver.MAX_POWER_PERCENT,
        ) / 100f
        val jitterFactor = 1f + (random.nextFloat() * 2f - 1f) * BallisticSolver.JITTER_AMPLITUDE

        // Isotropic polar radius scaled strictly by screenHeight (H), never screenWidth (W)
        val radiusPx = screenHeight *
            interpolated.pullRadiusH *
            userPowerScale *
            adaptiveOffset *
            jitterFactor

        val thetaRad = (interpolated.angleDeg * PI / 180.0).toFloat()
        val endX = (startX - radiusPx * cos(thetaRad)).coerceIn(1f, screenWidth - 1f)
        val endY = (startY + radiusPx * sin(thetaRad)).coerceIn(1f, screenHeight - 1f)
        val durationMs = ((210L + ((radiusPx / screenHeight) * 280f).toLong()) * interpolated.durationFactor)
            .toLong()
            .coerceIn(210L, 390L)

        return SwipeVector(
            startX = startX,
            startY = startY,
            endX = endX,
            endY = endY,
            durationMs = durationMs,
            target = TargetPoint(
                x = clampedX * screenWidth,
                y = clampedY * screenHeight,
                isAirTarget = clampedY < 0.65f,
            ),
            launchAngleRad = thetaRad,
            pullRadiusPx = radiusPx,
        )
    }

    /**
     * Backward-compatible calibration hook used by legacy callers/tests.
     */
    @Synchronized
    fun learnFromImpact(
        targetX: Float,
        targetY: Float,
        impactX: Float,
        impactY: Float,
        enemyDisappeared: Boolean,
        context: Context? = null,
    ) {
        val outcome = when {
            enemyDisappeared -> ShotOutcome.HIT
            impactX < targetX - 0.04f -> ShotOutcome.SHORT
            impactX > targetX + 0.04f -> ShotOutcome.OVERSHOOT
            impactY < targetY - 0.04f -> ShotOutcome.TOO_HIGH
            impactY > targetY + 0.04f -> ShotOutcome.TOO_LOW
            else -> ShotOutcome.HIT
        }
        val interp = interpolate(targetX, targetY)
        val record = ShotRecord(
            shotId = stats.totalShots + 1L,
            targetId = 0,
            targetNormX = targetX,
            targetNormY = targetY,
            predictedNormX = targetX,
            predictedNormY = targetY,
            pullRadiusH = interp.pullRadiusH,
            angleDeg = interp.angleDeg,
            gestureDurationMs = 260L,
            powerPercent = 100,
            trajectoryPoints = emptyList(),
            impactX = impactX,
            impactY = impactY,
            closestApproachX = impactX,
            closestApproachY = impactY,
            closestApproachDist = abs(targetX - impactX),
            explosionDetected = true,
            explosionX = impactX,
            explosionY = impactY,
            outcome = outcome,
            outcomeConfidence = 0.85f,
            timestampMs = System.currentTimeMillis(),
        )
        learnFromShotRecord(record, context)
    }

    /**
     * Online Reinforcement & Supervised Error-Driven Calibration update.
     * - Ignores UNKNOWN or low-confidence (< MIN_RELIABLE_LEARNING_CONFIDENCE) outcomes.
     * - Uses localized bilinear spatial updates (isolated per playfield region).
     * - Updates online linear residual regression across features (dist, elev).
     * - Maintains short-term experience replay and long-term anchored memory.
     */
    @Synchronized
    fun learnFromShotRecord(
        record: ShotRecord,
        context: Context? = null,
    ): Float {
        if (recentExperiences.size >= MAX_EXPERIENCE_HISTORY) {
            recentExperiences.removeFirst()
        }
        recentExperiences.addLast(record)

        // Reject UNKNOWN or unreliable observations completely — never corrupt model!
        if (record.outcome == ShotOutcome.UNKNOWN ||
            record.outcomeConfidence < MIN_RELIABLE_LEARNING_CONFIDENCE
        ) {
            stats = stats.copy(
                totalShots = stats.totalShots + 1,
                unknownShots = stats.unknownShots + 1,
                lastOutcome = ShotOutcome.UNKNOWN,
                lastCalibrationDelta = 0f,
                lastErrorSummary = "UNK(conf=${(record.outcomeConfidence * 100).toInt()}%)",
            )
            if (context != null) saveGrid(context)
            return 0f
        }

        val targetX = record.predictedNormX.coerceIn(PLAYFIELD_X_MIN, PLAYFIELD_X_MAX)
        val targetY = record.predictedNormY.coerceIn(PLAYFIELD_Y_MIN, PLAYFIELD_Y_MAX)
        val (c0, r0, fx, fy) = gridCoordinates(targetX, targetY)
        val c1 = c0 + 1
        val r1 = r0 + 1

        val weights = arrayOf(
            Triple(c0, r0, (1f - fx) * (1f - fy)),
            Triple(c1, r0, fx * (1f - fy)),
            Triple(c0, r1, (1f - fx) * fy),
            Triple(c1, r1, fx * fy),
        )

        if (record.outcome == ShotOutcome.HIT) {
            for ((col, row, w) in weights) {
                if (w <= 0f) continue
                val cell = grid[col][row]
                cell.sampleCount++
                cell.hitCount++
                cell.confidence = (cell.confidence + 0.08f * w * record.outcomeConfidence).coerceIn(0.25f, 0.99f)
                // Consolidate long-term anchor toward proven hit parameters
                cell.anchorPullRadiusH = lerp(cell.anchorPullRadiusH, cell.pullRadiusH, 0.22f * w)
                cell.anchorAngleDeg = lerp(cell.anchorAngleDeg, cell.angleDeg, 0.22f * w)
            }
            stats = stats.copy(
                totalShots = stats.totalShots + 1,
                confirmedHits = stats.confirmedHits + 1,
                lastOutcome = ShotOutcome.HIT,
                lastCalibrationDelta = 0f,
                lastErrorSummary = "HIT(d=${String.format(java.util.Locale.US, "%.2f", record.closestApproachDist)})",
            )
            if (context != null) saveGrid(context)
            return 0f
        }

        // Measured impact or closest-approach point
        val measuredX = record.impactX ?: record.closestApproachX
        val measuredY = record.impactY ?: record.closestApproachY
        if (measuredX == null || measuredY == null) {
            stats = stats.copy(
                totalShots = stats.totalShots + 1,
                unknownShots = stats.unknownShots + 1,
                lastOutcome = ShotOutcome.UNKNOWN,
                lastCalibrationDelta = 0f,
                lastErrorSummary = "NO_PT",
            )
            if (context != null) saveGrid(context)
            return 0f
        }

        val errX = targetX - measuredX
        val errY = targetY - measuredY

        val basePullSignal = when (record.outcome) {
            ShotOutcome.SHORT -> max(0.03f, errX)
            ShotOutcome.OVERSHOOT -> min(-0.03f, errX)
            ShotOutcome.TOO_HIGH, ShotOutcome.TOO_LOW -> errX * 0.55f
            ShotOutcome.HIT, ShotOutcome.UNKNOWN -> errX
        }
        val rawPullDelta = (basePullSignal * 0.16f * record.outcomeConfidence).coerceIn(-0.042f, 0.042f)

        val rawAngleDelta = when (record.outcome) {
            ShotOutcome.TOO_HIGH -> (-2.8f * record.outcomeConfidence).coerceIn(-4.0f, 0f)
            ShotOutcome.TOO_LOW -> (2.8f * record.outcomeConfidence).coerceIn(0f, 4.0f)
            else -> if (abs(errX) < 0.16f) {
                when {
                    measuredY < targetY - 0.04f -> -2.4f * record.outcomeConfidence
                    measuredY > targetY + 0.04f -> 2.4f * record.outcomeConfidence
                    else -> 0f
                }
            } else {
                0f
            }
        }

        var appliedPullDeltaSum = 0f
        for ((col, row, w) in weights) {
            if (w <= 0f) continue
            val cell = grid[col][row]
            cell.sampleCount++
            cell.missCount++
            cell.confidence = (cell.confidence - 0.03f * w).coerceIn(0.25f, 0.99f)

            // Stability dampening: mature cells with prior hits adapt smoothly without oscillation
            val adaptiveRate = (1.0f / (1.0f + cell.hitCount * 0.12f)).coerceIn(0.45f, 1.0f)
            val stepPull = rawPullDelta * w * adaptiveRate
            val stepAngle = rawAngleDelta * w * adaptiveRate

            // Soft L2 elastic pull back toward long-term anchor avoids runaway drift
            val anchorDiff = cell.anchorPullRadiusH - cell.pullRadiusH
            cell.pullRadiusH = (cell.pullRadiusH + stepPull + anchorDiff * 0.03f)
                .coerceIn(MIN_PULL_RADIUS_H, MAX_PULL_RADIUS_H)
            if (stepAngle != 0f) {
                cell.angleDeg = (cell.angleDeg + stepAngle).coerceIn(MIN_ANGLE_DEG, MAX_ANGLE_DEG)
            }
            appliedPullDeltaSum += stepPull
        }

        // Update online linear residual regression with gentle bounded SGD
        val (distFeat, elevFeat) = normalizedFeatures(targetX, targetY)
        val regLr = 0.22f * record.outcomeConfidence
        val pullErrStep = (rawPullDelta * regLr).coerceIn(-0.012f, 0.012f)
        regression.pullBias = (regression.pullBias * 0.97f + pullErrStep).coerceIn(-0.06f, 0.06f)
        regression.pullSlopeDist = (regression.pullSlopeDist * 0.97f + pullErrStep * distFeat).coerceIn(-0.05f, 0.05f)
        regression.pullSlopeElev = (regression.pullSlopeElev * 0.97f + pullErrStep * elevFeat).coerceIn(-0.04f, 0.04f)

        if (rawAngleDelta != 0f) {
            val angleStep = (rawAngleDelta * regLr).coerceIn(-1.2f, 1.2f)
            regression.angleBias = (regression.angleBias * 0.97f + angleStep).coerceIn(-10f, 10f)
            regression.angleSlopeDist = (regression.angleSlopeDist * 0.97f + angleStep * distFeat).coerceIn(-8f, 8f)
            regression.angleSlopeElev = (regression.angleSlopeElev * 0.97f + angleStep * elevFeat).coerceIn(-8f, 8f)
        }

        val errDesc = "${record.outcome.shortLabel}(dx=${String.format(java.util.Locale.US, "%+.2f", errX)})"
        stats = stats.copy(
            totalShots = stats.totalShots + 1,
            confirmedMisses = stats.confirmedMisses + 1,
            lastOutcome = record.outcome,
            lastCalibrationDelta = appliedPullDeltaSum,
            lastErrorSummary = errDesc,
        )

        if (context != null) {
            saveGrid(context)
        }
        return appliedPullDeltaSum
    }

    @Synchronized
    fun calibrationSummaryFactor(): Float {
        var currentSum = 0f
        var defaultSum = 0f
        for (c in 0 until GRID_COLS) {
            for (r in 0 until GRID_ROWS) {
                currentSum += grid[c][r].pullRadiusH
                defaultSum += defaultCellFor(c, r).pullRadiusH
            }
        }
        val baseRatio = if (defaultSum > 0f) currentSum / defaultSum else 1.0f
        return (baseRatio + regression.pullBias * 2f).coerceIn(0.40f, 2.20f)
    }

    private fun normalizedFeatures(normX: Float, normY: Float): Pair<Float, Float> {
        val dist = ((normX - PLAYFIELD_X_MIN) / (PLAYFIELD_X_MAX - PLAYFIELD_X_MIN) * 2f - 1f).coerceIn(-1f, 1f)
        val elev = ((PLAYFIELD_Y_MAX - normY) / (PLAYFIELD_Y_MAX - PLAYFIELD_Y_MIN) * 2f - 1f).coerceIn(-1f, 1f)
        return dist to elev
    }

    private data class GridCoord(val c0: Int, val r0: Int, val fx: Float, val fy: Float)

    private fun gridCoordinates(normX: Float, normY: Float): GridCoord {
        val clampedX = normX.coerceIn(PLAYFIELD_X_MIN, PLAYFIELD_X_MAX)
        val clampedY = normY.coerceIn(PLAYFIELD_Y_MIN, PLAYFIELD_Y_MAX)

        val gx = ((clampedX - PLAYFIELD_X_MIN) / (PLAYFIELD_X_MAX - PLAYFIELD_X_MIN)) * (GRID_COLS - 1)
        val gy = ((clampedY - PLAYFIELD_Y_MIN) / (PLAYFIELD_Y_MAX - PLAYFIELD_Y_MIN)) * (GRID_ROWS - 1)

        val c0 = floor(gx).toInt().coerceIn(0, GRID_COLS - 2)
        val r0 = floor(gy).toInt().coerceIn(0, GRID_ROWS - 2)
        val fx = (gx - c0).coerceIn(0f, 1f)
        val fy = (gy - r0).coerceIn(0f, 1f)
        return GridCoord(c0, r0, fx, fy)
    }

    private fun lerp(start: Float, stop: Float, fraction: Float): Float =
        start + (stop - start) * fraction
}
