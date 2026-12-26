package com.andblink.displayoffset.input

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.sign

/**
 * High-level offset commands produced by physical keyboard hotkeys or Bluetooth controllers.
 */
sealed interface OffsetCommand {
    data class Nudge(val dx: Float, val dy: Float) : OffsetCommand
    data object Reset : OffsetCommand
    data class AdjustScale(val delta: Float) : OffsetCommand
    data class RecallPreset(val slot: Int) : OffsetCommand
    data class SavePreset(val slot: Int) : OffsetCommand
    data object ToggleGuides : OffsetCommand
    data object ToggleOffsetLock : OffsetCommand
    data class ContinuousVelocity(val vxPxPerSec: Float, val vyPxPerSec: Float) : OffsetCommand
    /** Iteration 0 emulated singular blink: snaps offset to closest integer pixel via 3DoF IMU. */
    data object EmulateBlink : OffsetCommand
    /** Re-anchors the 3DoF IMU reference pose to the current head orientation. */
    data object RecenterImu : OffsetCommand
    /** Toggles the small preview dot showing where the screen would center on a blink. */
    data object ToggleBlinkPreviewDot : OffsetCommand
}

data class KeyHandleResult(
    val consumed: Boolean,
    val command: OffsetCommand? = null,
    val hudMessage: String? = null
)

/**
 * Pure input translator for physical keyboards and Bluetooth gamepads / remotes.
 *
 * Keyboard Hotkeys (always active regardless of offset-lock):
 * - Ctrl + Alt + Arrows           : Nudge desktop by [stepPx]
 * - Ctrl + Alt + Shift + Arrows   : Coarse nudge by [coarseStepPx]
 * - Ctrl + Alt + 0 / Home         : Reset offset to (0, 0) & scale 1.0x
 * - Ctrl + Alt + 1..4             : Recall offset preset 1..4
 * - Ctrl + Alt + Shift + 1..4     : Save current offset to preset 1..4
 * - Ctrl + Alt + [ / ]            : Zoom out / Zoom in (5% steps)
 * - Ctrl + Alt + G                : Toggle calibration border guides
 * - Ctrl + Alt + P                : Toggle Offset-Lock mode (bare arrows pan directly)
 *
 * Bluetooth Controller / Gamepad:
 * - Analog Stick (Left or Right)  : Smooth continuous panning (when Offset-Lock is ON or L1 held)
 * - D-Pad / Hat Switch            : Discrete pixel stepping (when Offset-Lock is ON or L1 held)
 * - L1 (LB)                       : Hold as modifier to pan with sticks/D-pad anytime
 * - R1 (RB)                       : Hold with L1 for coarse speed, or tap with L1+D-pad
 * - SELECT / BACK / THUMBL        : Toggle Offset-Lock (SELECT) or Reset offset (L1 + THUMBL/START)
 * - A / B / X / Y (while L1 held) : Recall presets 1 / 2 / 3 / 4
 */
