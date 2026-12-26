package com.andblink.displayoffset.imu

import org.junit.Assert.assertEquals
import org.junit.Test

class QuaternionTest {

    @Test
    fun pureYawAndPitch_matchCanonicalGlassesFrameSigns() {
        val leftYaw = Quaternion.fromAxisAngleDeg(0f, 1f, 0f, 10f)
        val (yawL, pitchL) = leftYaw.forwardYawPitchDeg()
        assertEquals(10f, yawL, 0.05f)
        assertEquals(0f, pitchL, 0.05f)

        val upPitch = Quaternion.fromAxisAngleDeg(1f, 0f, 0f, 8f)
        val (yawU, pitchU) = upPitch.forwardYawPitchDeg()
        assertEquals(0f, yawU, 0.05f)
        assertEquals(8f, pitchU, 0.05f)
    }

    @Test
    fun relativeYawPitch_cancelsArbitraryReferenceHeadingAndPitch() {
        // Wearer starts turned 45 deg right and looking 5 deg down
        val refYaw = Quaternion.fromAxisAngleDeg(0f, 1f, 0f, -45f)
        val refPitch = Quaternion.fromAxisAngleDeg(1f, 0f, 0f, -5f)
        val reference = (refYaw * refPitch).normalized()

        // Wearer then turns 12 deg left and tilts 7 deg up from reference
        val curYaw = Quaternion.fromAxisAngleDeg(0f, 1f, 0f, -33f)
        val curPitch = Quaternion.fromAxisAngleDeg(1f, 0f, 0f, 2f)
        val current = (curYaw * curPitch).normalized()

        val (deltaYaw, deltaPitch) = current.relativeYawPitchDeg(reference)
        assertEquals(12f, deltaYaw, 0.1f)
        assertEquals(7f, deltaPitch, 0.1f)
    }

    @Test
    fun slerp_interpolatesShortestArcAcrossHemisphereFlip() {
        val a = Quaternion.fromAxisAngleDeg(0f, 1f, 0f, 0f)
        val bPos = Quaternion.fromAxisAngleDeg(0f, 1f, 0f, 20f)
        val bNeg = Quaternion(-bPos.w, -bPos.x, -bPos.y, -bPos.z)

        val mid = a.slerp(bNeg, 0.5f)
        val (yaw, pitch) = mid.forwardYawPitchDeg()
        assertEquals(10f, yaw, 0.05f)
        assertEquals(0f, pitch, 0.05f)
    }
}
