package com.andblink.displayoffset.gl

import android.content.Context
import android.opengl.GLSurfaceView
import android.view.Choreographer
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.andblink.displayoffset.imu.ImuPoseManager
import com.andblink.displayoffset.input.InputCoordinateMapper
import com.andblink.displayoffset.input.OffsetCommand
import com.andblink.displayoffset.input.OffsetInputController
import com.andblink.displayoffset.shizuku.ShizukuSessionManager
import com.andblink.displayoffset.state.OffsetStore

/**
 * Fullscreen OpenGL ES surface rendered onto the Display Glasses (or Local Preview).
 *
 * Responsibilities:
 * - Hosts [OffsetGLRenderer] with RENDERMODE_WHEN_DIRTY for low latency & minimal GPU overhead.
 * - Intercepts keyboard hotkeys & Bluetooth controller inputs via [OffsetInputController].
 * - Triggers Iteration 0 emulated blinks against [ImuPoseManager] for integer-pixel 3DoF snapping.
 * - Drives smooth vsync-locked continuous panning when a Bluetooth analog stick is deflected.
 * - Remaps all remaining mouse/hover/scroll/touch/keyboard events back into the Shizuku VirtualDisplay.
 */
class GlassesGLSurfaceView(
    context: Context,
    private val offsetStore: OffsetStore,
    private val shizukuManager: ShizukuSessionManager,
    private val imuPoseManager: ImuPoseManager,
    fitToViewport: Boolean,
    private val onSurfaceReady: (Surface) -> Unit,
    private val onHudFeedback: (String) -> Unit
) : GLSurfaceView(context) {

    private val inputController = OffsetInputController()
    private val renderer: OffsetGLRenderer

    private var stickVx = 0f
    private var stickVy = 0f
    private var lastFrameNanos = 0L
    private var tickerRunning = false

    private val stickFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (stickVx == 0f && stickVy == 0f) {
                tickerRunning = false
                lastFrameNanos = 0L
                return
            }
            if (lastFrameNanos != 0L) {
                val dtSec = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                offsetStore.nudge(stickVx * dtSec, stickVy * dtSec)
                requestRender()
            }
            lastFrameNanos = frameTimeNanos
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    init {
        setEGLContextClientVersion(2)
        preserveEGLContextOnPause = true
        isFocusable = true
        isFocusableInTouchMode = true

        renderer = OffsetGLRenderer(
            offsetStore = offsetStore,
            imuPoseManager = imuPoseManager,
            fitToViewport = fitToViewport,
            onSurfaceReady = onSurfaceReady,
            onRequestRender = { requestRender() }
        )
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val state = offsetStore.current
        val result = inputController.handleKeyEvent(
            event = event,
            stepPx = state.stepPx,
            coarseStepPx = state.coarseStepPx,
            offsetLockMode = state.offsetLockMode
        )

        if (result.consumed) {
            result.command?.let { applyCommand(it, result.hudMessage) }
            return true
        }

        // Forward non-hotkey keys directly into the VirtualDisplay
        val virtualId = state.activeVirtualDisplayId
        if (virtualId >= 0) {
            shizukuManager.injectKeyEvent(event, virtualId)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val state = offsetStore.current

        // 1. Check Bluetooth controller / joystick axes first
        val joystickCommands = inputController.handleJoystickMotion(
            event = event,
            stepPx = state.stepPx,
            coarseStepPx = state.coarseStepPx,
            stickSpeedPxPerSec = state.stickSpeedPxPerSec,
            offsetLockMode = state.offsetLockMode
        )
        if (joystickCommands.isNotEmpty()) {
            joystickCommands.forEach { applyCommand(it, null) }
            return true
        }

        // 2. Remap mouse hover, scroll wheel, and button press/release to VirtualDisplay
        if (forwardRemappedMotion(event)) {
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (forwardRemappedMotion(event)) {
            return true
        }
        return super.onTouchEvent(event)
    }

    private fun forwardRemappedMotion(event: MotionEvent): Boolean {
        val state = offsetStore.current
        val virtualId = state.activeVirtualDisplayId
        if (virtualId < 0) return false

        val actionButton = InputCoordinateMapper.resolveActionButton(event)
        val remapped = InputCoordinateMapper.remapMotionEvent(
            source = event,
            rect = renderer.lastDisplayRect,
            virtualWidth = state.virtualWidth,
            virtualHeight = state.virtualHeight
        ) ?: return false

        return try {
            shizukuManager.injectMotionEvent(remapped, virtualId, actionButton)
            true
        } finally {
            remapped.recycle()
        }
    }

    private fun applyCommand(command: OffsetCommand, customMessage: String?) {
        when (command) {
            is OffsetCommand.Nudge -> {
                offsetStore.nudge(command.dx, command.dy)
                val s = offsetStore.current
                onHudFeedback("Offset: X=${s.offsetX.toInt()}px  Y=${s.offsetY.toInt()}px")
            }
            OffsetCommand.Reset -> {
                offsetStore.resetOffset()
                imuPoseManager.recenter(anchorCurrentOffset = false)
                onHudFeedback(customMessage ?: "Offset reset (0, 0) & 3DoF recentered")
            }
            is OffsetCommand.AdjustScale -> {
                offsetStore.adjustScale(command.delta)
                val s = offsetStore.current
                onHudFeedback("Scale: ${(s.scale * 100).toInt()}%")
            }
            is OffsetCommand.RecallPreset -> {
                val preset = offsetStore.recallPreset(command.slot)
                if (preset != null) {
                    onHudFeedback("Preset ${preset.slot} (${preset.label}): X=${preset.offsetX.toInt()} Y=${preset.offsetY.toInt()}")
                }
            }
            is OffsetCommand.SavePreset -> {
                val preset = offsetStore.savePreset(command.slot)
                if (preset != null) {
                    onHudFeedback("Saved Preset ${preset.slot}: X=${preset.offsetX.toInt()} Y=${preset.offsetY.toInt()}")
                }
            }
            OffsetCommand.ToggleGuides -> {
                val enabled = offsetStore.toggleGuides()
                onHudFeedback("Border Guides: ${if (enabled) "ON" else "OFF"}")
            }
            OffsetCommand.ToggleOffsetLock -> {
                val locked = offsetStore.toggleOffsetLock()
                onHudFeedback(
                    if (locked) "Offset-Lock ON (Arrows / Stick pan desktop)"
                    else "Offset-Lock OFF (Pass-through to desktop)"
                )
            }
            is OffsetCommand.ContinuousVelocity -> {
                stickVx = command.vxPxPerSec
                stickVy = command.vyPxPerSec
                if ((stickVx != 0f || stickVy != 0f) && !tickerRunning) {
                    tickerRunning = true
                    lastFrameNanos = 0L
                    Choreographer.getInstance().postFrameCallback(stickFrameCallback)
                }
            }
            OffsetCommand.EmulateBlink -> {
                val msg = imuPoseManager.triggerEmulatedBlink("Key")
                onHudFeedback(msg)
            }
            OffsetCommand.RecenterImu -> {
                val msg = imuPoseManager.recenter(anchorCurrentOffset = true)
                onHudFeedback(msg)
            }
            OffsetCommand.ToggleBlinkPreviewDot -> {
                val enabled = imuPoseManager.toggleBlinkPreviewDot()
                onHudFeedback("Blink Center Dot: ${if (enabled) "ON" else "OFF"}")
            }
        }
        requestRender()
    }

    fun releaseRenderer() {
        stickVx = 0f
        stickVy = 0f
        tickerRunning = false
        Choreographer.getInstance().removeFrameCallback(stickFrameCallback)
        queueEvent { renderer.release() }
    }
}

