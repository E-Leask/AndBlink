package com.andblink.displayoffset.ui

import android.app.ActivityOptions
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Choreographer
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.andblink.displayoffset.AndBlinkApplication
import com.andblink.displayoffset.R
import com.andblink.displayoffset.databinding.ActivityMainBinding
import com.andblink.displayoffset.input.OffsetCommand
import com.andblink.displayoffset.input.OffsetInputController
import com.andblink.displayoffset.model.ResolutionPreset
import com.andblink.displayoffset.shizuku.ShizukuConnectionState
import com.andblink.displayoffset.shizuku.ShizukuSessionManager
import com.andblink.displayoffset.state.OffsetStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    private lateinit var displayManager: DisplayManager

    private val inputController = OffsetInputController()
    private var detectedGlassesDisplay: Display? = null
    private var glassesPresentation: GlassesPresentation? = null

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

    private val resolutionPresets = ResolutionPreset.DEFAULT_PRESETS

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshConnectedDisplays()
        override fun onDisplayRemoved(displayId: Int) = refreshConnectedDisplays()
        override fun onDisplayChanged(displayId: Int) = refreshConnectedDisplays()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val app = application as AndBlinkApplication
        offsetStore = app.offsetStore
        shizukuManager = app.shizukuManager
        displayManager = getSystemService(DisplayManager::class.java)

        setupControls()
        observeState()
        refreshConnectedDisplays()

        if (intent.getBooleanExtra(EXTRA_MOVED_TO_DEFAULT_DISPLAY, false)) {
            intent.removeExtra(EXTRA_MOVED_TO_DEFAULT_DISPLAY)
            Toast.makeText(
                this,
                "Opened on Display #0 — tap Start on Glasses",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onStart() {
        super.onStart()
        displayManager.registerDisplayListener(displayListener, null)
        shizukuManager.refreshState()
        refreshConnectedDisplays()
    }

    override fun onStop() {
        displayManager.unregisterDisplayListener(displayListener)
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

        // Resolution spinner
        val labels = resolutionPresets.map { it.label }
        binding.spinnerResolution.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            labels
        )
        val cur = offsetStore.current
        val initialIdx = ResolutionPreset.findMatchingIndex(
            width = cur.virtualWidth,
            height = cur.virtualHeight,
            dpi = cur.virtualDpi
        )
        binding.spinnerResolution.setSelection(initialIdx)
        binding.switchDecorations.isChecked = cur.showSystemDecorations

        binding.spinnerResolution.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val preset = resolutionPresets[position]
                val prev = offsetStore.current
                val changed = prev.virtualWidth != preset.width ||
                    prev.virtualHeight != preset.height ||
                    prev.virtualDpi != preset.dpi
                offsetStore.setVirtualDisplayConfig(
                    width = preset.width,
                    height = preset.height,
                    dpi = preset.dpi,
                    showSystemDecorations = binding.switchDecorations.isChecked
                )
                if (changed && prev.activeVirtualDisplayId >= 0) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val resized = shizukuManager.resizeVirtualDisplay(
                            width = preset.width,
                            height = preset.height,
                            dpi = preset.dpi
                        )
                        withContext(Dispatchers.Main) {
                            val msg = if (resized) {
                                "Resized virtual display to ${preset.width}×${preset.height} (${preset.aspectRatio})"
                            } else {
                                "Saved ${preset.width}×${preset.height} — restart session to apply"
                            }
                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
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
            dismissGlassesPresentation()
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
        binding.btnResetOffset.setOnClickListener { offsetStore.resetOffset() }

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
                        binding.txtOffsetReadout.text =
                            "X: ${s.offsetX.toInt()} px   Y: ${s.offsetY.toInt()} px   Scale: ${(s.scale * 100).toInt()}%"
                        binding.txtModeFlags.text =
                            "Offset-Lock: ${if (s.offsetLockMode) "ON (panning)" else "OFF (pass-through)"}  |  Guides: ${if (s.showGuides) "ON" else "OFF"}"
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
            }
        }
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

        val currentDisplayId = display?.displayId ?: Display.DEFAULT_DISPLAY
        if (currentDisplayId == glasses.displayId) {
            if (offsetStore.current.autoMoveToDefaultDisplay) {
                openOnDefaultDisplay()
            } else {
                showWrongDisplayDialog(glasses)
            }
            return
        }

        dismissGlassesPresentation()

        try {
            // Attach a borderless Presentation directly to Display G so Android 17 Desktop
            // Windowing does not wrap our compositor in a freeform window with a title bar.
            val presentation = GlassesPresentation(
                outerContext = this,
                glassesDisplay = glasses,
                offsetStore = offsetStore,
                shizukuManager = shizukuManager,
                onSessionEnded = {
                    if (glassesPresentation != null) {
                        glassesPresentation = null
                    }
                }
            )
            glassesPresentation = presentation
            presentation.show()
            Toast.makeText(this, "Started on ${glasses.name}", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            glassesPresentation = null
            Toast.makeText(
                this,
                "Failed to open Presentation on glasses: ${t.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showWrongDisplayDialog(glasses: Display) {
        val density = resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padTop = (16 * density).toInt()
        val padBottom = (4 * density).toInt()
        val spacing = (12 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padTop, padH, padBottom)
        }

        val messageView = TextView(this).apply {
            text = "AndBlink is currently open on ${glasses.name} (Display #${glasses.displayId}). " +
                "To start the glasses presentation, AndBlink needs to be open on a different display " +
                "(such as your phone screen, Display #0)."
            textSize = 14f
        }
        container.addView(messageView)

        val dontAskCheckBox = CheckBox(this).apply {
            text = "Don't ask again"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = spacing
            }
        }
        container.addView(dontAskCheckBox)

        AlertDialog.Builder(this)
            .setTitle("Open on Different Display")
            .setView(container)
            .setPositiveButton("Open on Display #0") { _, _ ->
                if (dontAskCheckBox.isChecked) {
                    offsetStore.setAutoMoveToDefaultDisplay(true)
                }
                openOnDefaultDisplay()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openOnDefaultDisplay() {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK
            )
            putExtra(EXTRA_MOVED_TO_DEFAULT_DISPLAY, true)
        }
        val options = ActivityOptions.makeBasic().apply {
            launchDisplayId = Display.DEFAULT_DISPLAY
        }
        try {
            startActivity(launchIntent, options.toBundle())
            finishAndRemoveTask()
        } catch (t: Throwable) {
            Toast.makeText(
                this,
                "Could not open on Display #0: ${t.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun dismissGlassesPresentation() {
        val active = glassesPresentation ?: return
        glassesPresentation = null
        runCatching { active.teardown() }
        runCatching { active.dismiss() }
    }

    override fun onDestroy() {
        dismissGlassesPresentation()
        super.onDestroy()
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
            OffsetCommand.Reset -> offsetStore.resetOffset()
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
        }
    }

    companion object {
        private const val EXTRA_MOVED_TO_DEFAULT_DISPLAY = "extra_moved_to_default_display"
    }
}

