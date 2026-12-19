package com.andblink.displayoffset.model

data class OffsetPreset(
    val slot: Int,
    val label: String,
    val offsetX: Float,
    val offsetY: Float,
    val scale: Float = 1.0f
)

data class OffsetState(
    /** Horizontal pixel shift applied to the desktop output on the glasses (+ shifts right, - shifts left). */
    val offsetX: Float = 0f,
    /** Vertical pixel shift applied to the desktop output on the glasses (+ shifts down, - shifts up). */
    val offsetY: Float = 0f,
    /** Uniform scale factor applied around the origin (1.0 = 1:1 native pixel mapping). */
    val scale: Float = 1.0f,
    /** Discrete nudge step in pixels for keyboard hotkeys & D-pad taps. */
    val stepPx: Float = 24f,
    /** Coarse nudge step in pixels when holding Shift or bumper modifier. */
    val coarseStepPx: Float = 96f,
    /** Continuous panning speed in pixels/second for Bluetooth analog sticks. */
    val stickSpeedPxPerSec: Float = 720f,
    /** Draws a subtle alignment border around the virtual desktop frame on the glasses. */
    val showGuides: Boolean = true,
    /**
     * When true, bare Arrow keys / D-pad / thumbstick pan the offset directly instead of
     * forwarding to the virtual desktop. Toggle anytime with Ctrl+Alt+P or controller button.
     */
    val offsetLockMode: Boolean = false,
    /** Virtual desktop resolution & density requested from Android via Shizuku. */
    val virtualWidth: Int = 1920,
    val virtualHeight: Int = 1080,
    val virtualDpi: Int = 200,
    /** Request Android system decorations / Desktop Mode taskbar on the virtual display. */
    val showSystemDecorations: Boolean = true,
    /** Skip the wrong-display prompt and automatically reopen MainActivity on Display #0. */
    val autoMoveToDefaultDisplay: Boolean = false,
    /** Active virtual display ID created by the Shizuku service (-1 if inactive). */
    val activeVirtualDisplayId: Int = -1,
    /** Target physical glasses display ID (-1 for local preview mode on phone). */
    val targetGlassesDisplayId: Int = -1,
    /** Saved quick-recall presets (slots 1..4). */
    val presets: List<OffsetPreset> = defaultPresets()
) {
    companion object {
        const val MIN_SCALE = 0.35f
        const val MAX_SCALE = 2.0f

        fun defaultPresets(): List<OffsetPreset> = listOf(
            OffsetPreset(slot = 1, label = "Top-Left", offsetX = -240f, offsetY = -160f),
            OffsetPreset(slot = 2, label = "Top-Right", offsetX = 240f, offsetY = -160f),
            OffsetPreset(slot = 3, label = "Bottom-Left", offsetX = -240f, offsetY = 160f),
            OffsetPreset(slot = 4, label = "Bottom-Right", offsetX = 240f, offsetY = 160f)
        )
    }
}

