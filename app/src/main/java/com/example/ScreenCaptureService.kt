package com.example

import android.app.Activity
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlin.math.max

class ScreenCaptureService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var captureWidth = 0
    private var captureHeight = 0
    private var captureDensityDpi = DisplayMetrics.DENSITY_DEFAULT
    private var lastFrameProcessElapsedMs = 0L

    // Adaptive frame-rate controller: starts at 30 FPS (33ms) and backs off under CPU/RAM pressure
    @Volatile
    private var adaptiveFrameIntervalMs = TARGET_30FPS_INTERVAL_MS
    private var slowFrameStreak = 0
    private var fastFrameStreak = 0
    private var activityManager: ActivityManager? = null
    private val memoryInfo = ActivityManager.MemoryInfo()

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopCaptureAndSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activityManager = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCaptureAndSelf()
            return START_NOT_STICKY
        }

        val notification = buildForegroundNotification()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            },
        )

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData = intent?.let {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                it.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                it.getParcelableExtra(EXTRA_RESULT_DATA)
            }
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            stopCaptureAndSelf()
            return START_NOT_STICKY
        }

        startProjection(resultCode, resultData)
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (mediaProjection != null) {
            recreateVirtualDisplayForCurrentOrientation()
        }
    }

    override fun onDestroy() {
        cleanupProjection()
        super.onDestroy()
    }

    private fun startProjection(resultCode: Int, resultData: Intent) {
        cleanupProjection()

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = manager.getMediaProjection(resultCode, resultData) ?: run {
            stopCaptureAndSelf()
            return
        }

        val thread = HandlerThread("CatapultCaptureThread").apply { start() }
        val handler = Handler(thread.looper)

        captureThread = thread
        captureHandler = handler
        mediaProjection = projection
        adaptiveFrameIntervalMs = TARGET_30FPS_INTERVAL_MS
        slowFrameStreak = 0
        fastFrameStreak = 0
        projection.registerCallback(projectionCallback, handler)

        setupVirtualDisplay(projection, handler)
        ScreenCaptureManager.setCapturing(true)
    }

    private fun recreateVirtualDisplayForCurrentOrientation() {
        val projection = mediaProjection ?: return
        val handler = captureHandler ?: return
        val (newW, newH, newDpi) = computeDownscaledCaptureMetrics()
        if (newW == captureWidth && newH == captureHeight) return

        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null

        captureWidth = newW
        captureHeight = newH
        captureDensityDpi = newDpi
        setupVirtualDisplay(projection, handler)
    }

    private fun setupVirtualDisplay(projection: MediaProjection, handler: Handler) {
        val (w, h, dpi) = computeDownscaledCaptureMetrics()
        captureWidth = w
        captureHeight = h
        captureDensityDpi = dpi

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener(
            { r ->
                val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastFrameProcessElapsedMs >= adaptiveFrameIntervalMs) {
                        lastFrameProcessElapsedMs = now
                        val processMs = ScreenCaptureManager.updateFromRgbaImage(image)
                        adjustCaptureCadence(processMs)
                    }
                } finally {
                    image.close()
                }
            },
            handler,
        )
        imageReader = reader

        virtualDisplay = projection.createVirtualDisplay(
            "CatapultVisionCapture",
            w,
            h,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler,
        )
    }

    private fun adjustCaptureCadence(processMs: Long) {
        var lowMem = false
        activityManager?.let { am ->
            am.getMemoryInfo(memoryInfo)
            lowMem = memoryInfo.lowMemory
        }

        if (lowMem || processMs > CPU_PRESSURE_MS) {
            slowFrameStreak++
            fastFrameStreak = 0
            if (slowFrameStreak >= 3) {
                adaptiveFrameIntervalMs = when (adaptiveFrameIntervalMs) {
                    TARGET_30FPS_INTERVAL_MS -> FALLBACK_20FPS_INTERVAL_MS
                    else -> FALLBACK_15FPS_INTERVAL_MS
                }
                slowFrameStreak = 0
            }
        } else if (processMs <= CPU_HEADROOM_MS) {
            fastFrameStreak++
            slowFrameStreak = 0
            if (fastFrameStreak >= 20 && adaptiveFrameIntervalMs > TARGET_30FPS_INTERVAL_MS) {
                adaptiveFrameIntervalMs = when (adaptiveFrameIntervalMs) {
                    FALLBACK_15FPS_INTERVAL_MS -> FALLBACK_20FPS_INTERVAL_MS
                    else -> TARGET_30FPS_INTERVAL_MS
                }
                fastFrameStreak = 0
            }
        } else {
            slowFrameStreak = 0
            fastFrameStreak = 0
        }
    }

    private fun computeDownscaledCaptureMetrics(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dpi = resources.displayMetrics.densityDpi
        val (rawW, rawH) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }

        // Downscale 2x for ultra-fast ~30 FPS CPU analysis
        val downW = max(2, rawW / 2)
        val downH = max(2, rawH / 2)
        val downDpi = max(DisplayMetrics.DENSITY_LOW, dpi / 2)
        return Triple(downW, downH, downDpi)
    }

    private fun stopCaptureAndSelf() {
        cleanupProjection()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupProjection() {
        ScreenCaptureManager.setCapturing(false)
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection?.stop()
        mediaProjection = null
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.capture_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        nm.createNotificationChannel(channel)
    }

    private fun buildForegroundNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.capture_notification_text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "catapult_screen_capture"
        private const val NOTIFICATION_ID = 4102
        private const val TARGET_30FPS_INTERVAL_MS = 33L
        private const val FALLBACK_20FPS_INTERVAL_MS = 50L
        private const val FALLBACK_15FPS_INTERVAL_MS = 66L
        private const val CPU_PRESSURE_MS = 24L
        private const val CPU_HEADROOM_MS = 12L
        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val ACTION_STOP = "com.example.action.STOP_SCREEN_CAPTURE"

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
