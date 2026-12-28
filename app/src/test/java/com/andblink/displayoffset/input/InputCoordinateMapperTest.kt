package com.andblink.displayoffset.input

import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputCoordinateMapperTest {

    @Test
    fun nativeOneToOne_zeroOffset_mapsIdentity() {
        val rect = InputCoordinateMapper.computeDisplayRect(
            viewportWidth = 1920,
            viewportHeight = 1080,
            virtualWidth = 1920,
            virtualHeight = 1080,
            offsetX = 0f,
            offsetY = 0f,
            scale = 1.0f,
            fitToViewport = false
        )
        assertEquals(0f, rect.leftPx, 0.001f)
        assertEquals(0f, rect.topPx, 0.001f)
        assertEquals(1920f, rect.rightPx, 0.001f)
        assertEquals(1080f, rect.bottomPx, 0.001f)

        val mapped = InputCoordinateMapper.mapPointToVirtual(640f, 360f, rect, 1920, 1080)
        assertTrue(mapped.insideVirtualDisplay)
        assertEquals(640f, mapped.x, 0.001f)
        assertEquals(360f, mapped.y, 0.001f)
    }

    @Test
    fun positiveOffset_shiftsDesktopRightAndDown_andRemapsClicksAccurately() {
        val rect = InputCoordinateMapper.computeDisplayRect(
            viewportWidth = 1920,
            viewportHeight = 1080,
            virtualWidth = 1920,
            virtualHeight = 1080,
            offsetX = 300f,
            offsetY = 150f,
            scale = 1.0f,
            fitToViewport = false
        )
        assertEquals(300f, rect.leftPx, 0.001f)
        assertEquals(150f, rect.topPx, 0.001f)

        // Clicking at glasses (300, 150) should hit virtual desktop origin (0, 0)
        val originHit = InputCoordinateMapper.mapPointToVirtual(300f, 150f, rect, 1920, 1080)
        assertTrue(originHit.insideVirtualDisplay)
        assertEquals(0f, originHit.x, 0.001f)
        assertEquals(0f, originHit.y, 0.001f)

        // Clicking in the black exposed margin at (100, 100) is outside the virtual desktop
        val marginHit = InputCoordinateMapper.mapPointToVirtual(100f, 100f, rect, 1920, 1080)
        assertFalse(marginHit.insideVirtualDisplay)
    }

    @Test
    fun negativeOffset_pushesLeftSideOffScreen_andRemapsVisibleRightArea() {
        val rect = InputCoordinateMapper.computeDisplayRect(
            viewportWidth = 1920,
            viewportHeight = 1080,
            virtualWidth = 1920,
            virtualHeight = 1080,
            offsetX = -400f,
            offsetY = -200f,
            scale = 1.0f,
            fitToViewport = false
        )
        // Top-left pixel of the glasses (0, 0) now shows virtual desktop pixel (400, 200)
        val mapped = InputCoordinateMapper.mapPointToVirtual(0f, 0f, rect, 1920, 1080)
        assertTrue(mapped.insideVirtualDisplay)
        assertEquals(400f, mapped.x, 0.001f)
        assertEquals(200f, mapped.y, 0.001f)
    }

    @Test
    fun fitToViewport_scalesLandscapeDesktopInsidePortraitPreview() {
        val rect = InputCoordinateMapper.computeDisplayRect(
            viewportWidth = 1080,
            viewportHeight = 2400,
            virtualWidth = 1920,
            virtualHeight = 1080,
            offsetX = 0f,
            offsetY = 0f,
            scale = 1.0f,
            fitToViewport = true
        )
        val expectedScale = 1080f / 1920f
        assertEquals(expectedScale, rect.effectiveScale, 0.0001f)
        assertEquals(0f, rect.leftPx, 0.01f)
        assertEquals(1080f, rect.rightPx, 0.01f)

        // Center of preview maps to center of virtual desktop (960, 540)
        val center = InputCoordinateMapper.mapPointToVirtual(540f, 1200f, rect, 1920, 1080)
        assertTrue(center.insideVirtualDisplay)
        assertEquals(960f, center.x, 0.1f)
        assertEquals(540f, center.y, 0.1f)
    }

    @Test
    fun non16x9VirtualDisplays_centerOneToOneInside1080pExternalMonitor() {
        // 4:3 (1440x1080) inside 1920x1080 -> 240px pillarbox margin on each side
        val rect4x3 = InputCoordinateMapper.computeDisplayRect(
            viewportWidth = 1920,
            viewportHeight = 1080,
            virtualWidth = 1440,
            virtualHeight = 1080,
            offsetX = 0f,
            offsetY = 0f,
            scale = 1.0f,
            fitToViewport = false
        )
        assertEquals(240f, rect4x3.leftPx, 0.001f)
        assertEquals(0f, rect4x3.topPx, 0.001f)
        assertEquals(1680f, rect4x3.rightPx, 0.001f)
        assertEquals(1080f, rect4x3.bottomPx, 0.001f)

        val leftMargin = InputCoordinateMapper.mapPointToVirtual(100f, 540f, rect4x3, 1440, 1080)
        assertFalse(leftMargin.insideVirtualDisplay)

        val origin = InputCoordinateMapper.mapPointToVirtual(240f, 0f, rect4x3, 1440, 1080)
        assertTrue(origin.insideVirtualDisplay)
        assertEquals(0f, origin.x, 0.001f)
        assertEquals(0f, origin.y, 0.001f)

        // 5:4 (1280x1024) inside 1920x1080 -> centered with 320px horizontal, 28px vertical margins
        val rect5x4 = InputCoordinateMapper.computeDisplayRect(
            viewportWidth = 1920,
            viewportHeight = 1080,
            virtualWidth = 1280,
            virtualHeight = 1024,
            offsetX = 0f,
            offsetY = 0f,
            scale = 1.0f,
            fitToViewport = false
        )
        assertEquals(320f, rect5x4.leftPx, 0.001f)
        assertEquals(28f, rect5x4.topPx, 0.001f)
        assertEquals(1600f, rect5x4.rightPx, 0.001f)
        assertEquals(1052f, rect5x4.bottomPx, 0.001f)
    }

    @Test
    fun resolveActionButton_preservesMouseButtonForPressAndReleaseOnly() {
        assertEquals(
            MotionEvent.BUTTON_PRIMARY,
            InputCoordinateMapper.resolveActionButton(
                actionMasked = MotionEvent.ACTION_BUTTON_PRESS,
                actionButton = MotionEvent.BUTTON_PRIMARY,
                buttonState = MotionEvent.BUTTON_PRIMARY
            )
        )
        assertEquals(
            MotionEvent.BUTTON_SECONDARY,
            InputCoordinateMapper.resolveActionButton(
                actionMasked = MotionEvent.ACTION_BUTTON_RELEASE,
                actionButton = MotionEvent.BUTTON_SECONDARY,
                buttonState = 0
            )
        )
        // Fallback to buttonState if an input source omits actionButton on press
        assertEquals(
            MotionEvent.BUTTON_TERTIARY,
            InputCoordinateMapper.resolveActionButton(
                actionMasked = MotionEvent.ACTION_BUTTON_PRESS,
                actionButton = 0,
                buttonState = MotionEvent.BUTTON_TERTIARY
            )
        )
        // Non-button events should not carry an actionButton
        assertEquals(
            0,
            InputCoordinateMapper.resolveActionButton(
                actionMasked = MotionEvent.ACTION_DOWN,
                actionButton = MotionEvent.BUTTON_PRIMARY,
                buttonState = MotionEvent.BUTTON_PRIMARY
            )
        )
        assertEquals(
            0,
            InputCoordinateMapper.resolveActionButton(
                actionMasked = MotionEvent.ACTION_HOVER_MOVE,
                actionButton = MotionEvent.BUTTON_PRIMARY,
                buttonState = 0
            )
        )
    }

    @Test
    fun visibleFraction_detectsOffScreenPersistedOffsets() {
        val centered = InputCoordinateMapper.computeDisplayRect(
            viewportWidth = 1920,
            viewportHeight = 1080,
            virtualWidth = 1920,
            virtualHeight = 1080,
            offsetX = 0f,
            offsetY = 0f,
            scale = 1.0f,
            fitToViewport = false
        )
        assertEquals(1.0f, InputCoordinateMapper.visibleFraction(centered, 1920, 1080), 0.001f)

        // Default preset P1 (-240, -160): (1680 * 920) / (1920 * 1080) ≈ 0.745
        val preset = InputCoordinateMapper.computeDisplayRect(
            viewportWidth = 1920,
            viewportHeight = 1080,
            virtualWidth = 1920,
            virtualHeight = 1080,
            offsetX = -240f,
            offsetY = -160f,
            scale = 1.0f,
            fitToViewport = false
        )
        assertTrue(InputCoordinateMapper.visibleFraction(preset, 1920, 1080) > 0.7f)

        // Completely pushed off-screen (+2400, -940) -> 0% visible
        val offScreen = InputCoordinateMapper.computeDisplayRect(
            viewportWidth = 1920,
            viewportHeight = 1080,
            virtualWidth = 1920,
            virtualHeight = 1080,
            offsetX = 2400f,
            offsetY = -940f,
            scale = 1.0f,
            fitToViewport = false
        )
        assertEquals(0.0f, InputCoordinateMapper.visibleFraction(offScreen, 1920, 1080), 0.0001f)
    }
}

