package com.example

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Multi-object Target Tracking (Alpha-Beta kinematic filter + occlusion tolerance)
 * and Autonomous Target Selection Engine (threat, approach velocity, hit probability,
 * shot cost, lock-on hysteresis, and ballistic lead prediction).
 */
object TargetTracker {
    private const val MAX_MATCH_DIST_NORM = 0.085f
    private const val MAX_MISSED_FRAMES = 4
    private const val VELOCITY_SMOOTHING_ALPHA = 0.45f
    private const val MIN_DT_SEC = 0.015f
    private const val MAX_DT_SEC = 0.50f
    private const val LOCK_HYSTERESIS_BONUS = 140f

    private data class InternalTrack(
        val id: Int,
        var normX: Float,
        var normY: Float,
        var aimNormX: Float,
        var aimNormY: Float,
        var vxPerSec: Float,
        var vyPerSec: Float,
        var confidence: Float,
        var ageFrames: Int,
        var missedFrames: Int,
        var isAirPlatform: Boolean,
        var hasPairedCart: Boolean,
        var isMoving: Boolean,
        var threatScore: Float,
        var pointCount: Int,
        var lastSeenTimestampMs: Long,
    ) {
        fun toPublic(): TrackedTarget = TrackedTarget(
            id = id,
            normX = normX,
            normY = normY,
            aimNormX = aimNormX,
            aimNormY = aimNormY,
            vxPerSec = vxPerSec,
            vyPerSec = vyPerSec,
            confidence = confidence,
            ageFrames = ageFrames,
            missedFrames = missedFrames,
            isAirPlatform = isAirPlatform,
            hasPairedCart = hasPairedCart,
            isMoving = isMoving,
            threatScore = threatScore,
            pointCount = pointCount,
        )
    }

    private val activeTracks = mutableListOf<InternalTrack>()
    private var nextTrackId = 1
    private var lastUpdateTimestampMs = 0L

    @Synchronized
    fun reset() {
        activeTracks.clear()
        nextTrackId = 1
        lastUpdateTimestampMs = 0L
    }

