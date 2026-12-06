package com.example

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.RequiresApi
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class CatapultAccessibilityService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val visionExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var rootOverlay: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var targetMarkerView: TextView? = null
    private var targetMarkerParams: WindowManager.LayoutParams? = null
    private var impactMarkerView: TextView? = null
    private var impactMarkerParams: WindowManager.LayoutParams? = null

    private lateinit var dragHandleView: TextView
    private lateinit var playPauseView: TextView
    private lateinit var modeView: TextView
    private lateinit var enemyCountView: TextView
    private lateinit var learnedFactorView: TextView
    private lateinit var resetCalibrationView: TextView
    private lateinit var powerMinusView: TextView
    private lateinit var powerValueView: TextView
    private lateinit var powerPlusView: TextView
    private lateinit var speedView: TextView
    private lateinit var shotCounterView: TextView
    private lateinit var collapseView: TextView
    private lateinit var expandPillView: TextView

    private val expandedViews = mutableListOf<View>()

    private var isRunning = false
    private var isCollapsed = false
    private var targetMode = TargetMode.SMART
    private var powerPercent = BallisticSolver.DEFAULT_POWER_PERCENT
    private val cooldownOptionsMs = longArrayOf(1400L, 1000L, 1900L)
    private val cooldownLabels = arrayOf("1.4s", "1.0s", "1.9s")
    private var cooldownIndex = 0
    private var shotCount = 0
    private var activeSequenceToken = 0

    // Short-term target tracking memory
    private var lastTargetNormX: Float? = null
    private var lastTargetNormY: Float? = null
    private var consecutiveMisses = 0
    private var adaptiveOffset = 1.0f
    private val bracketOffsets = floatArrayOf(0.04f, -0.04f, 0.08f, -0.08f)
    private var emptyScanCount = 0

    // Consecutive-frame impact tracking state
    private var shotBestImpactX: Float? = null
    private var shotBestImpactY: Float? = null
    private var shotSawExplosion = false
    private var shotEnemyDisappeared = false

    // Skill cooldown tracking (elapsedRealtime)
    private var lastBlueSkillTimeMs = 0L
    private var lastRedSkillTimeMs = 0L

    private var landscapeWidth = 1920
    private var landscapeHeight = 1080
    private var currentBoundsWidth = 1080
    private var currentBoundsHeight = 1920

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        SpatialMemorySolver.loadGrid(this)
        BallisticSolver.loadCalibration(this)
        updateScreenBounds()
        createVisualMarkers()
        createFloatingControlBar()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Vision + spatial automation is controlled directly via the floating control bar.
    }

    override fun onInterrupt() {
        stopAutomation()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateScreenBounds()
        clampOverlayToScreen()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardownOverlay()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardownOverlay()
        visionExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun teardownOverlay() {
        stopAutomation()
        mainHandler.removeCallbacksAndMessages(null)
        rootOverlay?.let { view -> runCatching { windowManager.removeView(view) } }
        targetMarkerView?.let { view -> runCatching { windowManager.removeView(view) } }
        impactMarkerView?.let { view -> runCatching { windowManager.removeView(view) } }
        rootOverlay = null
        layoutParams = null
        targetMarkerView = null
        targetMarkerParams = null
        impactMarkerView = null
        impactMarkerParams = null
        expandedViews.clear()
    }

    private fun updateScreenBounds() {
        val (rawW, rawH) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }

        val safeW = max(1, rawW)
        val safeH = max(1, rawH)
        currentBoundsWidth = safeW
        currentBoundsHeight = safeH
        landscapeWidth = max(safeW, safeH)
        landscapeHeight = min(safeW, safeH)
    }

    private fun createVisualMarkers() {
        val markerSizePx = dp(MARKER_SIZE_DP)

        fun buildMarker(symbol: String, textColor: Int, shadowColor: Int): Pair<TextView, WindowManager.LayoutParams> {
            val tv = TextView(this).apply {
                text = symbol
                setTextColor(textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                includeFontPadding = false
                setShadowLayer(4f, 0f, 0f, shadowColor)
                visibility = View.GONE
            }
            val params = WindowManager.LayoutParams(
                markerSizePx,
                markerSizePx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                x = 0
                y = 0
            }
            windowManager.addView(tv, params)
            return tv to params
        }

        val (tView, tParams) = buildMarker(
            symbol = "◎",
            textColor = Color.parseColor("#FF3B30"),
            shadowColor = Color.parseColor("#FACC15"),
        )
        targetMarkerView = tView
        targetMarkerParams = tParams

        val (iView, iParams) = buildMarker(
            symbol = "✕",
            textColor = Color.parseColor("#00E5FF"),
            shadowColor = Color.parseColor("#0F172A"),
        )
        impactMarkerView = iView
        impactMarkerParams = iParams
    }

    private fun showTargetMarker(normX: Float, normY: Float) {
        val view = targetMarkerView ?: return
        val params = targetMarkerParams ?: return
        val half = dp(MARKER_SIZE_DP) / 2
        params.x = ((normX * landscapeWidth).toInt() - half).coerceIn(0, max(0, currentBoundsWidth - half * 2))
        params.y = ((normY * landscapeHeight).toInt() - half).coerceIn(0, max(0, currentBoundsHeight - half * 2))
        view.visibility = View.VISIBLE
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun showImpactMarker(normX: Float, normY: Float) {
        val view = impactMarkerView ?: return
        val params = impactMarkerParams ?: return
        val half = dp(MARKER_SIZE_DP) / 2
        params.x = ((normX * landscapeWidth).toInt() - half).coerceIn(0, max(0, currentBoundsWidth - half * 2))
        params.y = ((normY * landscapeHeight).toInt() - half).coerceIn(0, max(0, currentBoundsHeight - half * 2))
        view.visibility = View.VISIBLE
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun hideMarkers() {
        targetMarkerView?.visibility = View.GONE
        impactMarkerView?.visibility = View.GONE
    }

    private fun createFloatingControlBar() {
        if (rootOverlay != null) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = createPillDrawable(
                fillColor = Color.parseColor("#EB0F1622"),
                strokeColor = Color.parseColor("#334155"),
                cornerRadiusDp = 14f,
                strokeWidthDp = 1f,
            )
            elevation = dp(8).toFloat()
        }

        dragHandleView = createStyledChip(
            text = "⋮⋮",
            bgColor = Color.TRANSPARENT,
            strokeColor = Color.TRANSPARENT,
            textColor = Color.parseColor("#94A3B8"),
            horizontalPaddingDp = 6,
            bold = true,
        )

        expandPillView = createStyledChip(
            text = getString(R.string.overlay_expand),
            bgColor = Color.parseColor("#1B2638"),
            strokeColor = Color.parseColor("#F59E0B"),
            textColor = Color.parseColor("#FDE68A"),
            horizontalPaddingDp = 9,
            bold = true,
        ).apply {
            visibility = View.GONE
        }

        playPauseView = createStyledChip(
            text = getString(R.string.overlay_play),
            bgColor = Color.parseColor("#113227"),
            strokeColor = Color.parseColor("#10B981"),
            textColor = Color.parseColor("#6EE7B7"),
            horizontalPaddingDp = 9,
            bold = true,
        )

        modeView = createStyledChip(
            text = modeLabel(targetMode),
            bgColor = Color.parseColor("#1A2333"),
            strokeColor = Color.parseColor("#38BDF8"),
            textColor = Color.parseColor("#E0F2FE"),
            horizontalPaddingDp = 8,
            bold = true,
        )

        enemyCountView = createStyledChip(
            text = "👾 0",
            bgColor = Color.parseColor("#161F2E"),
            strokeColor = Color.parseColor("#334155"),
            textColor = Color.parseColor("#94A3B8"),
            horizontalPaddingDp = 7,
            bold = true,
        )

        learnedFactorView = createStyledChip(
            text = formatLearnedFactor(),
            bgColor = Color.parseColor("#132238"),
            strokeColor = Color.parseColor("#0EA5E9"),
            textColor = Color.parseColor("#7DD3FC"),
            horizontalPaddingDp = 7,
            bold = true,
        )

        resetCalibrationView = createStyledChip(
            text = "🔄",
            bgColor = Color.parseColor("#1E293B"),
            strokeColor = Color.parseColor("#475569"),
            textColor = Color.parseColor("#F8FAFC"),
            horizontalPaddingDp = 7,
            bold = true,
        )

        powerMinusView = createStyledChip(
            text = getString(R.string.overlay_power_minus),
            bgColor = Color.parseColor("#1E293B"),
            strokeColor = Color.parseColor("#475569"),
            textColor = Color.parseColor("#F8FAFC"),
            horizontalPaddingDp = 8,
            bold = true,
        )

        powerValueView = createStyledChip(
            text = "$powerPercent%",
            bgColor = Color.parseColor("#141D2B"),
            strokeColor = Color.parseColor("#334155"),
            textColor = Color.parseColor("#FBBF24"),
            horizontalPaddingDp = 7,
            bold = true,
        )

        powerPlusView = createStyledChip(
            text = getString(R.string.overlay_power_plus),
            bgColor = Color.parseColor("#1E293B"),
            strokeColor = Color.parseColor("#475569"),
            textColor = Color.parseColor("#F8FAFC"),
            horizontalPaddingDp = 8,
            bold = true,
        )

        speedView = createStyledChip(
            text = cooldownLabels[cooldownIndex],
            bgColor = Color.parseColor("#1A2333"),
            strokeColor = Color.parseColor("#64748B"),
            textColor = Color.parseColor("#E2E8F0"),
            horizontalPaddingDp = 8,
            bold = true,
        )

        shotCounterView = createStyledChip(
            text = "🏹 $shotCount",
            bgColor = Color.parseColor("#161F2E"),
            strokeColor = Color.parseColor("#334155"),
            textColor = Color.parseColor("#CBD5E1"),
            horizontalPaddingDp = 7,
            bold = false,
        )

        collapseView = createStyledChip(
            text = getString(R.string.overlay_collapse),
            bgColor = Color.parseColor("#1E293B"),
            strokeColor = Color.parseColor("#475569"),
            textColor = Color.parseColor("#CBD5E1"),
            horizontalPaddingDp = 8,
            bold = true,
        )

        val gap = dp(4)
        fun addChild(view: View, addGapAfter: Boolean = true, collapsible: Boolean = true) {
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (addGapAfter) marginEnd = gap
            }
            container.addView(view, lp)
            if (collapsible) {
                expandedViews.add(view)
            }
        }

        addChild(dragHandleView, addGapAfter = true, collapsible = false)
        addChild(expandPillView, addGapAfter = false, collapsible = false)
        addChild(playPauseView)
        addChild(modeView)
        addChild(enemyCountView)
        addChild(learnedFactorView)
        addChild(resetCalibrationView)
        addChild(powerMinusView)
        addChild(powerValueView)
        addChild(powerPlusView)
        addChild(speedView)
        addChild(shotCounterView)
        addChild(collapseView, addGapAfter = false)

        attachDraggableClick(dragHandleView, null)
        attachDraggableClick(expandPillView) { setCollapsed(false) }
        attachDraggableClick(playPauseView) { togglePlayPause() }
        attachDraggableClick(modeView) { cycleTargetMode() }
        attachDraggableClick(resetCalibrationView) { resetLearnedCalibration() }
        attachDraggableClick(powerMinusView) { adjustPower(-BallisticSolver.POWER_STEP_PERCENT) }
        attachDraggableClick(powerPlusView) { adjustPower(BallisticSolver.POWER_STEP_PERCENT) }
        attachDraggableClick(speedView) { cycleCooldownSpeed() }
        attachDraggableClick(collapseView) { setCollapsed(true) }
        attachDraggableClick(enemyCountView, null)
        attachDraggableClick(learnedFactorView, null)
        attachDraggableClick(powerValueView, null)
        attachDraggableClick(shotCounterView, null)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = dp(12)
            y = dp(18)
        }

        rootOverlay = container
        layoutParams = params
        windowManager.addView(container, params)
        container.post { clampOverlayToScreen() }
    }

    private fun formatLearnedFactor(): String =
        String.format(Locale.US, "K=%.2f", SpatialMemorySolver.calibrationSummaryFactor())

    private fun updateLearnedFactorDisplay() {
        if (::learnedFactorView.isInitialized) {
            learnedFactorView.text = formatLearnedFactor()
        }
    }

    private fun resetLearnedCalibration() {
        SpatialMemorySolver.resetGrid(this)
        BallisticSolver.resetCalibration(this)
        VisionEngine.resetMotionHistory()
        resetClosedLoopMemory()
        impactMarkerView?.visibility = View.GONE
        updateLearnedFactorDisplay()
    }

    private fun createStyledChip(
        text: String,
        bgColor: Int,
        strokeColor: Int,
        textColor: Int,
        horizontalPaddingDp: Int,
        bold: Boolean,
    ): TextView = TextView(this).apply {
        this.text = text
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        includeFontPadding = false
        gravity = Gravity.CENTER
        setPadding(dp(horizontalPaddingDp), dp(6), dp(horizontalPaddingDp), dp(6))
        if (bgColor != Color.TRANSPARENT || strokeColor != Color.TRANSPARENT) {
            background = createPillDrawable(
                fillColor = bgColor,
                strokeColor = strokeColor,
                cornerRadiusDp = 9f,
                strokeWidthDp = 1f,
            )
        }
        isClickable = true
        isFocusable = false
    }

    private fun createPillDrawable(
        fillColor: Int,
        strokeColor: Int,
        cornerRadiusDp: Float,
        strokeWidthDp: Float,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = cornerRadiusDp * resources.displayMetrics.density
        setColor(fillColor)
        if (strokeColor != Color.TRANSPARENT) {
            setStroke((strokeWidthDp * resources.displayMetrics.density).toInt().coerceAtLeast(1), strokeColor)
        }
    }

    private fun attachDraggableClick(view: View, onClick: (() -> Unit)?) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var isDragging = false

        view.setOnTouchListener { _, event ->
            val lp = layoutParams ?: return@setOnTouchListener false
            val overlay = rootOverlay ?: return@setOnTouchListener false

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = lp.x
                    initialY = lp.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val maxX = max(0, currentBoundsWidth - overlay.width)
                        val maxY = max(0, currentBoundsHeight - overlay.height)
                        lp.x = (initialX + dx).coerceIn(0, maxX)
                        lp.y = (initialY + dy).coerceIn(0, maxY)
                        runCatching { windowManager.updateViewLayout(overlay, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        onClick?.invoke()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun clampOverlayToScreen() {
        val overlay = rootOverlay ?: return
        val lp = layoutParams ?: return
        overlay.post {
            val viewWidth = if (overlay.width > 0) overlay.width else overlay.measuredWidth
            val viewHeight = if (overlay.height > 0) overlay.height else overlay.measuredHeight
            val maxX = max(0, currentBoundsWidth - viewWidth)
            val maxY = max(0, currentBoundsHeight - viewHeight)
            val clampedX = lp.x.coerceIn(0, maxX)
            val clampedY = lp.y.coerceIn(0, maxY)
            if (clampedX != lp.x || clampedY != lp.y) {
                lp.x = clampedX
                lp.y = clampedY
                runCatching { windowManager.updateViewLayout(overlay, lp) }
            }
        }
    }

    private fun setCollapsed(collapsed: Boolean) {
        isCollapsed = collapsed
        expandedViews.forEach { it.visibility = if (collapsed) View.GONE else View.VISIBLE }
        expandPillView.visibility = if (collapsed) View.VISIBLE else View.GONE
        updateExpandPillAppearance()
        clampOverlayToScreen()
    }

    private fun updateExpandPillAppearance() {
        if (!::expandPillView.isInitialized) return
        val stroke = if (isRunning) Color.parseColor("#10B981") else Color.parseColor("#F59E0B")
        val fill = if (isRunning) Color.parseColor("#113227") else Color.parseColor("#1B2638")
        val textCol = if (isRunning) Color.parseColor("#6EE7B7") else Color.parseColor("#FDE68A")
        expandPillView.background = createPillDrawable(fill, stroke, 9f, 1f)
        expandPillView.setTextColor(textCol)
    }

    private fun togglePlayPause() {
        if (isRunning) {
            stopAutomation()
        } else {
            startAutomation()
        }
    }

    private fun startAutomation() {
        isRunning = true
        activeSequenceToken++
        VisionEngine.resetMotionHistory()
        resetClosedLoopMemory()
        val token = activeSequenceToken
        updatePlayPauseVisuals()
        mainHandler.removeCallbacksAndMessages(null)
        runAutomationCycle(token)
    }

    private fun stopAutomation() {
        isRunning = false
        activeSequenceToken++
        resetClosedLoopMemory()
        mainHandler.removeCallbacksAndMessages(null)
        updatePlayPauseVisuals()
        updateEnemyIndicator(0)
        hideMarkers()
    }

    private fun resetClosedLoopMemory() {
        lastTargetNormX = null
        lastTargetNormY = null
        consecutiveMisses = 0
        adaptiveOffset = 1.0f
        emptyScanCount = 0
    }

    private fun updatePlayPauseVisuals() {
        if (!::playPauseView.isInitialized) return
        if (isRunning) {
            playPauseView.text = getString(R.string.overlay_pause)
            playPauseView.background = createPillDrawable(
                fillColor = Color.parseColor("#3A1D1B"),
                strokeColor = Color.parseColor("#F59E0B"),
                cornerRadiusDp = 9f,
                strokeWidthDp = 1f,
            )
            playPauseView.setTextColor(Color.parseColor("#FDE68A"))
        } else {
            playPauseView.text = getString(R.string.overlay_play)
            playPauseView.background = createPillDrawable(
                fillColor = Color.parseColor("#113227"),
                strokeColor = Color.parseColor("#10B981"),
                cornerRadiusDp = 9f,
                strokeWidthDp = 1f,
            )
            playPauseView.setTextColor(Color.parseColor("#6EE7B7"))
        }
        updateExpandPillAppearance()
    }

    private fun updateEnemyIndicator(enemyCount: Int) {
        if (!::enemyCountView.isInitialized) return
        enemyCountView.text = "👾 $enemyCount"
        val (fill, stroke, textCol) = when {
            enemyCount >= 3 -> Triple("#3B151B", "#EF4444", "#FCA5A5")
            enemyCount >= 1 -> Triple("#2E2110", "#F59E0B", "#FDE68A")
            else -> Triple("#161F2E", "#334155", "#94A3B8")
        }
        enemyCountView.background = createPillDrawable(
            Color.parseColor(fill),
            Color.parseColor(stroke),
            9f,
            1f,
        )
        enemyCountView.setTextColor(Color.parseColor(textCol))
    }

    private fun cycleTargetMode() {
        targetMode = targetMode.next()
        modeView.text = modeLabel(targetMode)
        resetClosedLoopMemory()
    }

    private fun modeLabel(mode: TargetMode): String = when (mode) {
        TargetMode.SMART -> getString(R.string.overlay_mode_smart)
        TargetMode.ALL -> getString(R.string.overlay_mode_all)
        TargetMode.GROUND -> getString(R.string.overlay_mode_ground)
        TargetMode.AIR -> getString(R.string.overlay_mode_air)
    }

    private fun adjustPower(delta: Int) {
        powerPercent = (powerPercent + delta).coerceIn(
            BallisticSolver.MIN_POWER_PERCENT,
            BallisticSolver.MAX_POWER_PERCENT,
        )
        powerValueView.text = "$powerPercent%"
    }

    private fun cycleCooldownSpeed() {
        cooldownIndex = (cooldownIndex + 1) % cooldownOptionsMs.size
        speedView.text = cooldownLabels[cooldownIndex]
    }

    private fun runAutomationCycle(token: Int) {
        if (!isRunning || token != activeSequenceToken) return

        updateScreenBounds()
        if (targetMode == TargetMode.SMART) {
            val fastFrame = ScreenCaptureManager.getLatestFrame(maxAgeMs = 400L)
            if (fastFrame != null) {
                if (!visionExecutor.isShutdown) {
                    visionExecutor.execute {
                        val detection = VisionEngine.detectEnemies(fastFrame)
                        mainHandler.post {
                            if (isRunning && token == activeSequenceToken) {
                                handleDetectionResult(token, detection)
                            }
                        }
                    }
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                captureFallbackScreenshotAndDetect(token)
            } else {
                executeBlindShot(token)
            }
        } else {
            executeBlindShot(token)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun captureFallbackScreenshotAndDetect(token: Int) {
        if (visionExecutor.isShutdown) return
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            visionExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val frame = screenshotToCapturedFrame(screenshot)
                    val detection = if (frame != null) {
                        VisionEngine.detectEnemies(frame)
                    } else {
                        VisionDetectionResult(emptyList(), 0, 1.0f)
                    }
                    mainHandler.post {
                        if (isRunning && token == activeSequenceToken) {
                            handleDetectionResult(token, detection)
                        }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    mainHandler.post {
                        if (isRunning && token == activeSequenceToken) {
                            scheduleNextCycle(token, IDLE_RESCAN_DELAY_MS)
                        }
                    }
                }
            },
        )
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun screenshotToCapturedFrame(screenshot: ScreenshotResult): CapturedFrame? {
        val buffer = screenshot.hardwareBuffer
        var hardwareBitmap: Bitmap? = null
        var softwareBitmap: Bitmap? = null
        return try {
            hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace) ?: return null
            softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            hardwareBitmap.recycle()
            hardwareBitmap = null
            ScreenCaptureManager.frameFromBitmap(softwareBitmap)
        } finally {
            hardwareBitmap?.let { if (!it.isRecycled) it.recycle() }
            softwareBitmap?.let { if (!it.isRecycled) it.recycle() }
            buffer.close()
        }
    }

    private fun handleDetectionResult(token: Int, detection: VisionDetectionResult) {
        if (!isRunning || token != activeSequenceToken) return

        updateEnemyIndicator(detection.enemyCount)
        val w = landscapeWidth.toFloat()
        val h = landscapeHeight.toFloat()

        if (detection.enemyCount == 0 || detection.targets.isEmpty()) {
            targetMarkerView?.visibility = View.GONE
            lastTargetNormX = null
            lastTargetNormY = null
            consecutiveMisses = 0
            adaptiveOffset = 1.0f
            emptyScanCount++

            if (emptyScanCount % EXPLORATORY_SWEEP_INTERVAL == 0) {
                val sweep = BallisticSolver.solveShot(
                    screenWidth = w,
                    screenHeight = h,
                    mode = TargetMode.GROUND,
                    powerPercent = powerPercent,
                    adaptiveOffset = 1.0f,
                )
                dispatchSwipeAndTrack(
                    token = token,
                    swipe = sweep,
                    width = w,
                    height = h,
                    detection = detection,
                    targetNormX = null,
                    targetNormY = null,
                )
            } else {
                val delay = if (ScreenCaptureManager.isCapturing.value) FAST_IDLE_RESCAN_MS else IDLE_RESCAN_DELAY_MS
                scheduleNextCycle(token, delay)
            }
            return
        }

        emptyScanCount = 0
        val primary = detection.targets.first()
        showTargetMarker(primary.normX, primary.normY)

        val prevX = lastTargetNormX
        val prevY = lastTargetNormY
        val sameTargetStillPresent = prevX != null &&
            prevY != null &&
            abs(primary.normX - prevX) < SAME_TARGET_TOLERANCE_X &&
            abs(primary.normY - prevY) < SAME_TARGET_TOLERANCE_Y

        if (sameTargetStillPresent) {
            consecutiveMisses++
            if (consecutiveMisses >= 2) {
                val idx = (consecutiveMisses - 2) % bracketOffsets.size
                adaptiveOffset = 1.0f + bracketOffsets[idx]
            }
        } else {
            consecutiveMisses = 0
            adaptiveOffset = 1.0f
        }

        lastTargetNormX = primary.normX
        lastTargetNormY = primary.normY

        val swipe = SpatialMemorySolver.solveFromTarget(
            screenWidth = w,
            screenHeight = h,
            targetNormX = primary.normX,
            targetNormY = primary.normY,
            powerPercent = powerPercent,
            adaptiveOffset = adaptiveOffset,
        )

        dispatchSwipeAndTrack(
            token = token,
            swipe = swipe,
            width = w,
            height = h,
            detection = detection,
            targetNormX = primary.normX,
            targetNormY = primary.normY,
        )
    }

    private fun executeBlindShot(token: Int) {
        val w = landscapeWidth.toFloat()
        val h = landscapeHeight.toFloat()
        val fallbackMode = if (targetMode == TargetMode.SMART) TargetMode.ALL else targetMode
        val swipe = BallisticSolver.solveShot(
            screenWidth = w,
            screenHeight = h,
            mode = fallbackMode,
            powerPercent = powerPercent,
            adaptiveOffset = 1.0f,
        )
        showTargetMarker(swipe.target.x / w, swipe.target.y / h)
        dispatchSwipeAndTrack(
            token = token,
            swipe = swipe,
            width = w,
            height = h,
            detection = null,
            targetNormX = null,
            targetNormY = null,
        )
    }

    private fun dispatchSwipeAndTrack(
        token: Int,
        swipe: SwipeVector,
        width: Float,
        height: Float,
        detection: VisionDetectionResult?,
        targetNormX: Float?,
        targetNormY: Float?,
    ) {
        if (!isRunning || token != activeSequenceToken) return

        val path = Path().apply {
            moveTo(swipe.startX.coerceIn(1f, width - 1f), swipe.startY.coerceIn(1f, height - 1f))
            lineTo(swipe.endX.coerceIn(1f, width - 1f), swipe.endY.coerceIn(1f, height - 1f))
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, swipe.durationMs))
            .build()

        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (!isRunning || token != activeSequenceToken) return
                    shotCount++
                    shotCounterView.text = "🏹 $shotCount"

                    val tapQueue = buildPostShotTapQueue(
                        width = width,
                        height = height,
                        detection = detection,
                        primaryTargetNormX = targetNormX,
                    )
                    dispatchTapQueue(tapQueue, width, height, token) {
                        if (targetNormX != null && targetNormY != null) {
                            startImpactTrackingSequence(token, targetNormX, targetNormY)
                        } else {
                            scheduleNextCycle(token, cooldownOptionsMs[cooldownIndex])
                        }
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (!isRunning || token != activeSequenceToken) return
                    scheduleNextCycle(token, cooldownOptionsMs[cooldownIndex])
                }
            },
            mainHandler,
        )

        if (!dispatched) {
            scheduleNextCycle(token, cooldownOptionsMs[cooldownIndex])
        }
    }

    private fun startImpactTrackingSequence(
        token: Int,
        targetNormX: Float,
        targetNormY: Float,
    ) {
        if (!isRunning || token != activeSequenceToken) return

        shotBestImpactX = null
        shotBestImpactY = null
        shotSawExplosion = false
        shotEnemyDisappeared = false

        if (ScreenCaptureManager.isCapturing.value) {
            // High-FPS consecutive frame tracking (~60ms intervals) via MediaProjection
            scheduleHighFpsImpactPoll(
                token = token,
                targetNormX = targetNormX,
                targetNormY = targetNormY,
                elapsedMs = HIGH_FPS_TRACK_START_MS,
                initialDelayMs = HIGH_FPS_TRACK_START_MS,
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Fallback 3-frame takeScreenshot tracking on API 30+
            FALLBACK_CHECK_OFFSETS_MS.forEachIndexed { index, delayMs ->
                mainHandler.postDelayed(
                    {
                        if (!isRunning || token != activeSequenceToken) return@postDelayed
                        performFallbackImpactCheck(
                            token = token,
                            targetNormX = targetNormX,
                            targetNormY = targetNormY,
                            isFinalCheck = index == FALLBACK_CHECK_OFFSETS_MS.lastIndex,
                        )
                    },
                    delayMs,
                )
            }
        } else {
            scheduleNextCycle(token, cooldownOptionsMs[cooldownIndex])
        }
    }

    private fun scheduleHighFpsImpactPoll(
        token: Int,
        targetNormX: Float,
        targetNormY: Float,
        elapsedMs: Long,
        initialDelayMs: Long,
    ) {
        mainHandler.postDelayed(
            {
                if (!isRunning || token != activeSequenceToken) return@postDelayed
                val frame = ScreenCaptureManager.getLatestFrame(maxAgeMs = 250L)
                if (frame != null && !visionExecutor.isShutdown) {
                    visionExecutor.execute {
                        val obs = VisionEngine.trackImpactFrame(frame, targetNormX, targetNormY)
                        mainHandler.post {
                            if (!isRunning || token != activeSequenceToken) return@post
                            applyImpactObservation(obs)
                            if (shotSawExplosion || elapsedMs >= HIGH_FPS_TRACK_END_MS) {
                                finalizeImpactLearning(token, targetNormX, targetNormY, elapsedMs)
                            } else {
                                scheduleHighFpsImpactPoll(
                                    token = token,
                                    targetNormX = targetNormX,
                                    targetNormY = targetNormY,
                                    elapsedMs = elapsedMs + HIGH_FPS_POLL_INTERVAL_MS,
                                    initialDelayMs = HIGH_FPS_POLL_INTERVAL_MS,
                                )
                            }
                        }
                    }
                } else if (elapsedMs >= HIGH_FPS_TRACK_END_MS) {
                    finalizeImpactLearning(token, targetNormX, targetNormY, elapsedMs)
                } else {
                    scheduleHighFpsImpactPoll(
                        token = token,
                        targetNormX = targetNormX,
                        targetNormY = targetNormY,
                        elapsedMs = elapsedMs + HIGH_FPS_POLL_INTERVAL_MS,
                        initialDelayMs = HIGH_FPS_POLL_INTERVAL_MS,
                    )
                }
            },
            initialDelayMs,
        )
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun performFallbackImpactCheck(
        token: Int,
        targetNormX: Float,
        targetNormY: Float,
        isFinalCheck: Boolean,
    ) {
        if (visionExecutor.isShutdown) {
            if (isFinalCheck) finalizeImpactLearning(token, targetNormX, targetNormY, FALLBACK_CHECK_OFFSETS_MS.last())
            return
        }

        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            visionExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val frame = screenshotToCapturedFrame(screenshot)
                    val obs = if (frame != null) {
                        VisionEngine.trackImpactFrame(frame, targetNormX, targetNormY)
                    } else {
                        VisionImpactResult(null, null, false, false, false)
                    }
                    mainHandler.post {
                        if (!isRunning || token != activeSequenceToken) return@post
                        applyImpactObservation(obs)
                        if (isFinalCheck) {
                            finalizeImpactLearning(token, targetNormX, targetNormY, FALLBACK_CHECK_OFFSETS_MS.last())
                        }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    mainHandler.post {
                        if (isFinalCheck && isRunning && token == activeSequenceToken) {
                            finalizeImpactLearning(token, targetNormX, targetNormY, FALLBACK_CHECK_OFFSETS_MS.last())
                        }
                    }
                }
            },
        )
    }

    private fun applyImpactObservation(obs: VisionImpactResult) {
        if (obs.impactX != null && obs.impactY != null) {
            if (obs.isExplosion || !shotSawExplosion) {
                shotBestImpactX = obs.impactX
                shotBestImpactY = obs.impactY
            }
            if (obs.isExplosion) {
                shotSawExplosion = true
            }
            showImpactMarker(obs.impactX, obs.impactY)
        }
        if (obs.enemyDisappeared) {
            shotEnemyDisappeared = true
        }
    }

    private fun finalizeImpactLearning(
        token: Int,
        targetNormX: Float,
        targetNormY: Float,
        trackedElapsedMs: Long,
    ) {
        if (!isRunning || token != activeSequenceToken) return

        val trackedX = shotBestImpactX
        val trackedY = shotBestImpactY

        if (trackedX != null && trackedY != null) {
            showImpactMarker(trackedX, trackedY)
            SpatialMemorySolver.learnFromImpact(
                targetX = targetNormX,
                targetY = targetNormY,
                impactX = trackedX,
                impactY = trackedY,
                enemyDisappeared = shotEnemyDisappeared,
                context = this,
            )
            updateLearnedFactorDisplay()
        } else if (shotEnemyDisappeared) {
            SpatialMemorySolver.learnFromImpact(
                targetX = targetNormX,
                targetY = targetNormY,
                impactX = targetNormX,
                impactY = targetNormY,
                enemyDisappeared = true,
                context = this,
            )
            updateLearnedFactorDisplay()
        }

        val remainingCooldown = max(140L, cooldownOptionsMs[cooldownIndex] - trackedElapsedMs)
        scheduleNextCycle(token, remainingCooldown)
    }

    private fun buildPostShotTapQueue(
        width: Float,
        height: Float,
        detection: VisionDetectionResult?,
        primaryTargetNormX: Float?,
    ): ArrayDeque<Pair<Float, Float>> {
        val queue = ArrayDeque<Pair<Float, Float>>()
        val now = SystemClock.elapsedRealtime()

        val lowHealth = detection != null &&
            detection.enemyCount > 0 &&
            detection.towerHealthRatio < REPAIR_HEALTH_THRESHOLD
        if (lowHealth || shotCount % 8 == 0) {
            queue.addLast(BallisticSolver.repairPoint(width, height))
        }

        if (detection != null) {
            val dangerouslyClose = primaryTargetNormX != null && primaryTargetNormX < DANGER_CLOSE_X_RATIO
            if ((detection.enemyCount >= 2 || dangerouslyClose) &&
                (now - lastBlueSkillTimeMs >= BLUE_SKILL_COOLDOWN_MS)
            ) {
                lastBlueSkillTimeMs = now
                queue.addLast(BallisticSolver.blueSkillPoint(width, height))
            }

            if (detection.enemyCount >= 3 &&
                (now - lastRedSkillTimeMs >= RED_SKILL_COOLDOWN_MS)
            ) {
                lastRedSkillTimeMs = now
                queue.addLast(BallisticSolver.redSkillPoint(width, height))
            }
        } else if (shotCount % 14 == 0) {
            queue.addLast(BallisticSolver.blueSkillPoint(width, height))
        }

        return queue
    }

    private fun dispatchTapQueue(
        queue: ArrayDeque<Pair<Float, Float>>,
        width: Float,
        height: Float,
        token: Int,
        onAllFinished: () -> Unit,
    ) {
        if (!isRunning || token != activeSequenceToken) return
        if (queue.isEmpty()) {
            onAllFinished()
            return
        }

        val (x, y) = queue.removeFirst()
        val path = Path().apply {
            moveTo(x.coerceIn(1f, width - 1f), y.coerceIn(1f, height - 1f))
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()

        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    dispatchTapQueue(queue, width, height, token, onAllFinished)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    dispatchTapQueue(queue, width, height, token, onAllFinished)
                }
            },
            mainHandler,
        )

        if (!dispatched) {
            dispatchTapQueue(queue, width, height, token, onAllFinished)
        }
    }

    private fun scheduleNextCycle(token: Int, delayMs: Long) {
        if (!isRunning || token != activeSequenceToken) return
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed(
            {
                if (isRunning && token == activeSequenceToken) {
                    runAutomationCycle(token)
                }
            },
            delayMs,
        )
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val MARKER_SIZE_DP = 36
        private const val HIGH_FPS_TRACK_START_MS = 180L
        private const val HIGH_FPS_TRACK_END_MS = 840L
        private const val HIGH_FPS_POLL_INTERVAL_MS = 60L
        private val FALLBACK_CHECK_OFFSETS_MS = longArrayOf(380L, 620L, 860L)
        private const val FAST_IDLE_RESCAN_MS = 220L
        private const val IDLE_RESCAN_DELAY_MS = 650L
        private const val EXPLORATORY_SWEEP_INTERVAL = 6
        private const val SAME_TARGET_TOLERANCE_X = 0.055f
        private const val SAME_TARGET_TOLERANCE_Y = 0.065f
        private const val REPAIR_HEALTH_THRESHOLD = 0.65f
        private const val DANGER_CLOSE_X_RATIO = 0.54f
        private const val BLUE_SKILL_COOLDOWN_MS = 10_000L
        private const val RED_SKILL_COOLDOWN_MS = 12_000L
    }
}
