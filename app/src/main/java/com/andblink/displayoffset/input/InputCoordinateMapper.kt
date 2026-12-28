package com.andblink.displayoffset.input

import android.view.InputDevice
import android.view.MotionEvent

/**
 * Shared geometry and coordinate remapping between the physical Display Glasses viewport and
 * the shifted Android VirtualDisplay desktop.
 *
 * Both [com.andblink.displayoffset.gl.OffsetGLRenderer] and pointer/touch injection derive their
 * coordinates from [computeDisplayRect] so visual pixels and click coordinates stay 1:1 aligned.
 */
object InputCoordinateMapper {

    data class DisplayRect(
        val leftPx: Float,
        val topPx: Float,
        val rightPx: Float,
        val bottomPx: Float,
        val effectiveScale: Float
    ) {
        val widthPx: Float get() = rightPx - leftPx
        val heightPx: Float get() = bottomPx - topPx
    }

    data class MappedPoint(
        val x: Float,
        val y: Float,
        val insideVirtualDisplay: Boolean
    )

    /**
     * Computes where the virtual desktop sits in glasses viewport pixel space (top-left origin, Y down).
     *
     * @param fitToViewport When false (default for 1:1 display glasses), [scale] = 1.0 maps 1 virtual pixel
     * to 1 physical pixel. When true (useful for local phone preview), fits the virtual desktop inside
     * the viewport before applying [scale] and [offsetX]/[offsetY].
     */
    fun computeDisplayRect(
        viewportWidth: Int,
        viewportHeight: Int,
        virtualWidth: Int,
        virtualHeight: Int,
        offsetX: Float,
        offsetY: Float,
        scale: Float,
        fitToViewport: Boolean = false
    ): DisplayRect {
        val vw = virtualWidth.coerceAtLeast(1).toFloat()
        val vh = virtualHeight.coerceAtLeast(1).toFloat()
        val pw = viewportWidth.coerceAtLeast(1).toFloat()
        val ph = viewportHeight.coerceAtLeast(1).toFloat()

        val baseScale = if (fitToViewport) {
            minOf(pw / vw, ph / vh)
        } else {
            1.0f
        }
        val effectiveScale = (baseScale * scale).coerceAtLeast(0.05f)
        val quadW = vw * effectiveScale
        val quadH = vh * effectiveScale

        val baseLeft = (pw - quadW) * 0.5f
        val baseTop = (ph - quadH) * 0.5f

        val left = baseLeft + offsetX
        val top = baseTop + offsetY
        return DisplayRect(
            leftPx = left,
            topPx = top,
            rightPx = left + quadW,
            bottomPx = top + quadH,
            effectiveScale = effectiveScale
        )
    }

    /**
     * Maps a point in glasses viewport pixel coordinates to virtual desktop pixel coordinates.
     */
    fun mapPointToVirtual(
        glassesX: Float,
        glassesY: Float,
        rect: DisplayRect,
        virtualWidth: Int,
        virtualHeight: Int
    ): MappedPoint {
        val vx = (glassesX - rect.leftPx) / rect.effectiveScale
        val vy = (glassesY - rect.topPx) / rect.effectiveScale
        val inside = vx >= 0f && vx <= virtualWidth.toFloat() &&
            vy >= 0f && vy <= virtualHeight.toFloat()
        return MappedPoint(vx, vy, inside)
    }

    /**
     * Returns the fraction `[0.0, 1.0]` of the virtual desktop quad that intersects the visible
     * viewport `[0, viewportWidth] x [0, viewportHeight]`. Used to detect when persisted or live
     * offsets have pushed the desktop completely off-screen (rendering pure black).
     */
    fun visibleFraction(
        rect: DisplayRect,
        viewportWidth: Int,
        viewportHeight: Int
    ): Float {
        val quadArea = rect.widthPx * rect.heightPx
        if (!quadArea.isFinite() || quadArea <= 0f || viewportWidth <= 0 || viewportHeight <= 0) {
            return 0f
        }
        val interLeft = maxOf(0f, rect.leftPx)
        val interTop = maxOf(0f, rect.topPx)
        val interRight = minOf(viewportWidth.toFloat(), rect.rightPx)
        val interBottom = minOf(viewportHeight.toFloat(), rect.bottomPx)
        val interW = (interRight - interLeft).coerceAtLeast(0f)
        val interH = (interBottom - interTop).coerceAtLeast(0f)
        return ((interW * interH) / quadArea).coerceIn(0f, 1f)
    }

