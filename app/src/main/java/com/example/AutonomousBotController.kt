package com.example

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

data class PlannedShot(
    val shotId: Long,
    val decision: TargetSelectionDecision,
    val swipe: SwipeVector,
    val pullRadiusH: Float,
    val angleDeg: Float,
    val detection: VisionDetectionResult,
    val postShotTaps: List<Pair<Float, Float>>,
)

sealed class ObserveStepResult {
    data object DuplicateOrStaleFrame : ObserveStepResult()
    data class NoEnemyDetected(val detection: VisionDetectionResult, val nextScanDelayMs: Long) : ObserveStepResult()
    data class ReadyToFire(val plannedShot: PlannedShot) : ObserveStepResult()
}

/**
 * Autonomous Game-Playing State Machine:
 * OBSERVE -> DETECT -> TRACK_TARGETS -> SELECT_TARGET -> PREDICT ->
 * CALCULATE_SHOT -> FIRE -> TRACK_PROJECTILE -> VERIFY_RESULT -> LEARN -> SELECT_NEXT_TARGET.
 *
 * Enforces:
 * - Single-gesture-in-flight lock (never dispatches concurrent gestures)
 * - Strict frame-sequence deduplication (never processes the same frame twice)
 * - Condition-driven Repair / Blue / Red skill usage
 * - Shot-ID correlated projectile verification and online learning
 */
