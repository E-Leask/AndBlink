package com.andblink.displayoffset.imu

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure wire codec for VITURE Gen2 / Pro 2 XR glasses (`VID 0x35CA`, `PID 0x1301`)
 * USB HID Protocol V2 (no proprietary binary SDK required).
 *
 * Frame layout (little-endian, max 64 bytes per HID interrupt report):
 * - `[0..1]` `u16` preamble = `0x0010`
 * - `[2..3]` `u16` msgId
 * - `[4..5]` `u16` payloadLen
 * - `[6..7]` `u16` checksum = byte sum of payload (mod 65536)
 * - `[8..8+payloadLen-1]` payload
 */
object VitureV2Protocol {

    const val VITURE_VENDOR_ID = 0x35CA
    const val VITURE_PRO2_PRODUCT_ID = 0x1301

    const val FRAME_MAX = 64
    const val HEADER_LEN = 8
    const val PREAMBLE = 0x0010

    // Known Protocol V2 Message IDs
    const val MSG_IMU_CTRL = 0x0301
    const val MSG_EVT_POSE = 0x7308
    const val MSG_EVT_RAW = 0x7309

    // IMU_CTRL stream flags (send POSE alone; combining POSE|RAW can silence Pro 2)
    const val STREAM_OFF = 0x00
    const val STREAM_POSE = 0x01
    const val STREAM_RAW = 0x02

    // Reporting rate indices
    const val RATE_60HZ = 0x00
    const val RATE_90HZ = 0x01
    const val RATE_120HZ = 0x02
    const val RATE_240HZ = 0x03

    data class Frame(
        val msgId: Int,
        val payload: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Frame) return false
            return msgId == other.msgId && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int = 31 * msgId + payload.contentHashCode()
    }

    data class PoseEvent(
        val tick: Long,
        val quaternion: Quaternion
    )

    fun buildFrame(msgId: Int, payload: ByteArray): ByteArray {
        val totalLen = HEADER_LEN + payload.size
        require(totalLen <= FRAME_MAX) { "Payload too large for 64-byte HID frame: ${payload.size}" }
        var sum = 0
        for (b in payload) {
            sum = (sum + (b.toInt() and 0xFF)) and 0xFFFF
        }
        val out = ByteArray(totalLen)
        putU16Le(out, 0, PREAMBLE)
        putU16Le(out, 2, msgId)
        putU16Le(out, 4, payload.size)
        putU16Le(out, 6, sum)
        payload.copyInto(out, destinationOffset = HEADER_LEN)
        return out
    }

    fun buildEnablePoseCommand(rate: Int = RATE_240HZ): ByteArray =
        buildFrame(MSG_IMU_CTRL, byteArrayOf(STREAM_POSE.toByte(), rate.toByte()))

    fun buildDisableImuCommand(): ByteArray =
        buildFrame(MSG_IMU_CTRL, byteArrayOf(STREAM_OFF.toByte(), 0))

    fun parseFrame(buffer: ByteArray, length: Int = buffer.size): Frame? {
        if (length < HEADER_LEN || length > buffer.size) return null
        val preamble = getU16Le(buffer, 0)
        if (preamble != PREAMBLE) return null
        val msgId = getU16Le(buffer, 2)
        val payloadLen = getU16Le(buffer, 4)
        val checksum = getU16Le(buffer, 6)
        val end = HEADER_LEN + payloadLen
        if (end > length) return null

        var sum = 0
        for (i in HEADER_LEN until end) {
            sum = (sum + (buffer[i].toInt() and 0xFF)) and 0xFFFF
        }
        if (sum != checksum) return null

        return Frame(msgId = msgId, payload = buffer.copyOfRange(HEADER_LEN, end))
    }

    /**
     * Parses `MSG_EVT_POSE (0x7308)` payload:
     * `u32 reserved (0..3), u32 tick (4..7), f32 w (8..11), f32 x (12..15), f32 y (16..19), f32 z (20..23)`.
     */
    fun parsePosePayload(payload: ByteArray): PoseEvent? {
        if (payload.size < 24) return null
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val tick = bb.getInt(4).toLong() and 0xFFFF_FFFFL
        val w = bb.getFloat(8)
        val x = bb.getFloat(12)
        val y = bb.getFloat(16)
        val z = bb.getFloat(20)
        if (!w.isFinite() || !x.isFinite() || !y.isFinite() || !z.isFinite()) return null
        val normSq = w * w + x * x + y * y + z * z
        if (normSq < 1e-4f) return null
        return PoseEvent(
            tick = tick,
            quaternion = Quaternion(w, x, y, z).canonicalHemisphere()
        )
    }

    private fun putU16Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun getU16Le(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)
}