    /**
     * Resolves the mouse/stylus button associated with [MotionEvent.ACTION_BUTTON_PRESS] or
     * [MotionEvent.ACTION_BUTTON_RELEASE].
     *
     * Because the multi-arg [MotionEvent.obtain] resets `actionButton` to 0, callers must pass
     * this value alongside the remapped event so the privileged Shizuku service restores it via
     * `MotionEvent.setActionButton()` before injecting (required by Chromium / Blink web clicks).
     */
    fun resolveActionButton(source: MotionEvent): Int = resolveActionButton(
        actionMasked = source.actionMasked,
        actionButton = source.actionButton,
        buttonState = source.buttonState
    )

    internal fun resolveActionButton(
        actionMasked: Int,
        actionButton: Int,
        buttonState: Int
    ): Int {
        if (actionMasked != MotionEvent.ACTION_BUTTON_PRESS &&
            actionMasked != MotionEvent.ACTION_BUTTON_RELEASE
        ) {
            return 0
        }
        if (actionButton != 0) return actionButton
        return if (actionMasked == MotionEvent.ACTION_BUTTON_PRESS) buttonState else 0
    }

    /**
     * Clones a [MotionEvent] with all pointer coordinates remapped into virtual desktop pixel space,
     * preserving mouse buttons, hover actions, scroll axes, and multitouch pointer IDs.
     *
     * Clears obscured/tainted window flags (`flags = 0`) so transient overlays never cause target
     * apps to reject injected clicks.
     *
     * Returns null if the primary pointer is outside the virtual desktop bounds (except UP/CANCEL
     * events so in-progress drags always finish cleanly).
     */
    fun remapMotionEvent(
        source: MotionEvent,
        rect: DisplayRect,
        virtualWidth: Int,
        virtualHeight: Int
    ): MotionEvent? {
        val pointerCount = source.pointerCount
        if (pointerCount <= 0) return null

        val actionMasked = source.actionMasked
        val allowOutside = actionMasked == MotionEvent.ACTION_UP ||
            actionMasked == MotionEvent.ACTION_CANCEL ||
            actionMasked == MotionEvent.ACTION_POINTER_UP ||
            actionMasked == MotionEvent.ACTION_BUTTON_RELEASE

        val properties = Array(pointerCount) { index ->
            MotionEvent.PointerProperties().also { source.getPointerProperties(index, it) }
        }
        val coords = Array(pointerCount) { index ->
            val pc = MotionEvent.PointerCoords()
            source.getPointerCoords(index, pc)
            val mapped = mapPointToVirtual(pc.x, pc.y, rect, virtualWidth, virtualHeight)
            if (index == 0 && !mapped.insideVirtualDisplay && !allowOutside) {
                return null
            }
            pc.x = mapped.x.coerceIn(0f, (virtualWidth - 1).coerceAtLeast(0).toFloat())
            pc.y = mapped.y.coerceIn(0f, (virtualHeight - 1).coerceAtLeast(0).toFloat())
            pc
        }

        val effectiveSource = if (source.source == InputDevice.SOURCE_UNKNOWN) {
            InputDevice.SOURCE_MOUSE
        } else {
            source.source
        }

        return MotionEvent.obtain(
            source.downTime,
            source.eventTime,
            source.action,
            pointerCount,
            properties,
            coords,
            source.metaState,
            source.buttonState,
            source.xPrecision,
            source.yPrecision,
            source.deviceId,
            source.edgeFlags,
            effectiveSource,
            0
        )
    }
}