class AutonomousBotController(
    private val context: Context? = null,
) {
    private val _telemetry = MutableStateFlow(BotTelemetrySnapshot())
    val telemetry: StateFlow<BotTelemetrySnapshot> = _telemetry.asStateFlow()

    private val gestureInFlight = AtomicBoolean(false)
    private val shotIdCounter = AtomicLong(0L)

    @Volatile
    var botState: BotState = BotState.IDLE
        private set

    @Volatile
    private var lastObservedFrameSeq: Long = -1L

    @Volatile
    private var currentLockedTargetId: Int = -1

    @Volatile
    private var activePlannedShot: PlannedShot? = null

    private val projectileTracker = ProjectileTracker()
    private val targetConfirmedMisses = HashMap<Int, Int>()

    // Skill & Repair cooldown tracking
    private var lastRepairTimeMs = 0L
    private var lastBlueSkillTimeMs = 0L
    private var lastRedSkillTimeMs = 0L

    private val bracketOffsets = floatArrayOf(0.035f, -0.035f, 0.065f, -0.065f)

    fun resetSession() {
        gestureInFlight.set(false)
        botState = BotState.IDLE
        lastObservedFrameSeq = -1L
        currentLockedTargetId = -1
        activePlannedShot = null
        targetConfirmedMisses.clear()
        TargetTracker.reset()
        VisionEngine.resetMotionHistory()
        publishTelemetry(
            state = BotState.IDLE,
            enemyCount = 0,
            targetId = -1,
            targetConf = 0f,
            targetX = 0f,
            targetY = 0f,
            pullRadiusH = 0f,
            angleDeg = 0f,
            cycleMs = 0L,
            healthRatio = 1.0f,
            learningStatus = "RESET",
        )
    }

    fun isGestureLocked(): Boolean = gestureInFlight.get()

    fun tryBeginGesture(): Boolean = gestureInFlight.compareAndSet(false, true)

    fun endGesture() {
        gestureInFlight.set(false)
    }

    fun startObserving() {
        transitionTo(BotState.OBSERVE)
    }

    /**
     * Executes OBSERVE -> DETECT -> TRACK_TARGETS -> SELECT_TARGET -> PREDICT -> CALCULATE_SHOT.
     */
    fun planNextActionFromFrame(
        frame: CapturedFrame,
        screenWidth: Float,
        screenHeight: Float,
        powerPercent: Int,
        nowMs: Long = System.currentTimeMillis(),
        captureModeLabel: String = "LIVE",
    ): ObserveStepResult {
        val cycleStartNs = System.nanoTime()
        if (frame.frameSequence > 0L && frame.frameSequence <= lastObservedFrameSeq) {
            return ObserveStepResult.DuplicateOrStaleFrame
        }
        if (frame.frameSequence > 0L) {
            lastObservedFrameSeq = frame.frameSequence
        }

        transitionTo(BotState.DETECT)
        val detection = VisionEngine.detectEnemies(frame)

        transitionTo(BotState.TRACK_TARGETS)
        val tracks = TargetTracker.updateTracks(detection)

        if (tracks.isEmpty()) {
            currentLockedTargetId = -1
            val cycleMs = (System.nanoTime() - cycleStartNs) / 1_000_000L
            publishTelemetry(
                state = BotState.OBSERVE,
                enemyCount = 0,
                targetId = -1,
                targetConf = 0f,
                targetX = 0f,
                targetY = 0f,
                pullRadiusH = 0f,
                angleDeg = 0f,
                cycleMs = cycleMs,
                healthRatio = detection.towerHealthRatio,
                learningStatus = "SCANNING",
                captureMode = captureModeLabel,
            )
            val delay = if (ScreenCaptureManager.isCapturing.value) FAST_IDLE_RESCAN_MS else FALLBACK_IDLE_RESCAN_MS
            return ObserveStepResult.NoEnemyDetected(detection, delay)
        }

        transitionTo(BotState.SELECT_TARGET)
        val decision = TargetTracker.selectBestTarget(
            tracks = tracks,
            currentLockedTargetId = currentLockedTargetId,
            towerHealthRatio = detection.towerHealthRatio,
            cellHitProbabilityProvider = { x, y -> SpatialMemorySolver.estimateCellConfidence(x, y) },
            timeOfFlightProvider = { x, y -> SpatialMemorySolver.estimateTimeOfFlightSec(x, y) },
        ) ?: return ObserveStepResult.NoEnemyDetected(detection, FAST_IDLE_RESCAN_MS)

        currentLockedTargetId = decision.target.id

        transitionTo(BotState.PREDICT)
        val predX = decision.predictedNormX
        val predY = decision.predictedNormY

        transitionTo(BotState.CALCULATE_SHOT)
        // Small adaptive bracket offset ONLY after verified consecutive misses on this exact targetId
        val missesForTarget = targetConfirmedMisses[decision.target.id] ?: 0
        val adaptiveOffset = if (missesForTarget >= 2) {
            1.0f + bracketOffsets[(missesForTarget - 2) % bracketOffsets.size]
        } else {
            1.0f
        }

        val swipe = SpatialMemorySolver.solveFromTarget(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            targetNormX = predX,
            targetNormY = predY,
            powerPercent = powerPercent,
            adaptiveOffset = adaptiveOffset,
        )
        val pullRadiusH = (swipe.pullRadiusPx / screenHeight).coerceIn(0.01f, 0.50f)
        val angleDeg = Math.toDegrees(swipe.launchAngleRad.toDouble()).toFloat()

        val shotId = shotIdCounter.incrementAndGet()
        val taps = evaluateSkillAndRepairTaps(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            towerHealthRatio = detection.towerHealthRatio,
            enemyCount = tracks.size,
            closestEnemyNormX = tracks.minOfOrNull { it.normX } ?: predX,
            nowMs = nowMs,
        )

        val planned = PlannedShot(
            shotId = shotId,
            decision = decision,
            swipe = swipe,
            pullRadiusH = pullRadiusH,
            angleDeg = angleDeg,
            detection = detection,
            postShotTaps = taps,
        )
        activePlannedShot = planned

        val cycleMs = (System.nanoTime() - cycleStartNs) / 1_000_000L
        publishTelemetry(
            state = BotState.FIRE,
            enemyCount = tracks.size,
            targetId = decision.target.id,
            targetConf = decision.target.confidence,
            targetX = predX,
            targetY = predY,
            pullRadiusH = pullRadiusH,
            angleDeg = angleDeg,
            cycleMs = cycleMs,
            healthRatio = detection.towerHealthRatio,
            learningStatus = "${decision.reason} | C=${(decision.expectedHitProbability * 100).toInt()}%",
            captureMode = captureModeLabel,
        )

        return ObserveStepResult.ReadyToFire(planned)
    }

    fun onShotGestureDispatched(planned: PlannedShot, launchTimeMs: Long = System.currentTimeMillis()) {
        transitionTo(BotState.TRACK_PROJECTILE)
        projectileTracker.startShot(
            shotId = planned.shotId,
            targetId = planned.decision.target.id,
            targetNormX = planned.decision.target.aimNormX,
            targetNormY = planned.decision.target.aimNormY,
            predictedNormX = planned.decision.predictedNormX,
            predictedNormY = planned.decision.predictedNormY,
            pullRadiusH = planned.pullRadiusH,
            angleDeg = planned.angleDeg,
            gestureDurationMs = planned.swipe.durationMs,
            powerPercent = 100,
            launchTimestampMs = launchTimeMs,
            lastSeenFrameSequence = lastObservedFrameSeq,
        )
    }

    /**
     * Feeds a flight frame into ProjectileTracker during TRACK_PROJECTILE / VERIFY_RESULT.
     * Returns true if frame was newly processed (false if duplicate frame).
     */
    fun processProjectileFrame(
        frame: CapturedFrame,
        nowMs: Long = frame.timestampMs,
    ): Boolean {
        if (frame.frameSequence > 0L) {
            lastObservedFrameSeq = maxOf(lastObservedFrameSeq, frame.frameSequence)
        }
        val accepted = projectileTracker.processFrame(frame, nowMs)
        if (accepted && projectileTracker.hasCompletedVerification()) {
            transitionTo(BotState.VERIFY_RESULT)
        }
        return accepted
    }

    fun isProjectileVerificationComplete(): Boolean = projectileTracker.hasCompletedVerification()

    fun latestProjectilePosition(): Pair<Float, Float>? = projectileTracker.latestTrackedPosition()

    /**
     * Completes VERIFY_RESULT -> LEARN -> SELECT_NEXT_TARGET for the active shot.
     */
    fun finalizeShotAndLearn(nowMs: Long = System.currentTimeMillis()): ShotRecord? {
        val planned = activePlannedShot ?: return null
        if (projectileTracker.currentShotId() != planned.shotId) return null

        transitionTo(BotState.VERIFY_RESULT)
        val trackerGone = TargetTracker.isTrackConfirmedGone(
            id = planned.decision.target.id,
            targetNormX = planned.decision.predictedNormX,
            targetNormY = planned.decision.predictedNormY,
        )
        val record = projectileTracker.buildFinalRecord(
            trackerConfirmedGone = trackerGone,
            timestampMs = nowMs,
        )

        transitionTo(BotState.LEARN)
        val deltaK = SpatialMemorySolver.learnFromShotRecord(record, context)

        // Update confirmed-miss map strictly from verified outcomes (NOT UNKNOWN / NOT raw target survival)
        when (record.outcome) {
            ShotOutcome.HIT -> {
                targetConfirmedMisses.remove(record.targetId)
                if (record.targetId == currentLockedTargetId) {
                    currentLockedTargetId = -1
                }
            }
            ShotOutcome.SHORT, ShotOutcome.OVERSHOOT, ShotOutcome.TOO_HIGH, ShotOutcome.TOO_LOW -> {
                if (record.outcomeConfidence >= SpatialMemorySolver.MIN_RELIABLE_LEARNING_CONFIDENCE) {
                    targetConfirmedMisses[record.targetId] = (targetConfirmedMisses[record.targetId] ?: 0) + 1
                }
            }
            ShotOutcome.UNKNOWN -> {
                // Do not alter miss streaks or calibration on unknown/unreliable outcomes
            }
        }

        val learnMsg = when {
            record.outcome == ShotOutcome.UNKNOWN -> "SKIPPED(LOW CONF)"
            record.outcome == ShotOutcome.HIT -> "REINFORCED HIT"
            abs(deltaK) > 0.0001f -> "UPDATED ${record.outcome.shortLabel}"
            else -> "NO DELTA"
        }

        transitionTo(BotState.SELECT_NEXT_TARGET)
        publishTelemetry(
            state = BotState.SELECT_NEXT_TARGET,
            enemyCount = _telemetry.value.enemyCount,
            targetId = record.targetId,
            targetConf = planned.decision.target.confidence,
            targetX = record.predictedNormX,
            targetY = record.predictedNormY,
            pullRadiusH = record.pullRadiusH,
            angleDeg = record.angleDeg,
            cycleMs = _telemetry.value.decisionCycleMs,
            healthRatio = planned.detection.towerHealthRatio,
            learningStatus = learnMsg,
        )

        activePlannedShot = null
        return record
    }

    /**
     * Condition-driven skill and repair decision (NO fixed "repair every 8 shots" heuristic).
     */
    fun evaluateSkillAndRepairTaps(
        screenWidth: Float,
        screenHeight: Float,
        towerHealthRatio: Float,
        enemyCount: Int,
        closestEnemyNormX: Float,
        nowMs: Long,
    ): List<Pair<Float, Float>> {
        val taps = ArrayList<Pair<Float, Float>>(3)

        // Repair ONLY when tower health is below threshold AND cooldown elapsed
        if (towerHealthRatio < REPAIR_HEALTH_THRESHOLD &&
            enemyCount > 0 &&
            (nowMs - lastRepairTimeMs >= REPAIR_COOLDOWN_MS)
        ) {
            lastRepairTimeMs = nowMs
            taps.add(BallisticSolver.repairPoint(screenWidth, screenHeight))
        }

        // Blue skill when crowded or enemy dangerously close to tower
        if ((enemyCount >= 2 || closestEnemyNormX < DANGER_CLOSE_X_RATIO) &&
            (nowMs - lastBlueSkillTimeMs >= BLUE_SKILL_COOLDOWN_MS)
        ) {
            lastBlueSkillTimeMs = nowMs
            taps.add(BallisticSolver.blueSkillPoint(screenWidth, screenHeight))
        }

        // Red skill only during heavy swarm or critical emergency
        if ((enemyCount >= 3 || (towerHealthRatio < CRITICAL_HEALTH_THRESHOLD && enemyCount >= 2)) &&
            (nowMs - lastRedSkillTimeMs >= RED_SKILL_COOLDOWN_MS)
        ) {
            lastRedSkillTimeMs = nowMs
            taps.add(BallisticSolver.redSkillPoint(screenWidth, screenHeight))
        }

        return taps
    }

    private fun transitionTo(next: BotState) {
        botState = next
    }

    private fun publishTelemetry(
        state: BotState,
        enemyCount: Int,
        targetId: Int,
        targetConf: Float,
        targetX: Float,
        targetY: Float,
        pullRadiusH: Float,
        angleDeg: Float,
        cycleMs: Long,
        healthRatio: Float,
        learningStatus: String,
        captureMode: String = _telemetry.value.captureModeLabel,
    ) {
        val stats = SpatialMemorySolver.currentStats()
        _telemetry.value = BotTelemetrySnapshot(
            fps = ScreenCaptureManager.measuredFps.value,
            decisionCycleMs = cycleMs,
            botState = state,
            enemyCount = enemyCount,
            currentTargetId = targetId,
            targetConfidence = targetConf,
            targetNormX = targetX,
            targetNormY = targetY,
            pullRadiusH = pullRadiusH,
            angleDeg = angleDeg,
            totalShots = stats.totalShots,
            confirmedHits = stats.confirmedHits,
            confirmedMisses = stats.confirmedMisses,
            unknownShots = stats.unknownShots,
            hitRatePercent = stats.hitRatePercent,
            lastOutcome = stats.lastOutcome,
            lastErrorText = stats.lastErrorSummary,
            lastCalibrationDelta = stats.lastCalibrationDelta,
            learningStatus = learningStatus,
            towerHealthRatio = healthRatio,
            captureModeLabel = captureMode,
        )
    }

    companion object {
        const val FAST_IDLE_RESCAN_MS = 120L
        const val FALLBACK_IDLE_RESCAN_MS = 380L
        const val REPAIR_HEALTH_THRESHOLD = 0.68f
        const val CRITICAL_HEALTH_THRESHOLD = 0.38f
        const val DANGER_CLOSE_X_RATIO = 0.54f
        const val REPAIR_COOLDOWN_MS = 9_000L
        const val BLUE_SKILL_COOLDOWN_MS = 10_000L
        const val RED_SKILL_COOLDOWN_MS = 12_000L
    }
}
