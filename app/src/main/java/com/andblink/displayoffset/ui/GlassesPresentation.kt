package com.andblink.displayoffset.ui

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.andblink.displayoffset.R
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
 * Edge-to-edge OpenGL ES [Presentation] attached directly to the physical Display Glasses (Display G).
 *
 * Unlike an Activity launched onto a Desktop-mode external display (which Android 17 wraps in a
 * freeform window with a title bar), a [Presentation] bypasses Desktop Windowing and renders
 * borderless fullscreen over pure #000000 black while leaving [MainActivity] active on the phone.
 */
class GlassesPresentation(
    outerContext: Context,
    private val glassesDisplay: Display,
    private val offsetStore: OffsetStore,
    private val shizukuManager: ShizukuSessionManager,
    private val useOverlayWindowType: Boolean = false,
    private val onSessionEnded: () -> Unit
) : Presentation(outerContext, glassesDisplay, R.style.Theme_AndBlink_GlassesFullscreen) {

    init {
        if (useOverlayWindowType) {
            window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var glSurfaceView: GlassesGLSurfaceView
    private lateinit var hudBadge: TextView

    private var hudFadeJob: Job? = null
    private var virtualDisplayCreated = false
    private var tornDown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        window?.requestFeature(Window.FEATURE_NO_TITLE)
        super.onCreate(savedInstanceState)

        setCancelable(false)
        setCanceledOnTouchOutside(false)

        configureFullscreenWindow()

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
        }

        glSurfaceView = GlassesGLSurfaceView(
            context = context,
            offsetStore = offsetStore,
            shizukuManager = shizukuManager,
            fitToViewport = false,
            onSurfaceReady = { surface -> attachVirtualDisplayToSurface(surface) },
            onHudFeedback = { msg -> showTransientHud(msg) }
        )
        root.addView(
            glSurfaceView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        hudBadge = TextView(context).apply {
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
        root.addView(hudBadge, hudParams)

        setContentView(root)
        enterImmersiveFullscreen()
        glSurfaceView.requestFocus()

        scope.launch {
            offsetStore.state.collect {
                if (::glSurfaceView.isInitialized) {
                    glSurfaceView.requestRender()
                }
            }
        }

        setOnDismissListener {
            teardown()
        }
    }

    private fun configureFullscreenWindow() {
        val win = window ?: return
        if (useOverlayWindowType) {
            win.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        }
        win.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        win.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        )
        win.attributes = win.attributes.apply {
            width = ViewGroup.LayoutParams.MATCH_PARENT
            height = ViewGroup.LayoutParams.MATCH_PARENT
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun enterImmersiveFullscreen() {
        val win = window ?: return
        WindowCompat.setDecorFitsSystemWindows(win, false)
        val controller = WindowInsetsControllerCompat(win, win.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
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
        if (!::hudBadge.isInitialized) return
        hudBadge.post {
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

    override fun onStart() {
        super.onStart()
        enterImmersiveFullscreen()
        if (::glSurfaceView.isInitialized) {
            glSurfaceView.onResume()
            glSurfaceView.requestFocus()
        }
    }

    override fun onStop() {
        if (::glSurfaceView.isInitialized) {
            glSurfaceView.onPause()
        }
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterImmersiveFullscreen()
            if (::glSurfaceView.isInitialized) {
                glSurfaceView.requestFocus()
            }
        }
    }

    override fun onDisplayRemoved() {
        Log.i(TAG, "Glasses display #${glassesDisplay.displayId} removed — tearing down session")
        teardown()
        super.onDisplayRemoved()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::glSurfaceView.isInitialized && glSurfaceView.dispatchKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (::glSurfaceView.isInitialized && glSurfaceView.onGenericMotionEvent(ev)) {
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (::glSurfaceView.isInitialized && glSurfaceView.onTouchEvent(event)) {
            return true
        }
        return super.onTouchEvent(event)
    }

    fun teardown() {
        if (tornDown) return
        tornDown = true
        hudFadeJob?.cancel()
        scope.cancel()
        if (::glSurfaceView.isInitialized) {
            glSurfaceView.releaseRenderer()
        }
        if (virtualDisplayCreated) {
            shizukuManager.destroyVirtualDisplay()
            offsetStore.setActiveSession(-1, -1)
            virtualDisplayCreated = false
        }
        onSessionEnded()
    }

    companion object {
        private const val TAG = "GlassesPresentation"
    }
}

