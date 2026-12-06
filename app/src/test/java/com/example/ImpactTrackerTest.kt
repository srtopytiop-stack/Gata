package com.example

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImpactTrackerTest {
    private fun createBlankBitmap(width: Int = 1920, height: Int = 1080): Bitmap {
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

    @Test
    fun analyzeBitmap_detectsExplosionAndConfirmsEnemyDisappeared() {
        val bitmap = createBlankBitmap()
        val expX = bitmap.width * 0.72f
        val expY = bitmap.height * 0.78f
        fillRect(bitmap, expX - 24f, expY - 24f, expX + 24f, expY + 24f, Color.rgb(245, 140, 25))

        val obs = ImpactTracker.analyzeBitmap(bitmap, targetNormX = 0.72f, targetNormY = 0.78f)
        bitmap.recycle()

        assertTrue(obs.isExplosion)
        assertTrue(obs.enemyDisappeared)
        assertNotNull(obs.impactX)
        assertNotNull(obs.impactY)
        assertEquals(0.72f, obs.impactX!!, 0.02f)
        assertEquals(0.78f, obs.impactY!!, 0.02f)
    }

    @Test
    fun analyzeBitmap_detectsCompactFlyingBoulderWhileIgnoringLargeBackgroundMountain() {
        val bitmap = createBlankBitmap()
        // Large gray background mountain along lower horizon (should be excluded)
        fillRect(bitmap, 1000f, 640f, 1500f, 840f, Color.rgb(85, 85, 88))

        // Compact flying stone boulder in mid-air at (0.62, 0.45)
        val bx = bitmap.width * 0.62f
        val by = bitmap.height * 0.45f
        fillRect(bitmap, bx - 12f, by - 12f, bx + 12f, by + 12f, Color.rgb(82, 82, 84))

        // Surviving enemy at (0.76, 0.78)
        val ex = bitmap.width * 0.76f
        val ey = bitmap.height * 0.78f
        fillRect(bitmap, ex - 20f, ey - 26f, ex + 20f, ey + 26f, Color.rgb(20, 20, 22))

        val obs = ImpactTracker.analyzeBitmap(bitmap, targetNormX = 0.76f, targetNormY = 0.78f)
        bitmap.recycle()

        assertFalse(obs.isExplosion)
        assertFalse(obs.enemyDisappeared)
        assertNotNull(obs.impactX)
        assertEquals(0.62f, obs.impactX!!, 0.02f)
        assertEquals(0.45f, obs.impactY!!, 0.02f)
    }
}