    @Synchronized
    fun updateTracks(detection: VisionDetectionResult): List<TrackedTarget> {
        val nowMs = if (detection.timestampMs > 0L) detection.timestampMs else System.currentTimeMillis()
        val dtSec = if (lastUpdateTimestampMs > 0L && nowMs > lastUpdateTimestampMs) {
            ((nowMs - lastUpdateTimestampMs) / 1000f).coerceIn(MIN_DT_SEC, MAX_DT_SEC)
        } else {
            0.05f
        }
        lastUpdateTimestampMs = nowMs

        val matchedTrackIndices = BooleanArray(activeTracks.size)
        val matchedDetIndices = BooleanArray(detection.targets.size)

        // Greedy global-minimum-distance association between tracks and new detections
        data class PairMatch(val trackIdx: Int, val detIdx: Int, val dist: Float)
        val pairs = ArrayList<PairMatch>(activeTracks.size * detection.targets.size)
        for (tIdx in activeTracks.indices) {
            val tr = activeTracks[tIdx]
            // Predict expected position for association
            val predX = tr.normX + tr.vxPerSec * dtSec * (1 + tr.missedFrames)
            val predY = tr.normY + tr.vyPerSec * dtSec * (1 + tr.missedFrames)
            for (dIdx in detection.targets.indices) {
                val det = detection.targets[dIdx]
                val dist = hypot(det.normX - predX, det.normY - predY)
                if (dist <= MAX_MATCH_DIST_NORM) {
                    pairs.add(PairMatch(tIdx, dIdx, dist))
                }
            }
        }
        pairs.sortBy { it.dist }

        for (pair in pairs) {
            if (matchedTrackIndices[pair.trackIdx] || matchedDetIndices[pair.detIdx]) continue
            matchedTrackIndices[pair.trackIdx] = true
            matchedDetIndices[pair.detIdx] = true

            val tr = activeTracks[pair.trackIdx]
            val det = detection.targets[pair.detIdx]

            val rawVx = (det.aimNormX - tr.aimNormX) / dtSec
            val rawVy = (det.aimNormY - tr.aimNormY) / dtSec
            val clampedRawVx = rawVx.coerceIn(-0.45f, 0.45f)
            val clampedRawVy = rawVy.coerceIn(-0.35f, 0.35f)

            tr.vxPerSec = tr.vxPerSec * (1f - VELOCITY_SMOOTHING_ALPHA) + clampedRawVx * VELOCITY_SMOOTHING_ALPHA
            tr.vyPerSec = tr.vyPerSec * (1f - VELOCITY_SMOOTHING_ALPHA) + clampedRawVy * VELOCITY_SMOOTHING_ALPHA
            // Deadzone tiny optical jitter
            if (abs(tr.vxPerSec) < 0.008f) tr.vxPerSec = 0f
            if (abs(tr.vyPerSec) < 0.008f) tr.vyPerSec = 0f

            tr.normX = det.normX
            tr.normY = det.normY
            tr.aimNormX = det.aimNormX
            tr.aimNormY = det.aimNormY
            tr.ageFrames++
            tr.missedFrames = 0
            tr.isAirPlatform = det.isAirPlatform
            tr.hasPairedCart = det.hasPairedCart
            tr.isMoving = det.hasMotion || abs(tr.vxPerSec) >= 0.015f || abs(tr.vyPerSec) >= 0.015f
            tr.threatScore = det.threatScore
            tr.pointCount = det.pointCount
            tr.lastSeenTimestampMs = nowMs

            // Multi-frame verification boosts confidence for consistently observed targets
            val persistenceBoost = min(tr.ageFrames, 8) * 0.03f
            tr.confidence = (tr.confidence * 0.55f + (det.confidence + persistenceBoost) * 0.45f)
                .coerceIn(0.30f, 0.99f)
        }

        // Handle occluded / missed tracks gracefully instead of deleting immediately
        val iterator = activeTracks.listIterator()
        var idx = 0
        while (iterator.hasNext()) {
            val tr = iterator.next()
            if (!matchedTrackIndices[idx]) {
                tr.missedFrames++
                tr.confidence = (tr.confidence - 0.14f).coerceAtLeast(0f)
                // Gently extrapolate position during short occlusion
                tr.normX = (tr.normX + tr.vxPerSec * dtSec * 0.5f).coerceIn(0.38f, 0.94f)
                tr.aimNormX = (tr.aimNormX + tr.vxPerSec * dtSec * 0.5f).coerceIn(0.38f, 0.94f)
                if (tr.missedFrames > MAX_MISSED_FRAMES) {
                    iterator.remove()
                }
            }
            idx++
        }

        // Create new tracks for unmatched detections
        for (dIdx in detection.targets.indices) {
            if (!matchedDetIndices[dIdx]) {
                val det = detection.targets[dIdx]
                activeTracks.add(
                    InternalTrack(
                        id = nextTrackId++,
                        normX = det.normX,
                        normY = det.normY,
                        aimNormX = det.aimNormX,
                        aimNormY = det.aimNormY,
                        vxPerSec = 0f,
                        vyPerSec = 0f,
                        confidence = det.confidence,
                        ageFrames = 1,
                        missedFrames = 0,
                        isAirPlatform = det.isAirPlatform,
                        hasPairedCart = det.hasPairedCart,
                        isMoving = det.hasMotion,
                        threatScore = det.threatScore,
                        pointCount = det.pointCount,
                        lastSeenTimestampMs = nowMs,
                    ),
                )
            }
        }

        return activeTracks.map { it.toPublic() }
    }

    @Synchronized
    fun findTrackById(id: Int): TrackedTarget? =
        activeTracks.firstOrNull { it.id == id }?.toPublic()

