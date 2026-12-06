package com.example

import android.graphics.Bitmap
import android.media.Image
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CapturedFrame(
    val argbPixels: IntArray,
    val width: Int,
    val height: Int,
    val timestampMs: Long,
)

object ScreenCaptureManager {
    private val _isCapturing = MutableStateFlow(false)
    val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

    @Volatile
    private var latestFrameRef: CapturedFrame? = null

    fun setCapturing(active: Boolean) {
        _isCapturing.value = active
        if (!active) {
            latestFrameRef = null
        }
    }

    fun getLatestFrame(maxAgeMs: Long = 500L): CapturedFrame? {
        val frame = latestFrameRef ?: return null
        if (maxAgeMs > 0L && (System.currentTimeMillis() - frame.timestampMs) > maxAgeMs) {
            return null
        }
        return frame
    }

    fun updateFrame(frame: CapturedFrame) {
        latestFrameRef = frame
    }

    fun updateFromRgbaImage(image: Image, timestampMs: Long = System.currentTimeMillis()) {
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return

        val plane = image.planes.firstOrNull() ?: return
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        val totalPixels = width * height
        val argb = IntArray(totalPixels)

        var dstIndex = 0
        for (y in 0 until height) {
            val rowBase = y * rowStride
            for (x in 0 until width) {
                val offset = rowBase + x * pixelStride
                val r = buffer.get(offset).toInt() and 0xFF
                val g = buffer.get(offset + 1).toInt() and 0xFF
                val b = buffer.get(offset + 2).toInt() and 0xFF
                val a = buffer.get(offset + 3).toInt() and 0xFF
                argb[dstIndex++] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        latestFrameRef = CapturedFrame(
            argbPixels = argb,
            width = width,
            height = height,
            timestampMs = timestampMs,
        )
    }

    fun frameFromBitmap(bitmap: Bitmap, timestampMs: Long = System.currentTimeMillis()): CapturedFrame {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        return CapturedFrame(
            argbPixels = pixels,
            width = w,
            height = h,
            timestampMs = timestampMs,
        )
    }
}
