package com.example

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import androidx.annotation.RequiresApi
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class TargetCandidate(
    val normX: Float,
    val normY: Float,
    val isAirPlatform: Boolean,
    val hasPairedCart: Boolean,
    val threatScore: Float,
    val pointCount: Int,
)

data class DetectionResult(
    val targets: List<TargetCandidate>,
    val enemyCount: Int,
    val towerHealthRatio: Float,
)

object EnemyDetector {
    const val SCAN_X_MIN_RATIO = 0.40f
    const val SCAN_X_MAX_RATIO = 0.92f
    const val SCAN_Y_MIN_RATIO = 0.26f
    const val SCAN_Y_MAX_RATIO = 0.84f
    const val GRID_STEP_PX = 6

    const val HUD_HEALTH_X_MIN_RATIO = 0.34f
    const val HUD_HEALTH_X_MAX_RATIO = 0.42f
    const val HUD_HEALTH_Y_MIN_RATIO = 0.08f
    const val HUD_HEALTH_Y_MAX_RATIO = 0.10f

    private const val AIR_PLATFORM_THRESHOLD_Y = 0.65f
    private const val MIN_DARK_CLUSTER_POINTS = 4
    private const val MIN_CART_CLUSTER_POINTS = 3
    private const val PORTAL_CYAN_THRESHOLD_COUNT = 3

    private data class ClusterBox(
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

        fun mergeWith(other: ClusterBox) {
            minX = min(minX, other.minX)
            maxX = max(maxX, other.maxX)
            minY = min(minY, other.minY)
            maxY = max(maxY, other.maxY)
            sumX += other.sumX
            sumY += other.sumY
            pointCount += other.pointCount
        }

        fun isNear(x: Int, y: Int, radiusX: Int, radiusY: Int): Boolean =
            x >= (minX - radiusX) &&
                x <= (maxX + radiusX) &&
                y >= (minY - radiusY) &&
                y <= (maxY + radiusY)

        fun overlapsExpanded(other: ClusterBox, radiusX: Int, radiusY: Int): Boolean =
            minX <= (other.maxX + radiusX) &&
                maxX >= (other.minX - radiusX) &&
                minY <= (other.maxY + radiusY) &&
                maxY >= (other.minY - radiusY)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun detectFromScreenshot(screenshot: AccessibilityService.ScreenshotResult): DetectionResult {
        val buffer = screenshot.hardwareBuffer
        var hardwareBitmap: Bitmap? = null
        var softwareBitmap: Bitmap? = null
        return try {
            hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
            if (hardwareBitmap == null) {
                DetectionResult(targets = emptyList(), enemyCount = 0, towerHealthRatio = 1.0f)
            } else {
                softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                hardwareBitmap.recycle()
                hardwareBitmap = null
                if (softwareBitmap == null) {
                    DetectionResult(targets = emptyList(), enemyCount = 0, towerHealthRatio = 1.0f)
                } else {
                    analyzeBitmap(softwareBitmap)
                }
            }
        } finally {
            hardwareBitmap?.let { if (!it.isRecycled) it.recycle() }
            softwareBitmap?.let { if (!it.isRecycled) it.recycle() }
            buffer.close()
        }
    }

    fun analyzeBitmap(bitmap: Bitmap): DetectionResult {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) {
            return DetectionResult(targets = emptyList(), enemyCount = 0, towerHealthRatio = 1.0f)
        }

        val scanLeft = (width * SCAN_X_MIN_RATIO).toInt().coerceIn(0, width - 1)
        val scanRight = (width * SCAN_X_MAX_RATIO).toInt().coerceIn(scanLeft + 1, width)
        val scanTop = (height * SCAN_Y_MIN_RATIO).toInt().coerceIn(0, height - 1)
        val scanBottom = (height * SCAN_Y_MAX_RATIO).toInt().coerceIn(scanTop + 1, height)

        val roiW = scanRight - scanLeft
        val roiH = scanBottom - scanTop
        val roiPixels = IntArray(roiW * roiH)
        bitmap.getPixels(roiPixels, 0, roiW, scanLeft, scanTop, roiW, roiH)

        val mergeRadiusX = max(20, (width * 0.022f).toInt())
        val mergeRadiusY = max(20, (height * 0.038f).toInt())

        val darkClusters = mutableListOf<ClusterBox>()
        val cartClusters = mutableListOf<ClusterBox>()

        var localY = 0
        while (localY < roiH) {
            val rowOffset = localY * roiW
            val absY = scanTop + localY
            var localX = 0
            while (localX < roiW) {
                val pixel = roiPixels[rowOffset + localX]
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)

                if (isDarkEnemyPixel(r, g, b)) {
                    addToCluster(darkClusters, scanLeft + localX, absY, mergeRadiusX, mergeRadiusY)
                } else if (isWarmBrownCartPixel(r, g, b)) {
                    addToCluster(cartClusters, scanLeft + localX, absY, mergeRadiusX, mergeRadiusY)
                }
                localX += GRID_STEP_PX
            }
            localY += GRID_STEP_PX
        }

