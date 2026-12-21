package com.andblink.displayoffset.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.andblink.displayoffset.gl.GlassesGLSurfaceView
import com.andblink.displayoffset.shizuku.ShizukuSessionManager
import com.andblink.displayoffset.state.OffsetStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Edge-to-edge OpenGL ES window host attached directly to the physical Display Glasses (Display G)
 * via an external-display [WindowManager] (`DisplayContext -> WindowContext -> addView`).
 *
 * Uses [WindowManager.LayoutParams.TYPE_PRESENTATION] when the target display supports public
 * presentations so Android's `DisplayPolicy` allows [WindowInsetsController.hide] to hide the
 * underlying Desktop Mode Taskbar & StatusBar on Display G (preventing the physical display's
 * taskbar from rendering on top of the virtual desktop's taskbar). Falls back to
 * [WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY] if needed.
 *
 * Owned by [com.andblink.displayoffset.service.GlassesSessionService] rather than an Activity so
 * it stays alive when switching apps or closing `MainActivity` on the phone.
 */
class GlassesOverlayHost(
    private val serviceContext: Context,
    private val glassesDisplay: Display,
    private val offsetStore: OffsetStore,
    private val shizukuManager: ShizukuSessionManager,
    private val onSessionEnded: () -> Unit
) {

    private val displayContext: Context = serviceContext.createDisplayContext(glassesDisplay)
    private var windowContext: Context? = null
    private var windowManager: WindowManager? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var rootView: OverlayRootView
    private lateinit var glSurfaceView: GlassesGLSurfaceView
    private lateinit var hudBadge: TextView

    private var hudFadeJob: Job? = null
    private var virtualDisplayCreated = false
    private var attached = false
    private var tornDown = false

    fun show() {
        check(!tornDown) { "GlassesOverlayHost has already been torn down" }
        if (attached) return

        val candidateTypes = buildList {
            if (supportsPublicPresentation(glassesDisplay)) {
                add(TYPE_PRESENTATION)
            }
            if (Settings.canDrawOverlays(serviceContext)) {
                add(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            }
        }
        check(candidateTypes.isNotEmpty()) {
            "Display #${glassesDisplay.displayId} does not support presentations and overlay permission is not granted"
        }

        var lastError: Throwable? = null
        for (windowType in candidateTypes) {
            try {
                attachWithWindowType(windowType)
                Log.i(TAG, "Attached glasses host on display #${glassesDisplay.displayId} with windowType=$windowType")
                return
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to attach with windowType=$windowType on display #${glassesDisplay.displayId}: ${t.message}")
                lastError = t
                cleanupPartialAttach()
            }
        }
        throw lastError ?: IllegalStateException("Unable to attach window on display #${glassesDisplay.displayId}")
    }

    private fun attachWithWindowType(windowType: Int) {
        val wCtx = displayContext.createWindowContext(windowType, null)
        val wm = wCtx.getSystemService(WindowManager::class.java)
        windowContext = wCtx
        windowManager = wm

        rootView = OverlayRootView(wCtx).apply {
            setBackgroundColor(Color.BLACK)
        }

        glSurfaceView = GlassesGLSurfaceView(
            context = wCtx,
            offsetStore = offsetStore,
            shizukuManager = shizukuManager,
            fitToViewport = false,
            onSurfaceReady = { surface -> attachVirtualDisplayToSurface(surface) },
            onHudFeedback = { msg -> showTransientHud(msg) }
        )
        rootView.addView(
            glSurfaceView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        hudBadge = TextView(wCtx).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xB80F172A.toInt())
            textSize = 14f
            setPadding(28, 14, 28, 14)
            visibility = View.GONE
        }
        val hudParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            topMargin = 32
        }
        rootView.addView(hudBadge, hudParams)

        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "AndBlinkGlassesOverlay"
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            fitInsetsTypes = 0
        }

        wm.addView(rootView, layoutParams)
        attached = true

        scope.launch {
            offsetStore.state.collect {
                if (::glSurfaceView.isInitialized && attached) {
                    glSurfaceView.requestRender()
                }
            }
        }
    }

    private fun cleanupPartialAttach() {
        if (::glSurfaceView.isInitialized) {
            runCatching { glSurfaceView.onPause() }
            runCatching { glSurfaceView.releaseRenderer() }
        }
        if (attached && ::rootView.isInitialized) {
            attached = false
            runCatching { windowManager?.removeViewImmediate(rootView) }
        }
        windowManager = null
        windowContext = null
    }

    private fun enterImmersiveFullscreen(view: View) {
        val controller = view.windowInsetsController ?: return
        controller.systemBarsBehavior =
            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsets.Type.systemBars())
    }

    private fun attachVirtualDisplayToSurface(surface: Surface) {
        scope.launch(Dispatchers.IO) {
            val state = offsetStore.current
            val displayId = if (virtualDisplayCreated && shizukuManager.getActiveVirtualDisplayId() >= 0) {
                val updated = shizukuManager.setVirtualDisplaySurface(surface)
                if (updated) shizukuManager.getActiveVirtualDisplayId() else -1
            } else {
                shizukuManager.createVirtualDisplay(
                    width = state.virtualWidth,
                    height = state.virtualHeight,
                    dpi = state.virtualDpi,
                    surface = surface,
                    showSystemDecorations = state.showSystemDecorations
                )
            }

            withContext(Dispatchers.Main) {
                if (tornDown) return@withContext
                if (displayId >= 0) {
                    virtualDisplayCreated = true
                    offsetStore.setActiveSession(displayId, glassesDisplay.displayId)
                    showTransientHud(
                        "Virtual Desktop #$displayId on ${glassesDisplay.name} — Ctrl+Alt+Arrows to offset"
                    )
                } else {
                    Log.e(TAG, "Failed to create VirtualDisplay via Shizuku")
                    showTransientHud("VirtualDisplay failed — check Shizuku connection")
                }
            }
        }
    }

    private fun showTransientHud(message: String) {
        if (!::hudBadge.isInitialized || tornDown) return
        hudBadge.post {
            if (tornDown) return@post
            hudBadge.text = message
            hudBadge.visibility = View.VISIBLE
            hudBadge.alpha = 1f
            hudFadeJob?.cancel()
            hudFadeJob = scope.launch {
                delay(1800)
                hudBadge.animate()
                    .alpha(0f)
                    .setDuration(250)
                    .withEndAction { hudBadge.visibility = View.GONE }
                    .start()
            }
        }
    }

    fun teardown() {
        if (tornDown) return
        tornDown = true
        hudFadeJob?.cancel()
        scope.cancel()

        cleanupPartialAttach()
        if (virtualDisplayCreated) {
            shizukuManager.destroyVirtualDisplay()
            offsetStore.setActiveSession(-1, -1)
            virtualDisplayCreated = false
        }
        onSessionEnded()
    }

    private inner class OverlayRootView(context: Context) : FrameLayout(context) {
        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            enterImmersiveFullscreen(this)
            post { if (isAttachedToWindow) enterImmersiveFullscreen(this) }
            if (::glSurfaceView.isInitialized) {
                glSurfaceView.onResume()
                glSurfaceView.requestFocus()
            }
        }

        override fun onDetachedFromWindow() {
            if (::glSurfaceView.isInitialized) {
                glSurfaceView.onPause()
            }
            super.onDetachedFromWindow()
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (hasWindowFocus) {
                enterImmersiveFullscreen(this)
                if (::glSurfaceView.isInitialized) {
                    glSurfaceView.requestFocus()
                }
            }
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (::glSurfaceView.isInitialized && glSurfaceView.dispatchKeyEvent(event)) {
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
            if (::glSurfaceView.isInitialized && glSurfaceView.onGenericMotionEvent(event)) {
                return true
            }
            return super.dispatchGenericMotionEvent(event)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (::glSurfaceView.isInitialized && glSurfaceView.onTouchEvent(event)) {
                return true
            }
            return super.onTouchEvent(event)
        }
    }

    companion object {
        private const val TAG = "GlassesOverlayHost"
        // WindowManager.LayoutParams.TYPE_PRESENTATION (@hide in SDK: FIRST_SYSTEM_WINDOW + 37 = 2037)
        private const val TYPE_PRESENTATION = WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW + 37

        fun supportsPublicPresentation(display: Display): Boolean {
            val flags = display.flags
            return (flags and Display.FLAG_PRESENTATION) != 0 &&
                (flags and Display.FLAG_PRIVATE) == 0
        }
    }
}
