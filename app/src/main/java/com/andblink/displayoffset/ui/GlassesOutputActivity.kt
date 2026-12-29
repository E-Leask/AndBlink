package com.andblink.displayoffset.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.andblink.displayoffset.AndBlinkApplication
import com.andblink.displayoffset.gl.GlassesGLSurfaceView
import com.andblink.displayoffset.input.InputCoordinateMapper
import com.andblink.displayoffset.service.GlassesSessionService
import com.andblink.displayoffset.shizuku.ShizukuSessionManager
import com.andblink.displayoffset.state.OffsetStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

/**
 * Fullscreen OpenGL ES host launched onto the physical Display Glasses in forced fullscreen
 * (`--windowingMode 1` via Shizuku, hiding Display G's Desktop Mode Taskbar & StatusBar) or
 * onto the phone screen in Local Preview mode.
 */
class GlassesOutputActivity : AppCompatActivity() {

    private lateinit var offsetStore: OffsetStore
    private lateinit var shizukuManager: ShizukuSessionManager
    private lateinit var glSurfaceView: GlassesGLSurfaceView
    private lateinit var hudBadge: TextView

    private var hudFadeJob: Job? = null
    private var fitToViewport: Boolean = false
    private var targetDisplayId: Int = -1
    private var virtualDisplayCreated: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val app = application as AndBlinkApplication
        offsetStore = app.offsetStore
        shizukuManager = app.shizukuManager

        fitToViewport = intent.getBooleanExtra(EXTRA_FIT_TO_VIEWPORT, false)
        targetDisplayId = intent.getIntExtra(EXTRA_TARGET_DISPLAY_ID, -1)

