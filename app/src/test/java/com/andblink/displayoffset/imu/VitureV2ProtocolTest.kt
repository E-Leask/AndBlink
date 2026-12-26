package com.andblink.displayoffset.imu

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VitureV2ProtocolTest {

    @Test
    fun buildEnablePoseCommand_matchesVerifiedWireBytes() {
        val frame = VitureV2Protocol.buildEnablePoseCommand(VitureV2Protocol.RATE_240HZ)
        // Preamble 0x0010 LE, MsgID 0x0301 LE, Len 2 LE, Checksum 0x01+0x03=4 LE, Payload [0x01, 0x03]
        assertArrayEquals(
            byteArrayOf(0x10, 0x00, 0x01, 0x03, 0x02, 0x00, 0x04, 0x00, 0x01, 0x03),
            frame
        )

        val parsed = VitureV2Protocol.parseFrame(frame)
        assertNotNull(parsed)
        assertEquals(VitureV2Protocol.MSG_IMU_CTRL, parsed!!.msgId)
        assertArrayEquals(byteArrayOf(0x01, 0x03), parsed.payload)
    }

    @Test
    fun parsePoseEvent_decodesQuaternionAndRejectsBadChecksum() {
        val payload = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0) // reserved
            putInt(123456) // tick
            putFloat(0.9961947f) // w (~10 deg around +Y)
            putFloat(0.0f) // x
            putFloat(0.08715574f) // y
            putFloat(0.0f) // z
        }.array()

        val wire = VitureV2Protocol.buildFrame(VitureV2Protocol.MSG_EVT_POSE, payload)
        val frame = VitureV2Protocol.parseFrame(wire)
        assertNotNull(frame)
        assertEquals(VitureV2Protocol.MSG_EVT_POSE, frame!!.msgId)

        val pose = VitureV2Protocol.parsePosePayload(frame.payload)
        assertNotNull(pose)
        assertEquals(123456L, pose!!.tick)
        val (yawDeg, pitchDeg) = pose.quaternion.forwardYawPitchDeg()
        assertEquals(10f, yawDeg, 0.05f)
        assertEquals(0f, pitchDeg, 0.05f)

        // Corrupt a payload byte -> checksum must reject
        wire[12] = (wire[12].toInt() xor 0xFF).toByte()
        assertNull(VitureV2Protocol.parseFrame(wire))
    }
}
