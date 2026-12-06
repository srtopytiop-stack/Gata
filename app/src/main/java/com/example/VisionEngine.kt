package com.example

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class VisionTargetCandidate(
    val normX: Float,
    val normY: Float,
    val aimNormX: Float = normX,
    val aimNormY: Float = normY,
    val isAirPlatform: Boolean,
    val hasPairedCart: Boolean,
    val hasMotion: Boolean,
    val confidence: Float = 0.7f,
    val threatScore: Float,
    val pointCount: Int,
)

data class VisionDetectionResult(
    val targets: List<VisionTargetCandidate>,
    val enemyCount: Int,
    val towerHealthRatio: Float,
    val frameSequence: Long = 0L,
    val timestampMs: Long = 0L,
    val processingTimeMs: Long = 0L,
)

data class ImpactCandidateBlob(
    val normX: Float,
    val normY: Float,
    val isExplosion: Boolean,
    val pointCount: Int,
)

data class VisionImpactResult(
    val impactX: Float?,
    val impactY: Float?,
    val isExplosion: Boolean,
    val isMovingBoulder: Boolean,
    val enemyDisappeared: Boolean,
    val enemyPresenceScore: Float = if (enemyDisappeared) 0f else 1f,
    val explosionCandidates: List<ImpactCandidateBlob> = emptyList(),
    val boulderCandidates: List<ImpactCandidateBlob> = emptyList(),
)

object VisionEngine {
    // Right playfield ROI for enemy detection
    const val ENEMY_X_MIN_RATIO = 0.38f
    const val ENEMY_X_MAX_RATIO = 0.93f
    const val ENEMY_Y_MIN_RATIO = 0.22f
    const val ENEMY_Y_MAX_RATIO = 0.84f

    // Impact & projectile tracking ROI
    const val IMPACT_X_MIN_RATIO = 0.25f
    const val IMPACT_X_MAX_RATIO = 0.95f
    const val IMPACT_Y_MIN_RATIO = 0.15f
    const val IMPACT_Y_MAX_RATIO = 0.85f

    // Top HUD tower red health bar ROI
    const val HUD_HEALTH_X_MIN_RATIO = 0.34f
    const val HUD_HEALTH_X_MAX_RATIO = 0.42f
    const val HUD_HEALTH_Y_MIN_RATIO = 0.08f
    const val HUD_HEALTH_Y_MAX_RATIO = 0.10f

    private const val MOTION_LUMA_THRESHOLD = 18
    private const val BG_DIFF_THRESHOLD = 22
    private const val MOTION_HOLD_FRAMES = 12

    private const val AIR_PLATFORM_THRESHOLD_Y = 0.65f
    private const val MIN_DARK_CLUSTER_POINTS = 3
    private const val MIN_CART_CLUSTER_POINTS = 3
    private const val PORTAL_CYAN_THRESHOLD_COUNT = 3
    private const val STATIC_GROUND_ENEMY_MIN_X = 0.49f

    private const val MIN_EXPLOSION_POINTS = 3
    private const val MIN_BOULDER_POINTS = 2
    private const val MAX_BOULDER_POINTS = 120
    private const val MAX_BOULDER_WIDTH_RATIO = 0.065f
    private const val MAX_BOULDER_HEIGHT_RATIO = 0.095f
    private const val TOWER_EXCLUSION_X_RATIO = 0.35f
    private const val TOWER_EXCLUSION_Y_RATIO = 0.35f

    // Rolling motion history buffers for the enemy playfield ROI
    private var lastFrameW = 0
    private var lastFrameH = 0
    private var prevPlayfieldLuma: IntArray? = null
    private var rollingBgLuma: IntArray? = null
    private var motionDecayFrames: ByteArray? = null

    // Previous frame luma for rapid (~33-60ms) projectile motion differencing
    private var prevImpactW = 0
    private var prevImpactH = 0
    private var prevImpactLuma: IntArray? = null

