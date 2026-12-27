package com.andblink.displayoffset.shizuku

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.hardware.display.VirtualDisplay
import android.os.Process
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import androidx.annotation.Keep
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running under UID 2000 (shell) or UID 0 (root).
 *
 * Receives the app's OpenGL SurfaceTexture Surface over Binder (zero-copy GPU BufferQueue),
 * attaches a trusted VirtualDisplay to it, injects remapped mouse/keyboard events, and launches
 * apps or a desktop launcher directly onto the virtual display.
 */
@Keep
class DisplayOffsetUserService : IDisplayOffsetService.Stub {

    private val context: Context

    @Keep
    constructor() {
        this.context = resolveSystemContext()
        Log.i(TAG, "DisplayOffsetUserService() created, uid=${Process.myUid()}")
    }

    @Keep
    constructor(context: Context) {
        this.context = context
        Log.i(TAG, "DisplayOffsetUserService(Context) created, uid=${Process.myUid()}, pkg=${context.packageName}")
    }

    private val lock = Any()
    private var virtualDisplay: VirtualDisplay? = null
    private var statusSummary: String = "Idle (UID ${Process.myUid()})"

    override fun destroy() {
        Log.i(TAG, "destroy() called")
        destroyVirtualDisplay()
        exitProcess(0)
    }

    override fun createVirtualDisplay(
        name: String?,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface?,
        showSystemDecorations: Boolean
    ): Int = synchronized(lock) {
        if (surface == null || !surface.isValid) {
            statusSummary = "Error: invalid Surface passed to createVirtualDisplay"
            Log.e(TAG, statusSummary)
            return -1
        }

        // Clean up any existing display before creating a fresh one
        releaseInternal()

        return try {
            val result = HiddenApiBridge.createPrivilegedVirtualDisplay(
                baseContext = context,
                name = name ?: "AndBlinkDesktop",
                width = width,
                height = height,
                dpi = dpi,
                surface = surface,
                showSystemDecorations = showSystemDecorations
            )
            virtualDisplay = result.virtualDisplay
            val displayId = result.virtualDisplay.display?.displayId ?: -1
            statusSummary = "Active display #$displayId (${width}x${height} @ ${dpi}dpi) — ${result.tierDescription}"
            Log.i(TAG, statusSummary)
            displayId
        } catch (t: Throwable) {
            statusSummary = "Failed to create VirtualDisplay: ${t.message}"
            Log.e(TAG, statusSummary, t)
            -1
        }
    }

    override fun setVirtualDisplaySurface(surface: Surface?): Boolean = synchronized(lock) {
        val vd = virtualDisplay ?: return false
        return try {
            vd.surface = surface
            true
        } catch (t: Throwable) {
            Log.e(TAG, "setVirtualDisplaySurface failed", t)
            false
        }
    }

    override fun resizeVirtualDisplay(width: Int, height: Int, dpi: Int): Boolean = synchronized(lock) {
        val vd = virtualDisplay ?: return false
        return try {
            vd.resize(width, height, dpi)
            statusSummary = "Active display #${vd.display?.displayId} (${width}x${height} @ ${dpi}dpi)"
            true
        } catch (t: Throwable) {
            Log.e(TAG, "resizeVirtualDisplay failed", t)
            false
        }
    }

    override fun destroyVirtualDisplay() = synchronized(lock) {
        releaseInternal()
        statusSummary = "Stopped (UID ${Process.myUid()})"
    }

    override fun getVirtualDisplayId(): Int = synchronized(lock) {
        virtualDisplay?.display?.displayId ?: -1
    }

    override fun getStatusSummary(): String = synchronized(lock) {
        statusSummary
    }

    override fun injectMotionEvent(event: MotionEvent?, targetDisplayId: Int): Boolean {
        if (event == null || targetDisplayId < 0) return false
        return HiddenApiBridge.injectInputEvent(event, targetDisplayId)
    }

    override fun injectMotionEventWithButton(
        event: MotionEvent?,
        targetDisplayId: Int,
        actionButton: Int
    ): Boolean {
        if (event == null || targetDisplayId < 0) return false
        return HiddenApiBridge.injectInputEvent(event, targetDisplayId, actionButton)
    }

    override fun injectKeyEvent(event: KeyEvent?, targetDisplayId: Int): Boolean {
        if (event == null || targetDisplayId < 0) return false
        return HiddenApiBridge.injectInputEvent(event, targetDisplayId)
    }