    @Synchronized
    fun isTrackConfirmedGone(id: Int, targetNormX: Float, targetNormY: Float): Boolean {
        val exact = activeTracks.firstOrNull { it.id == id }
        if (exact != null && exact.missedFrames == 0) return false
        val nearbyActive = activeTracks.any {
            it.missedFrames == 0 && hypot(it.normX - targetNormX, it.normY - targetNormY) < 0.06f
        }
        return !nearbyActive
    }

    fun selectBestTarget(
        tracks: List<TrackedTarget>,
        currentLockedTargetId: Int,
        towerHealthRatio: Float,
        cellHitProbabilityProvider: (Float, Float) -> Float = { x, _ ->
            (0.88f - (x - 0.45f).coerceIn(0f, 0.5f) * 0.45f).coerceIn(0.45f, 0.95f)
        },
        timeOfFlightProvider: (Float, Float) -> Float = { x, _ ->
            (0.42f + (x - 0.38f).coerceAtLeast(0.05f) * 0.95f).coerceIn(0.35f, 1.05f)
        },
    ): TargetSelectionDecision? {
        if (tracks.isEmpty()) return null

        // Filter out heavily occluded stale tracks if live tracks exist
        val liveTracks = tracks.filter { it.missedFrames <= 1 }
        val pool = if (liveTracks.isNotEmpty()) liveTracks else tracks

        var bestDecision: TargetSelectionDecision? = null

        for (track in pool) {
            val tofSec = timeOfFlightProvider(track.aimNormX, track.aimNormY)
            // Intercept prediction (dampened at large velocities for stability)
            val predX = (track.aimNormX + track.vxPerSec * tofSec).coerceIn(0.40f, 0.93f)
            val predY = (track.aimNormY + track.vyPerSec * tofSec * 0.5f).coerceIn(0.22f, 0.84f)

            val urgencyTowerWeight = if (towerHealthRatio < 0.5f) 1.35f else 1.0f
            val proximityDanger = (1.0f - predX).coerceIn(0f, 1f) * 420f * urgencyTowerWeight
            val approachingThreat = if (track.vxPerSec < -0.015f) {
                min(abs(track.vxPerSec) * 900f, 220f)
            } else {
                0f
            }
            val cartThreat = if (track.hasPairedCart) 280f else 0f
            val airThreat = if (track.isAirPlatform) 140f else 0f
            val swarmPressureBonus = if (pool.size >= 3 && track.normX < 0.65f) 90f else 0f

            val hitProb = (cellHitProbabilityProvider(predX, predY) * track.confidence).coerceIn(0.20f, 0.99f)
            val hitReward = hitProb * 240f
            val travelCost = (tofSec * 90f) + (if (abs(track.vxPerSec) > 0.12f) 45f else 0f)
            val lockBonus = if (track.id == currentLockedTargetId && track.missedFrames == 0) LOCK_HYSTERESIS_BONUS else 0f

            val totalScore = proximityDanger + approachingThreat + cartThreat + airThreat +
                swarmPressureBonus + hitReward + lockBonus - travelCost

            val reason = buildString {
                if (track.id == currentLockedTargetId) append("LOCK+")
                if (track.hasPairedCart) append("CART+")
                if (predX < 0.55f) append("CLOSE+")
                if (approachingThreat > 0f) append("ADVANCING+")
                if (track.isAirPlatform) append("AIR")
                if (isEmpty()) append("THREAT")
            }.trimEnd('+')

            if (bestDecision == null || totalScore > bestDecision.decisionScore) {
                bestDecision = TargetSelectionDecision(
                    target = track,
                    predictedNormX = predX,
                    predictedNormY = predY,
                    estimatedTimeOfFlightSec = tofSec,
                    decisionScore = totalScore,
                    expectedHitProbability = hitProb,
                    shotCost = travelCost,
                    reason = reason,
                )
            }
        }

        return bestDecision
    }
}
