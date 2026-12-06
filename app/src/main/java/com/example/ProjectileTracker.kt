package com.example

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Shot-scoped multi-frame projectile tracker and post-impact verifier.
 * Guarantees each shot has a unique [shotId], rejects duplicate frames,
 * tracks boulder kinematics forward along plausible launch trajectories,
 * calculates closest-approach error, and verifies enemy elimination across
 * multiple frames after impact before classifying the outcome.
 */
class ProjectileTracker {
    companion object {
        const val MIN_VERIFICATION_WINDOW_MS = 180L
        const val MAX_FLIGHT_WINDOW_MS = 1150L
        private const val LAUNCH_ORIGIN_MIN_X = 0.24f
        private const val LAUNCH_CORRIDOR_MAX_INIT_X = 0.74f
        private const val MAX_SINGLE_FRAME_JUMP_NORM = 0.34f
        private const val HIT_RADIUS_NORM = 0.060f
        private const val AXIS_MARGIN_X = 0.048f
        private const val AXIS_MARGIN_Y = 0.045f
    }

    private var activeShotId: Long = 0L
    private var targetId: Int = -1
    private var targetNormX: Float = 0f
    private var targetNormY: Float = 0f
    private var predictedNormX: Float = 0f
    private var predictedNormY: Float = 0f
    private var pullRadiusH: Float = 0f
    private var angleDeg: Float = 0f
    private var gestureDurationMs: Long = 0L
    private var powerPercent: Int = 100
    private var launchTimestampMs: Long = 0L

    private var lastProcessedFrameSeq: Long = -1L
    private val trajectoryPoints = mutableListOf<ProjectilePoint>()

    private var closestDist: Float = Float.MAX_VALUE
    private var closestX: Float? = null
    private var closestY: Float? = null

    private var explosionDetected = false
    private var explosionX: Float? = null
    private var explosionY: Float? = null
    private var explosionTimestampMs: Long = 0L

    private var postImpactEnemyMissingCount = 0
    private var postImpactEnemyPresentCount = 0
    private var verificationFramesAfterImpact = 0
    private var lastEnemyPresenceScore = 1.0f
    private var isCompleted = false

    fun startShot(
        shotId: Long,
        targetId: Int,
        targetNormX: Float,
        targetNormY: Float,
        predictedNormX: Float,
        predictedNormY: Float,
        pullRadiusH: Float,
        angleDeg: Float,
        gestureDurationMs: Long,
        powerPercent: Int,
        launchTimestampMs: Long = System.currentTimeMillis(),
        lastSeenFrameSequence: Long = 0L,
    ) {
        this.activeShotId = shotId
        this.targetId = targetId
        this.targetNormX = targetNormX
        this.targetNormY = targetNormY
        this.predictedNormX = predictedNormX
        this.predictedNormY = predictedNormY
        this.pullRadiusH = pullRadiusH
        this.angleDeg = angleDeg
        this.gestureDurationMs = gestureDurationMs
        this.powerPercent = powerPercent
        this.launchTimestampMs = launchTimestampMs

        this.lastProcessedFrameSeq = lastSeenFrameSequence
        this.trajectoryPoints.clear()

        this.closestDist = Float.MAX_VALUE
        this.closestX = null
        this.closestY = null

        this.explosionDetected = false
        this.explosionX = null
        this.explosionY = null
        this.explosionTimestampMs = 0L

        this.postImpactEnemyMissingCount = 0
        this.postImpactEnemyPresentCount = 0
        this.verificationFramesAfterImpact = 0
        this.lastEnemyPresenceScore = 1.0f
        this.isCompleted = false
    }

    fun currentShotId(): Long = activeShotId

    fun hasCompletedVerification(): Boolean = isCompleted

    /**
     * Updates the aimed target's live coordinates if [TargetTracker] tracks the moving enemy
     * during projectile flight.
     */
    fun refreshTargetPosition(liveNormX: Float, liveNormY: Float) {
        predictedNormX = liveNormX
        predictedNormY = liveNormY
    }

