package com.example

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import androidx.annotation.RequiresApi
import kotlin.math.max
import kotlin.math.min

data class ImpactObservation(
    val impactX: Float?,
    val impactY: Float?,
    val isExplosion: Boolean,
    val enemyDisappeared: Boolean,
)

object ImpactTracker {
    const val SCAN_X_MIN_RATIO = 0.25f
    const val SCAN_X_MAX_RATIO = 0.95f
    const val SCAN_Y_MIN_RATIO = 0.15f
    const val SCAN_Y_MAX_RATIO = 0.85f
    const val GRID_STEP_PX = 5

    private const val MIN_EXPLOSION_POINTS = 3
    private const val MIN_BOULDER_POINTS = 3
    private const val MAX_BOULDER_POINTS = 36
    private const val MAX_BOULDER_WIDTH_RATIO = 0.065f
    private const val MAX_BOULDER_HEIGHT_RATIO = 0.095f
    private const val TOWER_EXCLUSION_X_RATIO = 0.35f
    private const val TOWER_EXCLUSION_Y_RATIO = 0.35f

    private const val ENEMY_CHECK_RADIUS_X_RATIO = 0.045f
    private const val ENEMY_CHECK_RADIUS_Y_RATIO = 0.065f
    private const val ENEMY_PRESENT_MIN_DARK_POINTS = 3

    private data class ImpactCluster(
        var minX: Int,
        var maxX: Int,
        var minY: Int,
        var maxY: Int,
        var sumX: Long,
        var sumY: Long,
        var pointCount: Int,
    ) {
        val centerX: Float get() = sumX.toFloat() / pointCount
        val centerY: Float get() = sumY.toFloat() / pointCount
        val width: Int get() = maxX - minX
        val height: Int get() = maxY - minY

        fun addPoint(x: Int, y: Int) {
            minX = min(minX, x)
            maxX = max(maxX, x)
            minY = min(minY, y)
            maxY = max(maxY, y)
            sumX += x
            sumY += y
            pointCount++
        }

        fun isNear(x: Int, y: Int, radiusX: Int, radiusY: Int): Boolean =
            x >= (minX - radiusX) &&
                x <= (maxX + radiusX) &&
                y >= (minY - radiusY) &&
                y <= (maxY + radiusY)

        fun mergeWith(other: ImpactCluster) {
            minX = min(minX, other.minX)
            maxX = max(maxX, other.maxX)
            minY = min(minY, other.minY)
            maxY = max(maxY, other.maxY)
            sumX += other.sumX
            sumY += other.sumY
            pointCount += other.pointCount
        }

        fun overlapsExpanded(other: ImpactCluster, radiusX: Int, radiusY: Int): Boolean =
            minX <= (other.maxX + radiusX) &&
                maxX >= (other.minX - radiusX) &&
                minY <= (other.maxY + radiusY) &&
                maxY >= (other.minY - radiusY)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun trackFromScreenshot(
        screenshot: AccessibilityService.ScreenshotResult,
        targetNormX: Float?,
        targetNormY: Float?,
    ): ImpactObservation {
        val buffer = screenshot.hardwareBuffer
        var hardwareBitmap: Bitmap? = null
        var softwareBitmap: Bitmap? = null
        return try {
            hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
            if (hardwareBitmap == null) {
                ImpactObservation(null, null, isExplosion = false, enemyDisappeared = false)
            } else {
                softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                hardwareBitmap.recycle()
                hardwareBitmap = null
                if (softwareBitmap == null) {
                    ImpactObservation(null, null, isExplosion = false, enemyDisappeared = false)
                } else {
                    analyzeBitmap(softwareBitmap, targetNormX, targetNormY)
                }
            }
        } finally {
            hardwareBitmap?.let { if (!it.isRecycled) it.recycle() }
            softwareBitmap?.let { if (!it.isRecycled) it.recycle() }
            buffer.close()
        }
    }

    fun analyzeBitmap(
        bitmap: Bitmap,
        targetNormX: Float? = null,
        targetNormY: Float? = null,
    ): ImpactObservation {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) {
            return ImpactObservation(null, null, isExplosion = false, enemyDisappeared = false)
        }

        val scanLeft = (width * SCAN_X_MIN_RATIO).toInt().coerceIn(0, width - 1)
        val scanRight = (width * SCAN_X_MAX_RATIO).toInt().coerceIn(scanLeft + 1, width)
        val scanTop = (height * SCAN_Y_MIN_RATIO).toInt().coerceIn(0, height - 1)
        val scanBottom = (height * SCAN_Y_MAX_RATIO).toInt().coerceIn(scanTop + 1, height)

        val roiW = scanRight - scanLeft
        val roiH = scanBottom - scanTop
        val roiPixels = IntArray(roiW * roiH)
        bitmap.getPixels(roiPixels, 0, roiW, scanLeft, scanTop, roiW, roiH)

        val mergeRadiusX = max(18, (width * 0.020f).toInt())
        val mergeRadiusY = max(18, (height * 0.032f).toInt())

        val explosionClusters = mutableListOf<ImpactCluster>()
        val boulderClusters = mutableListOf<ImpactCluster>()

        val towerExcludeX = (width * TOWER_EXCLUSION_X_RATIO).toInt()
        val towerExcludeY = (height * TOWER_EXCLUSION_Y_RATIO).toInt()

        var localY = 0
        while (localY < roiH) {
            val rowOffset = localY * roiW
            val absY = scanTop + localY
            var localX = 0
            while (localX < roiW) {
                val absX = scanLeft + localX
                val pixel = roiPixels[rowOffset + localX]
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)

                if (isExplosionPixel(r, g, b)) {
                    addToCluster(explosionClusters, absX, absY, mergeRadiusX, mergeRadiusY)
                } else if (isGrayBoulderPixel(r, g, b) &&
                    !(absX < towerExcludeX && absY > towerExcludeY)
                ) {
                    addToCluster(boulderClusters, absX, absY, mergeRadiusX, mergeRadiusY)
                }
                localX += GRID_STEP_PX
            }
            localY += GRID_STEP_PX
        }

