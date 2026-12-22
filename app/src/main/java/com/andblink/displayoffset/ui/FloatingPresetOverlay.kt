package com.andblink.displayoffset.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.TextView
import android.widget.Toast
import com.andblink.displayoffset.model.OffsetState
import com.andblink.displayoffset.state.OffsetStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Compact, draggable, non-focusable floating overlay on the phone screen (Display #0) that lets
 * the user quickly recall/save Presets 1–4 and reset to (0, 0) while interacting with another app.
 *
 * Compass layout around center (0, 0):
 * - NW: Preset 1 (↖ P1)    N: Collapse (—)    NE: Preset 2 (↗ P2)
 * -                        Center: Reset (0,0)
 * - SW: Preset 3 (↙ P3)    S: Close (✕)       SE: Preset 4 (↘ P4)
 */
class FloatingPresetOverlay(
    serviceContext: Context,
    private val offsetStore: OffsetStore,
    private val onClosed: () -> Unit
) {

    private val displayManager: DisplayManager =
        serviceContext.getSystemService(DisplayManager::class.java)
    private val phoneDisplay: Display =
        displayManager.getDisplay(Display.DEFAULT_DISPLAY)
            ?: throw IllegalStateException("Default phone display (#0) unavailable")

    private val displayContext: Context = serviceContext.createDisplayContext(phoneDisplay)
    private val windowContext: Context = displayContext.createWindowContext(
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        null
    )
    private val windowManager: WindowManager =
        windowContext.getSystemService(WindowManager::class.java)

    private val density: Float = windowContext.resources.displayMetrics.density
    private val touchSlop: Int = ViewConfiguration.get(windowContext).scaledTouchSlop

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var rootContainer: FrameLayout
    private lateinit var expandedGrid: GridLayout
    private lateinit var collapsedPill: TextView
    private lateinit var layoutParams: WindowManager.LayoutParams

    private val presetButtons = mutableMapOf<Int, TextView>()
    private lateinit var centerResetButton: TextView

    private var collapsed = false
    private var attached = false
    private var tornDown = false

    fun show() {
        check(!tornDown) { "FloatingPresetOverlay has already been torn down" }
        if (attached) return

        rootContainer = FrameLayout(windowContext)
        expandedGrid = buildExpandedPad()
        collapsedPill = buildCollapsedPill()

        rootContainer.addView(expandedGrid)
        rootContainer.addView(collapsedPill)
        applyCollapsedState()

        val defaultX = dp(24)
        val defaultY = dp(220)
        val (rawSavedX, rawSavedY) = offsetStore.getFloatingWidgetPosition(defaultX, defaultY)
        val (savedX, savedY) = clampToSafeBounds(rawSavedX, rawSavedY, dp(48), dp(48))

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX
            y = savedY
            title = "AndBlinkFloatingPresets"
        }

        windowManager.addView(rootContainer, layoutParams)
        attached = true
        offsetStore.setFloatingWidgetVisible(true)

        scope.launch {
            offsetStore.state.collect { state ->
                updateActiveHighlights(state)
            }
        }
        Log.i(TAG, "FloatingPresetOverlay shown on Display #0 at ($savedX, $savedY)")
    }

    fun teardown() {
        if (tornDown) return
        tornDown = true
        scope.cancel()
        if (attached && ::rootContainer.isInitialized) {
            attached = false
            runCatching { windowManager.removeViewImmediate(rootContainer) }
        }
        offsetStore.setFloatingWidgetVisible(false)
        onClosed()
    }

    private fun buildExpandedPad(): GridLayout {
        val pad = dp(8)
        val grid = GridLayout(windowContext).apply {
            columnCount = 3
            rowCount = 3
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(COLOR_CARD_BG)
                setStroke(dp(1), COLOR_CARD_STROKE)
            }
            elevation = dp(8).toFloat()
        }

        // Allow dragging from anywhere on the pad background
        attachDragAndTapListener(grid, onClick = null)

        // Row 0: NW = P1, N = Collapse, NE = P2
        val btnP1 = createPresetButton(slot = 1, text = "↖\nP1")
        val btnCollapse = createUtilityButton(text = "—", textColor = COLOR_TEXT_SECONDARY)
        attachDragAndTapListener(btnCollapse) {
            collapsed = true
            applyCollapsedState()
        }
        val btnP2 = createPresetButton(slot = 2, text = "↗\nP2")

        // Row 1: Center = (0, 0) Reset + drag handle
        centerResetButton = createActionButton(text = "0,0", textSizeSp = 13f)
        attachDragAndTapListener(centerResetButton) {
            centerResetButton.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            offsetStore.resetOffset()
        }

        // Row 2: SW = P3, S = Close, SE = P4
        val btnP3 = createPresetButton(slot = 3, text = "↙\nP3")
        val btnClose = createUtilityButton(text = "✕", textColor = COLOR_ACCENT_RED)
        btnClose.setOnClickListener {
            btnClose.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            teardown()
        }
        val btnP4 = createPresetButton(slot = 4, text = "↘\nP4")

        addGridCell(grid, btnP1, row = 0, col = 0)
        addGridCell(grid, btnCollapse, row = 0, col = 1, compact = true)
        addGridCell(grid, btnP2, row = 0, col = 2)

        addGridCell(grid, centerResetButton, row = 1, col = 1)

        addGridCell(grid, btnP3, row = 2, col = 0)
        addGridCell(grid, btnClose, row = 2, col = 1, compact = true)
        addGridCell(grid, btnP4, row = 2, col = 2)

        return grid
    }

    private fun buildCollapsedPill(): TextView {
        val size = dp(48)
        return TextView(windowContext).apply {
            layoutParams = FrameLayout.LayoutParams(size, size)
            gravity = Gravity.CENTER
            text = "0,0"
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(COLOR_ACCENT_CYAN)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_CARD_BG)
                setStroke(dp(2), COLOR_ACCENT_CYAN)
            }
            elevation = dp(8).toFloat()
        }.also { pill ->
            attachDragAndTapListener(pill) {
                pill.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                collapsed = false
                applyCollapsedState()
            }
        }
    }

    private fun createPresetButton(slot: Int, text: String): TextView {
        val btn = createActionButton(text = text, textSizeSp = 12f)
        btn.setOnClickListener {
            btn.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            offsetStore.recallPreset(slot)
        }
        btn.setOnLongClickListener {
            btn.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            val saved = offsetStore.savePreset(slot)
            if (saved != null) {
                Toast.makeText(
                    windowContext,
                    "Saved P$slot (${saved.offsetX.toInt()}, ${saved.offsetY.toInt()})",
                    Toast.LENGTH_SHORT
                ).show()
            }
            true
        }
        presetButtons[slot] = btn
        return btn
    }

    private fun createActionButton(text: String, textSizeSp: Float): TextView {
        return TextView(windowContext).apply {
            this.text = text
            textSize = textSizeSp
            gravity = Gravity.CENTER
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(COLOR_TEXT_PRIMARY)
            setLineSpacing(0f, 0.92f)
            background = createButtonBackground(active = false)
            isClickable = true
            isFocusable = false
        }
    }

    private fun createUtilityButton(text: String, textColor: Int): TextView {
        return TextView(windowContext).apply {
            this.text = text
            textSize = 13f
            gravity = Gravity.CENTER
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(textColor)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_UTILITY_BG)
            }
            isClickable = true
            isFocusable = false
        }
    }

    private fun addGridCell(
        grid: GridLayout,
        view: View,
        row: Int,
        col: Int,
        compact: Boolean = false
    ) {
        val size = if (compact) dp(34) else dp(48)
        val margin = dp(3)
        val params = GridLayout.LayoutParams(
            GridLayout.spec(row, GridLayout.CENTER),
            GridLayout.spec(col, GridLayout.CENTER)
        ).apply {
            width = size
            height = size
            setMargins(margin, margin, margin, margin)
        }
        grid.addView(view, params)
    }

    private fun createButtonBackground(active: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            if (active) {
                setColor(COLOR_BTN_ACTIVE_BG)
                setStroke(dp(2), COLOR_ACCENT_CYAN)
            } else {
                setColor(COLOR_BTN_BG)
                setStroke(dp(1), COLOR_CARD_STROKE)
            }
        }
    }

    private fun applyCollapsedState() {
        expandedGrid.visibility = if (collapsed) View.GONE else View.VISIBLE
        collapsedPill.visibility = if (collapsed) View.VISIBLE else View.GONE
    }

    private fun updateActiveHighlights(state: OffsetState) {
        val isReset = abs(state.offsetX) < 1f && abs(state.offsetY) < 1f && abs(state.scale - 1.0f) < 0.01f
        centerResetButton.background = createButtonBackground(active = isReset)
        centerResetButton.setTextColor(if (isReset) COLOR_ACCENT_CYAN else COLOR_TEXT_PRIMARY)

        var activeLabel = if (isReset) "0,0" else "⊕"
        for ((slot, button) in presetButtons) {
            val preset = state.presets.firstOrNull { it.slot == slot }
            val matches = preset != null &&
                abs(state.offsetX - preset.offsetX) < 1f &&
                abs(state.offsetY - preset.offsetY) < 1f &&
                abs(state.scale - preset.scale) < 0.01f
            button.background = createButtonBackground(active = matches)
            button.setTextColor(if (matches) COLOR_ACCENT_CYAN else COLOR_TEXT_PRIMARY)
            if (matches) {
                activeLabel = "P$slot"
            }
        }
        collapsedPill.text = activeLabel
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragAndTapListener(view: View, onClick: (() -> Unit)?) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var isDragging = false

        view.setOnTouchListener { _, event ->
            if (!attached) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = layoutParams.x
                    startY = layoutParams.y
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!isDragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val (clampedX, clampedY) = clampToSafeBounds(
                            x = startX + dx.toInt(),
                            y = startY + dy.toInt(),
                            viewWidth = rootContainer.width,
                            viewHeight = rootContainer.height
                        )
                        layoutParams.x = clampedX
                        layoutParams.y = clampedY
                        runCatching { windowManager.updateViewLayout(rootContainer, layoutParams) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        offsetStore.setFloatingWidgetPosition(layoutParams.x, layoutParams.y)
                    } else {
                        onClick?.invoke()
                    }
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    true
                }
                else -> false
            }
        }
    }

    private fun clampToSafeBounds(x: Int, y: Int, viewWidth: Int, viewHeight: Int): Pair<Int, Int> {
        val windowMetrics = windowManager.currentWindowMetrics
        val bounds = windowMetrics.bounds
        val insets = windowMetrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        )
        val minX = insets.left
        val minY = insets.top
        val maxX = (bounds.width() - insets.right - viewWidth).coerceAtLeast(minX)
        val maxY = (bounds.height() - insets.bottom - viewHeight).coerceAtLeast(minY)
        return x.coerceIn(minX, maxX) to y.coerceIn(minY, maxY)
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    companion object {
        private const val TAG = "FloatingPresetOverlay"
        private const val COLOR_CARD_BG = 0xE6181C26.toInt()
        private const val COLOR_CARD_STROKE = 0xFF334155.toInt()
        private const val COLOR_BTN_BG = 0xFF232938.toInt()
        private const val COLOR_BTN_ACTIVE_BG = 0x4038BDF8
        private const val COLOR_UTILITY_BG = 0x552A3142
        private const val COLOR_ACCENT_CYAN = 0xFF38BDF8.toInt()
        private const val COLOR_ACCENT_RED = 0xFFF87171.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFF1F5F9.toInt()
        private const val COLOR_TEXT_SECONDARY = 0xFF94A3B8.toInt()
    }
}
