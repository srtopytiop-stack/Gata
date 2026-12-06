package com.example

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VisionEngineTest {
    private val w = 960
    private val h = 540

    @Before
    fun resetEngine() {
        VisionEngine.resetMotionHistory()
    }

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun blankPixels(): IntArray =
        IntArray(w * h) { argb(195, 215, 230) }

    private fun fillRect(
        pixels: IntArray,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        color: Int,
    ) {
        val x0 = left.toInt().coerceIn(0, w - 1)
        val x1 = right.toInt().coerceIn(x0, w)
        val y0 = top.toInt().coerceIn(0, h - 1)
        val y1 = bottom.toInt().coerceIn(y0, h)
        for (y in y0 until y1) {
            val row = y * w
            for (x in x0 until x1) {
                pixels[row + x] = color
            }
        }
    }

    private fun fillCircle(
        pixels: IntArray,
        cx: Float,
        cy: Float,
        radius: Float,
        color: Int,
    ) {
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
                if (dx * dx + dy * dy <= rSq) {
                    pixels[row + x] = color
                }
            }
        }
    }

    @Test
    fun detectEnemies_frameDifferencingIsolatesMovingEnemyAndIgnoresStaticFenceAndPortal() {
        val fenceColor = argb(18, 18, 22)
        val stickmanColor = argb(15, 15, 18)
        val cartColor = argb(145, 92, 42)
        val portalCyan = argb(40, 185, 240)

        // Frame 1: static fence at (0.46, 0.78), enemy at (0.74, 0.74), cyan portal at (0.60, 0.50)
        val f1 = blankPixels()
        fillRect(f1, w * 0.44f, h * 0.74f, w * 0.48f, h * 0.82f, fenceColor)
        fillRect(f1, w * 0.73f, h * 0.70f, w * 0.75f, h * 0.75f, stickmanColor)
        fillRect(f1, w * 0.72f, h * 0.76f, w * 0.76f, h * 0.80f, cartColor)
        fillCircle(f1, w * 0.60f, h * 0.50f, 26f, portalCyan)
        fillRect(f1, w * 0.59f, h * 0.47f, w * 0.61f, h * 0.53f, stickmanColor)
        VisionEngine.detectEnemies(CapturedFrame(f1, w, h, 1000L))

        // Frame 2 (60ms later): static fence & portal unchanged; enemy moved slightly left to 0.71
        val f2 = blankPixels()
        fillRect(f2, w * 0.44f, h * 0.74f, w * 0.48f, h * 0.82f, fenceColor)
        fillRect(f2, w * 0.70f, h * 0.70f, w * 0.72f, h * 0.75f, stickmanColor)
        fillRect(f2, w * 0.69f, h * 0.76f, w * 0.73f, h * 0.80f, cartColor)
        fillCircle(f2, w * 0.60f, h * 0.50f, 26f, portalCyan)
        fillRect(f2, w * 0.59f, h * 0.47f, w * 0.61f, h * 0.53f, stickmanColor)

        val result = VisionEngine.detectEnemies(CapturedFrame(f2, w, h, 1060L))

        assertEquals("Targets: ${result.targets}", 1, result.enemyCount)
        val target = result.targets.first()
        assertTrue(target.hasMotion)
        assertTrue(target.hasPairedCart)
        assertEquals(0.71f, target.normX, 0.03f)
    }

    @Test
    fun trackImpactFrame_tracksMovingStoneBoulderWhileIgnoringStaticGrayMountains() {
        val mountainColor = argb(86, 86, 88)
        val boulderColor = argb(80, 80, 82)

        // Frame 1: static gray mountain + boulder at (0.52, 0.42)
        val f1 = blankPixels()
        fillRect(f1, w * 0.50f, h * 0.55f, w * 0.82f, h * 0.80f, mountainColor)
        fillRect(f1, w * 0.51f, h * 0.40f, w * 0.53f, h * 0.44f, boulderColor)
        VisionEngine.trackImpactFrame(CapturedFrame(f1, w, h, 1000L), 0.75f, 0.75f)

        // Frame 2 (60ms later): mountain static, boulder flew to (0.64, 0.48)
        val f2 = blankPixels()
        fillRect(f2, w * 0.50f, h * 0.55f, w * 0.82f, h * 0.80f, mountainColor)
        fillRect(f2, w * 0.63f, h * 0.46f, w * 0.65f, h * 0.50f, boulderColor)

        val obs = VisionEngine.trackImpactFrame(CapturedFrame(f2, w, h, 1060L), 0.75f, 0.75f)

        assertTrue(obs.isMovingBoulder)
        assertFalse(obs.isExplosion)
        assertNotNull(obs.impactX)
        assertEquals(0.64f, obs.impactX!!, 0.03f)
        assertEquals(0.48f, obs.impactY!!, 0.03f)
    }

    @Test
    fun trackImpactFrame_detectsOrangeExplosionAndEnemyDisappeared() {
        val f = blankPixels()
        fillRect(f, w * 0.73f, h * 0.72f, w * 0.77f, h * 0.78f, argb(245, 145, 30))

        val obs = VisionEngine.trackImpactFrame(CapturedFrame(f, w, h, 1200L), 0.75f, 0.75f)

        assertTrue(obs.isExplosion)
        assertTrue(obs.enemyDisappeared)
        assertEquals(0.75f, obs.impactX!!, 0.03f)
        assertEquals(0.75f, obs.impactY!!, 0.03f)
    }
}
