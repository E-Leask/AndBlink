package com.andblink.displayoffset.imu

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.andblink.displayoffset.state.OffsetStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

enum class ImuSourceMode {
    OFF,
    VITURE_USB,
    PHONE_SENSOR
}

data class ImuStatus(
    val mode: ImuSourceMode = ImuSourceMode.OFF,
    val connected: Boolean = false,
    val detail: String = "IMU off — select VITURE USB or Phone IMU to test Blink-Sync",
    val deviceLabel: String = "None",
    val sampleCount: Long = 0L,
    val deltaYawDeg: Float = 0f,
    val deltaPitchDeg: Float = 0f,
    val pxPerDeg: Float = BlinkSync3DoFController.DEFAULT_VITURE_PRO2_PX_PER_DEG,
    val invertYaw: Boolean = false,
    val invertPitch: Boolean = false,
    val showBlinkPreviewDot: Boolean = false,
    val hasPreviewTarget: Boolean = false,
    val previewTargetX: Int = 0,
    val previewTargetY: Int = 0,
    val lastSnapSummary: String = "No blink snap yet"
)

/**
 * Iteration 0 Software-Only Blink-Sync 3DoF Manager:
 * - Reads 3DoF head orientation from VITURE Pro 2 over USB HID (`VID 0x35CA`, Protocol V2)
 *   OR falls back to the phone's `TYPE_GAME_ROTATION_VECTOR` sensor for Local Preview testing.
 * - Accepts emulated blink triggers (keyboard hotkey or UI button) and snaps `OffsetStore`
 *   to the closest integer pixel based on accumulated 3DoF head movement.
 */