        consolidateClusters(explosionClusters, mergeRadiusX, mergeRadiusY)
        consolidateClusters(boulderClusters, mergeRadiusX, mergeRadiusY)

        val validExplosion = explosionClusters
            .filter { it.pointCount >= MIN_EXPLOSION_POINTS }
            .maxByOrNull { it.pointCount }

        val maxBoulderW = (width * MAX_BOULDER_WIDTH_RATIO).toInt().coerceAtLeast(24)
        val maxBoulderH = (height * MAX_BOULDER_HEIGHT_RATIO).toInt().coerceAtLeast(24)
        val validBoulder = boulderClusters
            .filter {
                it.pointCount in MIN_BOULDER_POINTS..MAX_BOULDER_POINTS &&
                    it.width <= maxBoulderW &&
                    it.height <= maxBoulderH
            }
            .maxByOrNull { it.centerX }

        val chosenImpact = validExplosion ?: validBoulder
        val impactX = chosenImpact?.let { (it.centerX / width).coerceIn(0f, 1f) }
        val impactY = chosenImpact?.let { (it.centerY / height).coerceIn(0f, 1f) }

        val enemyDisappeared = if (targetNormX != null && targetNormY != null) {
            isEnemyDisappearedAt(
                bitmap = bitmap,
                width = width,
                height = height,
                targetNormX = targetNormX,
                targetNormY = targetNormY,
            )
        } else {
            false
        }

        return ImpactObservation(
            impactX = impactX,
            impactY = impactY,
            isExplosion = validExplosion != null,
            enemyDisappeared = enemyDisappeared,
        )
    }

    internal fun isExplosionPixel(r: Int, g: Int, b: Int): Boolean =
        r > 200 && g in 80..195 && b < 75

    internal fun isGrayBoulderPixel(r: Int, g: Int, b: Int): Boolean {
        if (r !in 55..110 || g !in 55..110 || b !in 55..110) return false
        val maxChannel = max(r, max(g, b))
        val minChannel = min(r, min(g, b))
        return (maxChannel - minChannel) <= 22
    }

    private fun isEnemyDisappearedAt(
        bitmap: Bitmap,
        width: Int,
        height: Int,
        targetNormX: Float,
        targetNormY: Float,
    ): Boolean {
        val cx = (targetNormX * width).toInt()
        val cy = (targetNormY * height).toInt()
        val rx = (width * ENEMY_CHECK_RADIUS_X_RATIO).toInt().coerceAtLeast(16)
        val ry = (height * ENEMY_CHECK_RADIUS_Y_RATIO).toInt().coerceAtLeast(16)

        val left = (cx - rx).coerceIn(0, width - 1)
        val right = (cx + rx).coerceIn(left + 1, width)
        val top = (cy - ry).coerceIn(0, height - 1)
        val bottom = (cy + ry).coerceIn(top + 1, height)

        val boxW = right - left
        val boxH = bottom - top
        val pixels = IntArray(boxW * boxH)
        bitmap.getPixels(pixels, 0, boxW, left, top, boxW, boxH)

        var darkCount = 0
        var y = 0
        while (y < boxH) {
            val rowOffset = y * boxW
            var x = 0
            while (x < boxW) {
                val pixel = pixels[rowOffset + x]
                if (EnemyDetector.isDarkEnemyPixel(Color.red(pixel), Color.green(pixel), Color.blue(pixel))) {
                    darkCount++
                    if (darkCount >= ENEMY_PRESENT_MIN_DARK_POINTS) {
                        return false
                    }
                }
                x += 4
            }
            y += 4
        }
        return true
    }

    private fun addToCluster(
        clusters: MutableList<ImpactCluster>,
        x: Int,
        y: Int,
        radiusX: Int,
        radiusY: Int,
    ) {
        for (i in clusters.indices) {
            if (clusters[i].isNear(x, y, radiusX, radiusY)) {
                clusters[i].addPoint(x, y)
                return
            }
        }
        clusters.add(
            ImpactCluster(
                minX = x,
                maxX = x,
                minY = y,
                maxY = y,
                sumX = x.toLong(),
                sumY = y.toLong(),
                pointCount = 1,
            ),
        )
    }

    private fun consolidateClusters(
        clusters: MutableList<ImpactCluster>,
        radiusX: Int,
        radiusY: Int,
    ) {
        var i = 0
        while (i < clusters.size) {
            var mergedAny = false
            var j = i + 1
            while (j < clusters.size) {
                if (clusters[i].overlapsExpanded(clusters[j], radiusX, radiusY)) {
                    clusters[i].mergeWith(clusters[j])
                    clusters.removeAt(j)
                    mergedAny = true
                } else {
                    j++
                }
            }
            if (!mergedAny) i++
        }
    }
}
