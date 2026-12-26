package com.andblink.displayoffset.input

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OffsetInputControllerTest {

    @Test
    fun ctrlAltArrows_nudgeByStandardStep_andShiftUsesCoarseStep() {
        val controller = OffsetInputController()

        val right = controller.handleKey(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_DPAD_RIGHT,
            isCtrlPressed = true,
            isAltPressed = true,
            isShiftPressed = false,
            stepPx = 24f,
            coarseStepPx = 96f,
            offsetLockMode = false
        )
        assertTrue(right.consumed)
        assertEquals(OffsetCommand.Nudge(24f, 0f), right.command)

        val coarseUp = controller.handleKey(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_DPAD_UP,
            isCtrlPressed = true,
            isAltPressed = true,
            isShiftPressed = true,
            stepPx = 24f,
            coarseStepPx = 96f,
            offsetLockMode = false
        )
        assertTrue(coarseUp.consumed)
        assertEquals(OffsetCommand.Nudge(0f, -96f), coarseUp.command)
    }

    @Test
    fun bareArrows_passThroughWhenUnlocked_andPanWhenLocked() {
        val controller = OffsetInputController()

        val unlocked = controller.handleKey(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_DPAD_LEFT,
            isCtrlPressed = false,
            isAltPressed = false,
            isShiftPressed = false,
            stepPx = 24f,
            coarseStepPx = 96f,
            offsetLockMode = false
        )
        assertFalse(unlocked.consumed)

        val locked = controller.handleKey(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_DPAD_LEFT,
            isCtrlPressed = false,
            isAltPressed = false,
            isShiftPressed = false,
            stepPx = 24f,
            coarseStepPx = 96f,
            offsetLockMode = true
        )
        assertTrue(locked.consumed)
        assertEquals(OffsetCommand.Nudge(-24f, 0f), locked.command)
    }

    @Test
    fun gamepadL1Modifier_enablesDpadAndPresets() {
        val controller = OffsetInputController()

        // Hold L1
        controller.handleKey(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_BUTTON_L1,
            isCtrlPressed = false,
            isAltPressed = false,
            isShiftPressed = false,
            stepPx = 20f,
            coarseStepPx = 80f,
            offsetLockMode = false
        )

        // Tap A -> Preset 1
        val preset1 = controller.handleKey(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_BUTTON_A,
            isCtrlPressed = false,
            isAltPressed = false,
            isShiftPressed = false,
            stepPx = 20f,
            coarseStepPx = 80f,
            offsetLockMode = false
        )
        assertTrue(preset1.consumed)
        assertEquals(OffsetCommand.RecallPreset(1), preset1.command)

        // Release L1 -> A should pass through again
        controller.handleKey(
            action = KeyEvent.ACTION_UP,
            keyCode = KeyEvent.KEYCODE_BUTTON_L1,
            isCtrlPressed = false,
            isAltPressed = false,
            isShiftPressed = false,
            stepPx = 20f,
            coarseStepPx = 80f,
            offsetLockMode = false
        )
        val passThrough = controller.handleKey(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_BUTTON_A,
            isCtrlPressed = false,
            isAltPressed = false,
            isShiftPressed = false,
            stepPx = 20f,
            coarseStepPx = 80f,
            offsetLockMode = false
        )
        assertFalse(passThrough.consumed)
    }

    @Test
    fun deadzoneCurve_zerosSmallDrift_andPreservesSign() {
        val controller = OffsetInputController(deadzone = 0.2f)
        assertEquals(0f, controller.applyDeadzoneCurve(0.15f), 0.0001f)
        assertEquals(0f, controller.applyDeadzoneCurve(-0.19f), 0.0001f)
        assertEquals(1f, controller.applyDeadzoneCurve(1.0f), 0.0001f)
        assertEquals(-1f, controller.applyDeadzoneCurve(-1.0f), 0.0001f)
        // Mid deflection (0.6 -> normalized 0.5 -> quadratic 0.25)
        assertEquals(0.25f, controller.applyDeadzoneCurve(0.6f), 0.001f)
    }

    @Test
    fun emulatedBlinkHotkeys_triggerOnCtrlAltSpace_andBareSpaceInOffsetLock() {
        val controller = OffsetInputController()

        // Ctrl+Alt+Space triggers EmulateBlink on first press, ignores key repeat
        val ctrlAltSpace = controller.handleKey(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_SPACE,
            isCtrlPressed = true,
            isAltPressed = true,
            isShiftPressed = false,
            stepPx = 24f,
            coarseStepPx = 96f,
            offsetLockMode = false,
            repeatCount = 0
        )
        assertTrue(ctrlAltSpace.consumed)
        assertEquals(OffsetCommand.EmulateBlink, ctrlAltSpace.command)

        val repeatSpace = controller.handleKey(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_SPACE,
            isCtrlPressed = true,
            isAltPressed = true,
            isShiftPressed = false,
            stepPx = 24f,
            coarseStepPx = 96f,
            offsetLockMode = false,
            repeatCount = 1
        )
        assertTrue(repeatSpace.consumed)
        assertEquals(null, repeatSpace.command)

        // Bare Space passes through when Offset-Lock is OFF, triggers EmulateBlink when ON
        val bareUnlocked = controller.handleKey(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_SPACE,
            isCtrlPressed = false,
            isAltPressed = false,
            isShiftPressed = false,
            stepPx = 24f,
            coarseStepPx = 96f,
            offsetLockMode = false
        )
        assertFalse(bareUnlocked.consumed)

        val bareLocked = controller.handleKey(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_SPACE,
            isCtrlPressed = false,
            isAltPressed = false,
            isShiftPressed = false,
            stepPx = 24f,
            coarseStepPx = 96f,
            offsetLockMode = true
        )
        assertTrue(bareLocked.consumed)
        assertEquals(OffsetCommand.EmulateBlink, bareLocked.command)

        // Ctrl+Alt+Shift+0 recenters 3DoF IMU anchor
        val recenter = controller.handleKey(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_0,
            isCtrlPressed = true,
            isAltPressed = true,
            isShiftPressed = true,
            stepPx = 24f,
            coarseStepPx = 96f,
            offsetLockMode = false
        )
        assertTrue(recenter.consumed)
        assertEquals(OffsetCommand.RecenterImu, recenter.command)

        // Ctrl+Alt+D toggles the Blink Center Dot preview
        val toggleDot = controller.handleKey(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_D,
            isCtrlPressed = true,
            isAltPressed = true,
            isShiftPressed = false,
            stepPx = 24f,
            coarseStepPx = 96f,
            offsetLockMode = false
        )
        assertTrue(toggleDot.consumed)
        assertEquals(OffsetCommand.ToggleBlinkPreviewDot, toggleDot.command)
    }
}