    /**
     * Processes one newly captured frame.
     * Returns true if the frame was accepted and processed; false if duplicate or inactive.
     */
    fun processFrame(frame: CapturedFrame, nowMs: Long = frame.timestampMs): Boolean {
        if (activeShotId <= 0L || isCompleted) return false
        if (frame.frameSequence > 0L && frame.frameSequence <= lastProcessedFrameSeq) {
            return false
        }
        if (frame.frameSequence > 0L) {
            lastProcessedFrameSeq = frame.frameSequence
        }

        val visionImpact = VisionEngine.trackImpactFrame(
            frame = frame,
            targetNormX = predictedNormX,
            targetNormY = predictedNormY,
        )
        lastEnemyPresenceScore = visionImpact.enemyPresenceScore

        // 1. Track projectile boulder forward along plausible trajectory from launcher
        val linkedBoulder = selectLinkedBoulder(visionImpact.boulderCandidates, nowMs)
        if (linkedBoulder != null) {
            val prev = trajectoryPoints.lastOrNull()
            val dtSec = if (prev != null && nowMs > prev.timestampMs) {
                ((nowMs - prev.timestampMs) / 1000f).coerceIn(0.015f, 0.35f)
            } else {
                0.04f
            }
            val vx = if (prev != null) (linkedBoulder.normX - prev.normX) / dtSec else 0.55f
            val vy = if (prev != null) (linkedBoulder.normY - prev.normY) / dtSec else -0.15f
            val pt = ProjectilePoint(
                frameSequence = frame.frameSequence,
                timestampMs = nowMs,
                normX = linkedBoulder.normX,
                normY = linkedBoulder.normY,
                vxPerSec = vx,
                vyPerSec = vy,
                isExplosion = false,
                confidence = 0.85f,
            )
            trajectoryPoints.add(pt)
            updateClosestApproach(pt.normX, pt.normY, prev?.normX, prev?.normY)
        }

        // 2. Correlate explosion with trajectory/target (do NOT grab unrelated far explosions)
        val linkedExplosion = selectLinkedExplosion(visionImpact.explosionCandidates)
        if (linkedExplosion != null) {
            if (!explosionDetected) {
                explosionDetected = true
                explosionX = linkedExplosion.normX
                explosionY = linkedExplosion.normY
                explosionTimestampMs = nowMs
                trajectoryPoints.add(
                    ProjectilePoint(
                        frameSequence = frame.frameSequence,
                        timestampMs = nowMs,
                        normX = linkedExplosion.normX,
                        normY = linkedExplosion.normY,
                        vxPerSec = 0f,
                        vyPerSec = 0f,
                        isExplosion = true,
                        confidence = 0.92f,
                    ),
                )
                val prev = trajectoryPoints.dropLast(1).lastOrNull()
                updateClosestApproach(linkedExplosion.normX, linkedExplosion.normY, prev?.normX, prev?.normY)
            }
        }

        // 3. Multi-frame enemy presence verification AFTER impact/explosion or late flight
        val elapsedSinceLaunch = max(0L, nowMs - launchTimestampMs)
        if (explosionDetected || elapsedSinceLaunch >= 450L) {
            verificationFramesAfterImpact++
            if (visionImpact.enemyDisappeared || visionImpact.enemyPresenceScore <= 0.15f) {
                postImpactEnemyMissingCount++
            } else {
                postImpactEnemyPresentCount++
            }
        }

        // 4. Only finish after multi-frame verification confirms outcome or timeout reached
        if (explosionDetected) {
            val sinceExplosion = max(0L, nowMs - explosionTimestampMs)
            if (sinceExplosion >= MIN_VERIFICATION_WINDOW_MS && verificationFramesAfterImpact >= 2) {
                isCompleted = true
            }
        } else if (elapsedSinceLaunch >= MAX_FLIGHT_WINDOW_MS) {
            isCompleted = true
        }

        return true
    }

    fun latestTrackedPosition(): Pair<Float, Float>? {
        if (explosionX != null && explosionY != null) {
            return explosionX!! to explosionY!!
        }
        return trajectoryPoints.lastOrNull()?.let { it.normX to it.normY }
    }

