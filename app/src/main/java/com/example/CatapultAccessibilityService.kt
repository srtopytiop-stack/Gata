package com.example

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.res.Configuration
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
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class CatapultAccessibilityService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootOverlay: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private lateinit var dragHandleView: TextView
    private lateinit var playPauseView: TextView
    private lateinit var modeView: TextView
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
    private var targetMode = TargetMode.ALL
    private var powerPercent = BallisticSolver.DEFAULT_POWER_PERCENT
    private val cooldownOptionsMs = longArrayOf(1400L, 1000L, 1900L)
    private val cooldownLabels = arrayOf("1.4s", "1.0s", "1.9s")
    private var cooldownIndex = 0
    private var shotCount = 0
    private var activeSequenceToken = 0

    private var landscapeWidth = 1920
    private var landscapeHeight = 1080
    private var currentBoundsWidth = 1080
    private var currentBoundsHeight = 1920

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        updateScreenBounds()
        createFloatingControlBar()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Gesture automation is controlled directly via the floating overlay bar.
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
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun teardown() {
        stopAutomation()
        mainHandler.removeCallbacksAndMessages(null)
        rootOverlay?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        rootOverlay = null
        layoutParams = null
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
        attachDraggableClick(powerMinusView) { adjustPower(-BallisticSolver.POWER_STEP_PERCENT) }
        attachDraggableClick(powerPlusView) { adjustPower(BallisticSolver.POWER_STEP_PERCENT) }
        attachDraggableClick(speedView) { cycleCooldownSpeed() }
        attachDraggableClick(collapseView) { setCollapsed(true) }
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
            x = dp(16)
            y = dp(48)
        }

        rootOverlay = container
        layoutParams = params
        windowManager.addView(container, params)
        container.post { clampOverlayToScreen() }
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
        val token = activeSequenceToken
        updatePlayPauseVisuals()
        mainHandler.removeCallbacksAndMessages(null)
        executeNextShot(token)
    }

    private fun stopAutomation() {
        isRunning = false
        activeSequenceToken++
        mainHandler.removeCallbacksAndMessages(null)
        updatePlayPauseVisuals()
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

    private fun cycleTargetMode() {
        targetMode = targetMode.next()
        modeView.text = modeLabel(targetMode)
    }

    private fun modeLabel(mode: TargetMode): String = when (mode) {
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

    private fun executeNextShot(token: Int) {
        if (!isRunning || token != activeSequenceToken) return

        updateScreenBounds()
        val w = landscapeWidth.toFloat()
        val h = landscapeHeight.toFloat()
        val swipe = BallisticSolver.solveShot(
            screenWidth = w,
            screenHeight = h,
            mode = targetMode,
            powerPercent = powerPercent,
        )

        val path = Path().apply {
            moveTo(swipe.startX.coerceIn(1f, w - 1f), swipe.startY.coerceIn(1f, h - 1f))
            lineTo(swipe.endX.coerceIn(1f, w - 1f), swipe.endY.coerceIn(1f, h - 1f))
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
                    handlePostShotSkills(token, w, h)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (!isRunning || token != activeSequenceToken) return
                    scheduleNextShot(token)
                }
            },
            mainHandler,
        )

        if (!dispatched) {
            scheduleNextShot(token)
        }
    }

    private fun handlePostShotSkills(token: Int, width: Float, height: Float) {
        val shouldRepair = shotCount % 8 == 0
        val shouldBlueSkill = shotCount % 14 == 0

        when {
            shouldRepair && shouldBlueSkill -> {
                val (rx, ry) = BallisticSolver.repairPoint(width, height)
                dispatchTap(rx, ry, width, height, token) {
                    val (bx, by) = BallisticSolver.blueSkillPoint(width, height)
                    dispatchTap(bx, by, width, height, token) {
                        scheduleNextShot(token)
                    }
                }
            }
            shouldRepair -> {
                val (rx, ry) = BallisticSolver.repairPoint(width, height)
                dispatchTap(rx, ry, width, height, token) {
                    scheduleNextShot(token)
                }
            }
            shouldBlueSkill -> {
                val (bx, by) = BallisticSolver.blueSkillPoint(width, height)
                dispatchTap(bx, by, width, height, token) {
                    scheduleNextShot(token)
                }
            }
            else -> scheduleNextShot(token)
        }
    }

    private fun dispatchTap(
        x: Float,
        y: Float,
        width: Float,
        height: Float,
        token: Int,
        onFinished: () -> Unit,
    ) {
        if (!isRunning || token != activeSequenceToken) return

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
                    if (isRunning && token == activeSequenceToken) {
                        onFinished()
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (isRunning && token == activeSequenceToken) {
                        onFinished()
                    }
                }
            },
            mainHandler,
        )

        if (!dispatched && isRunning && token == activeSequenceToken) {
            onFinished()
        }
    }

    private fun scheduleNextShot(token: Int) {
        if (!isRunning || token != activeSequenceToken) return
        mainHandler.removeCallbacksAndMessages(null)
        val delayMs = cooldownOptionsMs[cooldownIndex]
        mainHandler.postDelayed(
            {
                if (isRunning && token == activeSequenceToken) {
                    executeNextShot(token)
                }
            },
            delayMs,
        )
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
