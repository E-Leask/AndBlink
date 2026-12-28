package com.andblink.displayoffset.imu

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Result of evaluating a blink-occlusion event against the buffered 3DoF IMU pose.
 */
data class BlinkSnapResult(
    val applied: Boolean,
    val targetOffsetX: Int,
    val targetOffsetY: Int,
    val deltaYawDeg: Float,
    val deltaPitchDeg: Float,
    val reason: String
)

data class BlinkTargetPreview(
    val targetOffsetX: Int,
    val targetOffsetY: Int,
    val deltaYawDeg: Float,
    val deltaPitchDeg: Float
)

data class ImuPoseSample(
    val timestampUs: Long,
    val quaternion: Quaternion,
    val angularVelocityDps: Float
)

/**
 * Pure, hardware-agnostic controller implementing AndBlink's Blink-Synchronous 3DoF Snap:
 *
 * 1. Continuously buffers timestamped 3DoF quaternions (from VITURE Pro 2 USB HID or Phone IMU).
 * 2. On a singular blink occlusion trigger (Iteration 0: keyboard hotkey; Rev A+: Blink Pod),
 *    looks up / SLERPs the 3DoF pose at [eventTimestampUs], applies an optional angular-shock
 *    guard, converts relative yaw/pitch to display pixels, and rounds to the **closest integer
 *    pixel** `(round(offsetX), round(offsetY))`.
 */