    fun buildFinalRecord(
        trackerConfirmedGone: Boolean = false,
        timestampMs: Long = System.currentTimeMillis(),
    ): ShotRecord {
        isCompleted = true
        val finalImpactX = explosionX ?: trajectoryPoints.lastOrNull()?.normX
        val finalImpactY = explosionY ?: trajectoryPoints.lastOrNull()?.normY
        val multiFrameDisappeared = postImpactEnemyMissingCount >= 2 ||
            (postImpactEnemyMissingCount >= 1 && postImpactEnemyPresentCount == 0) ||
            (trackerConfirmedGone && (explosionDetected || trajectoryPoints.isNotEmpty()))

        val (outcome, outcomeConfidence) = classifyOutcome(
            finalImpactX = finalImpactX,
            finalImpactY = finalImpactY,
            multiFrameDisappeared = multiFrameDisappeared,
        )

        return ShotRecord(
            shotId = activeShotId,
            targetId = targetId,
            targetNormX = targetNormX,
            targetNormY = targetNormY,
            predictedNormX = predictedNormX,
            predictedNormY = predictedNormY,
            pullRadiusH = pullRadiusH,
            angleDeg = angleDeg,
            gestureDurationMs = gestureDurationMs,
            powerPercent = powerPercent,
            trajectoryPoints = trajectoryPoints.toList(),
            impactX = finalImpactX,
            impactY = finalImpactY,
            closestApproachX = closestX,
            closestApproachY = closestY,
            closestApproachDist = if (closestDist == Float.MAX_VALUE) 1f else closestDist,
            explosionDetected = explosionDetected,
            explosionX = explosionX,
            explosionY = explosionY,
            outcome = outcome,
            outcomeConfidence = outcomeConfidence,
            timestampMs = timestampMs,
        )
    }

    private fun selectLinkedBoulder(
        candidates: List<ImpactCandidateBlob>,
        nowMs: Long,
    ): ImpactCandidateBlob? {
        if (candidates.isEmpty()) return null
        val prev = trajectoryPoints.lastOrNull()
        if (prev == null) {
            // Initial boulder must be in forward launch corridor
            return candidates
                .filter { it.normX in LAUNCH_ORIGIN_MIN_X..LAUNCH_CORRIDOR_MAX_INIT_X }
                .minByOrNull { abs(it.normX - 0.42f) }
        }

        val dtSec = ((nowMs - prev.timestampMs) / 1000f).coerceIn(0.015f, 0.35f)
        val hasVelocity = trajectoryPoints.size >= 2
        val expectedX = if (hasVelocity) prev.normX + prev.vxPerSec * dtSec else prev.normX + 0.08f
        val expectedY = if (hasVelocity) prev.normY + prev.vyPerSec * dtSec else prev.normY

        return candidates
            .filter { cand ->
                val dx = cand.normX - prev.normX
                val jump = hypot(cand.normX - prev.normX, cand.normY - prev.normY)
                // Player projectile always moves predominantly rightward (never an incoming enemy stone)
                dx >= -0.025f && jump <= MAX_SINGLE_FRAME_JUMP_NORM
            }
            .minByOrNull { cand ->
                hypot(cand.normX - expectedX, cand.normY - expectedY)
            }
    }

    private fun selectLinkedExplosion(candidates: List<ImpactCandidateBlob>): ImpactCandidateBlob? {
        if (candidates.isEmpty()) return null
        val lastBoulder = trajectoryPoints.lastOrNull { !it.isExplosion }
        return if (lastBoulder != null) {
            // Must be reasonably near our tracked boulder trajectory OR target impact region
            candidates
                .filter { exp ->
                    val nearBoulder = hypot(exp.normX - lastBoulder.normX, exp.normY - lastBoulder.normY) <= 0.28f
                    val forwardOfBoulder = exp.normX >= lastBoulder.normX - 0.06f
                    val nearTarget = hypot(exp.normX - predictedNormX, exp.normY - predictedNormY) <= 0.25f
                    (nearBoulder && forwardOfBoulder) || nearTarget
                }
                .minByOrNull { exp ->
                    hypot(exp.normX - lastBoulder.normX, exp.normY - lastBoulder.normY)
                }
        } else {
            // No prior boulder point observed; accept explosion inside plausible shot corridor
            candidates
                .filter { exp -> exp.normX >= LAUNCH_ORIGIN_MIN_X }
                .minByOrNull { exp ->
                    hypot(exp.normX - predictedNormX, exp.normY - predictedNormY)
                }
        }
    }