    private data class ClusterBox(
        var minX: Int,
        var maxX: Int,
        var minY: Int,
        var maxY: Int,
        var sumX: Long,
        var sumY: Long,
        var pointCount: Int,
        var movingPoints: Int,
    ) {
        val centerX: Float get() = sumX.toFloat() / pointCount
        val centerY: Float get() = sumY.toFloat() / pointCount
        val width: Int get() = maxX - minX
        val height: Int get() = maxY - minY

        fun addPoint(x: Int, y: Int, isMoving: Boolean) {
            minX = min(minX, x)
            maxX = max(maxX, x)
            minY = min(minY, y)
            maxY = max(maxY, y)
            sumX += x
            sumY += y
            pointCount++
            if (isMoving) movingPoints++
        }

        fun mergeWith(other: ClusterBox) {
            minX = min(minX, other.minX)
            maxX = max(maxX, other.maxX)
            minY = min(minY, other.minY)
            maxY = max(maxY, other.maxY)
            sumX += other.sumX
            sumY += other.sumY
            pointCount += other.pointCount
            movingPoints += other.movingPoints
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

    @Synchronized
    fun resetMotionHistory() {
        lastFrameW = 0
        lastFrameH = 0
        prevPlayfieldLuma = null
        rollingBgLuma = null
        motionDecayFrames = null
        prevImpactW = 0
        prevImpactH = 0
        prevImpactLuma = null
    }

    @Synchronized
    fun detectEnemies(frame: CapturedFrame): VisionDetectionResult {
        val startNs = System.nanoTime()
        val width = frame.width
        val height = frame.height
        val pixels = frame.argbPixels
        if (width <= 0 || height <= 0 || pixels.size < width * height) {
            return VisionDetectionResult(
                targets = emptyList(),
                enemyCount = 0,
                towerHealthRatio = 1.0f,
                frameSequence = frame.frameSequence,
                timestampMs = frame.timestampMs,
            )
        }

        val scanLeft = (width * ENEMY_X_MIN_RATIO).toInt().coerceIn(0, width - 1)
        val scanRight = (width * ENEMY_X_MAX_RATIO).toInt().coerceIn(scanLeft + 1, width)
        val scanTop = (height * ENEMY_Y_MIN_RATIO).toInt().coerceIn(0, height - 1)
        val scanBottom = (height * ENEMY_Y_MAX_RATIO).toInt().coerceIn(scanTop + 1, height)

        val roiW = scanRight - scanLeft
        val roiH = scanBottom - scanTop
        val roiSize = roiW * roiH

        val hasBaseline = (lastFrameW == width && lastFrameH == height && prevPlayfieldLuma?.size == roiSize)
        if (!hasBaseline) {
            lastFrameW = width
            lastFrameH = height
            prevPlayfieldLuma = IntArray(roiSize)
            rollingBgLuma = IntArray(roiSize)
            motionDecayFrames = ByteArray(roiSize)
        }

        val prevLuma = prevPlayfieldLuma!!
        val bgLuma = rollingBgLuma!!
        val decay = motionDecayFrames!!

        val step = (width / 320).coerceIn(2, 6)
        val mergeRadiusX = max(12, (width * 0.022f).toInt())
        val mergeRadiusY = max(12, (height * 0.038f).toInt())

        val darkClusters = mutableListOf<ClusterBox>()
        val cartClusters = mutableListOf<ClusterBox>()

        var localY = 0
        while (localY < roiH) {
            val absY = scanTop + localY
            val frameRow = absY * width
            val roiRow = localY * roiW

            var localX = 0
            while (localX < roiW) {
                val absX = scanLeft + localX
                val roiIdx = roiRow + localX
                val pixel = pixels[frameRow + absX]

                val r = (pixel ushr 16) and 0xFF
                val g = (pixel ushr 8) and 0xFF
                val b = pixel and 0xFF
                val luma = (r * 77 + g * 150 + b * 29) ushr 8

                val isDeepBlack = isDeepBlackStickmanPixel(r, g, b)
                val isCart = !isDeepBlack && isWarmBrownCartPixel(r, g, b)

                val isMoving: Boolean
                if (!hasBaseline) {
                    prevLuma[roiIdx] = luma
                    bgLuma[roiIdx] = luma
                    decay[roiIdx] = 0
                    isMoving = false
                } else {
                    val frameDiff = abs(luma - prevLuma[roiIdx])
                    val bgDiff = abs(luma - bgLuma[roiIdx])
                    val activeMotion = frameDiff > MOTION_LUMA_THRESHOLD || bgDiff > BG_DIFF_THRESHOLD
                    if (activeMotion) {
                        decay[roiIdx] = MOTION_HOLD_FRAMES.toByte()
                    } else if (decay[roiIdx] > 0) {
                        decay[roiIdx] = (decay[roiIdx].toInt() - 1).toByte()
                    }
                    isMoving = decay[roiIdx] > 0
                    prevLuma[roiIdx] = luma
                    // Never absorb deep black stickman or warm cart pixels into the static background model
                    if (!isDeepBlack && !isCart && !activeMotion) {
                        bgLuma[roiIdx] = (bgLuma[roiIdx] * 15 + luma) ushr 4
                    }
                }

                if (isDeepBlack) {
                    addToCluster(darkClusters, absX, absY, isMoving, mergeRadiusX, mergeRadiusY)
                } else if (isCart) {
                    addToCluster(cartClusters, absX, absY, isMoving, mergeRadiusX, mergeRadiusY)
                }

                localX += step
            }
            localY += step
        }

        consolidateClusters(darkClusters, mergeRadiusX, mergeRadiusY)
        consolidateClusters(cartClusters, mergeRadiusX, mergeRadiusY)

        val minFootprintPx = max(step, (min(width, height) * 0.011f).toInt())
        val validCarts = cartClusters.filter {
            it.pointCount >= MIN_CART_CLUSTER_POINTS &&
                (it.width >= minFootprintPx || it.height >= minFootprintPx)
        }

        val maxDarkSpanX = (width * 0.14f).toInt().coerceAtLeast(24)
        val candidates = buildRankedCandidates(
            darkClusters = darkClusters.filter { cluster ->
                val bigEnough = cluster.pointCount >= MIN_DARK_CLUSTER_POINTS &&
                    (cluster.width >= minFootprintPx || cluster.height >= minFootprintPx)
                val notHorizonSpan = cluster.width <= maxDarkSpanX
                bigEnough && notHorizonSpan && !hasPortalCyanRing(
                    pixels = pixels,
                    frameW = width,
                    frameH = height,
                    cluster = cluster,
                    ringMarginX = max(8, (width * 0.016f).toInt()),
                    ringMarginY = max(8, (height * 0.026f).toInt()),
                    step = max(2, step / 2),
                )
            },
            cartClusters = validCarts,
            width = width,
            height = height,
        )

        val healthRatio = estimateTowerHealthRatio(pixels, width, height)
        val processingMs = (System.nanoTime() - startNs) / 1_000_000L

        return VisionDetectionResult(
            targets = candidates,
            enemyCount = candidates.size,
            towerHealthRatio = healthRatio,
            frameSequence = frame.frameSequence,
            timestampMs = frame.timestampMs,
            processingTimeMs = processingMs,
        )
    }

    @Synchronized
    fun trackImpactFrame(
        frame: CapturedFrame,
        targetNormX: Float? = null,
        targetNormY: Float? = null,
    ): VisionImpactResult {
        val width = frame.width
        val height = frame.height
        val pixels = frame.argbPixels
        if (width <= 0 || height <= 0 || pixels.size < width * height) {
            return VisionImpactResult(null, null, isExplosion = false, isMovingBoulder = false, enemyDisappeared = false)
        }

        val scanLeft = (width * IMPACT_X_MIN_RATIO).toInt().coerceIn(0, width - 1)
        val scanRight = (width * IMPACT_X_MAX_RATIO).toInt().coerceIn(scanLeft + 1, width)
        val scanTop = (height * IMPACT_Y_MIN_RATIO).toInt().coerceIn(0, height - 1)
        val scanBottom = (height * IMPACT_Y_MAX_RATIO).toInt().coerceIn(scanTop + 1, height)

        val roiW = scanRight - scanLeft
        val roiH = scanBottom - scanTop
        val roiSize = roiW * roiH

        val hasPrev = (prevImpactW == width && prevImpactH == height && prevImpactLuma?.size == roiSize)
        if (!hasPrev) {
            prevImpactW = width
            prevImpactH = height
            prevImpactLuma = IntArray(roiSize)
        }
        val prevLuma = prevImpactLuma!!

        val step = (width / 320).coerceIn(2, 5)
        val mergeRadiusX = max(10, (width * 0.020f).toInt())
        val mergeRadiusY = max(10, (height * 0.032f).toInt())
        val towerExcludeX = (width * TOWER_EXCLUSION_X_RATIO).toInt()
        val towerExcludeY = (height * TOWER_EXCLUSION_Y_RATIO).toInt()

        val explosionClusters = mutableListOf<ClusterBox>()
        val boulderClusters = mutableListOf<ClusterBox>()

        var localY = 0
        while (localY < roiH) {
            val absY = scanTop + localY
            val frameRow = absY * width
            val roiRow = localY * roiW

            var localX = 0
            while (localX < roiW) {
                val absX = scanLeft + localX
                val roiIdx = roiRow + localX
                val pixel = pixels[frameRow + absX]

                val r = (pixel ushr 16) and 0xFF
                val g = (pixel ushr 8) and 0xFF
                val b = pixel and 0xFF
                val luma = (r * 77 + g * 150 + b * 29) ushr 8

                val isMoving = !hasPrev || abs(luma - prevLuma[roiIdx]) > 16
                prevLuma[roiIdx] = luma

                if (isExplosionPixel(r, g, b)) {
                    addToCluster(explosionClusters, absX, absY, isMoving, mergeRadiusX, mergeRadiusY)
                } else if (isGrayBoulderPixel(r, g, b) &&
                    !(absX < towerExcludeX && absY > towerExcludeY) &&
                    isMoving
                ) {
                    addToCluster(boulderClusters, absX, absY, true, mergeRadiusX, mergeRadiusY)
                }
                localX += step
            }
            localY += step
        }

        consolidateClusters(explosionClusters, mergeRadiusX, mergeRadiusY)
        consolidateClusters(boulderClusters, mergeRadiusX, mergeRadiusY)

        val validExplosions = explosionClusters
            .filter { it.pointCount >= MIN_EXPLOSION_POINTS }
            .sortedByDescending { it.pointCount }
            .map {
                ImpactCandidateBlob(
                    normX = (it.centerX / width).coerceIn(0f, 1f),
                    normY = (it.centerY / height).coerceIn(0f, 1f),
                    isExplosion = true,
                    pointCount = it.pointCount,
                )
            }

        val maxBoulderW = (width * MAX_BOULDER_WIDTH_RATIO).toInt().coerceAtLeast(16)
        val maxBoulderH = (height * MAX_BOULDER_HEIGHT_RATIO).toInt().coerceAtLeast(16)
        val validBoulders = boulderClusters
            .filter {
                it.pointCount in MIN_BOULDER_POINTS..MAX_BOULDER_POINTS &&
                    it.width <= maxBoulderW &&
                    it.height <= maxBoulderH
            }
            .sortedByDescending { it.pointCount }
            .map {
                ImpactCandidateBlob(
                    normX = (it.centerX / width).coerceIn(0f, 1f),
                    normY = (it.centerY / height).coerceIn(0f, 1f),
                    isExplosion = false,
                    pointCount = it.pointCount,
                )
            }

        val primaryExplosion = validExplosions.firstOrNull()
        val primaryBoulder = validBoulders.maxByOrNull { it.normX }
        val chosen = primaryExplosion ?: primaryBoulder

        val presenceScore = if (targetNormX != null && targetNormY != null) {
            measureEnemyPresenceAt(pixels, width, height, targetNormX, targetNormY)
        } else {
            1.0f
        }
        val enemyDisappeared = (targetNormX != null && targetNormY != null) && presenceScore <= 0.15f

        return VisionImpactResult(
            impactX = chosen?.normX,
            impactY = chosen?.normY,
            isExplosion = primaryExplosion != null,
            isMovingBoulder = primaryExplosion == null && primaryBoulder != null,
            enemyDisappeared = enemyDisappeared,
            enemyPresenceScore = presenceScore,
            explosionCandidates = validExplosions,
            boulderCandidates = validBoulders,
        )
    }

    fun measureEnemyPresenceAt(
        pixels: IntArray,
        width: Int,
        height: Int,
        targetNormX: Float,
        targetNormY: Float,
    ): Float {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return 0f
        val cx = (targetNormX * width).toInt()
        val cy = (targetNormY * height).toInt()
        val rx = (width * 0.045f).toInt().coerceAtLeast(10)
        val ry = (height * 0.065f).toInt().coerceAtLeast(10)

        val left = (cx - rx).coerceIn(0, width - 1)
        val right = (cx + rx).coerceIn(left + 1, width)
        val top = (cy - ry).coerceIn(0, height - 1)
        val bottom = (cy + ry).coerceIn(top + 1, height)

        val step = max(2, width / 480)
        var darkCount = 0
        var cartCount = 0
        var y = top
        while (y < bottom) {
            val row = y * width
            var x = left
            while (x < right) {
                val pixel = pixels[row + x]
                val r = (pixel ushr 16) and 0xFF
                val g = (pixel ushr 8) and 0xFF
                val b = pixel and 0xFF
                if (isDeepBlackStickmanPixel(r, g, b)) {
                    darkCount++
                } else if (isWarmBrownCartPixel(r, g, b)) {
                    cartCount++
                }
                x += step
            }
            y += step
        }
        if (darkCount < 3 && cartCount < 4) return 0f
        return ((darkCount * 0.12f) + (cartCount * 0.06f)).coerceIn(0f, 1f)
    }

    internal fun isDeepBlackStickmanPixel(r: Int, g: Int, b: Int): Boolean =
        r < 38 && g < 38 && b < 38

    internal fun isWarmBrownCartPixel(r: Int, g: Int, b: Int): Boolean =
        r > 95 && g in 55..135 && b < 65 && (r - b) > 40

    internal fun isPortalCyanPixel(r: Int, g: Int, b: Int): Boolean =
        b > 165 && g > 125 && r < 90

    internal fun isExplosionPixel(r: Int, g: Int, b: Int): Boolean =
        r > 200 && g in 80..195 && b < 75

    internal fun isGrayBoulderPixel(r: Int, g: Int, b: Int): Boolean {
        if (r !in 55..110 || g !in 55..110 || b !in 55..110) return false
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        return (maxC - minC) <= 22
    }

    private fun hasPortalCyanRing(
        pixels: IntArray,
        frameW: Int,
        frameH: Int,
        cluster: ClusterBox,
        ringMarginX: Int,
        ringMarginY: Int,
        step: Int,
    ): Boolean {
        val outerMinX = (cluster.minX - ringMarginX).coerceIn(0, frameW - 1)
        val outerMaxX = (cluster.maxX + ringMarginX).coerceIn(0, frameW - 1)
        val outerMinY = (cluster.minY - ringMarginY).coerceIn(0, frameH - 1)
        val outerMaxY = (cluster.maxY + ringMarginY).coerceIn(0, frameH - 1)

        var cyanCount = 0
        var y = outerMinY
        while (y <= outerMaxY) {
            val row = y * frameW
            var x = outerMinX
            while (x <= outerMaxX) {
                val insideCore = x in cluster.minX..cluster.maxX && y in cluster.minY..cluster.maxY
                if (!insideCore) {
                    val pixel = pixels[row + x]
                    if (isPortalCyanPixel(
                            (pixel ushr 16) and 0xFF,
                            (pixel ushr 8) and 0xFF,
                            pixel and 0xFF,
                        )
                    ) {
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
    ): List<VisionTargetCandidate> {
        val usedCarts = BooleanArray(cartClusters.size)
        val candidates = mutableListOf<VisionTargetCandidate>()

        val pairMaxDx = width * 0.055f
        val pairMaxDyAbove = height * 0.035f
        val pairMaxDyBelow = height * 0.085f

        for (dark in darkClusters) {
            var pairedIdx = -1
            var bestDx = Float.MAX_VALUE
            for (cIdx in cartClusters.indices) {
                val cart = cartClusters[cIdx]
                val dx = abs(dark.centerX - cart.centerX)
                val dy = cart.centerY - dark.centerY
                if (dx <= pairMaxDx && dy >= -pairMaxDyAbove && dy <= pairMaxDyBelow && dx < bestDx) {
                    bestDx = dx
                    pairedIdx = cIdx
                }
            }

            val hasPairedCart = pairedIdx >= 0
            val bodyNormX = (dark.centerX / width).coerceIn(0f, 1f)
            val bodyNormY = (dark.centerY / height).coerceIn(0f, 1f)
            val isAirPlatform = bodyNormY < AIR_PLATFORM_THRESHOLD_Y
            var hasMotion = dark.movingPoints > 0

            // Structural guard for lone static dark clusters:
            // Reject static tower-side perimeter blocks/fences (normX < 0.49 without cart/motion/air platform)
            // and flat horizontal props (width > height * 1.35) unless moving or paired with a cart.
            if (!hasPairedCart && !hasMotion && !isAirPlatform) {
                val isSlenderStickman = dark.height >= dark.width * 1.10f && dark.width <= width * 0.06f
                if (bodyNormX < STATIC_GROUND_ENEMY_MIN_X || !isSlenderStickman) {
                    continue
                }
            }

            val aimX: Float
            val aimY: Float
            val totalPoints: Int

            if (hasPairedCart) {
                usedCarts[pairedIdx] = true
                val cart = cartClusters[pairedIdx]
                hasMotion = hasMotion || cart.movingPoints > 0
                // Aim at the stickman torso/cart upper rim junction (avoids empty space above head & wheels below)
                val torsoY = dark.minY + dark.height * 0.62f
                val cartRimY = cart.minY + cart.height * 0.25f
                aimX = ((dark.centerX * 0.65f + cart.centerX * 0.35f) / width).coerceIn(0f, 1f)
                aimY = ((torsoY * 0.65f + cartRimY * 0.35f) / height).coerceIn(0f, 1f)
                totalPoints = dark.pointCount + cart.pointCount
            } else {
                // Aim at lower torso / center of action rather than raw top-heavy center-of-mass
                val lowerTorsoY = dark.minY + dark.height * 0.56f
                aimX = bodyNormX
                aimY = (lowerTorsoY / height).coerceIn(0f, 1f)
                totalPoints = dark.pointCount
            }

            candidates.add(
                createCandidate(
                    normX = bodyNormX,
                    normY = bodyNormY,
                    aimNormX = aimX,
                    aimNormY = aimY,
                    hasPairedCart = hasPairedCart,
                    hasMotion = hasMotion,
                    pointCount = totalPoints,
                ),
            )
        }

        for (cIdx in cartClusters.indices) {
            if (!usedCarts[cIdx]) {
                val cart = cartClusters[cIdx]
                // Accept moving lone carts OR substantial carts inside enemy playfield
                val cartNormX = (cart.centerX / width).coerceIn(0f, 1f)
                val cartNormY = (cart.centerY / height).coerceIn(0f, 1f)
                if (cart.movingPoints > 0 || (cart.pointCount >= 6 && cartNormX >= STATIC_GROUND_ENEMY_MIN_X)) {
                    val cartUpperAimY = ((cart.minY + cart.height * 0.30f) / height).coerceIn(0f, 1f)
                    candidates.add(
                        createCandidate(
                            normX = cartNormX,
                            normY = cartNormY,
                            aimNormX = cartNormX,
                            aimNormY = cartUpperAimY,
                            hasPairedCart = false,
                            hasMotion = cart.movingPoints > 0,
                            pointCount = cart.pointCount,
                        ),
                    )
                }
            }
        }

        return candidates.sortedByDescending { it.threatScore }
    }

    private fun createCandidate(
        normX: Float,
        normY: Float,
        aimNormX: Float,
        aimNormY: Float,
        hasPairedCart: Boolean,
        hasMotion: Boolean,
        pointCount: Int,
    ): VisionTargetCandidate {
        val isAirPlatform = normY < AIR_PLATFORM_THRESHOLD_Y
        val proximityBonus = (1.0f - normX).coerceIn(0f, 1f) * 350f
        val pairedBonus = if (hasPairedCart) 500f else 0f
        val platformBonus = if (isAirPlatform) 180f else 0f
        val motionBonus = if (hasMotion) 120f else 0f
        val densityBonus = min(pointCount, 40) * 2f

        val baseConf = 0.42f +
            (if (hasPairedCart) 0.28f else 0f) +
            (if (isAirPlatform) 0.14f else 0f) +
            (if (hasMotion) 0.10f else 0f) +
            (min(pointCount, 24) / 24f) * 0.16f

        return VisionTargetCandidate(
            normX = normX,
            normY = normY,
            aimNormX = aimNormX,
            aimNormY = aimNormY,
            isAirPlatform = isAirPlatform,
            hasPairedCart = hasPairedCart,
            hasMotion = hasMotion,
            confidence = baseConf.coerceIn(0.30f, 0.98f),
            threatScore = pairedBonus + proximityBonus + platformBonus + motionBonus + densityBonus,
            pointCount = pointCount,
        )
    }

    private fun estimateTowerHealthRatio(pixels: IntArray, width: Int, height: Int): Float {
        val hudLeft = (width * HUD_HEALTH_X_MIN_RATIO).toInt().coerceIn(0, width - 1)
        val hudRight = (width * HUD_HEALTH_X_MAX_RATIO).toInt().coerceIn(hudLeft + 1, width)
        val hudTop = (height * HUD_HEALTH_Y_MIN_RATIO).toInt().coerceIn(0, height - 1)
        val hudBottom = (height * HUD_HEALTH_Y_MAX_RATIO).toInt().coerceIn(hudTop + 1, height)

        val colStep = max(1, (hudRight - hudLeft) / 36)
        var totalCols = 0
        var redCols = 0

        var x = hudLeft
        while (x < hudRight) {
            totalCols++
            var hasRed = false
            for (y in hudTop until hudBottom) {
                val pixel = pixels[y * width + x]
                val r = (pixel ushr 16) and 0xFF
                val g = (pixel ushr 8) and 0xFF
                val b = pixel and 0xFF
                if (r > 150 && g < 85 && b < 85 && (r - g) > 70) {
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

    private fun addToCluster(
        clusters: MutableList<ClusterBox>,
        x: Int,
        y: Int,
        isMoving: Boolean,
        radiusX: Int,
        radiusY: Int,
    ) {
        for (i in clusters.indices) {
            if (clusters[i].isNear(x, y, radiusX, radiusY)) {
                clusters[i].addPoint(x, y, isMoving)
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
                movingPoints = if (isMoving) 1 else 0,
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
}
