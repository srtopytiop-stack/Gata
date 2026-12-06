package com.example

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EnemyDetectorTest {
    private fun createBlankBattleBitmap(width: Int = 1920, height: Int = 1080): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(195, 215, 230))
        return bitmap
    }

    private fun fillRect(
        bitmap: Bitmap,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        color: Int,
    ) {
        val x0 = left.roundToInt().coerceIn(0, bitmap.width - 1)
        val x1 = right.roundToInt().coerceIn(x0, bitmap.width)
        val y0 = top.roundToInt().coerceIn(0, bitmap.height - 1)
        val y1 = bottom.roundToInt().coerceIn(y0, bitmap.height)
        val w = x1 - x0
        val h = y1 - y0
        if (w <= 0 || h <= 0) return
        val row = IntArray(w * h) { color }
        bitmap.setPixels(row, 0, w, x0, y0, w, h)
    }

    private fun fillCircle(
        bitmap: Bitmap,
        centerX: Float,
        centerY: Float,
        radius: Float,
        color: Int,
    ) {
        val x0 = (centerX - radius).roundToInt().coerceIn(0, bitmap.width - 1)
        val x1 = (centerX + radius).roundToInt().coerceIn(x0, bitmap.width - 1)
        val y0 = (centerY - radius).roundToInt().coerceIn(0, bitmap.height - 1)
        val y1 = (centerY + radius).roundToInt().coerceIn(y0, bitmap.height - 1)
        val rSq = radius * radius
        for (y in y0..y1) {
            val dy = y - centerY
            for (x in x0..x1) {
                val dx = x - centerX
                if (dx * dx + dy * dy <= rSq) {
                    bitmap.setPixel(x, y, color)
                }
            }
        }
    }

    private fun drawDarkEnemy(bitmap: Bitmap, centerX: Float, centerY: Float, radius: Float = 24f) {
        fillRect(
            bitmap = bitmap,
            left = centerX - radius,
            top = centerY - radius * 1.4f,
            right = centerX + radius,
            bottom = centerY + radius * 1.4f,
            color = Color.rgb(20, 20, 25),
        )
    }

    private fun drawBrownCart(bitmap: Bitmap, centerX: Float, centerY: Float, halfW: Float = 32f, halfH: Float = 18f) {
        fillRect(
            bitmap = bitmap,
            left = centerX - halfW,
            top = centerY - halfH,
            right = centerX + halfW,
            bottom = centerY + halfH,
            color = Color.rgb(145, 92, 42),
        )
    }

    private fun drawHealthBar(bitmap: Bitmap, fillRatio: Float) {
        val xMin = bitmap.width * EnemyDetector.HUD_HEALTH_X_MIN_RATIO
        val xMax = bitmap.width * EnemyDetector.HUD_HEALTH_X_MAX_RATIO
        val yMin = bitmap.height * EnemyDetector.HUD_HEALTH_Y_MIN_RATIO
        val yMax = bitmap.height * EnemyDetector.HUD_HEALTH_Y_MAX_RATIO
        fillRect(bitmap, xMin, yMin, xMax, yMax, Color.rgb(40, 40, 45))

        if (fillRatio > 0f) {
            val fillEnd = xMin + (xMax - xMin) * fillRatio.coerceIn(0f, 1f)
            fillRect(bitmap, xMin, yMin, fillEnd, yMax, Color.rgb(220, 35, 35))
        }
    }

    @Test
    fun detectEnemies_ignoresCyanBlackHolePortalAndTinyMidAirBoulder() {
        val bitmap = createBlankBattleBitmap()
        drawHealthBar(bitmap, 1.0f)

        // 1. Black-hole portal: dark core surrounded by bright cyan ring
        val portalX = bitmap.width * 0.65f
        val portalY = bitmap.height * 0.50f
        fillCircle(bitmap, portalX, portalY, 48f, Color.rgb(40, 185, 240))
        drawDarkEnemy(bitmap, portalX, portalY, radius = 22f)

        // 2. Tiny boulder in mid-air (only ~8x8 px)
        fillRect(
            bitmap = bitmap,
            left = bitmap.width * 0.55f,
            top = bitmap.height * 0.35f,
            right = bitmap.width * 0.55f + 8f,
            bottom = bitmap.height * 0.35f + 8f,
            color = Color.rgb(25, 25, 25),
        )

        val result = EnemyDetector.analyzeBitmap(bitmap)
        bitmap.recycle()

        assertEquals(0, result.enemyCount)
        assertTrue(result.targets.isEmpty())
    }

    @Test
    fun detectEnemies_prioritizesPairedStickmanAndCartOverFarLoneEnemy() {
        val bitmap = createBlankBattleBitmap()
        drawHealthBar(bitmap, 0.85f)

        // Far lone enemy on right
        drawDarkEnemy(bitmap, bitmap.width * 0.86f, bitmap.height * 0.78f)

        // Closer stickman directly above warm brown cart
        val closeX = bitmap.width * 0.52f
        drawDarkEnemy(bitmap, closeX, bitmap.height * 0.71f)
        drawBrownCart(bitmap, closeX, bitmap.height * 0.78f)

        val result = EnemyDetector.analyzeBitmap(bitmap)
        bitmap.recycle()

        assertEquals("Targets: ${result.targets}", 2, result.enemyCount)
        val primary = result.targets.first()
        assertTrue(primary.hasPairedCart)
        assertEquals(0.52f, primary.normX, 0.03f)
        assertFalse(primary.isAirPlatform)
    }

    @Test
    fun detectEnemies_prioritizesFloatingPlatformOverLowerGroundAtSimilarDistance() {
        val bitmap = createBlankBattleBitmap()
        drawHealthBar(bitmap, 0.50f)

        // Ground enemy
        drawDarkEnemy(bitmap, bitmap.width * 0.70f, bitmap.height * 0.78f)
        // Floating platform enemy at same X
        drawDarkEnemy(bitmap, bitmap.width * 0.70f, bitmap.height * 0.42f)

        val result = EnemyDetector.analyzeBitmap(bitmap)
        bitmap.recycle()

        assertEquals("Targets: ${result.targets}", 2, result.enemyCount)
        assertTrue(result.targets.first().isAirPlatform)
        assertEquals(0.50f, result.towerHealthRatio, 0.08f)
    }

    @Test
    fun estimateTowerHealthRatio_detectsLowHealthBelowThreshold() {
        val bitmap = createBlankBattleBitmap()
        drawHealthBar(bitmap, 0.40f)

        val result = EnemyDetector.analyzeBitmap(bitmap)
        bitmap.recycle()

        assertTrue("Expected health < 0.65f, got ${result.towerHealthRatio}", result.towerHealthRatio < 0.65f)
        assertEquals(0.40f, result.towerHealthRatio, 0.08f)
    }
}