    private fun updateClosestApproach(
        x: Float,
        y: Float,
        prevX: Float?,
        prevY: Float?,
    ) {
        val dPoint = hypot(x - predictedNormX, y - predictedNormY)
        if (dPoint < closestDist) {
            closestDist = dPoint
            closestX = x
            closestY = y
        }
        // Check interpolated segment between prev and current point so fast stones don't skip past target
        if (prevX != null && prevY != null) {
            val segDx = x - prevX
            val segDy = y - prevY
            val segLenSq = segDx * segDx + segDy * segDy
            if (segLenSq > 1e-6f) {
                val t = (((predictedNormX - prevX) * segDx + (predictedNormY - prevY) * segDy) / segLenSq)
                    .coerceIn(0f, 1f)
                val projX = prevX + t * segDx
                val projY = prevY + t * segDy
                val dSeg = hypot(projX - predictedNormX, projY - predictedNormY)
                if (dSeg < closestDist) {
                    closestDist = dSeg
                    closestX = projX
                    closestY = projY
                }
            }
        }
    }

    private fun classifyOutcome(
        finalImpactX: Float?,
        finalImpactY: Float?,
        multiFrameDisappeared: Boolean,
    ): Pair<ShotOutcome, Float> {
        val hasTrajectoryEvidence = trajectoryPoints.isNotEmpty() || explosionDetected
        if (multiFrameDisappeared && hasTrajectoryEvidence) {
            return ShotOutcome.HIT to 0.94f
        }
        if (multiFrameDisappeared && !explosionDetected && trajectoryPoints.isEmpty()) {
            // Enemy may have simply moved out of ROI without reliable shot evidence
            return ShotOutcome.UNKNOWN to 0.25f
        }

        if (explosionDetected && explosionX != null && explosionY != null) {
            val expDist = hypot(explosionX!! - predictedNormX, explosionY!! - predictedNormY)
            if (expDist <= HIT_RADIUS_NORM && postImpactEnemyPresentCount == 0) {
                return ShotOutcome.HIT to 0.82f
            }
            val errX = explosionX!! - predictedNormX
            val errY = explosionY!! - predictedNormY
            if (errX < -AXIS_MARGIN_X) {
                return ShotOutcome.SHORT to 0.88f
            }
            if (errX > AXIS_MARGIN_X) {
                return ShotOutcome.OVERSHOOT to 0.88f
            }
            if (errY < -AXIS_MARGIN_Y) {
                return ShotOutcome.TOO_HIGH to 0.82f
            }
            if (errY > AXIS_MARGIN_Y) {
                return ShotOutcome.TOO_LOW to 0.82f
            }
            // Explosion right near target but enemy survived (armor/shield/multi-HP): treat as near-hit
            return ShotOutcome.HIT to 0.72f
        }

        // No explosion seen; evaluate projectile trajectory closest approach & endpoint
        if (trajectoryPoints.size >= 2 && closestX != null && closestY != null) {
            val lastPt = trajectoryPoints.last()
            val cX = closestX!!
            val cY = closestY!!
            if (closestDist <= HIT_RADIUS_NORM && multiFrameDisappeared) {
                return ShotOutcome.HIT to 0.80f
            }
            if (abs(cX - predictedNormX) <= 0.085f) {
                if (cY < predictedNormY - AXIS_MARGIN_Y) {
                    return ShotOutcome.TOO_HIGH to 0.72f
                }
                if (cY > predictedNormY + AXIS_MARGIN_Y) {
                    return ShotOutcome.TOO_LOW to 0.72f
                }
            }
            if (lastPt.normX < predictedNormX - AXIS_MARGIN_X) {
                return ShotOutcome.SHORT to 0.68f
            }
            if (lastPt.normX > predictedNormX + AXIS_MARGIN_X) {
                return ShotOutcome.OVERSHOOT to 0.68f
            }
        } else if (finalImpactX != null && finalImpactY != null && trajectoryPoints.isNotEmpty()) {
            val dx = finalImpactX - predictedNormX
            if (dx < -0.09f) return ShotOutcome.SHORT to 0.58f
            if (dx > 0.09f) return ShotOutcome.OVERSHOOT to 0.58f
        }

        return ShotOutcome.UNKNOWN to 0.20f
    }
}
