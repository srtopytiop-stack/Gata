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
    private lateinit var botController: AutonomousBotController
    private val mainHandler = Handler(Looper.getMainLooper())
    private val visionExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var rootOverlay: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var telemetryPanelView: TextView? = null
    private var telemetryPanelParams: WindowManager.LayoutParams? = null
    private var isTelemetryVisible = false

    private var targetMarkerView: TextView? = null
    private var targetMarkerParams: WindowManager.LayoutParams? = null
    private var impactMarkerView: TextView? = null
    private var impactMarkerParams: WindowManager.LayoutParams? = null

    private lateinit var dragHandleView: TextView
    private lateinit var playPauseView: TextView
    private lateinit var modeView: TextView
    private lateinit var enemyCountView: TextView
    private lateinit var learnedFactorView: TextView
    private lateinit var telemetryToggleView: TextView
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
    private val cooldownOptionsMs = longArrayOf(1100L, 800L, 1600L)
    private val cooldownLabels = arrayOf("1.1s", "0.8s", "1.6s")
    private var cooldownIndex = 0
    private var shotCount = 0
    private var activeSequenceToken = 0
    private var lastFlightFrameSeqSeen = -1L

    private var landscapeWidth = 1920
    private var landscapeHeight = 1080
    private var currentBoundsWidth = 1080
    private var currentBoundsHeight = 1920

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        botController = AutonomousBotController(applicationContext)
        SpatialMemorySolver.loadGrid(this)
        BallisticSolver.loadCalibration(this)
        updateScreenBounds()
        createVisualMarkers()
        createTelemetryHudPanel()
        createFloatingControlBar()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Controlled via autonomous vision loop and floating bar.
    }

    override fun onInterrupt() {
        stopAutomation()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateScreenBounds()
        clampOverlayToScreen()
        clampTelemetryPanelToScreen()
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
        telemetryPanelView?.let { view -> runCatching { windowManager.removeView(view) } }
        targetMarkerView?.let { view -> runCatching { windowManager.removeView(view) } }
        impactMarkerView?.let { view -> runCatching { windowManager.removeView(view) } }
        rootOverlay = null
        layoutParams = null
        telemetryPanelView = null
        telemetryPanelParams = null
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

    private fun createTelemetryHudPanel() {
        if (telemetryPanelView != null) return
        val tv = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = createPillDrawable(
                fillColor = Color.parseColor("#D90B111C"),
                strokeColor = Color.parseColor("#38BDF8"),
                cornerRadiusDp = 10f,
                strokeWidthDp = 1f,
            )
            visibility = View.GONE
            text = "GATA AI HUD — READY"
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = dp(12)
            y = dp(64)
        }
        telemetryPanelView = tv
        telemetryPanelParams = params
        windowManager.addView(tv, params)
    }

    private fun refreshTelemetryHud() {
        if (!isTelemetryVisible) return
        val panel = telemetryPanelView ?: return
        val snap = botController.telemetry.value
        val fpsTxt = String.format(Locale.US, "%.0f", snap.fps)
        val confTxt = "${(snap.targetConfidence * 100).toInt()}%"
        val tgtCoord = if (snap.currentTargetId >= 0) {
            String.format(Locale.US, "#%d (%.2f,%.2f)", snap.currentTargetId, snap.targetNormX, snap.targetNormY)
        } else {
            "NONE"
        }
        val pullTxt = String.format(Locale.US, "%.3fH", snap.pullRadiusH)
        val angTxt = String.format(Locale.US, "%.1f°", snap.angleDeg)
        val hitPct = String.format(Locale.US, "%.0f%%", snap.hitRatePercent)
        val deltaTxt = String.format(Locale.US, "%+.4f", snap.lastCalibrationDelta)
        val hpTxt = "${(snap.towerHealthRatio * 100).toInt()}%"

        panel.text = buildString {
            append("FPS:").append(fpsTxt)
            append(" | ").append(snap.botState.label)
            append(" | ").append(snap.decisionCycleMs).append("ms")
            append(" | HP:").append(hpTxt)
            append('\n')
            append("EN:").append(snap.enemyCount)
            append(" | TGT:").append(tgtCoord)
            append(" C:").append(confTxt)
            append('\n')
            append("PULL:").append(pullTxt)
            append(" ANG:").append(angTxt)
            append(" | H:").append(snap.confirmedHits)
            append("/M:").append(snap.confirmedMisses)
            append(" (").append(hitPct).append(")")
            append('\n')
            append("ERR:").append(snap.lastErrorText)
            append(" Δ:").append(deltaTxt)
            append(" | ").append(snap.learningStatus)
        }
    }

    private fun clampTelemetryPanelToScreen() {
        val panel = telemetryPanelView ?: return
        val lp = telemetryPanelParams ?: return
        panel.post {
            val w = max(1, panel.width)
            val h = max(1, panel.height)
            lp.x = lp.x.coerceIn(0, max(0, currentBoundsWidth - w))
            lp.y = lp.y.coerceIn(0, max(0, currentBoundsHeight - h))
            runCatching { windowManager.updateViewLayout(panel, lp) }
        }
    }

    private fun toggleTelemetryPanel() {
        isTelemetryVisible = !isTelemetryVisible
        telemetryPanelView?.visibility = if (isTelemetryVisible) View.VISIBLE else View.GONE
        if (::telemetryToggleView.isInitialized) {
            telemetryToggleView.background = createPillDrawable(
                fillColor = Color.parseColor(if (isTelemetryVisible) "#12344D" else "#1A2333"),
                strokeColor = Color.parseColor(if (isTelemetryVisible) "#38BDF8" else "#475569"),
                cornerRadiusDp = 9f,
                strokeWidthDp = 1f,
            )
        }
        if (isTelemetryVisible) {
            refreshTelemetryHud()
            clampTelemetryPanelToScreen()
        }
    }

    private fun showTargetMarker(normX: Float, normY: Float) {
        val view = targetMarkerView ?: return
        val params = targetMarkerParams ?: return
        val (touchX, touchY) = ScreenCaptureManager.normalizedToScreenTouch(
            normX = normX,
            normY = normY,
            screenWidth = landscapeWidth.toFloat(),
            screenHeight = landscapeHeight.toFloat(),
        )
        val half = dp(MARKER_SIZE_DP) / 2
        params.x = (touchX.toInt() - half).coerceIn(0, max(0, currentBoundsWidth - half * 2))
        params.y = (touchY.toInt() - half).coerceIn(0, max(0, currentBoundsHeight - half * 2))
        view.visibility = View.VISIBLE
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun showImpactMarker(normX: Float, normY: Float) {
        val view = impactMarkerView ?: return
        val params = impactMarkerParams ?: return
        val (touchX, touchY) = ScreenCaptureManager.normalizedToScreenTouch(
            normX = normX,
            normY = normY,
            screenWidth = landscapeWidth.toFloat(),
            screenHeight = landscapeHeight.toFloat(),
        )
        val half = dp(MARKER_SIZE_DP) / 2
        params.x = (touchX.toInt() - half).coerceIn(0, max(0, currentBoundsWidth - half * 2))
        params.y = (touchY.toInt() - half).coerceIn(0, max(0, currentBoundsHeight - half * 2))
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

        dragHandleView = createStyledChip("⋮⋮", Color.TRANSPARENT, Color.TRANSPARENT, Color.parseColor("#94A3B8"), 6, true)
        expandPillView = createStyledChip(getString(R.string.overlay_expand), Color.parseColor("#1B2638"), Color.parseColor("#F59E0B"), Color.parseColor("#FDE68A"), 9, true).apply {
            visibility = View.GONE
        }
        playPauseView = createStyledChip(getString(R.string.overlay_play), Color.parseColor("#113227"), Color.parseColor("#10B981"), Color.parseColor("#6EE7B7"), 9, true)
        modeView = createStyledChip(modeLabel(targetMode), Color.parseColor("#1A2333"), Color.parseColor("#38BDF8"), Color.parseColor("#E0F2FE"), 8, true)
        enemyCountView = createStyledChip("👾 0", Color.parseColor("#161F2E"), Color.parseColor("#334155"), Color.parseColor("#94A3B8"), 7, true)
        learnedFactorView = createStyledChip(formatLearnedFactor(), Color.parseColor("#132238"), Color.parseColor("#0EA5E9"), Color.parseColor("#7DD3FC"), 7, true)
        telemetryToggleView = createStyledChip("📊", Color.parseColor("#1A2333"), Color.parseColor("#475569"), Color.parseColor("#E2E8F0"), 7, true)
        resetCalibrationView = createStyledChip("🔄", Color.parseColor("#1E293B"), Color.parseColor("#475569"), Color.parseColor("#F8FAFC"), 7, true)
        powerMinusView = createStyledChip(getString(R.string.overlay_power_minus), Color.parseColor("#1E293B"), Color.parseColor("#475569"), Color.parseColor("#F8FAFC"), 8, true)
        powerValueView = createStyledChip("$powerPercent%", Color.parseColor("#141D2B"), Color.parseColor("#334155"), Color.parseColor("#FBBF24"), 7, true)
        powerPlusView = createStyledChip(getString(R.string.overlay_power_plus), Color.parseColor("#1E293B"), Color.parseColor("#475569"), Color.parseColor("#F8FAFC"), 8, true)
        speedView = createStyledChip(cooldownLabels[cooldownIndex], Color.parseColor("#1A2333"), Color.parseColor("#64748B"), Color.parseColor("#E2E8F0"), 8, true)
        shotCounterView = createStyledChip("🏹 $shotCount", Color.parseColor("#161F2E"), Color.parseColor("#334155"), Color.parseColor("#CBD5E1"), 7, false)
        collapseView = createStyledChip(getString(R.string.overlay_collapse), Color.parseColor("#1E293B"), Color.parseColor("#475569"), Color.parseColor("#CBD5E1"), 8, true)

        val gap = dp(4)
        fun addChild(view: View, addGapAfter: Boolean = true, collapsible: Boolean = true) {
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (addGapAfter) marginEnd = gap
            }
            container.addView(view, lp)
            if (collapsible) expandedViews.add(view)
        }

        addChild(dragHandleView, addGapAfter = true, collapsible = false)
        addChild(expandPillView, addGapAfter = false, collapsible = false)
        addChild(playPauseView)
        addChild(modeView)
        addChild(enemyCountView)
        addChild(learnedFactorView)
        addChild(telemetryToggleView)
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
        attachDraggableClick(telemetryToggleView) { toggleTelemetryPanel() }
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
            y = dp(14)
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
        refreshTelemetryHud()
    }

    private fun resetLearnedCalibration() {
        SpatialMemorySolver.resetGrid(this)
        BallisticSolver.resetCalibration(this)
        botController.resetSession()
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
            background = createPillDrawable(bgColor, strokeColor, 9f, 1f)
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
        botController.resetSession()
        botController.startObserving()
        val token = activeSequenceToken
        updatePlayPauseVisuals()
        refreshTelemetryHud()
        mainHandler.removeCallbacksAndMessages(null)
        runAutomationCycle(token)
    }

    private fun stopAutomation() {
        isRunning = false
        activeSequenceToken++
        botController.resetSession()
        mainHandler.removeCallbacksAndMessages(null)
        updatePlayPauseVisuals()
        updateEnemyIndicator(0)
        hideMarkers()
        refreshTelemetryHud()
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
        botController.resetSession()
        if (isRunning) botController.startObserving()
        refreshTelemetryHud()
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
        if (botController.isGestureLocked()) {
            scheduleNextCycle(token, GESTURE_CONTENTION_RETRY_MS)
            return
        }

        updateScreenBounds()
        if (targetMode == TargetMode.SMART) {
            val fastFrame = ScreenCaptureManager.getLatestFrame(maxAgeMs = 400L)
            if (fastFrame != null) {
                if (!visionExecutor.isShutdown) {
                    visionExecutor.execute {
                        val stepResult = botController.planNextActionFromFrame(
                            frame = fastFrame,
                            screenWidth = landscapeWidth.toFloat(),
                            screenHeight = landscapeHeight.toFloat(),
                            powerPercent = powerPercent,
                            captureModeLabel = "30FPS",
                        )
                        mainHandler.post {
                            if (isRunning && token == activeSequenceToken) {
                                handleObserveResult(token, stepResult)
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
                    val stepResult = if (frame != null) {
                        botController.planNextActionFromFrame(
                            frame = frame,
                            screenWidth = landscapeWidth.toFloat(),
                            screenHeight = landscapeHeight.toFloat(),
                            powerPercent = powerPercent,
                            captureModeLabel = "FALLBACK",
                        )
                    } else {
                        ObserveStepResult.NoEnemyDetected(
                            VisionDetectionResult(emptyList(), 0, 1.0f),
                            AutonomousBotController.FALLBACK_IDLE_RESCAN_MS,
                        )
                    }
                    mainHandler.post {
                        if (isRunning && token == activeSequenceToken) {
                            handleObserveResult(token, stepResult)
                        }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    mainHandler.post {
                        if (isRunning && token == activeSequenceToken) {
                            scheduleNextCycle(token, AutonomousBotController.FALLBACK_IDLE_RESCAN_MS)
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

    private fun handleObserveResult(token: Int, result: ObserveStepResult) {
        if (!isRunning || token != activeSequenceToken) return
        refreshTelemetryHud()

        when (result) {
            is ObserveStepResult.DuplicateOrStaleFrame -> {
                scheduleNextCycle(token, DUPLICATE_FRAME_WAIT_MS)
            }
            is ObserveStepResult.NoEnemyDetected -> {
                updateEnemyIndicator(0)
                targetMarkerView?.visibility = View.GONE
                scheduleNextCycle(token, result.nextScanDelayMs)
            }
            is ObserveStepResult.ReadyToFire -> {
                val planned = result.plannedShot
                updateEnemyIndicator(planned.detection.enemyCount)
                showTargetMarker(planned.decision.predictedNormX, planned.decision.predictedNormY)
                dispatchPlannedShot(token, planned)
            }
        }
    }

    private fun executeBlindShot(token: Int) {
        if (!botController.tryBeginGesture()) {
            scheduleNextCycle(token, GESTURE_CONTENTION_RETRY_MS)
            return
        }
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
        dispatchRawSwipe(
            token = token,
            swipe = swipe,
            width = w,
            height = h,
            postTaps = emptyList(),
            plannedShot = null,
        )
    }

    private fun dispatchPlannedShot(token: Int, planned: PlannedShot) {
        if (!botController.tryBeginGesture()) {
            scheduleNextCycle(token, GESTURE_CONTENTION_RETRY_MS)
            return
        }
        dispatchRawSwipe(
            token = token,
            swipe = planned.swipe,
            width = landscapeWidth.toFloat(),
            height = landscapeHeight.toFloat(),
            postTaps = planned.postShotTaps,
            plannedShot = planned,
        )
    }

    private fun dispatchRawSwipe(
        token: Int,
        swipe: SwipeVector,
        width: Float,
        height: Float,
        postTaps: List<Pair<Float, Float>>,
        plannedShot: PlannedShot?,
    ) {
        if (!isRunning || token != activeSequenceToken) {
            botController.endGesture()
            return
        }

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
                    if (!isRunning || token != activeSequenceToken) {
                        botController.endGesture()
                        return
                    }
                    shotCount++
                    shotCounterView.text = "🏹 $shotCount"

                    val tapQueue = ArrayDeque(postTaps)
                    dispatchTapQueue(tapQueue, width, height, token) {
                        botController.endGesture()
                        if (plannedShot != null) {
                            botController.onShotGestureDispatched(plannedShot)
                            startProjectileTrackingLoop(token)
                        } else {
                            scheduleNextCycle(token, cooldownOptionsMs[cooldownIndex])
                        }
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    botController.endGesture()
                    if (!isRunning || token != activeSequenceToken) return
                    scheduleNextCycle(token, cooldownOptionsMs[cooldownIndex])
                }
            },
            mainHandler,
        )

        if (!dispatched) {
            botController.endGesture()
            scheduleNextCycle(token, cooldownOptionsMs[cooldownIndex])
        }
    }

    private fun startProjectileTrackingLoop(token: Int) {
        if (!isRunning || token != activeSequenceToken) return
        lastFlightFrameSeqSeen = ScreenCaptureManager.currentFrameSequence()

        if (ScreenCaptureManager.isCapturing.value) {
            scheduleHighFpsImpactPoll(
                token = token,
                elapsedMs = HIGH_FPS_TRACK_START_MS,
                initialDelayMs = HIGH_FPS_TRACK_START_MS,
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            FALLBACK_CHECK_OFFSETS_MS.forEachIndexed { index, delayMs ->
                mainHandler.postDelayed(
                    {
                        if (!isRunning || token != activeSequenceToken) return@postDelayed
                        performFallbackImpactCheck(
                            token = token,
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
        elapsedMs: Long,
        initialDelayMs: Long,
    ) {
        mainHandler.postDelayed(
            {
                if (!isRunning || token != activeSequenceToken) return@postDelayed
                // Strictly prevent reprocessing the exact same frame
                val newFrame = ScreenCaptureManager.getLatestFrameIfNew(
                    lastSeenSequence = lastFlightFrameSeqSeen,
                    maxAgeMs = 250L,
                )
                if (newFrame != null && !visionExecutor.isShutdown) {
                    lastFlightFrameSeqSeen = newFrame.frameSequence
                    visionExecutor.execute {
                        botController.processProjectileFrame(newFrame)
                        val done = botController.isProjectileVerificationComplete()
                        val markerPos = botController.latestProjectilePosition()
                        mainHandler.post {
                            if (!isRunning || token != activeSequenceToken) return@post
                            if (markerPos != null) {
                                showImpactMarker(markerPos.first, markerPos.second)
                            }
                            if (done || elapsedMs >= HIGH_FPS_TRACK_END_MS) {
                                finalizeShotLearning(token, elapsedMs)
                            } else {
                                scheduleHighFpsImpactPoll(
                                    token = token,
                                    elapsedMs = elapsedMs + HIGH_FPS_POLL_INTERVAL_MS,
                                    initialDelayMs = HIGH_FPS_POLL_INTERVAL_MS,
                                )
                            }
                        }
                    }
                } else if (elapsedMs >= HIGH_FPS_TRACK_END_MS) {
                    finalizeShotLearning(token, elapsedMs)
                } else {
                    scheduleHighFpsImpactPoll(
                        token = token,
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
        isFinalCheck: Boolean,
    ) {
        if (visionExecutor.isShutdown) {
            if (isFinalCheck) finalizeShotLearning(token, FALLBACK_CHECK_OFFSETS_MS.last())
            return
        }

        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            visionExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val frame = screenshotToCapturedFrame(screenshot)
                    if (frame != null) {
                        botController.processProjectileFrame(frame)
                    }
                    val markerPos = botController.latestProjectilePosition()
                    mainHandler.post {
                        if (!isRunning || token != activeSequenceToken) return@post
                        if (markerPos != null) {
                            showImpactMarker(markerPos.first, markerPos.second)
                        }
                        if (isFinalCheck) {
                            finalizeShotLearning(token, FALLBACK_CHECK_OFFSETS_MS.last())
                        }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    mainHandler.post {
                        if (isFinalCheck && isRunning && token == activeSequenceToken) {
                            finalizeShotLearning(token, FALLBACK_CHECK_OFFSETS_MS.last())
                        }
                    }
                }
            },
        )
    }

    private fun finalizeShotLearning(token: Int, trackedElapsedMs: Long) {
        if (!isRunning || token != activeSequenceToken) return

        val record = botController.finalizeShotAndLearn()
        if (record?.impactX != null && record.impactY != null) {
            showImpactMarker(record.impactX, record.impactY)
        }
        updateLearnedFactorDisplay()

        val remainingCooldown = max(90L, cooldownOptionsMs[cooldownIndex] - trackedElapsedMs)
        scheduleNextCycle(token, remainingCooldown)
    }

    private fun dispatchTapQueue(
        queue: ArrayDeque<Pair<Float, Float>>,
        width: Float,
        height: Float,
        token: Int,
        onAllFinished: () -> Unit,
    ) {
        if (!isRunning || token != activeSequenceToken) {
            botController.endGesture()
            return
        }
        if (queue.isEmpty()) {
            onAllFinished()
            return
        }

        val (x, y) = queue.removeFirst()
        val path = Path().apply {
            moveTo(x.coerceIn(1f, width - 1f), y.coerceIn(1f, height - 1f))
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 55L))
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
        private const val HIGH_FPS_TRACK_START_MS = 140L
        private const val HIGH_FPS_TRACK_END_MS = 1050L
        private const val HIGH_FPS_POLL_INTERVAL_MS = 40L
        private val FALLBACK_CHECK_OFFSETS_MS = longArrayOf(350L, 620L, 920L)
        private const val DUPLICATE_FRAME_WAIT_MS = 35L
        private const val GESTURE_CONTENTION_RETRY_MS = 80L
    }
}
