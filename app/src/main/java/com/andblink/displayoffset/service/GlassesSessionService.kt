package com.andblink.displayoffset.service

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.andblink.displayoffset.AndBlinkApplication
import com.andblink.displayoffset.R
import com.andblink.displayoffset.shizuku.ShizukuConnectionState
import com.andblink.displayoffset.shizuku.ShizukuSessionManager
import com.andblink.displayoffset.state.OffsetStore
import com.andblink.displayoffset.ui.GlassesOutputActivity
import com.andblink.displayoffset.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service that launches [GlassesOutputActivity] onto the physical Display Glasses in
 * true fullscreen (`--windowingMode 1` via Shizuku, hiding Display G's Desktop Mode Taskbar and
 * StatusBar), keeps the app process out of Android's Cached Apps Freezer / LMK while the user
 * switches apps on the phone screen, and tears down cleanly on Stop or display unplug.
 */
class GlassesSessionService : Service() {

    private lateinit var offsetStore: OffsetStore
    private lateinit var shizukuManager: ShizukuSessionManager
    private lateinit var displayManager: DisplayManager
    private lateinit var notificationManager: NotificationManager

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateObserverJob: Job? = null
    private var launchJob: Job? = null

    private var activeGlassesDisplayId: Int = -1
    private var activeGlassesName: String = "Display Glasses"

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) {
            if (activeGlassesDisplayId >= 0 && displayId == activeGlassesDisplayId) {
                Log.i(TAG, "Glasses display #$displayId removed — stopping session service")
                stopSessionAndSelf()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val app = application as AndBlinkApplication
        offsetStore = app.offsetStore
        shizukuManager = app.shizukuManager
        displayManager = getSystemService(DisplayManager::class.java)
        notificationManager = getSystemService(NotificationManager::class.java)
        displayManager.registerDisplayListener(displayListener, null)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSessionAndSelf()
            return START_NOT_STICKY
        }

        // Promote immediately to satisfy Android's 5-second startForegroundService() contract
        promoteToForeground("Starting glasses desktop…")

        val glassesDisplayId = intent?.getIntExtra(EXTRA_GLASSES_DISPLAY_ID, -1) ?: -1
        if (glassesDisplayId < 0) {
            Log.w(TAG, "Missing glasses display ID in start intent")
            stopSessionAndSelf()
            return START_NOT_STICKY
        }

        val shouldLaunchActivity = intent?.getBooleanExtra(EXTRA_LAUNCH_ACTIVITY, true) ?: true
        val glassesDisplay = displayManager.getDisplay(glassesDisplayId)
        if (glassesDisplay == null) {
            Toast.makeText(
                this,
                "Display Glasses (#$glassesDisplayId) no longer connected",
                Toast.LENGTH_SHORT
            ).show()
            stopSessionAndSelf()
            return START_NOT_STICKY
        }

        activeGlassesDisplayId = glassesDisplay.displayId
        activeGlassesName = glassesDisplay.name
        observeSessionForNotification()

        if (shouldLaunchActivity) {
            launchFullscreenOnGlasses(glassesDisplay.displayId, glassesDisplay.name)
        }

        return START_NOT_STICKY
    }

    private fun launchFullscreenOnGlasses(glassesDisplayId: Int, displayName: String) {
        if (shizukuManager.status.value.connectionState != ShizukuConnectionState.CONNECTED) {
            Toast.makeText(this, "Shizuku is not connected", Toast.LENGTH_SHORT).show()
            stopSessionAndSelf()
            return
        }

        launchJob?.cancel()
        launchJob = serviceScope.launch {
            val launchedViaShizuku = withContext(Dispatchers.IO) {
                shizukuManager.launchGlassesOutputFullscreen(
                    glassesDisplayId = glassesDisplayId,
                    fitToViewport = false
                )
            }

            if (launchedViaShizuku) {
                Toast.makeText(this@GlassesSessionService, "Started on $displayName", Toast.LENGTH_SHORT).show()
                return@launch
            }

            Log.w(TAG, "Shizuku fullscreen launch failed for display #$glassesDisplayId; falling back to ActivityOptions")
            val intent = GlassesOutputActivity.createIntent(
                context = this@GlassesSessionService,
                targetDisplayId = glassesDisplayId,
                fitToViewport = false
            )
            val options = ActivityOptions.makeBasic().apply {
                launchDisplayId = glassesDisplayId
            }
            try {
                startActivity(intent, options.toBundle())
                Toast.makeText(this@GlassesSessionService, "Started on $displayName", Toast.LENGTH_SHORT).show()
            } catch (t: Throwable) {
                Log.e(TAG, "Fallback launch on display #$glassesDisplayId failed", t)
                Toast.makeText(
                    this@GlassesSessionService,
                    "Failed to launch on glasses: ${t.message}",
                    Toast.LENGTH_LONG
                ).show()
                stopSessionAndSelf()
            }
        }
    }

    private fun observeSessionForNotification() {
        stateObserverJob?.cancel()
        stateObserverJob = serviceScope.launch {
            offsetStore.state.collect { state ->
                val text = if (state.activeVirtualDisplayId >= 0) {
                    "Virtual Desktop #${state.activeVirtualDisplayId} (${state.virtualWidth}×${state.virtualHeight}) → $activeGlassesName"
                } else {
                    "Active on $activeGlassesName (${state.virtualWidth}×${state.virtualHeight})"
                }
                runCatching {
                    notificationManager.notify(NOTIFICATION_ID, buildNotification(text))
                }
            }
        }
    }

    private fun stopSessionAndSelf() {
        launchJob?.cancel()
        launchJob = null
        stateObserverJob?.cancel()
        stateObserverJob = null
        activeGlassesDisplayId = -1

        GlassesOutputActivity.finishActiveInstance()

        if (offsetStore.current.activeVirtualDisplayId >= 0) {
            shizukuManager.destroyVirtualDisplay()
            offsetStore.setActiveSession(-1, -1)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun promoteToForeground(contentText: String) {
        ensureNotificationChannel()
        val notification = buildNotification(contentText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Glasses Display Session",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the shifted virtual desktop active on connected display glasses"
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {
        val openDashboardIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openDashboardIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, GlassesSessionService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("AndBlink Glasses Active")
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(contentPendingIntent)
            .addAction(0, "Stop", stopPendingIntent)
            .build()
    }

    override fun onDestroy() {
        displayManager.unregisterDisplayListener(displayListener)
        launchJob?.cancel()
        stateObserverJob?.cancel()
        serviceScope.cancel()
        GlassesOutputActivity.finishActiveInstance()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "GlassesSessionService"
        private const val CHANNEL_ID = "andblink_glasses_session"
        private const val NOTIFICATION_ID = 1001

        private const val ACTION_START = "com.andblink.displayoffset.action.START_GLASSES_SESSION"
        private const val ACTION_STOP = "com.andblink.displayoffset.action.STOP_GLASSES_SESSION"
        private const val EXTRA_GLASSES_DISPLAY_ID = "extra_glasses_display_id"
        private const val EXTRA_LAUNCH_ACTIVITY = "extra_launch_activity"

        fun start(context: Context, glassesDisplayId: Int) {
            val intent = Intent(context, GlassesSessionService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_GLASSES_DISPLAY_ID, glassesDisplayId)
                putExtra(EXTRA_LAUNCH_ACTIVITY, true)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun ensureRunning(context: Context, glassesDisplayId: Int) {
            val intent = Intent(context, GlassesSessionService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_GLASSES_DISPLAY_ID, glassesDisplayId)
                putExtra(EXTRA_LAUNCH_ACTIVITY, false)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GlassesSessionService::class.java))
        }
    }
}
