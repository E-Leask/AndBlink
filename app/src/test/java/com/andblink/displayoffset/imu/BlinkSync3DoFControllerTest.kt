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
}