class ImuPoseManager(
    context: Context,
    private val offsetStore: OffsetStore
) {
    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val controller = BlinkSync3DoFController(
        pxPerDeg = prefs.getFloat(KEY_PX_PER_DEG, BlinkSync3DoFController.DEFAULT_VITURE_PRO2_PX_PER_DEG)
    ).apply {
        invertYaw = prefs.getBoolean(KEY_INVERT_YAW, false)
        invertPitch = prefs.getBoolean(KEY_INVERT_PITCH, false)
    }

    private val _status = MutableStateFlow(
        ImuStatus(
            pxPerDeg = controller.pxPerDeg,
            invertYaw = controller.invertYaw,
            invertPitch = controller.invertPitch,
            showBlinkPreviewDot = prefs.getBoolean(KEY_SHOW_BLINK_PREVIEW_DOT, false)
        )
    )
    val status: StateFlow<ImuStatus> = _status.asStateFlow()

    private val usbRunning = AtomicBoolean(false)
    private var usbThread: Thread? = null
    private val lastUiPublishMs = AtomicLong(0L)
    private var receiverRegistered = false
    @Volatile private var dashboardActive = false
    @Volatile private var outputActive = false
    @Volatile private var phoneSensorActive = false
    @Volatile private var pausedInBackground = false

    private fun hasActiveConsumer(): Boolean = dashboardActive || outputActive

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val device = extractUsbDevice(intent)
                    if (granted && device != null && _status.value.mode == ImuSourceMode.VITURE_USB) {
                        if (hasActiveConsumer()) {
                            pausedInBackground = false
                            startVitureUsbReader(device)
                        } else {
                            pausedInBackground = true
                        }
                    } else if (!granted && _status.value.mode == ImuSourceMode.VITURE_USB) {
                        _status.update {
                            it.copy(
                                connected = false,
                                detail = "USB permission denied for VITURE glasses"
                            )
                        }
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (_status.value.mode == ImuSourceMode.VITURE_USB &&
                        !usbRunning.get() &&
                        hasActiveConsumer()
                    ) {
                        pausedInBackground = false
                        connectVitureUsb()
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val detached = extractUsbDevice(intent)
                    if (detached != null && detached.vendorId == VitureV2Protocol.VITURE_VENDOR_ID) {
                        stopVitureUsbReader()
                        if (_status.value.mode == ImuSourceMode.VITURE_USB) {
                            _status.update {
                                it.copy(
                                    connected = false,
                                    deviceLabel = "Disconnected",
                                    detail = "VITURE glasses unplugged — waiting for reconnect"
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private val phoneSensorListener = object : SensorEventListener {
        private val quatBuf = FloatArray(4)
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_GAME_ROTATION_VECTOR) return
            SensorManager.getQuaternionFromVector(quatBuf, event.values)
            val nowUs = SystemClock.elapsedRealtimeNanos() / 1_000L
            controller.onImuSample(
                timestampUs = nowUs,
                rawPose = Quaternion(quatBuf[0], quatBuf[1], quatBuf[2], quatBuf[3])
            )
            maybePublishTelemetry()
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    fun register() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(
            appContext,
            usbReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true
    }

    fun unregister() {
        setMode(ImuSourceMode.OFF)
        if (receiverRegistered) {
            runCatching { appContext.unregisterReceiver(usbReceiver) }
            receiverRegistered = false
        }
    }

    fun setDashboardActive(active: Boolean) {
        if (dashboardActive == active) return
        dashboardActive = active
        syncStreamingLifecycle()
        if (active) {
            maybePublishTelemetry(force = true)
        }
    }

    fun setOutputActive(active: Boolean) {
        if (outputActive == active) return
        outputActive = active
        syncStreamingLifecycle()
        if (active && _status.value.showBlinkPreviewDot) {
            maybePublishTelemetry(force = true)
        }
    }

    private fun syncStreamingLifecycle() {
        val mode = _status.value.mode
        if (mode == ImuSourceMode.OFF) {
            pausedInBackground = false
            return
        }
        if (hasActiveConsumer()) {
            if (pausedInBackground) {
                pausedInBackground = false
                val cur = offsetStore.current
                controller.clear()
                controller.recenter(cur.offsetX.roundToInt(), cur.offsetY.roundToInt())
                when (mode) {
                    ImuSourceMode.VITURE_USB -> connectVitureUsb()
                    ImuSourceMode.PHONE_SENSOR -> startPhoneImu()
                    ImuSourceMode.OFF -> Unit
                }
            }
        } else {
            if (usbRunning.get() || phoneSensorActive) {
                Log.i(TAG, "No active dashboard or glasses session — pausing $mode IMU in background")
                stopAllSources()
            }
            pausedInBackground = true
            _status.update {
                it.copy(
                    connected = false,
                    detail = "IMU paused in background (will auto-resume)"
                )
            }
        }
    }

    fun setMode(mode: ImuSourceMode) {
        if (_status.value.mode == mode &&
            (mode == ImuSourceMode.OFF || (_status.value.connected && !pausedInBackground))
        ) {
            return
        }
        stopAllSources()
        pausedInBackground = false
        controller.clear()
        val cur = offsetStore.current
        controller.recenter(cur.offsetX.roundToInt(), cur.offsetY.roundToInt())

        _status.update {
            it.copy(
                mode = mode,
                connected = false,
                sampleCount = 0L,
                deltaYawDeg = 0f,
                deltaPitchDeg = 0f,
                hasPreviewTarget = false,
                previewTargetX = cur.offsetX.roundToInt(),
                previewTargetY = cur.offsetY.roundToInt()
            )
        }

        when (mode) {
            ImuSourceMode.OFF -> {
                _status.update {
                    it.copy(
                        deviceLabel = "None",
                        detail = "IMU off — select VITURE USB or Phone IMU to test Blink-Sync"
                    )
                }
            }
            ImuSourceMode.VITURE_USB -> {
                if (hasActiveConsumer()) {
                    connectVitureUsb()
                } else {
                    pausedInBackground = true
                }
            }
            ImuSourceMode.PHONE_SENSOR -> {
                if (hasActiveConsumer()) {
                    startPhoneImu()
                } else {
                    pausedInBackground = true
                }
            }
        }
    }

    fun setPxPerDeg(pxPerDeg: Float) {
        val clamped = pxPerDeg.coerceIn(5f, 150f)
        controller.pxPerDeg = clamped
        prefs.edit().putFloat(KEY_PX_PER_DEG, clamped).apply()
        _status.update { it.copy(pxPerDeg = clamped) }
        maybePublishTelemetry(force = true)
    }

    fun setInvertAxes(invertYaw: Boolean, invertPitch: Boolean) {
        controller.invertYaw = invertYaw
        controller.invertPitch = invertPitch
        prefs.edit()
            .putBoolean(KEY_INVERT_YAW, invertYaw)
            .putBoolean(KEY_INVERT_PITCH, invertPitch)
            .apply()
        _status.update { it.copy(invertYaw = invertYaw, invertPitch = invertPitch) }
        maybePublishTelemetry(force = true)
    }

    fun setShowBlinkPreviewDot(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SHOW_BLINK_PREVIEW_DOT, enabled).apply()
        _status.update { it.copy(showBlinkPreviewDot = enabled) }
        maybePublishTelemetry(force = true)
    }

    fun toggleBlinkPreviewDot(): Boolean {
        val next = !_status.value.showBlinkPreviewDot
        setShowBlinkPreviewDot(next)
        return next
    }

    /**
     * Re-anchors the 3DoF reference pose to the current orientation at the given offset.
     */
    fun recenter(anchorCurrentOffset: Boolean = false): String {
        val cur = offsetStore.current
        val baseX = if (anchorCurrentOffset) cur.offsetX.roundToInt() else 0
        val baseY = if (anchorCurrentOffset) cur.offsetY.roundToInt() else 0
        if (!anchorCurrentOffset) {
            offsetStore.setOffset(0f, 0f)
        }
        val hadPose = controller.recenter(baseX, baseY)
        maybePublishTelemetry(force = true)
        return if (hadPose) {
            "3DoF recentered at ($baseX, $baseY)"
        } else {
            "3DoF anchor reset (waiting for IMU pose)"
        }
    }

    /**
     * Iteration 0 Emulated Blink entry point (called from keyboard hotkey or UI button).
     * Snaps `OffsetStore` to the closest integer pixel based on the live 3DoF IMU delta.
     */
    fun triggerEmulatedBlink(triggerLabel: String = "Key"): String {
        val s = _status.value
        if (s.mode == ImuSourceMode.OFF) {
            val msg = "Blink ignored — enable VITURE USB or Phone IMU first"
            _status.update { it.copy(lastSnapSummary = msg) }
            return msg
        }

        val nowUs = SystemClock.elapsedRealtimeNanos() / 1_000L
        val cur = offsetStore.current
        val result = controller.onBlinkOccluded(
            eventTimestampUs = nowUs,
            currentOffsetX = cur.offsetX,
            currentOffsetY = cur.offsetY
        )

        val summary = if (result.applied) {
            offsetStore.setOffset(result.targetOffsetX.toFloat(), result.targetOffsetY.toFloat())
            String.format(
                Locale.US,
                "Blink ($triggerLabel) → X:%+d Y:%+d px (ΔY %+.1f° ΔP %+.1f°)",
                result.targetOffsetX,
                result.targetOffsetY,
                result.deltaYawDeg,
                result.deltaPitchDeg
            )
        } else {
            String.format(
                Locale.US,
                "Blink ($triggerLabel): %s (X:%+d Y:%+d)",
                result.reason,
                result.targetOffsetX,
                result.targetOffsetY
            )
        }

        _status.update {
            it.copy(
                deltaYawDeg = result.deltaYawDeg,
                deltaPitchDeg = result.deltaPitchDeg,
                hasPreviewTarget = true,
                previewTargetX = result.targetOffsetX,
                previewTargetY = result.targetOffsetY,
                lastSnapSummary = summary
            )
        }
        return summary
    }

    private fun stopAllSources() {
        stopVitureUsbReader()
        if (phoneSensorActive) {
            sensorManager.unregisterListener(phoneSensorListener)
            phoneSensorActive = false
        }
    }

    private fun startPhoneImu() {
        val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        if (sensor == null) {
            phoneSensorActive = false
            _status.update {
                it.copy(
                    connected = false,
                    deviceLabel = "Unavailable",
                    detail = "Phone lacks TYPE_GAME_ROTATION_VECTOR sensor"
                )
            }
            return
        }
        val ok = sensorManager.registerListener(
            phoneSensorListener,
            sensor,
            SensorManager.SENSOR_DELAY_GAME
        )
        phoneSensorActive = ok
        _status.update {
            it.copy(
                connected = ok,
                deviceLabel = sensor.name,
                detail = if (ok) {
                    "Phone Game Rotation Vector active — tilt phone & press Ctrl+Alt+Space"
                } else {
                    "Failed to register Phone IMU listener"
                }
            )
        }
    }

    private fun connectVitureUsb() {
        val vitureDevice = findVitureUsbDevice()
        if (vitureDevice == null) {
            _status.update {
                it.copy(
                    connected = false,
                    deviceLabel = "Not found",
                    detail = "No VITURE USB device (VID 0x35CA) found — plug in VITURE Pro 2"
                )
            }
            return
        }

        val label = String.format(
            Locale.US,
            "%s (%04X:%04X)",
            vitureDevice.productName ?: "VITURE XR",
            vitureDevice.vendorId,
            vitureDevice.productId
        )

        if (!usbManager.hasPermission(vitureDevice)) {
            _status.update {
                it.copy(
                    connected = false,
                    deviceLabel = label,
                    detail = "Requesting Android USB permission for $label…"
                )
            }
            val permIntent = Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(appContext, 0, permIntent, flags)
            usbManager.requestPermission(vitureDevice, pendingIntent)
            return
        }

        startVitureUsbReader(vitureDevice)
    }

    private fun findVitureUsbDevice(): UsbDevice? {
        val devices = usbManager.deviceList.values
        return devices.firstOrNull {
            it.vendorId == VitureV2Protocol.VITURE_VENDOR_ID &&
                it.productId == VitureV2Protocol.VITURE_PRO2_PRODUCT_ID
        } ?: devices.firstOrNull {
            it.vendorId == VitureV2Protocol.VITURE_VENDOR_ID
        }
    }

    private fun startVitureUsbReader(device: UsbDevice) {
        stopVitureUsbReader()

        val label = String.format(
            Locale.US,
            "%s (%04X:%04X)",
            device.productName ?: "VITURE XR",
            device.vendorId,
            device.productId
        )

        val endpointBundle = findHidEndpoints(device)
        if (endpointBundle == null) {
            _status.update {
                it.copy(
                    connected = false,
                    deviceLabel = label,
                    detail = "Could not locate HID IN/OUT endpoints on $label"
                )
            }
            return
        }

        usbRunning.set(true)
        usbThread = Thread({
            runVitureUsbLoop(device, endpointBundle.first, endpointBundle.second, endpointBundle.third, label)
        }, "AndBlink-VitureIMU").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopVitureUsbReader() {
        usbRunning.set(false)
        usbThread?.let { t ->
            runCatching { t.join(350) }
        }
        usbThread = null
    }

    private fun findHidEndpoints(device: UsbDevice): Triple<UsbInterface, UsbEndpoint, UsbEndpoint>? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            var epIn: UsbEndpoint? = null
            var epOut: UsbEndpoint? = null
            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                val isIntOrBulk = ep.type == UsbConstants.USB_ENDPOINT_XFER_INT ||
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK
                if (!isIntOrBulk) continue
                if (ep.direction == UsbConstants.USB_DIR_IN && epIn == null) {
                    epIn = ep
                } else if (ep.direction == UsbConstants.USB_DIR_OUT && epOut == null) {
                    epOut = ep
                }
            }
            if (epIn != null && epOut != null) {
                return Triple(iface, epIn, epOut)
            }
        }
        return null
    }

    private fun runVitureUsbLoop(
        device: UsbDevice,
        iface: UsbInterface,
        epIn: UsbEndpoint,
        epOut: UsbEndpoint,
        label: String
    ) {
        var conn: UsbDeviceConnection? = null
        try {
            conn = usbManager.openDevice(device)
            if (conn == null) {
                _status.update {
                    it.copy(connected = false, deviceLabel = label, detail = "Failed to open USB device $label")
                }
                return
            }

            if (!conn.claimInterface(iface, true)) {
                _status.update {
                    it.copy(connected = false, deviceLabel = label, detail = "Failed to claim USB HID interface on $label")
                }
                return
            }

            val enableCmd = VitureV2Protocol.buildEnablePoseCommand(VitureV2Protocol.RATE_240HZ)
            val sent = conn.bulkTransfer(epOut, enableCmd, enableCmd.size, 300)
            if (sent < 0) {
                Log.w(TAG, "VITURE IMU enable transfer returned $sent")
            }

            _status.update {
                it.copy(
                    connected = true,
                    deviceLabel = label,
                    detail = "VITURE V2 Pose stream active (240 Hz) — press Ctrl+Alt+Space to blink-snap"
                )
            }

            val rxBuf = ByteArray(VitureV2Protocol.FRAME_MAX)
            while (usbRunning.get()) {
                val n = conn.bulkTransfer(epIn, rxBuf, rxBuf.size, 100)
                if (n <= 0) continue
                val frame = VitureV2Protocol.parseFrame(rxBuf, n) ?: continue
                if (frame.msgId == VitureV2Protocol.MSG_EVT_POSE) {
                    val pose = VitureV2Protocol.parsePosePayload(frame.payload) ?: continue
                    val nowUs = SystemClock.elapsedRealtimeNanos() / 1_000L
                    controller.onImuSample(nowUs, pose.quaternion)
                    maybePublishTelemetry()
                }
            }

            // Politely disable IMU stream on shutdown
            val disableCmd = VitureV2Protocol.buildDisableImuCommand()
            runCatching { conn.bulkTransfer(epOut, disableCmd, disableCmd.size, 150) }
        } catch (t: Throwable) {
            Log.e(TAG, "VITURE USB IMU loop error", t)
            if (usbRunning.get()) {
                _status.update {
                    it.copy(
                        connected = false,
                        deviceLabel = label,
                        detail = "VITURE USB error: ${t.message}"
                    )
                }
            }
        } finally {
            usbRunning.set(false)
            runCatching { conn?.releaseInterface(iface) }
            runCatching { conn?.close() }
        }
    }

    private fun maybePublishTelemetry(force: Boolean = false) {
        val showDot = _status.value.showBlinkPreviewDot
        // Skip UI/StateFlow churn when dashboard isn't visible and Blink Center Dot is off;
        // 240 Hz samples still buffer in BlinkSync3DoFController for instant blink snaps.
        if (!force && !dashboardActive && !showDot) return

        val nowMs = SystemClock.elapsedRealtime()
        val intervalMs = if (showDot) {
            PREVIEW_PUBLISH_INTERVAL_MS
        } else {
            UI_PUBLISH_INTERVAL_MS
        }
        val prevMs = lastUiPublishMs.get()
        if (!force && nowMs - prevMs < intervalMs) return
        if (!force && !lastUiPublishMs.compareAndSet(prevMs, nowMs)) return
        if (force) lastUiPublishMs.set(nowMs)

        val os = offsetStore.current
        val preview = controller.previewBlinkTarget(
            maxOffsetX = os.virtualWidth * 1.25f,
            maxOffsetY = os.virtualHeight * 1.25f
        )
        val samples = controller.totalSamples()
        _status.update {
            it.copy(
                sampleCount = samples,
                deltaYawDeg = preview?.deltaYawDeg ?: 0f,
                deltaPitchDeg = preview?.deltaPitchDeg ?: 0f,
                hasPreviewTarget = preview != null,
                previewTargetX = preview?.targetOffsetX ?: os.offsetX.roundToInt(),
                previewTargetY = preview?.targetOffsetY ?: os.offsetY.roundToInt()
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun extractUsbDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    companion object {
        private const val TAG = "ImuPoseManager"
        private const val PREFS_NAME = "andblink_imu_prefs"
        private const val KEY_PX_PER_DEG = "imu_px_per_deg"
        private const val KEY_INVERT_YAW = "imu_invert_yaw"
        private const val KEY_INVERT_PITCH = "imu_invert_pitch"
        private const val KEY_SHOW_BLINK_PREVIEW_DOT = "imu_show_blink_preview_dot"
        private const val ACTION_USB_PERMISSION = "com.andblink.displayoffset.action.USB_PERMISSION"
        private const val UI_PUBLISH_INTERVAL_MS = 66L // ~15 Hz dashboard updates
        private const val PREVIEW_PUBLISH_INTERVAL_MS = 16L // ~60 Hz smooth blink-target dot updates
    }
}