    override fun launchPackageOnDisplay(packageName: String?, targetDisplayId: Int): Boolean {
        if (packageName.isNullOrBlank() || targetDisplayId < 0) return false
        return try {
            val resolved = ShellContextWrapper(context).packageManager
                .getLaunchIntentForPackage(packageName)?.component
            if (resolved != null) {
                val proc = Runtime.getRuntime().exec(
                    arrayOf(
                        "am", "start",
                        "--display", targetDisplayId.toString(),
                        "-n", resolved.flattenToShortString()
                    )
                )
                return proc.waitFor() == 0
            }
            val proc = Runtime.getRuntime().exec(
                arrayOf(
                    "cmd", "activity", "start-activity",
                    "--display", targetDisplayId.toString(),
                    "-a", Intent.ACTION_MAIN,
                    "-c", Intent.CATEGORY_LAUNCHER,
                    packageName
                )
            )
            proc.waitFor() == 0
        } catch (t: Throwable) {
            Log.e(TAG, "launchPackageOnDisplay failed for $packageName on display=$targetDisplayId", t)
            false
        }
    }

    override fun launchHomeOnDisplay(targetDisplayId: Int): Boolean {
        if (targetDisplayId < 0) return false
        return try {
            // Inject KEYCODE_HOME targeted specifically to targetDisplayId so Android brings up
            // home/desktop on the virtual display without stealing focus on Display 0.
            val now = android.os.SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME, 0)
            val up = KeyEvent(now, now + 20, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HOME, 0)
            val okDown = HiddenApiBridge.injectInputEvent(down, targetDisplayId)
            val okUp = HiddenApiBridge.injectInputEvent(up, targetDisplayId)
            okDown && okUp
        } catch (t: Throwable) {
            Log.e(TAG, "launchHomeOnDisplay failed for display=$targetDisplayId", t)
            false
        }
    }

    override fun launchGlassesOutputFullscreen(
        glassesDisplayId: Int,
        fitToViewport: Boolean
    ): Boolean {
        if (glassesDisplayId < 0) return false
        return try {
            // FLAG_ACTIVITY_NEW_TASK (0x10000000) | FLAG_ACTIVITY_CLEAR_TASK (0x00008000)
            // forces a fresh task so Android 17 honors --windowingMode 1 (WINDOWING_MODE_FULLSCREEN)
            // instead of reusing a prior freeform desktop window on the external display.
            val flagsHex = "0x10008000"
            val cmd = arrayOf(
                "am", "start",
                "--display", glassesDisplayId.toString(),
                "--windowingMode", WINDOWING_MODE_FULLSCREEN.toString(),
                "-f", flagsHex,
                "-n", GLASSES_ACTIVITY_COMPONENT,
                "--ei", EXTRA_TARGET_DISPLAY_ID, glassesDisplayId.toString(),
                "--ez", EXTRA_FIT_TO_VIEWPORT, fitToViewport.toString()
            )
            val proc = Runtime.getRuntime().exec(cmd)
            val stdout = proc.inputStream.bufferedReader().readText().trim()
            val stderr = proc.errorStream.bufferedReader().readText().trim()
            val exitCode = proc.waitFor()
            if (exitCode == 0 && !stderr.contains("Error", ignoreCase = true)) {
                Log.i(TAG, "Launched GlassesOutputActivity fullscreen on display #$glassesDisplayId: $stdout")
                true
            } else {
                Log.w(TAG, "am start --windowingMode 1 failed (exit=$exitCode): stdout='$stdout' stderr='$stderr'")
                false
            }
        } catch (t: Throwable) {
            Log.e(TAG, "launchGlassesOutputFullscreen failed for display=$glassesDisplayId", t)
            false
        }
    }

    override fun grantOverlayPermission(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return try {
            val proc = Runtime.getRuntime().exec(
                arrayOf("appops", "set", packageName, "SYSTEM_ALERT_WINDOW", "allow")
            )
            val exitCode = proc.waitFor()
            Log.i(TAG, "appops set $packageName SYSTEM_ALERT_WINDOW allow -> exit=$exitCode")
            exitCode == 0
        } catch (t: Throwable) {
            Log.e(TAG, "grantOverlayPermission failed for $packageName", t)
            false
        }
    }

    private fun releaseInternal() {
        try {
            virtualDisplay?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "Error releasing VirtualDisplay: ${t.message}")
        } finally {
            virtualDisplay = null
        }
    }

    companion object {
        private const val TAG = "DisplayOffsetService"
        private const val WINDOWING_MODE_FULLSCREEN = 1
        private const val GLASSES_ACTIVITY_COMPONENT =
            "com.andblink.displayoffset/com.andblink.displayoffset.ui.GlassesOutputActivity"
        private const val EXTRA_FIT_TO_VIEWPORT = "extra_fit_to_viewport"
        private const val EXTRA_TARGET_DISPLAY_ID = "extra_target_display_id"

        @SuppressLint("PrivateApi")
        private fun resolveSystemContext(): Context {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentThread = activityThreadClass.getMethod("currentActivityThread").invoke(null)
                ?: activityThreadClass.getMethod("systemMain").invoke(null)
            return activityThreadClass.getMethod("getSystemContext").invoke(currentThread) as Context
        }
    }
}