        consolidateClusters(darkClusters, mergeRadiusX, mergeRadiusY)
        consolidateClusters(cartClusters, mergeRadiusX, mergeRadiusY)

        val minFootprintPx = max(GRID_STEP_PX, (min(width, height) * 0.012f).toInt())

        val validCarts = cartClusters.filter {
            it.pointCount >= MIN_CART_CLUSTER_POINTS &&
                (it.width >= minFootprintPx || it.height >= minFootprintPx)
        }

        val validDark = darkClusters.filter { cluster ->
            val bigEnough = cluster.pointCount >= MIN_DARK_CLUSTER_POINTS &&
                (cluster.width >= minFootprintPx || cluster.height >= minFootprintPx)
            bigEnough && !hasPortalCyanRing(
                roiPixels = roiPixels,
                roiLeft = scanLeft,
                roiTop = scanTop,
                roiW = roiW,
                roiH = roiH,
                cluster = cluster,
                ringMarginX = max(16, (width * 0.016f).toInt()),
                ringMarginY = max(16, (height * 0.026f).toInt()),
            )
        }

        val candidates = buildRankedCandidates(
            darkClusters = validDark,
            cartClusters = validCarts,
            width = width,
            height = height,
        )

        val towerHealthRatio = estimateTowerHealthRatio(bitmap, width, height)

