package com.andblink.displayoffset.shizuku

import android.annotation.SuppressLint
import android.app.ActivityOptions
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

    override fun injectKeyEvent(event: KeyEvent?, targetDisplayId: Int): Boolean {
        if (event == null || targetDisplayId < 0) return false
        return HiddenApiBridge.injectInputEvent(event, targetDisplayId)
    }

    override fun launchPackageOnDisplay(packageName: String?, targetDisplayId: Int): Boolean {
        if (packageName.isNullOrBlank() || targetDisplayId < 0) return false
        return try {
            val shellCtx = ShellContextWrapper(context)
            val launchIntent = shellCtx.packageManager.getLaunchIntentForPackage(packageName)
                ?: return runAmStartFallback(packageName, targetDisplayId)
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            val options = ActivityOptions.makeBasic().apply {
                launchDisplayId = targetDisplayId
            }
            shellCtx.startActivity(launchIntent, options.toBundle())
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Direct startActivity failed for $packageName, falling back to cmd/am: ${t.message}")
            runAmStartFallback(packageName, targetDisplayId)
        }
    }

    override fun launchHomeOnDisplay(targetDisplayId: Int): Boolean {
        if (targetDisplayId < 0) return false
        return try {
            // Try secondary home category first (Desktop Mode / secondary display launcher), then standard HOME.
            val secondaryHome = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_SECONDARY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val options = ActivityOptions.makeBasic().apply {
                launchDisplayId = targetDisplayId
            }
            val shellCtx = ShellContextWrapper(context)
            if (secondaryHome.resolveActivity(shellCtx.packageManager) != null) {
                shellCtx.startActivity(secondaryHome, options.toBundle())
                return true
            }

            val proc = Runtime.getRuntime().exec(
                arrayOf(
                    "am", "start",
                    "--display", targetDisplayId.toString(),
                    "-a", Intent.ACTION_MAIN,
                    "-c", Intent.CATEGORY_SECONDARY_HOME
                )
            )
            proc.waitFor() == 0
        } catch (t: Throwable) {
            Log.e(TAG, "launchHomeOnDisplay failed for display=$targetDisplayId", t)
            false
        }
    }

    private fun runAmStartFallback(packageName: String, targetDisplayId: Int): Boolean {
        return try {
            val proc = Runtime.getRuntime().exec(
                arrayOf(
                    "monkey", "-p", packageName,
                    "-c", Intent.CATEGORY_LAUNCHER, "1"
                )
            )
            // Prefer `cmd activity start-activity` when we can resolve component
            val resolved = ShellContextWrapper(context).packageManager
                .getLaunchIntentForPackage(packageName)?.component
            if (resolved != null) {
                proc.destroy()
                val startProc = Runtime.getRuntime().exec(
                    arrayOf(
                        "am", "start",
                        "--display", targetDisplayId.toString(),
                        "-n", resolved.flattenToShortString()
                    )
                )
                return startProc.waitFor() == 0
            }
            proc.waitFor() == 0
        } catch (t: Throwable) {
            Log.e(TAG, "runAmStartFallback failed", t)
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

        @SuppressLint("PrivateApi")
        private fun resolveSystemContext(): Context {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentThread = activityThreadClass.getMethod("currentActivityThread").invoke(null)
                ?: activityThreadClass.getMethod("systemMain").invoke(null)
            return activityThreadClass.getMethod("getSystemContext").invoke(currentThread) as Context
        }
    }
}

