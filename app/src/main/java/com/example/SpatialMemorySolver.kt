package com.example

import android.content.Context
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.random.Random

data class GridCell(
    var pullRadiusH: Float,
    var angleDeg: Float,
)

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

    private const val PREFS_NAME = "catapult_spatial_grid_prefs"
    private const val KEY_GRID_DATA = "grid_8x5_csv"

    private val grid: Array<Array<GridCell>> = Array(GRID_COLS) { col ->
        Array(GRID_ROWS) { row ->
            defaultCellFor(col, row)
        }
    }

    private fun defaultCellFor(col: Int, row: Int): GridCell {
        val normX = lerp(PLAYFIELD_X_MIN, PLAYFIELD_X_MAX, col / (GRID_COLS - 1).toFloat())
        val normY = lerp(PLAYFIELD_Y_MIN, PLAYFIELD_Y_MAX, row / (GRID_ROWS - 1).toFloat())
        val distFactor = ((normX - BallisticSolver.ANCHOR_X_RATIO) /
            (PLAYFIELD_X_MAX - BallisticSolver.ANCHOR_X_RATIO)).coerceIn(0f, 1f)
        val elevH = (BallisticSolver.GROUND_Y_RATIO - normY).coerceIn(-0.15f, 0.70f)

        val initPullRadiusH = (0.075f + distFactor * 0.135f).coerceIn(MIN_PULL_RADIUS_H, MAX_PULL_RADIUS_H)
        val initAngleDeg = (38f + elevH * 30f).coerceIn(MIN_ANGLE_DEG, MAX_ANGLE_DEG)
        return GridCell(pullRadiusH = initPullRadiusH, angleDeg = initAngleDeg)
    }

    @Synchronized
    fun cellAt(col: Int, row: Int): GridCell =
        grid[col.coerceIn(0, GRID_COLS - 1)][row.coerceIn(0, GRID_ROWS - 1)].copy()

    @Synchronized
    fun resetGrid(context: Context? = null) {
        for (c in 0 until GRID_COLS) {
            for (r in 0 until GRID_ROWS) {
                grid[c][r] = defaultCellFor(c, r)
            }
        }
        if (context != null) {
            saveGrid(context)
        }
    }

    @Synchronized
    fun loadGrid(context: Context) {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GRID_DATA, null) ?: return
        val tokens = raw.split(';')
        if (tokens.size != GRID_COLS * GRID_ROWS) return
        var idx = 0
        for (c in 0 until GRID_COLS) {
            for (r in 0 until GRID_ROWS) {
                val parts = tokens[idx++].split(',')
                if (parts.size == 2) {
                    val pullH = parts[0].toFloatOrNull()
                    val angle = parts[1].toFloatOrNull()
                    if (pullH != null && angle != null) {
                        grid[c][r] = GridCell(
                            pullRadiusH = pullH.coerceIn(MIN_PULL_RADIUS_H, MAX_PULL_RADIUS_H),
                            angleDeg = angle.coerceIn(MIN_ANGLE_DEG, MAX_ANGLE_DEG),
                        )
                    }
                }
            }
        }
    }

    @Synchronized
    fun saveGrid(context: Context) {
        val sb = StringBuilder(GRID_COLS * GRID_ROWS * 16)
        for (c in 0 until GRID_COLS) {
            for (r in 0 until GRID_ROWS) {
                if (c > 0 || r > 0) sb.append(';')
                val cell = grid[c][r]
                sb.append(cell.pullRadiusH).append(',').append(cell.angleDeg)
            }
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GRID_DATA, sb.toString())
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
        val pullRadiusH = lerp(topR, botR, fy)

        val topA = lerp(c00.angleDeg, c10.angleDeg, fx)
        val botA = lerp(c01.angleDeg, c11.angleDeg, fx)
        val angleDeg = lerp(topA, botA, fy)

        return GridCell(
            pullRadiusH = pullRadiusH.coerceIn(MIN_PULL_RADIUS_H, MAX_PULL_RADIUS_H),
            angleDeg = angleDeg.coerceIn(MIN_ANGLE_DEG, MAX_ANGLE_DEG),
        )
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
        val radiusPx = screenHeight * interpolated.pullRadiusH * userPowerScale * adaptiveOffset * jitterFactor
        val thetaRad = (interpolated.angleDeg * PI / 180.0).toFloat()

        val endX = (startX - radiusPx * cos(thetaRad)).coerceIn(1f, screenWidth - 1f)
        val endY = (startY + radiusPx * sin(thetaRad)).coerceIn(1f, screenHeight - 1f)
        val durationMs = (210L + ((radiusPx / screenHeight) * 280f).toLong()).coerceIn(210L, 380L)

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

    @Synchronized
    fun learnFromImpact(
        targetX: Float,
        targetY: Float,
        impactX: Float,
        impactY: Float,
        enemyDisappeared: Boolean,
        context: Context? = null,
    ) {
        if (!enemyDisappeared) {
            val (c0, r0, fx, fy) = gridCoordinates(targetX, targetY)
            val c1 = c0 + 1
            val r1 = r0 + 1

            val errX = targetX - impactX
            val errY = targetY - impactY

            val pullDelta = (errX * 0.14f).coerceIn(-0.040f, 0.040f)
            val angleDelta = if (abs(errX) < 0.16f) {
                when {
                    impactY < targetY - 0.04f -> -3.0f
                    impactY > targetY + 0.04f -> 3.0f
                    else -> 0f
                }
            } else {
                0f
            }

            val weights = arrayOf(
                Triple(c0, r0, (1f - fx) * (1f - fy)),
                Triple(c1, r0, fx * (1f - fy)),
                Triple(c0, r1, (1f - fx) * fy),
                Triple(c1, r1, fx * fy),
            )

            for ((col, row, weight) in weights) {
                if (weight <= 0f) continue
                val cell = grid[col][row]
                cell.pullRadiusH = (cell.pullRadiusH + pullDelta * weight)
                    .coerceIn(MIN_PULL_RADIUS_H, MAX_PULL_RADIUS_H)
                if (angleDelta != 0f) {
                    cell.angleDeg = (cell.angleDeg + angleDelta * weight)
                        .coerceIn(MIN_ANGLE_DEG, MAX_ANGLE_DEG)
                }
            }
        }

        if (context != null) {
            saveGrid(context)
        }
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
        return if (defaultSum > 0f) currentSum / defaultSum else 1.0f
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