        return DetectionResult(
            targets = candidates,
            enemyCount = candidates.size,
            towerHealthRatio = towerHealthRatio,
        )
    }

    internal fun isDarkEnemyPixel(r: Int, g: Int, b: Int): Boolean =
        r < 50 && g < 50 && b < 50

    internal fun isWarmBrownCartPixel(r: Int, g: Int, b: Int): Boolean =
        r > 95 && g in 55..135 && b < 65 && (r - b) > 40

    internal fun isPortalCyanPixel(r: Int, g: Int, b: Int): Boolean =
        b > 165 && g > 125 && r < 90

    internal fun isHudRedHealthPixel(r: Int, g: Int, b: Int): Boolean =
        r > 150 && g < 85 && b < 85 && (r - g) > 70

    private fun addToCluster(
        clusters: MutableList<ClusterBox>,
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
            ClusterBox(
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
        clusters: MutableList<ClusterBox>,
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

    private fun hasPortalCyanRing(
        roiPixels: IntArray,
        roiLeft: Int,
        roiTop: Int,
        roiW: Int,
        roiH: Int,
        cluster: ClusterBox,
        ringMarginX: Int,
        ringMarginY: Int,
    ): Boolean {
        val outerMinX = (cluster.minX - ringMarginX - roiLeft).coerceIn(0, roiW - 1)
        val outerMaxX = (cluster.maxX + ringMarginX - roiLeft).coerceIn(0, roiW - 1)
        val outerMinY = (cluster.minY - ringMarginY - roiTop).coerceIn(0, roiH - 1)
        val outerMaxY = (cluster.maxY + ringMarginY - roiTop).coerceIn(0, roiH - 1)

        val coreMinX = cluster.minX - roiLeft
        val coreMaxX = cluster.maxX - roiLeft
        val coreMinY = cluster.minY - roiTop
        val coreMaxY = cluster.maxY - roiTop

        var cyanCount = 0
        val step = max(3, GRID_STEP_PX / 2)
        var y = outerMinY
        while (y <= outerMaxY) {
            val rowOffset = y * roiW
            var x = outerMinX
            while (x <= outerMaxX) {
                val insideCore = x in coreMinX..coreMaxX && y in coreMinY..coreMaxY
                if (!insideCore) {
                    val pixel = roiPixels[rowOffset + x]
                    if (isPortalCyanPixel(Color.red(pixel), Color.green(pixel), Color.blue(pixel))) {
                        cyanCount++
                        if (cyanCount >= PORTAL_CYAN_THRESHOLD_COUNT) {
                            return true
                        }
                    }
                }
                x += step
            }
            y += step
        }
        return false
    }

    private fun buildRankedCandidates(
        darkClusters: List<ClusterBox>,
        cartClusters: List<ClusterBox>,
        width: Int,
        height: Int,
    ): List<TargetCandidate> {
        val usedCartIndices = BooleanArray(cartClusters.size)
        val candidates = mutableListOf<TargetCandidate>()

        val pairMaxDx = width * 0.055f
        val pairMaxDyAbove = height * 0.035f
        val pairMaxDyBelow = height * 0.085f

        for (dark in darkClusters) {
            var pairedCartIdx = -1
            var bestDist = Float.MAX_VALUE

            for (cIdx in cartClusters.indices) {
                val cart = cartClusters[cIdx]
                val dx = abs(dark.centerX - cart.centerX)
                val dy = cart.centerY - dark.centerY
                if (dx <= pairMaxDx && dy >= -pairMaxDyAbove && dy <= pairMaxDyBelow) {
                    if (dx < bestDist) {
                        bestDist = dx
                        pairedCartIdx = cIdx
                    }
                }
            }

            val hasPairedCart = pairedCartIdx >= 0
            val aimX: Float
            val aimY: Float
            val totalPoints: Int

            if (hasPairedCart) {
                usedCartIndices[pairedCartIdx] = true
                val cart = cartClusters[pairedCartIdx]
                aimX = ((dark.centerX * 0.6f + cart.centerX * 0.4f) / width).coerceIn(0f, 1f)
                aimY = ((dark.centerY * 0.65f + cart.centerY * 0.35f) / height).coerceIn(0f, 1f)
                totalPoints = dark.pointCount + cart.pointCount
            } else {
                aimX = (dark.centerX / width).coerceIn(0f, 1f)
                aimY = (dark.centerY / height).coerceIn(0f, 1f)
                totalPoints = dark.pointCount
            }

            candidates.add(
                createCandidate(
                    normX = aimX,
                    normY = aimY,
                    hasPairedCart = hasPairedCart,
                    pointCount = totalPoints,
                ),
            )
        }

        for (cIdx in cartClusters.indices) {
            if (!usedCartIndices[cIdx]) {
                val cart = cartClusters[cIdx]
                candidates.add(
                    createCandidate(
                        normX = (cart.centerX / width).coerceIn(0f, 1f),
                        normY = (cart.centerY / height).coerceIn(0f, 1f),
                        hasPairedCart = false,
                        pointCount = cart.pointCount,
                    ),
                )
            }
        }

        return candidates.sortedByDescending { it.threatScore }
    }

    private fun createCandidate(
        normX: Float,
        normY: Float,
        hasPairedCart: Boolean,
        pointCount: Int,
    ): TargetCandidate {
        val isAirPlatform = normY < AIR_PLATFORM_THRESHOLD_Y
        val proximityBonus = (1.0f - normX).coerceIn(0f, 1f) * 350f
        val pairedCartBonus = if (hasPairedCart) 500f else 0f
        val platformBonus = if (isAirPlatform) 180f else 0f
        val densityBonus = min(pointCount, 40) * 2f

        return TargetCandidate(
            normX = normX,
            normY = normY,
            isAirPlatform = isAirPlatform,
            hasPairedCart = hasPairedCart,
            threatScore = pairedCartBonus + proximityBonus + platformBonus + densityBonus,
            pointCount = pointCount,
        )
    }

    private fun estimateTowerHealthRatio(bitmap: Bitmap, width: Int, height: Int): Float {
        val hudLeft = (width * HUD_HEALTH_X_MIN_RATIO).toInt().coerceIn(0, width - 1)
        val hudRight = (width * HUD_HEALTH_X_MAX_RATIO).toInt().coerceIn(hudLeft + 1, width)
        val hudTop = (height * HUD_HEALTH_Y_MIN_RATIO).toInt().coerceIn(0, height - 1)
        val hudBottom = (height * HUD_HEALTH_Y_MAX_RATIO).toInt().coerceIn(hudTop + 1, height)

        val hudW = hudRight - hudLeft
        val hudH = hudBottom - hudTop
        val hudPixels = IntArray(hudW * hudH)
        bitmap.getPixels(hudPixels, 0, hudW, hudLeft, hudTop, hudW, hudH)

        var totalCols = 0
        var redCols = 0
        val colStep = max(1, hudW / 40)

        var x = 0
        while (x < hudW) {
            totalCols++
            var hasRed = false
            for (y in 0 until hudH) {
                val pixel = hudPixels[y * hudW + x]
                if (isHudRedHealthPixel(Color.red(pixel), Color.green(pixel), Color.blue(pixel))) {
                    hasRed = true
                    break
                }
            }
            if (hasRed) redCols++
            x += colStep
        }

        if (totalCols == 0) return 1.0f
        return (redCols.toFloat() / totalCols.toFloat()).coerceIn(0f, 1f)
    }
}
