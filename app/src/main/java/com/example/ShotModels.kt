package com.example

enum class ShotOutcome(val shortLabel: String) {
    HIT("HIT"),
    SHORT("SHORT"),
    OVERSHOOT("OVER"),
    TOO_HIGH("HIGH"),
    TOO_LOW("LOW"),
    UNKNOWN("UNK"),
}

enum class BotState(val label: String) {
    IDLE("IDLE"),
    OBSERVE("OBSERVE"),
    DETECT("DETECT"),
    TRACK_TARGETS("TRACK"),
    SELECT_TARGET("SELECT"),
    PREDICT("PREDICT"),
    CALCULATE_SHOT("SOLVE"),
    FIRE("FIRE"),
    TRACK_PROJECTILE("FLIGHT"),
    VERIFY_RESULT("VERIFY"),
    LEARN("LEARN"),
    SELECT_NEXT_TARGET("NEXT"),
}

data class TrackedTarget(
    val id: Int,
    val normX: Float,
    val normY: Float,
    val aimNormX: Float,
    val aimNormY: Float,
    val vxPerSec: Float,
    val vyPerSec: Float,
    val confidence: Float,
    val ageFrames: Int,
    val missedFrames: Int,
    val isAirPlatform: Boolean,
    val hasPairedCart: Boolean,
    val isMoving: Boolean,
    val threatScore: Float,
    val pointCount: Int,
)

data class TargetSelectionDecision(
    val target: TrackedTarget,
    val predictedNormX: Float,
    val predictedNormY: Float,
    val estimatedTimeOfFlightSec: Float,
    val decisionScore: Float,
    val expectedHitProbability: Float,
    val shotCost: Float,
    val reason: String,
)

data class ProjectilePoint(
    val frameSequence: Long,
    val timestampMs: Long,
    val normX: Float,
    val normY: Float,
    val vxPerSec: Float,
    val vyPerSec: Float,
    val isExplosion: Boolean,
    val confidence: Float,
)

data class ShotRecord(
    val shotId: Long,
    val targetId: Int,
    val targetNormX: Float,
    val targetNormY: Float,
    val predictedNormX: Float,
    val predictedNormY: Float,
    val pullRadiusH: Float,
    val angleDeg: Float,
    val gestureDurationMs: Long,
    val powerPercent: Int,
    val trajectoryPoints: List<ProjectilePoint>,
    val impactX: Float?,
    val impactY: Float?,
    val closestApproachX: Float?,
    val closestApproachY: Float?,
    val closestApproachDist: Float,
    val explosionDetected: Boolean,
    val explosionX: Float?,
    val explosionY: Float?,
    val outcome: ShotOutcome,
    val outcomeConfidence: Float,
    val timestampMs: Long,
)

data class BotTelemetrySnapshot(
    val fps: Float = 0f,
    val decisionCycleMs: Long = 0L,
    val botState: BotState = BotState.IDLE,
    val enemyCount: Int = 0,
    val currentTargetId: Int = -1,
    val targetConfidence: Float = 0f,
    val targetNormX: Float = 0f,
    val targetNormY: Float = 0f,
    val pullRadiusH: Float = 0f,
    val angleDeg: Float = 0f,
    val totalShots: Int = 0,
    val confirmedHits: Int = 0,
    val confirmedMisses: Int = 0,
    val unknownShots: Int = 0,
    val hitRatePercent: Float = 0f,
    val lastOutcome: ShotOutcome = ShotOutcome.UNKNOWN,
    val lastErrorText: String = "-",
    val lastCalibrationDelta: Float = 0f,
    val learningStatus: String = "READY",
    val towerHealthRatio: Float = 1.0f,
    val captureModeLabel: String = "NONE",
)
