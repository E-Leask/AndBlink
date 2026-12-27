package com.andblink.displayoffset.shizuku;

import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

interface IDisplayOffsetService {
    /**
     * Terminates the Shizuku UserService cleanly.
     */
    void destroy() = 16777114; // Shizuku standard destroy transaction code

    /**
     * Creates a privileged VirtualDisplay rendering directly into the provided Surface.
     * Returns the created displayId (>= 0), or -1 on failure.
     */
    int createVirtualDisplay(
        String name,
        int width,
        int height,
        int dpi,
        in Surface surface,
        boolean showSystemDecorations
    ) = 1;

    /**
     * Updates the output Surface of the active VirtualDisplay (e.g., after GL context recreation).
     */
    boolean setVirtualDisplaySurface(in Surface surface) = 2;

    /**
     * Resizes the active VirtualDisplay.
     */
    boolean resizeVirtualDisplay(int width, int height, int dpi) = 3;

    /**
     * Releases the active VirtualDisplay.
     */
    void destroyVirtualDisplay() = 4;

    /**
     * Returns the active VirtualDisplay ID, or -1 if none is active.
     */
    int getVirtualDisplayId() = 5;

    /**
     * Returns a human-readable summary of the active display creation tier/flags or last error.
     */
    String getStatusSummary() = 6;

    /**
     * Injects a remapped MotionEvent targeting the specified displayId.
     */
    boolean injectMotionEvent(in MotionEvent event, int targetDisplayId) = 7;

    /**
     * Injects a KeyEvent targeting the specified displayId.
     */
    boolean injectKeyEvent(in KeyEvent event, int targetDisplayId) = 8;

    /**
     * Launches a package's launcher activity onto the specified displayId.
     */
    boolean launchPackageOnDisplay(String packageName, int targetDisplayId) = 9;

    /**
     * Launches the secondary desktop/home launcher onto the specified displayId.
     */
    boolean launchHomeOnDisplay(int targetDisplayId) = 10;

    /**
     * Launches GlassesOutputActivity onto the physical Display Glasses in forced fullscreen
     * (--windowingMode 1) so Android 17 Desktop Mode does not wrap it in a freeform window.
     */
    boolean launchGlassesOutputFullscreen(int glassesDisplayId, boolean fitToViewport) = 11;

    /**
     * Grants SYSTEM_ALERT_WINDOW (Display over other apps) via appops so the floating
     * preset widget can appear over other phone apps without manual Settings navigation.
     */
    boolean grantOverlayPermission(String packageName) = 12;

    /**
     * Injects a remapped MotionEvent targeting the specified displayId while restoring its
     * actionButton (e.g. BUTTON_PRIMARY / BUTTON_SECONDARY) via MotionEvent.setActionButton()
     * so Chromium/WebView and desktop apps receive ACTION_BUTTON_PRESS / ACTION_BUTTON_RELEASE.
     */
    boolean injectMotionEventWithButton(in MotionEvent event, int targetDisplayId, int actionButton) = 13;
}