        activeInstance = WeakReference(this)

        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        )
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        enterImmersiveFullscreen()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        glSurfaceView = GlassesGLSurfaceView(
            context = this,
            offsetStore = offsetStore,
            shizukuManager = shizukuManager,
            imuPoseManager = app.imuPoseManager,
            fitToViewport = fitToViewport,
            onSurfaceReady = { surface -> attachVirtualDisplayToSurface(surface) },
            onHudFeedback = { message -> showTransientHud(message) }
        )
        root.addView(
            glSurfaceView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        hudBadge = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xB80F172A.toInt())
            textSize = 14f
            setPadding(28, 14, 28, 14)
            visibility = View.GONE
        }
        val hudParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            topMargin = 32
        }
        root.addView(hudBadge, hudParams)

        setContentView(root)
        window.decorView.post { enterImmersiveFullscreen() }
        glSurfaceView.requestFocus()

        if (targetDisplayId >= 0) {
            GlassesSessionService.ensureRunning(this, targetDisplayId)
        }

        observeOffsetState()
    }

    private fun attachVirtualDisplayToSurface(surface: Surface) {
        lifecycleScope.launch(Dispatchers.IO) {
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
                if (isFinishing || isDestroyed) return@withContext
                if (displayId >= 0) {
                    val wasFreshStart = !virtualDisplayCreated
                    virtualDisplayCreated = true
                    offsetStore.setActiveSession(displayId, targetDisplayId)

                    val viewW = glSurfaceView.width.takeIf { it > 0 } ?: state.virtualWidth
                    val viewH = glSurfaceView.height.takeIf { it > 0 } ?: state.virtualHeight
                    val autoCentered = wasFreshStart && offsetStore.ensureVisibleForViewport(
                        viewportWidth = viewW,
                        viewportHeight = viewH,
                        fitToViewport = fitToViewport
                    )
                    if (autoCentered) {
                        (application as AndBlinkApplication).imuPoseManager.recenter(anchorCurrentOffset = false)
                        showTransientHud(
                            "Virtual Desktop #$displayId auto-centered (saved offset was off-screen)"
                        )
                    } else {
                        showTransientHud(
                            "Virtual Desktop #$displayId active (${state.virtualWidth}×${state.virtualHeight}) — Ctrl+Alt+Arrows to offset"
                        )
                    }
                } else {
                    Log.e(TAG, "Failed to create VirtualDisplay via Shizuku")
                    showTransientHud("VirtualDisplay failed — check Shizuku connection & logs")
                }
            }
        }
    }

    private fun observeOffsetState() {
        val imuPoseManager = (application as AndBlinkApplication).imuPoseManager
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    var wasOffScreen = false
                    offsetStore.state.collect { s ->
                        glSurfaceView.requestRender()
                        val viewW = glSurfaceView.width
                        val viewH = glSurfaceView.height
                        if (viewW > 0 && viewH > 0 && s.activeVirtualDisplayId >= 0) {
                            val rect = InputCoordinateMapper.computeDisplayRect(
                                viewportWidth = viewW,
                                viewportHeight = viewH,
                                virtualWidth = s.virtualWidth,
                                virtualHeight = s.virtualHeight,
                                offsetX = s.offsetX,
                                offsetY = s.offsetY,
                                scale = s.scale,
                                fitToViewport = fitToViewport
                            )
                            val isOffScreen = InputCoordinateMapper.visibleFraction(rect, viewW, viewH) <= 0f
                            if (isOffScreen && !wasOffScreen) {
                                showTransientHud(
                                    "Desktop off-screen (X=${s.offsetX.toInt()}, Y=${s.offsetY.toInt()}) — press Ctrl+Alt+0 or tap 0,0"
                                )
                            }
                            wasOffScreen = isOffScreen
                        }
                    }
                }
                launch {
                    var wasShowingDot = false
                    imuPoseManager.status.collect { imu ->
                        if (imu.showBlinkPreviewDot || wasShowingDot) {
                            glSurfaceView.requestRender()
                        }
                        wasShowingDot = imu.showBlinkPreviewDot
                    }
                }
            }
        }
    }

    private fun showTransientHud(message: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            hudBadge.text = message
            hudBadge.visibility = View.VISIBLE
            hudBadge.alpha = 1f
            hudFadeJob?.cancel()
            hudFadeJob = lifecycleScope.launch {
                delay(1800)
                hudBadge.animate()
                    .alpha(0f)
                    .setDuration(250)
                    .withEndAction { hudBadge.visibility = View.GONE }
                    .start()
            }
        }
    }

    private fun enterImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.captionBar()
        )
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

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterImmersiveFullscreen()
            if (::glSurfaceView.isInitialized) {
                glSurfaceView.requestFocus()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        enterImmersiveFullscreen()
        (application as AndBlinkApplication).imuPoseManager.setOutputActive(true)
        glSurfaceView.onResume()
        glSurfaceView.requestFocus()
    }

    override fun onStop() {
        (application as AndBlinkApplication).imuPoseManager.setOutputActive(false)
        glSurfaceView.onPause()
        super.onStop()
    }

    override fun onDestroy() {
        hudFadeJob?.cancel()
        (application as AndBlinkApplication).imuPoseManager.setOutputActive(false)
        if (::glSurfaceView.isInitialized) {
            glSurfaceView.releaseRenderer()
        }
        if (virtualDisplayCreated) {
            shizukuManager.destroyVirtualDisplay()
            offsetStore.setActiveSession(-1, -1)
            virtualDisplayCreated = false
        }
        if (activeInstance?.get() === this) {
            activeInstance = null
            if (targetDisplayId >= 0) {
                GlassesSessionService.stop(this)
            }
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GlassesOutputActivity"
        private const val EXTRA_FIT_TO_VIEWPORT = "extra_fit_to_viewport"
        private const val EXTRA_TARGET_DISPLAY_ID = "extra_target_display_id"

        @Volatile
        private var activeInstance: WeakReference<GlassesOutputActivity>? = null

        fun finishActiveInstance() {
            val activity = activeInstance?.get() ?: return
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    runCatching { activity.finishAndRemoveTask() }
                        .onFailure { activity.finish() }
                }
            }
        }

        fun createIntent(
            context: Context,
            targetDisplayId: Int,
            fitToViewport: Boolean
        ): Intent = Intent(context, GlassesOutputActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            putExtra(EXTRA_TARGET_DISPLAY_ID, targetDisplayId)
            putExtra(EXTRA_FIT_TO_VIEWPORT, fitToViewport)
        }
    }
}
