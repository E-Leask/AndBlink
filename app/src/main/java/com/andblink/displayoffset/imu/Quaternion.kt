package com.andblink.displayoffset.imu

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Unit quaternion in `[w, x, y, z]` Hamilton order.
 *
 * Canonical AndBlink Glasses Frame (right-handed, OpenGL-aligned):
 * - `+X`: Right (wearer's right temple)
 * - `+Y`: Up (top of wearer's head)
 * - `+Z`: Backward (toward wearer's eyes; forward view direction is `-Z`)
 */
data class Quaternion(
    val w: Float,
    val x: Float,
    val y: Float,
    val z: Float
) {
    fun normalized(): Quaternion {
        val norm = sqrt(w * w + x * x + y * y + z * z)
        if (!norm.isFinite() || norm < 1e-6f) return IDENTITY
        val inv = 1f / norm
        return Quaternion(w * inv, x * inv, y * inv, z * inv)
    }

    fun canonicalHemisphere(): Quaternion {
        val n = normalized()
        return if (n.w < 0f) Quaternion(-n.w, -n.x, -n.y, -n.z) else n
    }

    fun conjugate(): Quaternion = Quaternion(w, -x, -y, -z)

    operator fun times(other: Quaternion): Quaternion = Quaternion(
        w = w * other.w - x * other.x - y * other.y - z * other.z,
        x = w * other.x + x * other.w + y * other.z - z * other.y,
        y = w * other.y - x * other.z + y * other.w + z * other.x,
        z = w * other.z + x * other.y - y * other.x + z * other.w
    )

    fun dot(other: Quaternion): Float =
        w * other.w + x * other.x + y * other.y + z * other.z

    /**
     * Shortest-arc angular distance between two orientations, in degrees `[0, 180]`.
     */
    fun angularDistanceDeg(other: Quaternion): Float {
        val d = abs(normalized().dot(other.normalized())).coerceIn(0f, 1f)
        return (2.0 * acos(d.toDouble()) * RAD_TO_DEG).toFloat()
    }

    /**
     * Spherical linear interpolation along the shortest arc.
     */
    fun slerp(other: Quaternion, t: Float): Quaternion {
        val alpha = t.coerceIn(0f, 1f)
        val a = normalized()
        var b = other.normalized()
        var cosTheta = a.dot(b)
        if (cosTheta < 0f) {
            b = Quaternion(-b.w, -b.x, -b.y, -b.z)
            cosTheta = -cosTheta
        }
        if (cosTheta > 0.9995f) {
            return Quaternion(
                w = a.w + alpha * (b.w - a.w),
                x = a.x + alpha * (b.x - a.x),
                y = a.y + alpha * (b.y - a.y),
                z = a.z + alpha * (b.z - a.z)
            ).normalized()
        }
        val theta = acos(cosTheta.coerceIn(-1f, 1f).toDouble())
        val sinTheta = sin(theta)
        val w0 = (sin((1.0 - alpha) * theta) / sinTheta).toFloat()
        val w1 = (sin(alpha * theta) / sinTheta).toFloat()
        return Quaternion(
            w = w0 * a.w + w1 * b.w,
            x = w0 * a.x + w1 * b.x,
            y = w0 * a.y + w1 * b.y,
            z = w0 * a.z + w1 * b.z
        ).normalized()
    }

    /**
     * Extracts the heading (yaw) twist about the world `+Y` axis as a unit `(cos, sin)` pair.
     */
    fun yawTwistAboutY(): Pair<Float, Float> {
        val n = hypot(w.toDouble(), y.toDouble()).toFloat()
        return if (n > 1e-6f) (w / n) to (y / n) else 1f to 0f
    }

    /**
     * Cancels only the world-Y heading component of [reference], keeping pitch & roll
     * gravity-anchored so panning does not tilt the virtual horizon.
     */
    fun recenterYawOnly(reference: Quaternion): Quaternion {
        val (c, s) = reference.normalized().yawTwistAboutY()
        val q = normalized()
        // conj(yawTwist) * q where yawTwist = (c, 0, s, 0)
        return Quaternion(
            w = c * q.w + s * q.y,
            x = c * q.x - s * q.z,
            y = c * q.y - s * q.w,
            z = c * q.z + s * q.x
        ).normalized()
    }

    /**
     * Computes absolute heading (yaw) and elevation (pitch) in degrees by rotating the
     * canonical forward vector `(0, 0, -1)`.
     *
     * - Positive yaw: turning head LEFT (counter-clockwise from above about `+Y`)
     * - Positive pitch: tilting head UP (chin rising about `+X`)
     */
    fun forwardYawPitchDeg(): Pair<Float, Float> {
        val q = normalized()
        // v' = q * (0, 0, -1) * conj(q)
        val fx = -2f * (q.x * q.z + q.w * q.y)
        val fy = -2f * (q.y * q.z - q.w * q.x)
        val fz = -(1f - 2f * (q.x * q.x + q.y * q.y))
        val yawDeg = (atan2(-fx.toDouble(), -fz.toDouble()) * RAD_TO_DEG).toFloat()
        val pitchDeg = (asin(fy.coerceIn(-1f, 1f).toDouble()) * RAD_TO_DEG).toFloat()
        return yawDeg to pitchDeg
    }

    /**
     * Computes gravity-anchored relative `(deltaYawDeg, deltaPitchDeg)` from [reference] to `this`:
     * - Yaw is computed after cancelling [reference]'s world-Y heading (no roll coupling).
     * - Pitch is the direct gravity-referenced elevation delta `pitch(this) - pitch(reference)`.
     */
    fun relativeYawPitchDeg(reference: Quaternion): Pair<Float, Float> {
        val yawRecentered = recenterYawOnly(reference)
        val (deltaYawDeg, curPitchDeg) = yawRecentered.forwardYawPitchDeg()
        val (_, refPitchDeg) = reference.forwardYawPitchDeg()
        return deltaYawDeg to (curPitchDeg - refPitchDeg)
    }

    companion object {
        val IDENTITY = Quaternion(1f, 0f, 0f, 0f)
        private const val RAD_TO_DEG = 180.0 / PI

        fun fromAxisAngleDeg(ax: Float, ay: Float, az: Float, angleDeg: Float): Quaternion {
            val norm = sqrt(ax * ax + ay * ay + az * az)
            if (norm < 1e-6f) return IDENTITY
            val halfRad = (angleDeg.toDouble() * PI / 180.0) * 0.5
            val s = (sin(halfRad) / norm).toFloat()
            val c = kotlin.math.cos(halfRad).toFloat()
            return Quaternion(c, ax * s, ay * s, az * s).normalized()
        }
    }
}
