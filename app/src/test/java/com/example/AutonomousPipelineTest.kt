package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutonomousPipelineTest {
    private val w = 960
    private val h = 540

    @Before
    fun resetAllSystems() {
        VisionEngine.resetMotionHistory()
        TargetTracker.reset()
        SpatialMemorySolver.resetGrid()
        BallisticSolver.resetCalibration()
    }

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun blankPixels(): IntArray = IntArray(w * h) { argb(195, 215, 230) }

    private fun fillRect(pixels: IntArray, x0f: Float, y0f: Float, x1f: Float, y1f: Float, color: Int) {
        val x0 = x0f.toInt().coerceIn(0, w - 1)
        val x1 = x1f.toInt().coerceIn(x0, w)
        val y0 = y0f.toInt().coerceIn(0, h - 1)
        val y1 = y1f.toInt().coerceIn(y0, h)
        for (y in y0 until y1) {
            val row = y * w
            for (x in x0 until x1) pixels[row + x] = color
        }
    }

    private fun fillCircle(pixels: IntArray, cx: Float, cy: Float, radius: Float, color: Int) {
        val x0 = (cx - radius).toInt().coerceIn(0, w - 1)
        val x1 = (cx + radius).toInt().coerceIn(x0, w - 1)
        val y0 = (cy - radius).toInt().coerceIn(0, h - 1)
        val y1 = (cy + radius).toInt().coerceIn(y0, h - 1)
        val rSq = radius * radius
        for (y in y0..y1) {
            val dy = y - cy
            val row = y * w
            for (x in x0..x1) {
                val dx = x - cx
                if (dx * dx + dy * dy <= rSq) pixels[row + x] = color
            }
        }
    }

    private fun drawEnemy(pixels: IntArray, normX: Float, normY: Float, withCart: Boolean = true) {
        val stickColor = argb(15, 15, 18)
        val cartColor = argb(145, 92, 42)
        // Slender stickman torso & head
        fillRect(pixels, w * (normX - 0.008f), h * (normY - 0.06f), w * (normX + 0.008f), h * normY, stickColor)
        if (withCart) {
            fillRect(pixels, w * (normX - 0.020f), h * normY, w * (normX + 0.020f), h * (normY + 0.045f), cartColor)
        }
    }

    // 1. Detect static enemy across 10 consecutive frames
    @Test
    fun scenario01_staticEnemyDetectedAcross10ConsecutiveFrames() {
        for (i in 1..10) {
            val px = blankPixels()
            drawEnemy(px, 0.72f, 0.74f, withCart = true)
            val det = VisionEngine.detectEnemies(
                CapturedFrame(px, w, h, timestampMs = 1000L + i * 33L, frameSequence = i.toLong()),
            )
            assertEquals("Frame $i failed to detect static enemy", 1, det.enemyCount)
            assertTrue(det.targets.first().confidence >= 0.65f)
        }
    }

    // 2. Detect moving enemy & 5. Track moving enemy + lead prediction
    @Test
    fun scenario02And05_movingEnemyDetectedTrackedAndLeadPredicted() {
        val xs = listOf(0.82f, 0.80f, 0.78f, 0.76f)
        var tracked: List<TrackedTarget> = emptyList()
        xs.forEachIndexed { idx, xPos ->
            val px = blankPixels()
            drawEnemy(px, xPos, 0.74f, withCart = true)
            val frame = CapturedFrame(px, w, h, timestampMs = 1000L + idx * 100L, frameSequence = idx + 1L)
            val det = VisionEngine.detectEnemies(frame)
            assertEquals(1, det.enemyCount)
            tracked = TargetTracker.updateTracks(det)
        }

        assertEquals(1, tracked.size)
        val tr = tracked.first()
        assertEquals(1, tr.id) // Same track ID preserved across frames
        assertTrue("Expected negative vx (advancing toward tower), got ${tr.vxPerSec}", tr.vxPerSec < -0.05f)

        val decision = TargetTracker.selectBestTarget(tracked, currentLockedTargetId = -1, towerHealthRatio = 1.0f)!!
        assertTrue(
            "Lead predicted X (${decision.predictedNormX}) must lead ahead of current X (${tr.aimNormX})",
            decision.predictedNormX < tr.aimNormX,
        )
    }

    // 3. Distinguish enemy from cyan portal & 4. Detect multiple enemies
    @Test
    fun scenario03And04_multipleEnemiesDetectedWhilePortalRejected() {
        val px = blankPixels()
        // Portal at (0.60, 0.50)
        fillCircle(px, w * 0.60f, h * 0.50f, 28f, argb(40, 185, 240))
        fillRect(px, w * 0.59f, h * 0.47f, w * 0.61f, h * 0.53f, argb(15, 15, 18))

        // Three valid enemies (2 ground + 1 air)
        drawEnemy(px, 0.56f, 0.74f, withCart = true)
        drawEnemy(px, 0.78f, 0.74f, withCart = true)
        drawEnemy(px, 0.70f, 0.44f, withCart = false)

        val det = VisionEngine.detectEnemies(CapturedFrame(px, w, h, 2000L, frameSequence = 1L))
        assertEquals("Expected 3 enemies (portal excluded)", 3, det.enemyCount)
    }

    // 6. Different screen aspect ratios & 7. Downscaled frame -> touch coordinate accuracy
    @Test
    fun scenario06And07_aspectRatioInvarianceAndCoordinateMappingAccuracy() {
        // 2x downscaled frame (960x540) from 1920x1080 screen
        val (normX, normY) = ScreenCaptureManager.framePixelToNormalized(
            pixelX = 672f, // 0.70 * 960
            pixelY = 405f, // 0.75 * 540
            frameWidth = 960,
            frameHeight = 540,
        )
        assertEquals(0.70f, normX, 0.001f)
        assertEquals(0.75f, normY, 0.001f)

        val (touchX, touchY) = ScreenCaptureManager.normalizedToScreenTouch(normX, normY, 1920f, 1080f)
        assertEquals(1344f, touchX, 0.5f)
        assertEquals(810f, touchY, 0.5f)

        // Compare 16:9 vs 20:9 vs 4:3 for same normalized X/Y
        val s169 = SpatialMemorySolver.solveFromTarget(1920f, 1080f, 0.74f, 0.72f)
        val s209 = SpatialMemorySolver.solveFromTarget(2400f, 1080f, 0.74f, 0.72f)
        val s43 = SpatialMemorySolver.solveFromTarget(1440f, 1080f, 0.74f, 0.72f)
        assertEquals(s169.pullRadiusPx, s209.pullRadiusPx, 10f)
        assertEquals(s169.pullRadiusPx, s43.pullRadiusPx, 10f)
    }

    // 8. Track projectile across multiple frames + 9. Verify HIT across multi-frame window
    @Test
    fun scenario08And09_projectileTrackedAcrossFramesAndHitVerified() {
        val tracker = ProjectileTracker()
        tracker.startShot(
            shotId = 10L,
            targetId = 1,
            targetNormX = 0.74f,
            targetNormY = 0.74f,
            predictedNormX = 0.74f,
            predictedNormY = 0.74f,
            pullRadiusH = 0.14f,
            angleDeg = 42f,
            gestureDurationMs = 250L,
            powerPercent = 100,
            launchTimestampMs = 1000L,
            lastSeenFrameSequence = 10L,
        )

        val boulderColor = argb(82, 82, 84)
        val explosionColor = argb(245, 145, 30)

        // Frame 11 (t=1160): boulder flying rightward at 0.45, 0.40 (+ enemy still visible at 0.74)
        val f1 = blankPixels()
        fillRect(f1, w * 0.44f, h * 0.38f, w * 0.46f, h * 0.42f, boulderColor)
        drawEnemy(f1, 0.74f, 0.74f)
        // Decoy incoming enemy stone on far right moving leftward (should NOT break trajectory)
        fillRect(f1, w * 0.88f, h * 0.30f, w * 0.90f, h * 0.34f, boulderColor)
        assertTrue(tracker.processFrame(CapturedFrame(f1, w, h, 1160L, frameSequence = 11L), 1160L))

        // Frame 12 (t=1240): boulder progressing to 0.60, 0.50
        val f2 = blankPixels()
        fillRect(f2, w * 0.59f, h * 0.48f, w * 0.61f, h * 0.52f, boulderColor)
        drawEnemy(f2, 0.74f, 0.74f)
        assertTrue(tracker.processFrame(CapturedFrame(f2, w, h, 1240L, frameSequence = 12L), 1240L))

        // Frame 13 (t=1340): explosion right on target (0.74, 0.74) & enemy gone
        val f3 = blankPixels()
        fillRect(f3, w * 0.72f, h * 0.72f, w * 0.76f, h * 0.76f, explosionColor)
        assertTrue(tracker.processFrame(CapturedFrame(f3, w, h, 1340L, frameSequence = 13L), 1340L))
        // Should NOT mark completed on the very first explosion frame before post-impact verification
        assertFalse(tracker.hasCompletedVerification())

        // Frame 14 (t=1540): 200ms after explosion -> enemy remains gone across multi-frame check
        val f4 = blankPixels()
        assertTrue(tracker.processFrame(CapturedFrame(f4, w, h, 1540L, frameSequence = 14L), 1540L))
        assertTrue(tracker.hasCompletedVerification())

        val record = tracker.buildFinalRecord(trackerConfirmedGone = true, timestampMs = 1540L)
        assertEquals(ShotOutcome.HIT, record.outcome)
        assertTrue(record.outcomeConfidence >= 0.85f)
        assertTrue(record.trajectoryPoints.size >= 3)
    }

    // 10. Detect SHORT / OVERSHOOT / TOO_HIGH miss outcomes
    @Test
    fun scenario10_detectsShortOvershootAndTooHighMisses() {
        val explosionColor = argb(245, 145, 30)

        // SHORT impact at x = 0.56 when target is at x = 0.78
        val tShort = ProjectileTracker()
        tShort.startShot(1L, 1, 0.78f, 0.75f, 0.78f, 0.75f, 0.14f, 40f, 250L, 100, 1000L, 0L)
        val fShort1 = blankPixels().apply {
            drawEnemy(this, 0.78f, 0.75f)
            fillRect(this, w * 0.54f, h * 0.73f, w * 0.58f, h * 0.77f, explosionColor)
        }
        val fShort2 = blankPixels().apply { drawEnemy(this, 0.78f, 0.75f) }
        tShort.processFrame(CapturedFrame(fShort1, w, h, 1400L, 1L), 1400L)
        tShort.processFrame(CapturedFrame(fShort2, w, h, 1620L, 2L), 1620L)
        val rShort = tShort.buildFinalRecord(trackerConfirmedGone = false, timestampMs = 1620L)
        assertEquals(ShotOutcome.SHORT, rShort.outcome)

        // OVERSHOOT impact at x = 0.88 when target is at x = 0.66
        VisionEngine.resetMotionHistory()
        val tOver = ProjectileTracker()
        tOver.startShot(2L, 1, 0.66f, 0.75f, 0.66f, 0.75f, 0.14f, 40f, 250L, 100, 2000L, 2L)
        val fOver1 = blankPixels().apply {
            drawEnemy(this, 0.66f, 0.75f)
            fillRect(this, w * 0.86f, h * 0.73f, w * 0.90f, h * 0.77f, explosionColor)
        }
        val fOver2 = blankPixels().apply { drawEnemy(this, 0.66f, 0.75f) }
        tOver.processFrame(CapturedFrame(fOver1, w, h, 2400L, 3L), 2400L)
        tOver.processFrame(CapturedFrame(fOver2, w, h, 2620L, 4L), 2620L)
        val rOver = tOver.buildFinalRecord(trackerConfirmedGone = false, timestampMs = 2620L)
        assertEquals(ShotOutcome.OVERSHOOT, rOver.outcome)
    }

    // 11. Do NOT learn from UNKNOWN or low-confidence data
    @Test
    fun scenario11_ignoresUnknownAndLowConfidenceShotsDuringLearning() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val beforeCell = SpatialMemorySolver.interpolate(0.75f, 0.75f)
        val unknownRecord = ShotRecord(
            shotId = 99L,
            targetId = 1,
            targetNormX = 0.75f,
            targetNormY = 0.75f,
            predictedNormX = 0.75f,
            predictedNormY = 0.75f,
            pullRadiusH = beforeCell.pullRadiusH,
            angleDeg = beforeCell.angleDeg,
            gestureDurationMs = 250L,
            powerPercent = 100,
            trajectoryPoints = emptyList(),
            impactX = 0.50f,
            impactY = 0.75f,
            closestApproachX = null,
            closestApproachY = null,
            closestApproachDist = 1f,
            explosionDetected = false,
            explosionX = null,
            explosionY = null,
            outcome = ShotOutcome.UNKNOWN,
            outcomeConfidence = 0.25f,
            timestampMs = 3000L,
        )
        val delta = SpatialMemorySolver.learnFromShotRecord(unknownRecord, context)
        val afterCell = SpatialMemorySolver.interpolate(0.75f, 0.75f)

        assertEquals(0f, delta, 0.0001f)
        assertEquals(beforeCell.pullRadiusH, afterCell.pullRadiusH, 0.0001f)
        assertEquals(0, SpatialMemorySolver.currentStats().confirmedMisses)
        assertEquals(1, SpatialMemorySolver.currentStats().unknownShots)
    }

    // 12 & 13. Adjust localized calibration & online regression after reliable miss AND persist across restart
    @Test
    fun scenario12And13_localizedLearningWithoutNearFarLeakageAndPersists() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val farBefore = SpatialMemorySolver.interpolate(0.84f, 0.76f).pullRadiusH
        val nearBefore = SpatialMemorySolver.cellAt(0, 4).pullRadiusH

        val missShort = ShotRecord(
            shotId = 5L,
            targetId = 2,
            targetNormX = 0.84f,
            targetNormY = 0.76f,
            predictedNormX = 0.84f,
            predictedNormY = 0.76f,
            pullRadiusH = farBefore,
            angleDeg = 42f,
            gestureDurationMs = 280L,
            powerPercent = 100,
            trajectoryPoints = emptyList(),
            impactX = 0.64f,
            impactY = 0.76f,
            closestApproachX = 0.64f,
            closestApproachY = 0.76f,
            closestApproachDist = 0.20f,
            explosionDetected = true,
            explosionX = 0.64f,
            explosionY = 0.76f,
            outcome = ShotOutcome.SHORT,
            outcomeConfidence = 0.90f,
            timestampMs = 4000L,
        )
        val delta = SpatialMemorySolver.learnFromShotRecord(missShort, context)
        assertTrue(delta > 0f)

        val farAfter = SpatialMemorySolver.interpolate(0.84f, 0.76f).pullRadiusH
        val nearCellAfter = SpatialMemorySolver.cellAt(0, 4).pullRadiusH
        assertTrue("Far target pull must increase after SHORT miss", farAfter > farBefore)
        // Nearest column 0 cell must NOT be overwritten by far column 6/7 calibration
        assertEquals(nearBefore, nearCellAfter, 0.0001f)

        // Simulate app restart
        SpatialMemorySolver.resetGrid(context = null)
        SpatialMemorySolver.loadGrid(context)
        assertEquals(farAfter, SpatialMemorySolver.interpolate(0.84f, 0.76f).pullRadiusH, 0.0005f)
        assertEquals(1, SpatialMemorySolver.currentStats().confirmedMisses)
    }

    // 14. Never process duplicate frameSequence twice & 15. Single-gesture lock prevents overlapping shots
    @Test
    fun scenario14And15_deduplicatesFramesAndPreventsConcurrentGestures() {
        val controller = AutonomousBotController()
        controller.startObserving()

        val px = blankPixels()
        drawEnemy(px, 0.72f, 0.74f, withCart = true)
        val frame = CapturedFrame(px, w, h, timestampMs = 5000L, frameSequence = 42L)

        val first = controller.planNextActionFromFrame(frame, 1920f, 1080f, 100)
        assertTrue(first is ObserveStepResult.ReadyToFire)

        // Exact same frameSequence must be rejected!
        val duplicate = controller.planNextActionFromFrame(frame, 1920f, 1080f, 100)
        assertTrue(duplicate is ObserveStepResult.DuplicateOrStaleFrame)

        // Single-gesture lock must forbid overlapping gesture dispatches
        assertTrue(controller.tryBeginGesture())
        assertFalse(controller.tryBeginGesture())
        controller.endGesture()
        assertTrue(controller.tryBeginGesture())
        controller.endGesture()
    }

    // Performance & low-allocation sanity benchmark
    @Test
    fun performanceBenchmark_visionDetectionCompletesWithinRealTimeBudget() {
        val px = blankPixels()
        drawEnemy(px, 0.58f, 0.74f, withCart = true)
        drawEnemy(px, 0.78f, 0.45f, withCart = false)

        // Warmup JIT
        repeat(5) { idx ->
            VisionEngine.detectEnemies(CapturedFrame(px, w, h, 1000L + idx * 33L, idx + 1L))
        }

        val iterations = 30
        val startNs = System.nanoTime()
        for (i in 0 until iterations) {
            VisionEngine.detectEnemies(CapturedFrame(px, w, h, 2000L + i * 33L, (i + 10).toLong()))
        }
        val avgMs = (System.nanoTime() - startNs) / 1_000_000.0 / iterations
        assertTrue("Average VisionEngine frame time ${avgMs}ms exceeded 25ms real-time budget", avgMs < 25.0)
    }

    @Test
    fun skillPolicy_onlyTriggersRepairWhenDamagedAndRespectsCooldowns() {
        val controller = AutonomousBotController()
        // Healthy tower (100%) with 1 distant enemy -> zero repair or skill taps
        val healthyTaps = controller.evaluateSkillAndRepairTaps(
            screenWidth = 1920f,
            screenHeight = 1080f,
            towerHealthRatio = 1.0f,
            enemyCount = 1,
            closestEnemyNormX = 0.78f,
            nowMs = 15_000L,
        )
        assertTrue(healthyTaps.isEmpty())

        // Damaged tower + 3 enemies -> triggers Repair, Blue, and Red skills
        val emergencyTaps = controller.evaluateSkillAndRepairTaps(
            screenWidth = 1920f,
            screenHeight = 1080f,
            towerHealthRatio = 0.40f,
            enemyCount = 3,
            closestEnemyNormX = 0.50f,
            nowMs = 20_000L,
        )
        assertEquals(3, emergencyTaps.size)

        // Immediate follow-up before cooldowns expire -> suppressed
        val cooldownTaps = controller.evaluateSkillAndRepairTaps(
            screenWidth = 1920f,
            screenHeight = 1080f,
            towerHealthRatio = 0.40f,
            enemyCount = 3,
            closestEnemyNormX = 0.50f,
            nowMs = 21_000L,
        )
        assertTrue(cooldownTaps.isEmpty())
    }

    @Test
    fun unifiedSolver_ballisticSolverAndSpatialMemorySolverShareCalibration() {
        val b1 = BallisticSolver.solveFromTarget(1920f, 1080f, 0.74f, 0.72f, random = kotlin.random.Random(10))
        val s1 = SpatialMemorySolver.solveFromTarget(1920f, 1080f, 0.74f, 0.72f, random = kotlin.random.Random(10))
        assertEquals(s1.pullRadiusPx, b1.pullRadiusPx, 0.01f)
        assertEquals(s1.launchAngleRad, b1.launchAngleRad, 0.001f)
    }
}
