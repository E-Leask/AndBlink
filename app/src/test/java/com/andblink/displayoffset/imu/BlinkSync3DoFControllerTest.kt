package com.andblink.displayoffset.imu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlinkSync3DoFControllerTest {

    @Test
    fun blinkOccluded_snapsToClosestIntegerPixelFrom3DoFDelta() {
        val controller = BlinkSync3DoFController(pxPerDeg = 47.9f, deadbandPx = 1, shockThresholdDps = 250f)

        // Establish reference at t = 1_000_000 us
        controller.onImuSample(1_000_000L, Quaternion.IDENTITY)
        // Smoothly turn +2.4 deg left and -0.5 deg down over 100 ms (~24.5 dps, well under shock limit)
        val moved = (Quaternion.fromAxisAngleDeg(0f, 1f, 0f, 2.4f) *
            Quaternion.fromAxisAngleDeg(1f, 0f, 0f, -0.5f)).normalized()
        controller.onImuSample(1_100_000L, moved)

        val snap = controller.onBlinkOccluded(
            eventTimestampUs = 1_102_000L,
            currentOffsetX = 0f,
            currentOffsetY = 0f
        )

        // 2.4 * 47.9 = 114.96 -> rounds to +115 px; -0.5 * 47.9 = -23.95 -> rounds to -24 px
        assertTrue(snap.applied)
        assertEquals(115, snap.targetOffsetX)
        assertEquals(-24, snap.targetOffsetY)
    }

    @Test
    fun blinkOccluded_slerpsRingBufferAtExactBlinkTimestamp() {
        val controller = BlinkSync3DoFController(pxPerDeg = 50f, deadbandPx = 1, shockThresholdDps = 500f)
        controller.onImuSample(1_000_000L, Quaternion.IDENTITY)
        controller.onImuSample(1_050_000L, Quaternion.fromAxisAngleDeg(0f, 1f, 0f, 2f))
        controller.onImuSample(1_100_000L, Quaternion.fromAxisAngleDeg(0f, 1f, 0f, 4f))

        // Midpoint between 2 deg and 4 deg -> 3 deg * 50 px/deg = +150 px
        val snap = controller.onBlinkOccluded(
            eventTimestampUs = 1_075_000L,
            currentOffsetX = 0f,
            currentOffsetY = 0f
        )
        assertTrue(snap.applied)
        assertEquals(150, snap.targetOffsetX)
        assertEquals(0, snap.targetOffsetY)
    }

    @Test
    fun shockGate_suppressesSnapDuringSharpPhysicalBump() {
        val controller = BlinkSync3DoFController(pxPerDeg = 48f, deadbandPx = 1, shockThresholdDps = 250f)
        controller.onImuSample(1_000_000L, Quaternion.IDENTITY)
        // 10 deg jump in 10 ms = 1000 deg/s shock
        controller.onImuSample(1_010_000L, Quaternion.fromAxisAngleDeg(0f, 1f, 0f, 10f))

        val snap = controller.onBlinkOccluded(
            eventTimestampUs = 1_015_000L,
            currentOffsetX = 0f,
            currentOffsetY = 0f
        )
        assertFalse(snap.applied)
        assertTrue(snap.reason.contains("Shock gate"))
    }

    @Test
    fun recenter_zerosDeltaAndSupportsAxisInversion() {
        val controller = BlinkSync3DoFController(pxPerDeg = 50f, deadbandPx = 1)
        val initial = Quaternion.fromAxisAngleDeg(0f, 1f, 0f, 10f)
        controller.onImuSample(1_000_000L, initial)
        controller.recenter(newBaseOffsetX = 100, newBaseOffsetY = -50)

        controller.invertYaw = true
        controller.onImuSample(1_100_000L, Quaternion.fromAxisAngleDeg(0f, 1f, 0f, 12f))

        val snap = controller.onBlinkOccluded(
            eventTimestampUs = 1_102_000L,
            currentOffsetX = 100f,
            currentOffsetY = -50f
        )
        // +2 deg yaw inverted -> -2 deg * 50 = -100 px from baseOffsetX (100) -> 0 px
        assertTrue(snap.applied)
        assertEquals(0, snap.targetOffsetX)
        assertEquals(-50, snap.targetOffsetY)
    }

    @Test
    fun previewBlinkTarget_matchesSnapAndClampsToBounds() {
        val controller = BlinkSync3DoFController(pxPerDeg = 50f, deadbandPx = 1)
        controller.onImuSample(1_000_000L, Quaternion.IDENTITY)
        controller.onImuSample(
            1_100_000L,
            (Quaternion.fromAxisAngleDeg(0f, 1f, 0f, 3.0f) *
                Quaternion.fromAxisAngleDeg(1f, 0f, 0f, -2.0f)).normalized()
        )

        val preview = controller.previewBlinkTarget(maxOffsetX = 120f, maxOffsetY = 200f)
        assertTrue(preview != null)
        // +3.0 * 50 = +150 clamped to +120; -2.0 * 50 = -100 within ±200
        assertEquals(120, preview!!.targetOffsetX)
        assertEquals(-100, preview.targetOffsetY)
    }

    @Test
    fun blinkDotPosition_movesInLookDirectionAndCentersAfterBlink() {
        val controller = BlinkSync3DoFController(pxPerDeg = 50f, deadbandPx = 1)
        controller.onImuSample(1_000_000L, Quaternion.IDENTITY)
        // Look UP (+3 deg pitch) and RIGHT (-4 deg yaw):
        // World-anchored screen target shifts LEFT (-200 px) and DOWN (+150 px)
        val lookUpRight = (Quaternion.fromAxisAngleDeg(0f, 1f, 0f, -4.0f) *
            Quaternion.fromAxisAngleDeg(1f, 0f, 0f, 3.0f)).normalized()
        controller.onImuSample(1_100_000L, lookUpRight)

        val preview = controller.previewBlinkTarget()!!
        assertEquals(-200, preview.targetOffsetX)
        assertEquals(150, preview.targetOffsetY)

        // Before blink (currentOffset = 0, 0): dot should move UP (-Y) and RIGHT (+X)
        val (dotXBefore, dotYBefore) = BlinkSync3DoFController.computeBlinkDotPosition(
            viewportWidth = 1920,
            viewportHeight = 1080,
            currentOffsetX = 0f,
            currentOffsetY = 0f,
            targetOffsetX = preview.targetOffsetX.toFloat(),
            targetOffsetY = preview.targetOffsetY.toFloat()
        )
        assertEquals(1160f, dotXBefore, 0.01f) // 960 + 200 (right)
        assertEquals(390f, dotYBefore, 0.01f)  // 540 - 150 (up)

        // After blink (currentOffset snapped to targetOffset = -200, +150): dot centers in vision
        val (dotXAfter, dotYAfter) = BlinkSync3DoFController.computeBlinkDotPosition(
            viewportWidth = 1920,
            viewportHeight = 1080,
            currentOffsetX = preview.targetOffsetX.toFloat(),
            currentOffsetY = preview.targetOffsetY.toFloat(),
            targetOffsetX = preview.targetOffsetX.toFloat(),
            targetOffsetY = preview.targetOffsetY.toFloat()
        )
        assertEquals(960f, dotXAfter, 0.01f)
        assertEquals(540f, dotYAfter, 0.01f)
    }
}
