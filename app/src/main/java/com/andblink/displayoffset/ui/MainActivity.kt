package com.andblink.displayoffset.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Choreographer
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.andblink.displayoffset.AndBlinkApplication
import com.andblink.displayoffset.R
import com.andblink.displayoffset.databinding.ActivityMainBinding
import com.andblink.displayoffset.databinding.DialogResolutionPickerBinding
import com.andblink.displayoffset.imu.BlinkSync3DoFController
import com.andblink.displayoffset.imu.ImuPoseManager
import com.andblink.displayoffset.imu.ImuSourceMode
import com.andblink.displayoffset.input.OffsetCommand
import com.andblink.displayoffset.input.OffsetInputController
import com.andblink.displayoffset.model.ResolutionPreset
import com.andblink.displayoffset.service.GlassesSessionService
import com.andblink.displayoffset.shizuku.ShizukuConnectionState
import com.andblink.displayoffset.shizuku.ShizukuSessionManager
import com.andblink.displayoffset.state.OffsetStore
import com.google.android.material.chip.Chip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs

/**
 * Phone companion dashboard for AndBlink:
 * - Manages Shizuku permissions & UserService status
 * - Auto-detects plugged-in USB-C Display Glasses
 * - Starts/stops the shifted OpenGL output on the glasses (or Local Preview)
 * - Listens to physical keyboard hotkeys & Bluetooth controllers even while phone UI has focus
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var offsetStore: OffsetStore
    private lateinit var shizukuManager: ShizukuSessionManager
    private lateinit var imuPoseManager: ImuPoseManager
    private lateinit var displayManager: DisplayManager
    private var updatingImuUi = false

    private val inputController = OffsetInputController()
    private var detectedGlassesDisplay: Display? = null

    private var stickVx = 0f
    private var stickVy = 0f
    private var lastFrameNanos = 0L
    private var tickerRunning = false

    private val stickFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (stickVx == 0f && stickVy == 0f) {
                tickerRunning = false
                lastFrameNanos = 0L
                return
            }
            if (lastFrameNanos != 0L) {
                val dtSec = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                offsetStore.nudge(stickVx * dtSec, stickVy * dtSec)
            }
            lastFrameNanos = frameTimeNanos
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private val quickRatioChips: List<Pair<Chip, ResolutionPreset>> by lazy {
        val presets = ResolutionPreset.FULL_HEIGHT_RATIO_PRESETS
        listOf(
            binding.chipRatio16x9 to presets[0],
            binding.chipRatio16x10 to presets[1],
            binding.chipRatio3x2 to presets[2],
            binding.chipRatio4x3 to presets[3],
            binding.chipRatio5x4 to presets[4]
        )
    }
    private var updatingRatioChips = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshConnectedDisplays()
        override fun onDisplayRemoved(displayId: Int) = refreshConnectedDisplays()
        override fun onDisplayChanged(displayId: Int) = refreshConnectedDisplays()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()

        val app = application as AndBlinkApplication
        offsetStore = app.offsetStore
        shizukuManager = app.shizukuManager
        imuPoseManager = app.imuPoseManager
        displayManager = getSystemService(DisplayManager::class.java)

        setupCollapsibleSections()
        setupControls()
        observeState()
        refreshConnectedDisplays()
    }

    private fun setupCollapsibleSections() {
        val uiPrefs = getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE)

        fun bindSection(
            prefKey: String,
            defaultCollapsed: Boolean,
            header: View,
            body: View,
            chevron: TextView,
            summary: TextView? = null
        ) {
            fun applyState(collapsed: Boolean) {
                body.visibility = if (collapsed) View.GONE else View.VISIBLE
                chevron.text = if (collapsed) "▸" else "▾"
                summary?.visibility = if (collapsed) View.VISIBLE else View.GONE
            }

            var collapsed = uiPrefs.getBoolean(prefKey, defaultCollapsed)
            applyState(collapsed)
            header.setOnClickListener {
                collapsed = !collapsed
                applyState(collapsed)
                uiPrefs.edit().putBoolean(prefKey, collapsed).apply()
            }
        }

        bindSection(
            prefKey = "collapsed_shizuku",
            defaultCollapsed = false,
            header = binding.headerShizuku,
            body = binding.bodyShizuku,
            chevron = binding.chevronShizuku,
            summary = binding.txtSummaryShizuku
        )
        bindSection(
            prefKey = "collapsed_display",
            defaultCollapsed = false,
            header = binding.headerDisplay,
            body = binding.bodyDisplay,
            chevron = binding.chevronDisplay,
            summary = binding.txtSummaryDisplay
        )
        bindSection(
            prefKey = "collapsed_offset",
            defaultCollapsed = false,
            header = binding.headerOffset,
            body = binding.bodyOffset,
            chevron = binding.chevronOffset,
            summary = binding.txtSummaryOffset
        )
        bindSection(
            prefKey = "collapsed_blink_sync",
            defaultCollapsed = false,
            header = binding.headerBlinkSync,
            body = binding.bodyBlinkSync,
            chevron = binding.chevronBlinkSync,
            summary = binding.txtSummaryBlinkSync
        )
        bindSection(
            prefKey = "collapsed_launch",
            defaultCollapsed = false,
            header = binding.headerLaunch,
            body = binding.bodyLaunch,
            chevron = binding.chevronLaunch
        )
        bindSection(
            prefKey = "collapsed_shortcuts",
            defaultCollapsed = true,
            header = binding.headerShortcuts,
            body = binding.bodyShortcuts,
            chevron = binding.chevronShortcuts
        )
    }

    private fun applySystemBarInsets() {
        val insetsController = WindowInsetsControllerCompat(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = false

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
            val safeInsets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(
                left = safeInsets.left,
                top = safeInsets.top,
                right = safeInsets.right,
                bottom = safeInsets.bottom
            )
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    override fun onStart() {
        super.onStart()
        displayManager.registerDisplayListener(displayListener, null)
        imuPoseManager.setDashboardActive(true)
        shizukuManager.refreshState()
        refreshConnectedDisplays()
    }

    override fun onStop() {
        displayManager.unregisterDisplayListener(displayListener)
        imuPoseManager.setDashboardActive(false)
        stickVx = 0f
        stickVy = 0f
        tickerRunning = false
        Choreographer.getInstance().removeFrameCallback(stickFrameCallback)
        super.onStop()
    }

    private fun setupControls() {
        binding.btnShizukuAction.setOnClickListener {
            when (shizukuManager.status.value.connectionState) {
                ShizukuConnectionState.NOT_RUNNING -> {
                    val shizukuLaunch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                    if (shizukuLaunch != null) {
                        startActivity(shizukuLaunch)
                    } else {
                        Toast.makeText(this, "Shizuku app not installed", Toast.LENGTH_SHORT).show()
                    }
                }
                ShizukuConnectionState.PERMISSION_REQUIRED -> {
                    shizukuManager.requestPermission()
                }
                ShizukuConnectionState.BINDING -> Unit
                ShizukuConnectionState.CONNECTED -> {
                    Toast.makeText(this, "Shizuku is already connected", Toast.LENGTH_SHORT).show()
                }
            }
        }
        binding.btnRefreshShizuku.setOnClickListener {
            shizukuManager.refreshState()
            val status = shizukuManager.status.value
            Toast.makeText(this, status.detail, Toast.LENGTH_SHORT).show()
        }

        // Quick full-height ratio chips + More/Custom dialog
        val cur = offsetStore.current
        binding.switchDecorations.isChecked = cur.showSystemDecorations
        syncResolutionUi(cur.virtualWidth, cur.virtualHeight, cur.virtualDpi)

        quickRatioChips.forEach { (chip, preset) ->
            chip.setOnClickListener {
                if (updatingRatioChips) return@setOnClickListener
                val currentDpi = offsetStore.current.virtualDpi
                applyResolutionConfig(
                    width = preset.width,
                    height = preset.height,
                    dpi = currentDpi
                )
            }
        }
        binding.chipRatioMore.setOnClickListener {
            showCustomResolutionDialog()
        }
        binding.txtResolutionSummary.setOnClickListener {
            showCustomResolutionDialog()
        }

        binding.switchDecorations.setOnCheckedChangeListener { _, isChecked ->
            val s = offsetStore.current
            offsetStore.setVirtualDisplayConfig(s.virtualWidth, s.virtualHeight, s.virtualDpi, isChecked)
        }

        // Session launch buttons
        binding.btnStartGlasses.setOnClickListener {
            startOnGlasses()
        }
        binding.btnStartPreview.setOnClickListener {
            startLocalPreview()
        }
        binding.btnStopSession.setOnClickListener {
            GlassesSessionService.stop(this)
            GlassesOutputActivity.finishActiveInstance()
            lifecycleScope.launch(Dispatchers.IO) {
                shizukuManager.destroyVirtualDisplay()
                withContext(Dispatchers.Main) {
                    offsetStore.setActiveSession(-1, -1)
                    Toast.makeText(this@MainActivity, "Virtual display stopped", Toast.LENGTH_SHORT).show()
                }
            }
        }

        // Fallback on-screen nudge buttons
        binding.btnNudgeLeft.setOnClickListener { offsetStore.nudge(-offsetStore.current.stepPx, 0f) }
        binding.btnNudgeRight.setOnClickListener { offsetStore.nudge(offsetStore.current.stepPx, 0f) }
        binding.btnNudgeUp.setOnClickListener { offsetStore.nudge(0f, -offsetStore.current.stepPx) }
        binding.btnNudgeDown.setOnClickListener { offsetStore.nudge(0f, offsetStore.current.stepPx) }
        binding.btnResetOffset.setOnClickListener {
            offsetStore.resetOffset()
            imuPoseManager.recenter(anchorCurrentOffset = false)
        }

        binding.btnToggleLock.setOnClickListener { offsetStore.toggleOffsetLock() }
        binding.btnToggleGuides.setOnClickListener { offsetStore.toggleGuides() }

        // Preset buttons (click = recall, long click = save)
        val presetButtons = listOf(
            1 to binding.btnPreset1,
            2 to binding.btnPreset2,
            3 to binding.btnPreset3,
            4 to binding.btnPreset4
        )
        presetButtons.forEach { (slot, button) ->
            button.setOnClickListener {
                val p = offsetStore.recallPreset(slot)
                if (p != null) {
                    Toast.makeText(
                        this,
                        "Loaded P$slot (${p.offsetX.toInt()}, ${p.offsetY.toInt()})",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            button.setOnLongClickListener {
                val p = offsetStore.savePreset(slot)
                if (p != null) {
                    Toast.makeText(
                        this,
                        "Saved P$slot (${p.offsetX.toInt()}, ${p.offsetY.toInt()})",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                true
            }
        }

        binding.btnToggleFloatingWidget.setOnClickListener {
            toggleFloatingPresetWidget()
        }

        // Iteration 0: Software-only Emulated Blink + 3DoF IMU controls
        binding.chipImuOff.setOnClickListener {
            if (!updatingImuUi) imuPoseManager.setMode(ImuSourceMode.OFF)
        }
        binding.chipImuVitureUsb.setOnClickListener {
            if (!updatingImuUi) imuPoseManager.setMode(ImuSourceMode.VITURE_USB)
        }
        binding.chipImuPhone.setOnClickListener {
            if (!updatingImuUi) imuPoseManager.setMode(ImuSourceMode.PHONE_SENSOR)
        }
        binding.btnEmulateBlink.setOnClickListener {
            val msg = imuPoseManager.triggerEmulatedBlink("UI")
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        binding.btnRecenterImu.setOnClickListener {
            val msg = imuPoseManager.recenter(anchorCurrentOffset = false)
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        binding.chipGain36.setOnClickListener {
            if (!updatingImuUi) imuPoseManager.setPxPerDeg(36f)
        }
        binding.chipGain48.setOnClickListener {
            if (!updatingImuUi) imuPoseManager.setPxPerDeg(BlinkSync3DoFController.DEFAULT_VITURE_PRO2_PX_PER_DEG)
        }
        binding.chipGain64.setOnClickListener {
            if (!updatingImuUi) imuPoseManager.setPxPerDeg(64f)
        }
        binding.switchInvertYaw.setOnCheckedChangeListener { _, isChecked ->
            if (!updatingImuUi) {
                imuPoseManager.setInvertAxes(isChecked, binding.switchInvertPitch.isChecked)
            }
        }
        binding.switchInvertPitch.setOnCheckedChangeListener { _, isChecked ->
            if (!updatingImuUi) {
                imuPoseManager.setInvertAxes(binding.switchInvertYaw.isChecked, isChecked)
            }
        }
        binding.switchBlinkPreviewDot.setOnCheckedChangeListener { _, isChecked ->
            if (!updatingImuUi) {
                imuPoseManager.setShowBlinkPreviewDot(isChecked)
            }
        }

        // Launch apps onto the Virtual Desktop
        binding.btnLaunchDesktopHome.setOnClickListener {
            val vdId = offsetStore.current.activeVirtualDisplayId
            if (vdId < 0) {
                Toast.makeText(this, "Start a Virtual Display session first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch(Dispatchers.IO) {
                shizukuManager.launchHomeOnDisplay(vdId)
            }
        }
        binding.btnLaunchAppPicker.setOnClickListener {
            showAppPickerDialog()
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    shizukuManager.status.collect { status ->
                        val statusText = when (status.connectionState) {
                            ShizukuConnectionState.CONNECTED -> "Connected — ${status.detail}"
                            else -> status.detail
                        }
                        binding.txtShizukuStatus.text = statusText
                        val colorRes = when (status.connectionState) {
                            ShizukuConnectionState.CONNECTED -> R.color.accent_green
                            ShizukuConnectionState.BINDING -> R.color.accent_cyan
                            ShizukuConnectionState.PERMISSION_REQUIRED -> R.color.accent_amber
                            ShizukuConnectionState.NOT_RUNNING -> R.color.accent_red
                        }
                        binding.txtShizukuStatus.setTextColor(ContextCompat.getColor(this@MainActivity, colorRes))
                        binding.txtSummaryShizuku.text = when (status.connectionState) {
                            ShizukuConnectionState.CONNECTED -> "Connected ✓"
                            ShizukuConnectionState.BINDING -> "Connecting…"
                            ShizukuConnectionState.PERMISSION_REQUIRED -> "Needs perm"
                            ShizukuConnectionState.NOT_RUNNING -> "Offline"
                        }
                        binding.txtSummaryShizuku.setTextColor(ContextCompat.getColor(this@MainActivity, colorRes))

                        when (status.connectionState) {
                            ShizukuConnectionState.NOT_RUNNING -> {
                                binding.btnShizukuAction.text = "Open Shizuku"
                                binding.btnShizukuAction.isEnabled = true
                            }
                            ShizukuConnectionState.PERMISSION_REQUIRED -> {
                                binding.btnShizukuAction.text = "Grant Shizuku Permission"
                                binding.btnShizukuAction.isEnabled = true
                            }
                            ShizukuConnectionState.BINDING -> {
                                binding.btnShizukuAction.text = "Connecting…"
                                binding.btnShizukuAction.isEnabled = false
                            }
                            ShizukuConnectionState.CONNECTED -> {
                                binding.btnShizukuAction.text = "Shizuku Connected ✓"
                                binding.btnShizukuAction.isEnabled = false
                            }
                        }

                        val ready = status.connectionState == ShizukuConnectionState.CONNECTED
                        binding.btnStartGlasses.isEnabled = ready && detectedGlassesDisplay != null
                        binding.btnStartPreview.isEnabled = ready
                    }
                }

                launch {
                    offsetStore.state.collect { s ->
                        syncResolutionUi(s.virtualWidth, s.virtualHeight, s.virtualDpi)
                        binding.txtOffsetReadout.text =
                            "X: ${s.offsetX.toInt()} px   Y: ${s.offsetY.toInt()} px   Scale: ${(s.scale * 100).toInt()}%"
                        binding.txtSummaryOffset.text =
                            "X:${s.offsetX.toInt()} Y:${s.offsetY.toInt()} ${(s.scale * 100).toInt()}%"
                        binding.txtSummaryDisplay.text = if (s.activeVirtualDisplayId >= 0) {
                            "Active #${s.activeVirtualDisplayId} • ${s.virtualWidth}×${s.virtualHeight}"
                        } else {
                            "Inactive • ${s.virtualWidth}×${s.virtualHeight}"
                        }
                        binding.txtModeFlags.text =
                            "Offset-Lock: ${if (s.offsetLockMode) "ON (panning)" else "OFF (pass-through)"}  |  Guides: ${if (s.showGuides) "ON" else "OFF"}"
                        binding.btnToggleFloatingWidget.text = if (s.floatingWidgetVisible) {
                            "Hide Floating Preset Pad"
                        } else {
                            "Show Floating Preset Pad"
                        }
                        binding.txtSessionStatus.text = if (s.activeVirtualDisplayId >= 0) {
                            val target = if (s.targetGlassesDisplayId >= 0) {
                                "Glasses Display #${s.targetGlassesDisplayId}"
                            } else {
                                "Local Preview"
                            }
                            "Session: Active Virtual Desktop #${s.activeVirtualDisplayId} → $target"
                        } else {
                            "Session: Inactive"
                        }
                    }
                }

                launch {
                    imuPoseManager.status.collect { imu ->
                        updatingImuUi = true
                        binding.txtImuStatus.text = imu.detail
                        val imuColor = when {
                            imu.mode == ImuSourceMode.OFF -> R.color.text_secondary
                            imu.connected -> R.color.accent_green
                            else -> R.color.accent_amber
                        }
                        binding.txtImuStatus.setTextColor(ContextCompat.getColor(this@MainActivity, imuColor))
                        binding.txtSummaryBlinkSync.text = when (imu.mode) {
                            ImuSourceMode.OFF -> "Off"
                            ImuSourceMode.VITURE_USB -> if (imu.connected) "VITURE ✓" else "VITURE…"
                            ImuSourceMode.PHONE_SENSOR -> if (imu.connected) "Phone ✓" else "Phone…"
                        }
                        binding.txtSummaryBlinkSync.setTextColor(ContextCompat.getColor(this@MainActivity, imuColor))
                        binding.txtImuTelemetry.text = String.format(
                            Locale.US,
                            "ΔYaw: %+.1f°   ΔPitch: %+.1f°   Samples: %d   Gain: %.0f px/°",
                            imu.deltaYawDeg,
                            imu.deltaPitchDeg,
                            imu.sampleCount,
                            imu.pxPerDeg
                        )
                        binding.txtLastBlinkSnap.text = imu.lastSnapSummary

                        when (imu.mode) {
                            ImuSourceMode.OFF -> binding.chipImuOff.isChecked = true
                            ImuSourceMode.VITURE_USB -> binding.chipImuVitureUsb.isChecked = true
                            ImuSourceMode.PHONE_SENSOR -> binding.chipImuPhone.isChecked = true
                        }
                        when {
                            abs(imu.pxPerDeg - 36f) < 1f -> binding.chipGain36.isChecked = true
                            abs(imu.pxPerDeg - BlinkSync3DoFController.DEFAULT_VITURE_PRO2_PX_PER_DEG) < 1f ->
                                binding.chipGain48.isChecked = true
                            abs(imu.pxPerDeg - 64f) < 1f -> binding.chipGain64.isChecked = true
                            else -> binding.chipGroupImuGain.clearCheck()
                        }
                        if (binding.switchInvertYaw.isChecked != imu.invertYaw) {
                            binding.switchInvertYaw.isChecked = imu.invertYaw
                        }
                        if (binding.switchInvertPitch.isChecked != imu.invertPitch) {
                            binding.switchInvertPitch.isChecked = imu.invertPitch
                        }
                        if (binding.switchBlinkPreviewDot.isChecked != imu.showBlinkPreviewDot) {
                            binding.switchBlinkPreviewDot.isChecked = imu.showBlinkPreviewDot
                        }
                        binding.btnEmulateBlink.isEnabled = imu.mode != ImuSourceMode.OFF
                        updatingImuUi = false
                    }
                }
            }
        }
    }

    private fun syncResolutionUi(width: Int, height: Int, dpi: Int) {
        binding.txtResolutionSummary.text = ResolutionPreset.formatSummary(width, height, dpi)
        updatingRatioChips = true
        val matchingChip = quickRatioChips.firstOrNull { (_, preset) ->
            preset.width == width && preset.height == height
        }?.first
        if (matchingChip != null) {
            if (!matchingChip.isChecked) {
                matchingChip.isChecked = true
            }
        } else {
            binding.chipGroupRatios.clearCheck()
        }
        updatingRatioChips = false
    }

    private fun applyResolutionConfig(width: Int, height: Int, dpi: Int) {
        val normWidth = ResolutionPreset.normalizeEvenDimension(
            width,
            ResolutionPreset.MIN_WIDTH,
            ResolutionPreset.MAX_WIDTH
        )
        val normHeight = ResolutionPreset.normalizeEvenDimension(
            height,
            ResolutionPreset.MIN_HEIGHT,
            ResolutionPreset.MAX_HEIGHT
        )
        val normDpi = dpi.coerceIn(ResolutionPreset.MIN_DPI, ResolutionPreset.MAX_DPI)

        val prev = offsetStore.current
        val changed = prev.virtualWidth != normWidth ||
            prev.virtualHeight != normHeight ||
            prev.virtualDpi != normDpi

        offsetStore.setVirtualDisplayConfig(
            width = normWidth,
            height = normHeight,
            dpi = normDpi,
            showSystemDecorations = binding.switchDecorations.isChecked
        )
        syncResolutionUi(normWidth, normHeight, normDpi)

        if (changed && prev.activeVirtualDisplayId >= 0) {
            val ratioLabel = ResolutionPreset.formatAspectRatio(normWidth, normHeight)
            lifecycleScope.launch(Dispatchers.IO) {
                val resized = shizukuManager.resizeVirtualDisplay(
                    width = normWidth,
                    height = normHeight,
                    dpi = normDpi
                )
                withContext(Dispatchers.Main) {
                    val msg = if (resized) {
                        "Resized virtual display to ${normWidth}×${normHeight} ($ratioLabel, $normDpi dpi)"
                    } else {
                        "Saved ${normWidth}×${normHeight} — restart session to apply"
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showCustomResolutionDialog() {
        val dialogBinding = DialogResolutionPickerBinding.inflate(layoutInflater)
        val cur = offsetStore.current

        dialogBinding.editCustomWidth.setText(cur.virtualWidth.toString())
        dialogBinding.editCustomHeight.setText(cur.virtualHeight.toString())
        dialogBinding.editCustomDpi.setText(cur.virtualDpi.toString())

        fun updateAspectReadout() {
            val w = dialogBinding.editCustomWidth.text?.toString()?.toIntOrNull() ?: 0
            val h = dialogBinding.editCustomHeight.text?.toString()?.toIntOrNull() ?: 0
            val ratioText = if (w > 0 && h > 0) {
                ResolutionPreset.formatAspectRatio(w, h)
            } else {
                "—"
            }
            dialogBinding.txtCustomAspectReadout.text = "Aspect ratio: $ratioText"
        }
        updateAspectReadout()

        dialogBinding.editCustomWidth.doAfterTextChanged { updateAspectReadout() }
        dialogBinding.editCustomHeight.doAfterTextChanged { updateAspectReadout() }

        val dpiChips = listOf(
            dialogBinding.chipDpi160 to 160,
            dialogBinding.chipDpi200 to 200,
            dialogBinding.chipDpi240 to 240
        )
        var updatingDpi = false
        fun syncDpiChips(dpi: Int) {
            updatingDpi = true
            val match = dpiChips.firstOrNull { it.second == dpi }?.first
            if (match != null) {
                match.isChecked = true
            } else {
                dialogBinding.chipGroupDpi.clearCheck()
            }
            updatingDpi = false
        }
        syncDpiChips(cur.virtualDpi)

        dpiChips.forEach { (chip, dpiVal) ->
            chip.setOnClickListener {
                if (updatingDpi) return@setOnClickListener
                updatingDpi = true
                dialogBinding.editCustomDpi.setText(dpiVal.toString())
                updatingDpi = false
            }
        }
        dialogBinding.editCustomDpi.doAfterTextChanged { text ->
            if (updatingDpi) return@doAfterTextChanged
            val parsed = text?.toString()?.toIntOrNull() ?: -1
            syncDpiChips(parsed)
        }

        // Populate smaller presets (tap to fill Width, Height, and suggested DPI)
        ResolutionPreset.COMPACT_PRESETS.forEach { preset ->
            val chip = Chip(this).apply {
                text = preset.compactLabel
                isCheckable = false
                setOnClickListener {
                    dialogBinding.editCustomWidth.setText(preset.width.toString())
                    dialogBinding.editCustomHeight.setText(preset.height.toString())
                    dialogBinding.editCustomDpi.setText(preset.dpi.toString())
                }
            }
            dialogBinding.chipGroupCompactPresets.addView(chip)
        }

        AlertDialog.Builder(this)
            .setTitle("More / Custom Resolution")
            .setView(dialogBinding.root)
            .setPositiveButton("Apply") { _, _ ->
                val w = dialogBinding.editCustomWidth.text?.toString()?.toIntOrNull()
                    ?: cur.virtualWidth
                val h = dialogBinding.editCustomHeight.text?.toString()?.toIntOrNull()
                    ?: cur.virtualHeight
                val d = dialogBinding.editCustomDpi.text?.toString()?.toIntOrNull()
                    ?: cur.virtualDpi
                applyResolutionConfig(w, h, d)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshConnectedDisplays() {
        val activeVirtualId = offsetStore.current.activeVirtualDisplayId
        val externalDisplays = displayManager.displays.filter { d ->
            d.displayId != Display.DEFAULT_DISPLAY &&
                d.displayId != activeVirtualId &&
                d.name != "AndBlinkDesktop"
        }

        val glasses = externalDisplays.firstOrNull()
        detectedGlassesDisplay = glasses

        if (glasses != null) {
            val mode = glasses.mode
            binding.txtExternalDisplay.text =
                "Detected: ${glasses.name} (Display #${glasses.displayId}, ${mode.physicalWidth}×${mode.physicalHeight} @ ${mode.refreshRate.toInt()} Hz)"
            binding.txtExternalDisplay.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
        } else {
            binding.txtExternalDisplay.text =
                "No Display Glasses detected. Plug in USB-C glasses and select Desktop or Mirror on Android's prompt (or use Local Preview)."
            binding.txtExternalDisplay.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        val shizukuReady = shizukuManager.status.value.connectionState == ShizukuConnectionState.CONNECTED
        binding.btnStartGlasses.isEnabled = shizukuReady && glasses != null
    }

    private fun startOnGlasses() {
        val glasses = detectedGlassesDisplay
        if (glasses == null) {
            Toast.makeText(this, "Plug in your Display Glasses first", Toast.LENGTH_SHORT).show()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_POST_NOTIFICATIONS
            )
        }

        GlassesSessionService.start(this, glasses.displayId)
    }

    private fun toggleFloatingPresetWidget() {
        if (offsetStore.current.floatingWidgetVisible) {
            GlassesSessionService.hideFloatingWidget(this)
            return
        }

        lifecycleScope.launch {
            if (!Settings.canDrawOverlays(this@MainActivity)) {
                withContext(Dispatchers.IO) {
                    shizukuManager.grantOverlayPermission(packageName)
                }
            }

            if (!Settings.canDrawOverlays(this@MainActivity)) {
                Toast.makeText(
                    this@MainActivity,
                    "Enable 'Display over other apps' so the floating preset pad can appear over other apps",
                    Toast.LENGTH_LONG
                ).show()
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                runCatching { startActivity(settingsIntent) }
                return@launch
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this@MainActivity,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQUEST_POST_NOTIFICATIONS
                )
            }

            GlassesSessionService.showFloatingWidget(this@MainActivity)
        }
    }

    private fun startLocalPreview() {
        val intent = GlassesOutputActivity.createIntent(
            context = this,
            targetDisplayId = -1,
            fitToViewport = true
        )
        startActivity(intent)
    }

    private fun showAppPickerDialog() {
        val vdId = offsetStore.current.activeVirtualDisplayId
        if (vdId < 0) {
            Toast.makeText(this, "Start a Virtual Display session first", Toast.LENGTH_SHORT).show()
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = packageManager.queryIntentActivities(launcherIntent, 0)
                .filter { it.activityInfo.packageName != packageName }
                .map { info ->
                    val label = info.loadLabel(packageManager).toString()
                    label to info.activityInfo.packageName
                }
                .distinctBy { it.second }
                .sortedBy { it.first.lowercase() }

            withContext(Dispatchers.Main) {
                val labels = resolved.map { it.first }.toTypedArray()
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Launch App on Virtual Desktop #$vdId")
                    .setItems(labels) { _, which ->
                        val pkg = resolved[which].second
                        lifecycleScope.launch(Dispatchers.IO) {
                            val ok = shizukuManager.launchPackageOnDisplay(pkg, vdId)
                            withContext(Dispatchers.Main) {
                                if (!ok) {
                                    Toast.makeText(
                                        this@MainActivity,
                                        "Could not launch $pkg on display #$vdId",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    // Intercept keyboard hotkeys & Bluetooth controller buttons even while phone UI has focus
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val s = offsetStore.current
        val result = inputController.handleKeyEvent(
            event = event,
            stepPx = s.stepPx,
            coarseStepPx = s.coarseStepPx,
            offsetLockMode = s.offsetLockMode
        )
        if (result.consumed) {
            result.command?.let { applyOffsetCommand(it) }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        val s = offsetStore.current
        val commands = inputController.handleJoystickMotion(
            event = ev,
            stepPx = s.stepPx,
            coarseStepPx = s.coarseStepPx,
            stickSpeedPxPerSec = s.stickSpeedPxPerSec,
            offsetLockMode = s.offsetLockMode
        )
        if (commands.isNotEmpty()) {
            commands.forEach { applyOffsetCommand(it) }
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun applyOffsetCommand(command: OffsetCommand) {
        when (command) {
            is OffsetCommand.Nudge -> offsetStore.nudge(command.dx, command.dy)
            OffsetCommand.Reset -> {
                offsetStore.resetOffset()
                imuPoseManager.recenter(anchorCurrentOffset = false)
            }
            is OffsetCommand.AdjustScale -> offsetStore.adjustScale(command.delta)
            is OffsetCommand.RecallPreset -> offsetStore.recallPreset(command.slot)
            is OffsetCommand.SavePreset -> offsetStore.savePreset(command.slot)
            OffsetCommand.ToggleGuides -> offsetStore.toggleGuides()
            OffsetCommand.ToggleOffsetLock -> offsetStore.toggleOffsetLock()
            is OffsetCommand.ContinuousVelocity -> {
                stickVx = command.vxPxPerSec
                stickVy = command.vyPxPerSec
                if ((stickVx != 0f || stickVy != 0f) && !tickerRunning) {
                    tickerRunning = true
                    lastFrameNanos = 0L
                    Choreographer.getInstance().postFrameCallback(stickFrameCallback)
                }
            }
            OffsetCommand.EmulateBlink -> {
                val msg = imuPoseManager.triggerEmulatedBlink("Key")
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
            OffsetCommand.RecenterImu -> {
                val msg = imuPoseManager.recenter(anchorCurrentOffset = true)
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
            OffsetCommand.ToggleBlinkPreviewDot -> {
                val enabled = imuPoseManager.toggleBlinkPreviewDot()
                Toast.makeText(this, "Blink Center Dot: ${if (enabled) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        private const val REQUEST_POST_NOTIFICATIONS = 2001
        private const val UI_PREFS_NAME = "andblink_ui_prefs"
    }
}