class OffsetInputController(
    private val deadzone: Float = 0.16f
) {
    private var leftBumperHeld = false
    private var rightBumperHeld = false
    private var lastHatX = 0
    private var lastHatY = 0
    private var lastVelocityX = 0f
    private var lastVelocityY = 0f

    fun handleKeyEvent(
        event: KeyEvent,
        stepPx: Float,
        coarseStepPx: Float,
        offsetLockMode: Boolean
    ): KeyHandleResult = handleKey(
        action = event.action,
        keyCode = event.keyCode,
        isCtrlPressed = event.isCtrlPressed,
        isAltPressed = event.isAltPressed,
        isShiftPressed = event.isShiftPressed,
        stepPx = stepPx,
        coarseStepPx = coarseStepPx,
        offsetLockMode = offsetLockMode,
        repeatCount = event.repeatCount
    )

    internal fun handleKey(
        action: Int,
        keyCode: Int,
        isCtrlPressed: Boolean,
        isAltPressed: Boolean,
        isShiftPressed: Boolean,
        stepPx: Float,
        coarseStepPx: Float,
        offsetLockMode: Boolean,
        repeatCount: Int = 0
    ): KeyHandleResult {
        val isDown = action == KeyEvent.ACTION_DOWN
        val isUp = action == KeyEvent.ACTION_UP

        // Track Bluetooth gamepad L1/R1 modifiers
        if (keyCode == KeyEvent.KEYCODE_BUTTON_L1) {
            leftBumperHeld = isDown
            return KeyHandleResult(consumed = offsetLockMode || isDown)
        }
        if (keyCode == KeyEvent.KEYCODE_BUTTON_R1) {
            rightBumperHeld = isDown
            return KeyHandleResult(consumed = leftBumperHeld || offsetLockMode)
        }

        val ctrlAlt = isCtrlPressed && isAltPressed
        val shift = isShiftPressed

        // 1) Keyboard Hotkeys: Ctrl + Alt + ...
        if (ctrlAlt) {
            if (isUp) {
                // Consume matching key-up for any hotkey we handle on key-down
                return KeyHandleResult(consumed = isHotkeyKeyCode(keyCode))
            }
            val step = if (shift) coarseStepPx else stepPx
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> KeyHandleResult(true, OffsetCommand.Nudge(-step, 0f))
                KeyEvent.KEYCODE_DPAD_RIGHT -> KeyHandleResult(true, OffsetCommand.Nudge(step, 0f))
                KeyEvent.KEYCODE_DPAD_UP -> KeyHandleResult(true, OffsetCommand.Nudge(0f, -step))
                KeyEvent.KEYCODE_DPAD_DOWN -> KeyHandleResult(true, OffsetCommand.Nudge(0f, step))
                KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_MOVE_HOME ->
                    if (shift) {
                        KeyHandleResult(true, OffsetCommand.RecenterImu, "3DoF IMU recentered")
                    } else {
                        KeyHandleResult(true, OffsetCommand.Reset, "Offset reset (0, 0)")
                    }
                KeyEvent.KEYCODE_1 -> presetResult(1, shift)
                KeyEvent.KEYCODE_2 -> presetResult(2, shift)
                KeyEvent.KEYCODE_3 -> presetResult(3, shift)
                KeyEvent.KEYCODE_4 -> presetResult(4, shift)
                KeyEvent.KEYCODE_LEFT_BRACKET, KeyEvent.KEYCODE_MINUS ->
                    KeyHandleResult(true, OffsetCommand.AdjustScale(-0.05f))
                KeyEvent.KEYCODE_RIGHT_BRACKET, KeyEvent.KEYCODE_EQUALS ->
                    KeyHandleResult(true, OffsetCommand.AdjustScale(0.05f))
                KeyEvent.KEYCODE_G ->
                    KeyHandleResult(true, OffsetCommand.ToggleGuides, "Toggled border guides")
                KeyEvent.KEYCODE_D ->
                    KeyHandleResult(true, OffsetCommand.ToggleBlinkPreviewDot, "Toggled Blink Center Dot")
                KeyEvent.KEYCODE_P ->
                    KeyHandleResult(true, OffsetCommand.ToggleOffsetLock, "Toggled Offset-Lock mode")
                KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_B ->
                    if (repeatCount == 0) {
                        KeyHandleResult(true, OffsetCommand.EmulateBlink, "Emulated Blink (3DoF Snap)")
                    } else {
                        KeyHandleResult(consumed = true)
                    }
                else -> KeyHandleResult(consumed = false)
            }
        }

        // 2) Bluetooth Gamepad shortcuts when L1 is held or Offset-Lock mode is active
        val gamepadActive = leftBumperHeld || offsetLockMode
        if (isGamepadButton(keyCode) && (gamepadActive || keyCode == KeyEvent.KEYCODE_BUTTON_SELECT)) {
            if (isUp) return KeyHandleResult(consumed = true)
            return when (keyCode) {
                KeyEvent.KEYCODE_BUTTON_SELECT ->
                    KeyHandleResult(true, OffsetCommand.ToggleOffsetLock, "Toggled Offset-Lock mode")
                KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_START ->
                    KeyHandleResult(true, OffsetCommand.Reset, "Offset reset (0, 0)")
                KeyEvent.KEYCODE_BUTTON_A -> KeyHandleResult(true, OffsetCommand.RecallPreset(1), "Preset 1")
                KeyEvent.KEYCODE_BUTTON_B -> KeyHandleResult(true, OffsetCommand.RecallPreset(2), "Preset 2")
                KeyEvent.KEYCODE_BUTTON_X -> KeyHandleResult(true, OffsetCommand.RecallPreset(3), "Preset 3")
                KeyEvent.KEYCODE_BUTTON_Y -> KeyHandleResult(true, OffsetCommand.RecallPreset(4), "Preset 4")
                KeyEvent.KEYCODE_BUTTON_THUMBR ->
                    KeyHandleResult(true, OffsetCommand.ToggleGuides, "Toggled border guides")
                else -> KeyHandleResult(consumed = false)
            }
        }

        // 3) Direct D-pad / Arrow keys & 1-key Space blink trigger when Offset-Lock or L1 is active
        if (gamepadActive && keyCode == KeyEvent.KEYCODE_SPACE) {
            if (isUp || repeatCount > 0) return KeyHandleResult(consumed = true)
            return KeyHandleResult(true, OffsetCommand.EmulateBlink, "Emulated Blink (3DoF Snap)")
        }
        if (gamepadActive && isDirectionKey(keyCode)) {
            if (isUp) return KeyHandleResult(consumed = true)
            val step = if (shift || rightBumperHeld) coarseStepPx else stepPx
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> KeyHandleResult(true, OffsetCommand.Nudge(-step, 0f))
                KeyEvent.KEYCODE_DPAD_RIGHT -> KeyHandleResult(true, OffsetCommand.Nudge(step, 0f))
                KeyEvent.KEYCODE_DPAD_UP -> KeyHandleResult(true, OffsetCommand.Nudge(0f, -step))
                KeyEvent.KEYCODE_DPAD_DOWN -> KeyHandleResult(true, OffsetCommand.Nudge(0f, step))
                else -> KeyHandleResult(consumed = false)
            }
        }

        return KeyHandleResult(consumed = false)
    }

    /**
     * Handles Bluetooth joystick / gamepad generic motion events (analog sticks & HAT D-pad).
     */
    fun handleJoystickMotion(
        event: MotionEvent,
        stepPx: Float,
        coarseStepPx: Float,
        stickSpeedPxPerSec: Float,
        offsetLockMode: Boolean
    ): List<OffsetCommand> {
        val isJoystick = (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
            (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        if (!isJoystick || event.action != MotionEvent.ACTION_MOVE) return emptyList()

        val active = leftBumperHeld || offsetLockMode
        val commands = mutableListOf<OffsetCommand>()

        if (!active) {
            if (lastVelocityX != 0f || lastVelocityY != 0f) {
                lastVelocityX = 0f
                lastVelocityY = 0f
                commands += OffsetCommand.ContinuousVelocity(0f, 0f)
            }
            lastHatX = 0
            lastHatY = 0
            return commands
        }

        // HAT switch discrete D-pad stepping
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X).toInt()
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y).toInt()
        val step = if (rightBumperHeld) coarseStepPx else stepPx
        if ((hatX != 0 && hatX != lastHatX) || (hatY != 0 && hatY != lastHatY)) {
            commands += OffsetCommand.Nudge(hatX * step, hatY * step)
        }
        lastHatX = hatX
        lastHatY = hatY

        // Combine left stick (AXIS_X/Y) with right stick (AXIS_Z/RZ)
        val rawX = pickDominantAxis(
            event.getAxisValue(MotionEvent.AXIS_X),
            event.getAxisValue(MotionEvent.AXIS_Z)
        )
        val rawY = pickDominantAxis(
            event.getAxisValue(MotionEvent.AXIS_Y),
            event.getAxisValue(MotionEvent.AXIS_RZ)
        )

        val speedMultiplier = if (rightBumperHeld) 2.2f else 1.0f
        val vx = applyDeadzoneCurve(rawX) * stickSpeedPxPerSec * speedMultiplier
        val vy = applyDeadzoneCurve(rawY) * stickSpeedPxPerSec * speedMultiplier

        if (vx != lastVelocityX || vy != lastVelocityY) {
            lastVelocityX = vx
            lastVelocityY = vy
            commands += OffsetCommand.ContinuousVelocity(vx, vy)
        }

        return commands
    }

    /**
     * Pure helper to compute analog axis response with deadzone + quadratic precision curve.
     */
    internal fun applyDeadzoneCurve(rawAxis: Float): Float {
        val mag = abs(rawAxis)
        if (mag <= deadzone) return 0f
        val normalized = ((mag - deadzone) / (1f - deadzone)).coerceIn(0f, 1f)
        // Quadratic curve gives fine pixel precision near center and fast travel at full deflection
        return sign(rawAxis) * normalized * normalized
    }

    private fun pickDominantAxis(a: Float, b: Float): Float {
        return if (abs(a) >= abs(b)) a else b
    }

    private fun presetResult(slot: Int, save: Boolean): KeyHandleResult {
        return if (save) {
            KeyHandleResult(true, OffsetCommand.SavePreset(slot), "Saved Preset $slot")
        } else {
            KeyHandleResult(true, OffsetCommand.RecallPreset(slot), "Loaded Preset $slot")
        }
    }

    private fun isDirectionKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_DPAD_DOWN -> true
        else -> false
    }

    private fun isGamepadButton(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A,
        KeyEvent.KEYCODE_BUTTON_B,
        KeyEvent.KEYCODE_BUTTON_X,
        KeyEvent.KEYCODE_BUTTON_Y,
        KeyEvent.KEYCODE_BUTTON_SELECT,
        KeyEvent.KEYCODE_BUTTON_START,
        KeyEvent.KEYCODE_BUTTON_THUMBL,
        KeyEvent.KEYCODE_BUTTON_THUMBR -> true
        else -> false
    }

    private fun isHotkeyKeyCode(keyCode: Int): Boolean = isDirectionKey(keyCode) || when (keyCode) {
        KeyEvent.KEYCODE_0,
        KeyEvent.KEYCODE_MOVE_HOME,
        KeyEvent.KEYCODE_1,
        KeyEvent.KEYCODE_2,
        KeyEvent.KEYCODE_3,
        KeyEvent.KEYCODE_4,
        KeyEvent.KEYCODE_LEFT_BRACKET,
        KeyEvent.KEYCODE_RIGHT_BRACKET,
        KeyEvent.KEYCODE_MINUS,
        KeyEvent.KEYCODE_EQUALS,
        KeyEvent.KEYCODE_G,
        KeyEvent.KEYCODE_D,
        KeyEvent.KEYCODE_P,
        KeyEvent.KEYCODE_SPACE,
        KeyEvent.KEYCODE_B -> true
        else -> false
    }
}
