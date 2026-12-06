package com.example

import android.graphics.Bitmap
import android.media.Image
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

data class CapturedFrame(
    val argbPixels: IntArray,
    val width: Int,
    val height: Int,
    val timestampMs: Long,
    val frameSequence: Long = 0L,
    val processingTimeMs: Long = 0L,
)

object ScreenCaptureManager {
    private const val BUFFER_POOL_SIZE = 4

    private val _isCapturing = MutableStateFlow(false)
    val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

    private val _measuredFps = MutableStateFlow(0f)
    val measuredFps: StateFlow<Float> = _measuredFps.asStateFlow()

    private val sequenceCounter = AtomicLong(0L)
    private val poolLock = Any()
    private val pixelPool = arrayOfNulls<IntArray>(BUFFER_POOL_SIZE)
    private var poolWidth = 0
    private var poolHeight = 0
    private var poolCursor = 0
    private var lastFrameTimestampMs = 0L

    @Volatile
    private var latestFrameRef: CapturedFrame? = null

    fun setCapturing(active: Boolean) {
        _isCapturing.value = active
        if (!active) {
            latestFrameRef = null
            _measuredFps.value = 0f
            lastFrameTimestampMs = 0L
        }
    }

    fun getLatestFrame(maxAgeMs: Long = 500L): CapturedFrame? {
        val frame = latestFrameRef ?: return null
        if (maxAgeMs > 0L && (System.currentTimeMillis() - frame.timestampMs) > maxAgeMs) {
            return null
        }
        return frame
    }

    fun getLatestFrameIfNew(lastSeenSequence: Long, maxAgeMs: Long = 500L): CapturedFrame? {
        val frame = getLatestFrame(maxAgeMs) ?: return null
        return if (frame.frameSequence > lastSeenSequence) frame else null
    }

    fun currentFrameSequence(): Long = latestFrameRef?.frameSequence ?: 0L

    fun updateFrame(frame: CapturedFrame) {
        val seq = if (frame.frameSequence > 0L) frame.frameSequence else sequenceCounter.incrementAndGet()
        val stamped = if (frame.frameSequence == seq) frame else frame.copy(frameSequence = seq)
        updateFpsEstimate(stamped.timestampMs)
        latestFrameRef = stamped
    }

    fun updateFromRgbaImage(image: Image, timestampMs: Long = System.currentTimeMillis()): Long {
        val startNs = System.nanoTime()
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return 0L

        val plane = image.planes.firstOrNull() ?: return 0L
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        val argb = acquirePooledBuffer(width, height)

        if (pixelStride == 4) {
            // Fast path for tightly packed 4-byte RGBA_8888 planes
            var dstIndex = 0
            for (y in 0 until height) {
                val rowBase = y * rowStride
                var offset = rowBase
                for (x in 0 until width) {
                    val r = buffer.get(offset).toInt() and 0xFF
                    val g = buffer.get(offset + 1).toInt() and 0xFF
                    val b = buffer.get(offset + 2).toInt() and 0xFF
                    val a = buffer.get(offset + 3).toInt() and 0xFF
                    argb[dstIndex++] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    offset += 4
                }
            }
        } else {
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
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        val seq = sequenceCounter.incrementAndGet()
        updateFpsEstimate(timestampMs)
        latestFrameRef = CapturedFrame(
            argbPixels = argb,
            width = width,
            height = height,
            timestampMs = timestampMs,
            frameSequence = seq,
            processingTimeMs = elapsedMs,
        )
        return elapsedMs
    }

    fun frameFromBitmap(bitmap: Bitmap, timestampMs: Long = System.currentTimeMillis()): CapturedFrame {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = acquirePooledBuffer(w, h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val seq = sequenceCounter.incrementAndGet()
        return CapturedFrame(
            argbPixels = pixels,
            width = w,
            height = h,
            timestampMs = timestampMs,
            frameSequence = seq,
        )
    }

    fun framePixelToNormalized(
        pixelX: Float,
        pixelY: Float,
        frameWidth: Int,
        frameHeight: Int,
    ): Pair<Float, Float> {
        if (frameWidth <= 0 || frameHeight <= 0) return 0f to 0f
        val normX = (pixelX / frameWidth.toFloat()).coerceIn(0f, 1f)
        val normY = (pixelY / frameHeight.toFloat()).coerceIn(0f, 1f)
        return normX to normY
    }

    fun normalizedToScreenTouch(
        normX: Float,
        normY: Float,
        screenWidth: Float,
        screenHeight: Float,
    ): Pair<Float, Float> {
        val x = (normX.coerceIn(0f, 1f) * screenWidth).coerceIn(1f, (screenWidth - 1f).coerceAtLeast(1f))
        val y = (normY.coerceIn(0f, 1f) * screenHeight).coerceIn(1f, (screenHeight - 1f).coerceAtLeast(1f))
        return x to y
    }

    private fun acquirePooledBuffer(width: Int, height: Int): IntArray = synchronized(poolLock) {
        val needed = width * height
        if (poolWidth != width || poolHeight != height) {
            for (i in 0 until BUFFER_POOL_SIZE) {
                pixelPool[i] = null
            }
            poolWidth = width
            poolHeight = height
            poolCursor = 0
        }
        val idx = poolCursor
        poolCursor = (poolCursor + 1) % BUFFER_POOL_SIZE
        val existing = pixelPool[idx]
        if (existing != null && existing.size == needed) {
            existing
        } else {
            IntArray(needed).also { pixelPool[idx] = it }
        }
    }

    private fun updateFpsEstimate(timestampMs: Long) {
        val prev = lastFrameTimestampMs
        lastFrameTimestampMs = timestampMs
        if (prev > 0L && timestampMs > prev) {
            val dtMs = (timestampMs - prev).coerceAtLeast(1L)
            val instantFps = (1000f / dtMs.toFloat()).coerceIn(1f, 60f)
            val current = _measuredFps.value
            _measuredFps.value = if (current <= 0f) instantFps else (current * 0.78f + instantFps * 0.22f)
        }
    }
}
