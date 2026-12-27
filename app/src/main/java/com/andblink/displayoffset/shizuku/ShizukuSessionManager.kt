package com.andblink.displayoffset.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.andblink.displayoffset.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku

enum class ShizukuConnectionState {
    NOT_RUNNING,
    PERMISSION_REQUIRED,
    BINDING,
    CONNECTED
}

data class ShizukuStatus(
    val connectionState: ShizukuConnectionState = ShizukuConnectionState.NOT_RUNNING,
    val detail: String = "Checking Shizuku…",
    val uid: Int = -1
)

/**
 * Manages Shizuku binder availability, runtime permission grants, and binding to
 * [DisplayOffsetUserService].
 */
class ShizukuSessionManager(private val context: Context) {

    private val _status = MutableStateFlow(ShizukuStatus())
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    @Volatile
    private var service: IDisplayOffsetService? = null

    private var isBound = false

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, DisplayOffsetUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("display_offset_service")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder != null && binder.pingBinder()) {
                val svc = IDisplayOffsetService.Stub.asInterface(binder)
                service = svc
                isBound = true
                val summary = runCatching { svc.statusSummary }.getOrDefault("Connected")
                _status.value = ShizukuStatus(
                    connectionState = ShizukuConnectionState.CONNECTED,
                    detail = summary,
                    uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
                )
                Log.i(TAG, "Bound to DisplayOffsetUserService: $summary")
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            isBound = false
            refreshState()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshState()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        service = null
        isBound = false
        _status.value = ShizukuStatus(
            connectionState = ShizukuConnectionState.NOT_RUNNING,
            detail = "Shizuku binder disconnected. Restart Shizuku."
        )
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    bindUserService()
                } else {
                    _status.value = ShizukuStatus(
                        connectionState = ShizukuConnectionState.PERMISSION_REQUIRED,
                        detail = "Shizuku permission denied."
                    )
                }
            }
        }

    fun register() {
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        refreshState()
    }

    fun unregister() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
    }

    fun refreshState() {
        val binderReady = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderReady) {
            _status.value = ShizukuStatus(
                connectionState = ShizukuConnectionState.NOT_RUNNING,
                detail = "Shizuku is not running. Start Shizuku via Wireless ADB."
            )
            return
        }

        if (Shizuku.isPreV11()) {
            _status.value = ShizukuStatus(
                connectionState = ShizukuConnectionState.NOT_RUNNING,
                detail = "Shizuku version too old (v11+ required)."
            )
            return
        }

        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        if (!granted) {
            _status.value = ShizukuStatus(
                connectionState = ShizukuConnectionState.PERMISSION_REQUIRED,
                detail = "Shizuku running (UID ${runCatching { Shizuku.getUid() }.getOrDefault(-1)}). Tap Grant Permission.",
                uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
            )
            return
        }

        if (service?.asBinder()?.pingBinder() == true) {
            val summary = runCatching { service?.statusSummary }.getOrNull() ?: "Connected"
            _status.value = ShizukuStatus(
                connectionState = ShizukuConnectionState.CONNECTED,
                detail = summary,
                uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
            )
        } else {
            bindUserService()
        }
    }

    fun requestPermission() {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            refreshState()
            return
        }
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            bindUserService()
        } else {
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
        }
    }

    fun bindUserService() {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            refreshState()
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            refreshState()
            return
        }
        _status.value = ShizukuStatus(
            connectionState = ShizukuConnectionState.BINDING,
            detail = "Binding privileged DisplayOffsetUserService…",
            uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        )
        runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }.onFailure { err ->
            Log.e(TAG, "bindUserService failed", err)
            _status.value = ShizukuStatus(
                connectionState = ShizukuConnectionState.NOT_RUNNING,
                detail = "Bind failed: ${err.message}"
            )
        }
    }

    fun unbindUserService() {
        runCatching {
            service?.destroyVirtualDisplay()
        }
        if (isBound) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
        }
        service = null
        isBound = false
    }

    fun createVirtualDisplay(
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        showSystemDecorations: Boolean
    ): Int {
        val svc = service ?: return -1
        return runCatching {
            val id = svc.createVirtualDisplay(
                "AndBlinkDesktop",
                width,
                height,
                dpi,
                surface,
                showSystemDecorations
            )
            refreshServiceSummary()
            id
        }.getOrElse { err ->
            Log.e(TAG, "createVirtualDisplay IPC failed", err)
            -1
        }
    }

    fun setVirtualDisplaySurface(surface: Surface?): Boolean {
        val svc = service ?: return false
        return runCatching { svc.setVirtualDisplaySurface(surface) }.getOrDefault(false)
    }

    fun resizeVirtualDisplay(width: Int, height: Int, dpi: Int): Boolean {
        val svc = service ?: return false
        return runCatching {
            val ok = svc.resizeVirtualDisplay(width, height, dpi)
            if (ok) {
                refreshServiceSummary()
            }
            ok
        }.getOrElse { err ->
            Log.e(TAG, "resizeVirtualDisplay IPC failed", err)
            false
        }
    }

    fun destroyVirtualDisplay() {
        runCatching { service?.destroyVirtualDisplay() }
        refreshServiceSummary()
    }

    fun getActiveVirtualDisplayId(): Int {
        return runCatching { service?.virtualDisplayId ?: -1 }.getOrDefault(-1)
    }

    fun injectMotionEvent(
        event: MotionEvent,
        targetDisplayId: Int,
        actionButton: Int = 0
    ): Boolean {
        val svc = service ?: return false
        return runCatching {
            if (actionButton != 0) {
                svc.injectMotionEventWithButton(event, targetDisplayId, actionButton)
            } else {
                svc.injectMotionEvent(event, targetDisplayId)
            }
        }.getOrDefault(false)
    }

    fun injectKeyEvent(event: KeyEvent, targetDisplayId: Int): Boolean {
        val svc = service ?: return false
        return runCatching { svc.injectKeyEvent(event, targetDisplayId) }.getOrDefault(false)
    }

    fun launchPackageOnDisplay(packageName: String, targetDisplayId: Int): Boolean {
        val svc = service ?: return false
        return runCatching { svc.launchPackageOnDisplay(packageName, targetDisplayId) }.getOrDefault(false)
    }

    fun launchHomeOnDisplay(targetDisplayId: Int): Boolean {
        val svc = service ?: return false
        return runCatching { svc.launchHomeOnDisplay(targetDisplayId) }.getOrDefault(false)
    }

    fun launchGlassesOutputFullscreen(glassesDisplayId: Int, fitToViewport: Boolean = false): Boolean {
        val svc = service ?: return false
        return runCatching {
            svc.launchGlassesOutputFullscreen(glassesDisplayId, fitToViewport)
        }.getOrDefault(false)
    }

    fun grantOverlayPermission(packageName: String): Boolean {
        val svc = service ?: return false
        return runCatching {
            svc.grantOverlayPermission(packageName)
        }.getOrDefault(false)
    }

    private fun refreshServiceSummary() {
        val svc = service ?: return
        val summary = runCatching { svc.statusSummary }.getOrNull() ?: return
        _status.value = _status.value.copy(detail = summary)
    }

    companion object {
        private const val TAG = "ShizukuSessionManager"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001
    }
}