class BlinkSync3DoFController(
    private val capacity: Int = 256,
    pxPerDeg: Float = DEFAULT_VITURE_PRO2_PX_PER_DEG,
    deadbandPx: Int = 1,
    shockThresholdDps: Float = 250f,
    staleLimitUs: Long = 250_000L
) {
    private val ring = arrayOfNulls<ImuPoseSample>(capacity)
    private var writeIndex = 0
    private var sampleCount = 0

    @Volatile var pxPerDeg: Float = pxPerDeg
    @Volatile var deadbandPx: Int = deadbandPx
    @Volatile var shockThresholdDps: Float = shockThresholdDps
    @Volatile var staleLimitUs: Long = staleLimitUs
    @Volatile var invertYaw: Boolean = false
    @Volatile var invertPitch: Boolean = false

    private var referencePose: Quaternion? = null
    private var baseOffsetX: Int = 0
    private var baseOffsetY: Int = 0
    private var totalSamplesReceived: Long = 0L

    @Synchronized
    fun onImuSample(timestampUs: Long, rawPose: Quaternion) {
        val q = rawPose.canonicalHemisphere()
        val prev = latestSampleLocked()
        val angVelDps = if (prev != null && timestampUs > prev.timestampUs) {
            val dtSec = (timestampUs - prev.timestampUs) / 1_000_000f
            if (dtSec > 1e-5f) q.angularDistanceDeg(prev.quaternion) / dtSec else 0f
        } else {
            0f
        }

        ring[writeIndex] = ImuPoseSample(timestampUs, q, angVelDps)
        writeIndex = (writeIndex + 1) % capacity
        if (sampleCount < capacity) sampleCount++
        totalSamplesReceived++

        if (referencePose == null) {
            referencePose = q
        }
    }

    @Synchronized
    fun clear() {
        ring.fill(null)
        writeIndex = 0
        sampleCount = 0
        referencePose = null
        totalSamplesReceived = 0L
    }

    /**
     * Re-anchors the 3DoF reference orientation to the current head pose at `(baseOffsetX, baseOffsetY)`.
     */
    @Synchronized
    fun recenter(newBaseOffsetX: Int = 0, newBaseOffsetY: Int = 0): Boolean {
        baseOffsetX = newBaseOffsetX
        baseOffsetY = newBaseOffsetY
        val latest = latestSampleLocked()
        referencePose = latest?.quaternion
        return latest != null
    }

    @Synchronized
    fun totalSamples(): Long = totalSamplesReceived

    @Synchronized
    fun currentRelativeYawPitchDeg(): Pair<Float, Float> {
        val latest = latestSampleLocked() ?: return 0f to 0f
        val ref = referencePose ?: return 0f to 0f
        val (yaw, pitch) = latest.quaternion.relativeYawPitchDeg(ref)
        return applySignInversion(yaw, pitch)
    }

    /**
     * Computes where the screen offset would snap if a blink occurred right now, rounded to the
     * closest integer pixel and clamped to `[±maxOffsetX, ±maxOffsetY]`.
     */
    @Synchronized
    fun previewBlinkTarget(
        maxOffsetX: Float = Float.POSITIVE_INFINITY,
        maxOffsetY: Float = Float.POSITIVE_INFINITY
    ): BlinkTargetPreview? {
        val latest = latestSampleLocked() ?: return null
        val ref = referencePose ?: latest.quaternion
        val (rawYawDeg, rawPitchDeg) = latest.quaternion.relativeYawPitchDeg(ref)
        val (yawDeg, pitchDeg) = applySignInversion(rawYawDeg, rawPitchDeg)
        val gain = pxPerDeg
        val rawX = (baseOffsetX + yawDeg * gain).roundToInt().toFloat()
        val rawY = (baseOffsetY + pitchDeg * gain).roundToInt().toFloat()
        val clampedX = if (maxOffsetX.isFinite()) rawX.coerceIn(-maxOffsetX, maxOffsetX).roundToInt() else rawX.roundToInt()
        val clampedY = if (maxOffsetY.isFinite()) rawY.coerceIn(-maxOffsetY, maxOffsetY).roundToInt() else rawY.roundToInt()
        return BlinkTargetPreview(
            targetOffsetX = clampedX,
            targetOffsetY = clampedY,
            deltaYawDeg = yawDeg,
            deltaPitchDeg = pitchDeg
        )
    }

    /**
     * Evaluates a blink-occlusion event at [eventTimestampUs] and returns the closest integer-pixel
     * offset target for `OffsetStore`.
     */
    @Synchronized
    fun onBlinkOccluded(
        eventTimestampUs: Long,
        currentOffsetX: Float,
        currentOffsetY: Float
    ): BlinkSnapResult {
        val curX = currentOffsetX.roundToInt()
        val curY = currentOffsetY.roundToInt()

        val latest = latestSampleLocked()
            ?: return BlinkSnapResult(false, curX, curY, 0f, 0f, "No IMU pose received yet")

        val ageUs = eventTimestampUs - latest.timestampUs
        if (ageUs > staleLimitUs) {
            return BlinkSnapResult(false, curX, curY, 0f, 0f, "IMU stream stale (${ageUs / 1000} ms)")
        }

        val ref = referencePose ?: latest.quaternion.also { referencePose = it }
        val poseAtBlink = sampleAtLocked(eventTimestampUs) ?: latest.quaternion

        // Shock gate: reject snaps during sharp physical bumps to the glasses frame
        if (shockThresholdDps > 0f) {
            val peakDps = maxAngularVelocityInWindowLocked(
                startUs = eventTimestampUs - 40_000L,
                endUs = eventTimestampUs + 10_000L
            )
            if (peakDps > shockThresholdDps) {
                return BlinkSnapResult(
                    applied = false,
                    targetOffsetX = curX,
                    targetOffsetY = curY,
                    deltaYawDeg = 0f,
                    deltaPitchDeg = 0f,
                    reason = "Shock gate suppressed (${peakDps.roundToInt()} °/s)"
                )
            }
        }

        val (rawYawDeg, rawPitchDeg) = poseAtBlink.relativeYawPitchDeg(ref)
        val (yawDeg, pitchDeg) = applySignInversion(rawYawDeg, rawPitchDeg)

        val gain = pxPerDeg
        // Positive yaw (head turned left) moves world-anchored screen right (+X).
        // Positive pitch (head tilted up) moves world-anchored screen down (+Y).
        val targetX = (baseOffsetX + yawDeg * gain).roundToInt()
        val targetY = (baseOffsetY + pitchDeg * gain).roundToInt()

        if (abs(targetX - curX) < deadbandPx && abs(targetY - curY) < deadbandPx) {
            return BlinkSnapResult(
                applied = false,
                targetOffsetX = targetX,
                targetOffsetY = targetY,
                deltaYawDeg = yawDeg,
                deltaPitchDeg = pitchDeg,
                reason = "Within deadband (${deadbandPx} px)"
            )
        }

        return BlinkSnapResult(
            applied = true,
            targetOffsetX = targetX,
            targetOffsetY = targetY,
            deltaYawDeg = yawDeg,
            deltaPitchDeg = pitchDeg,
            reason = "Snapped to closest pixel"
        )
    }

    private fun applySignInversion(yawDeg: Float, pitchDeg: Float): Pair<Float, Float> {
        val y = if (invertYaw) -yawDeg else yawDeg
        val p = if (invertPitch) -pitchDeg else pitchDeg
        return y to p
    }

    private fun latestSampleLocked(): ImuPoseSample? {
        if (sampleCount == 0) return null
        val idx = (writeIndex - 1 + capacity) % capacity
        return ring[idx]
    }

    private fun sampleAtLocked(targetUs: Long): Quaternion? {
        if (sampleCount == 0) return null
        val latest = latestSampleLocked() ?: return null
        if (targetUs >= latest.timestampUs) return latest.quaternion

        var prev: ImuPoseSample? = null
        val oldestIdx = (writeIndex - sampleCount + capacity) % capacity
        for (i in 0 until sampleCount) {
            val s = ring[(oldestIdx + i) % capacity] ?: continue
            if (s.timestampUs >= targetUs) {
                if (prev == null) return s.quaternion
                val span = s.timestampUs - prev.timestampUs
                if (span <= 0L) return s.quaternion
                val t = ((targetUs - prev.timestampUs).toFloat() / span.toFloat()).coerceIn(0f, 1f)
                return prev.quaternion.slerp(s.quaternion, t)
            }
            prev = s
        }
        return latest.quaternion
    }

    private fun maxAngularVelocityInWindowLocked(startUs: Long, endUs: Long): Float {
        var maxDps = 0f
        val oldestIdx = (writeIndex - sampleCount + capacity) % capacity
        for (i in 0 until sampleCount) {
            val s = ring[(oldestIdx + i) % capacity] ?: continue
            if (s.timestampUs in startUs..endUs && s.angularVelocityDps > maxDps) {
                maxDps = s.angularVelocityDps
            }
        }
        return maxDps
    }

    companion object {
        /** VITURE Pro 2 1920x1080 over ~46° diagonal (~40.1° H) FOV ≈ 47.9 px/deg. */
        const val DEFAULT_VITURE_PRO2_PX_PER_DEG = 47.9f

        /**
         * Computes where on the current viewport the Blink Center Dot should be drawn so it marks
         * the exact point of the currently displayed virtual screen that will land at the center
         * of the user's vision (`viewportWidth/2, viewportHeight/2`) after a blink snap shifts
         * the screen from `(currentOffsetX, currentOffsetY)` to `(targetOffsetX, targetOffsetY)`.
         *
         * Derivation: a virtual-screen point at `(u, v)` from screen center is currently drawn at
         * `viewportCenter + (currentOffsetX + u, currentOffsetY + v)`, and after the blink will be
         * drawn at `viewportCenter + (targetOffsetX + u, targetOffsetY + v)`. Setting the post-blink
         * position equal to `viewportCenter` gives `(u, v) = (-targetOffsetX, -targetOffsetY)`, whose
         * current on-screen location is `viewportCenter + (currentOffset - targetOffset)`.
         */
        fun computeBlinkDotPosition(
            viewportWidth: Int,
            viewportHeight: Int,
            currentOffsetX: Float,
            currentOffsetY: Float,
            targetOffsetX: Float,
            targetOffsetY: Float
        ): Pair<Float, Float> {
            val dotX = viewportWidth * 0.5f + (currentOffsetX - targetOffsetX)
            val dotY = viewportHeight * 0.5f + (currentOffsetY - targetOffsetY)
            return dotX to dotY
        }
    }
}
