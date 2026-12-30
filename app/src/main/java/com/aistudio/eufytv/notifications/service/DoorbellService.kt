package com.aistudio.eufytv.notifications.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.aistudio.eufytv.notifications.R
import com.aistudio.eufytv.notifications.eufy.AccountStore
import com.aistudio.eufytv.notifications.eufy.BridgeState
import com.aistudio.eufytv.notifications.eufy.DoorbellEvent
import com.aistudio.eufytv.notifications.eufy.EufyConnection
import com.aistudio.eufytv.notifications.eufy.EventType
import com.aistudio.eufytv.notifications.popup.PopupController
import com.aistudio.eufytv.notifications.settings.Settings
import com.aistudio.eufytv.notifications.settings.SettingsActivity

/**
 * Always-on background service. Keeps the Eufy connection up, listens for
 * ring and motion events and hands them to [EventRouter].
 */
class DoorbellService : Service() {
    private lateinit var router: EventRouter
    private lateinit var alerts: ProblemAlerts
    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val observer = EufyConnection.Observer { onConnectionChanged() }
    private var lastNotificationText: String? = null
    private val tick = object : Runnable {
        override fun run() {
            alerts.check()
            handler.postDelayed(this, 60_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        router = EventRouter(this)
        alerts = ProblemAlerts(this)
        startInForeground(getString(R.string.status_starting))
        if (Settings(this).keepAwake) {
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "eufytv:connection")
                .apply { setReferenceCounted(false); acquire() }
        }
        EufyConnection.eventHandler = { event -> handler.post { router.onEvent(event) } }
        EufyConnection.addObserver(observer)
        if (!EufyConnection.isRunning) EufyConnection.start(this)
        handler.postDelayed(tick, 60_000L)
        status = "running"
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TEST -> {
                val delayMs = intent.getLongExtra(EXTRA_DELAY_MS, 0L)
                Log.i(TAG, "Test pop-up in ${delayMs / 1000} s")
                val look = lookOf(intent)
                handler.postDelayed({ router.onEvent(testEvent().copy(looksLike = look)) }, delayMs)
            }
            ACTION_LIVE -> {
                val serial = intent.getStringExtra(EXTRA_SERIAL)
                    ?: EufyConnection.cameras.firstOrNull { it.isDoorbell }?.serial
                    ?: EufyConnection.cameras.firstOrNull()?.serial
                val delayMs = intent.getLongExtra(EXTRA_DELAY_MS, 0L)
                if (serial != null) {
                    val name = EufyConnection.cameraName(serial) ?: serial
                    handler.postDelayed({ router.onEvent(DoorbellEvent(serial, name, EventType.LIVE, looksLike = lookOf(intent))) }, delayMs)
                } else {
                    Log.w(TAG, "No camera for live view (not signed in?)")
                }
            }
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        EufyConnection.removeObserver(observer)
        EufyConnection.eventHandler = null
        EufyConnection.stop()
        alerts.release()
        wakeLock?.takeIf { it.isHeld }?.release()
        status = "stopped"
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** The kind of event a test pop-up's "connecting" card should look like, if asked for. */
    private fun lookOf(intent: Intent): EventType? = when (intent.getStringExtra(EXTRA_LOOK)?.lowercase()) {
        "ring" -> EventType.RING
        "motion" -> EventType.MOTION
        "person" -> EventType.PERSON
        else -> null
    }

    /** The first chosen camera's live view, or an empty test pop-up before signing in or when none are chosen. */
    private fun testEvent(): DoorbellEvent {
        val chosen = Settings(this).popupCameras
        val serial = EufyConnection.cameras.firstOrNull { it.serial in chosen }?.serial
            ?: chosen.firstOrNull()
        val name = serial?.let { EufyConnection.cameraName(it) }
        return if (serial != null && name != null && AccountStore(this).email != null) {
            DoorbellEvent(serial, name, EventType.LIVE)
        } else {
            DoorbellEvent("test", getString(R.string.test_device_name), EventType.TEST)
        }
    }

    private fun onConnectionChanged() {
        val email = AccountStore(this).email ?: ""
        val text = when (val s = EufyConnection.state) {
            BridgeState.SignedOut -> getString(R.string.account_signed_out)
            is BridgeState.Connected -> getString(R.string.account_connected, email)
            BridgeState.Connecting -> getString(R.string.account_connecting, email)
            is BridgeState.Disconnected -> getString(R.string.account_offline, email) + " (${s.message})"
            else -> getString(R.string.account_action, email)
        }
        if (text != lastNotificationText) {
            lastNotificationText = text
            startInForeground(text)
        }
        alerts.check()
    }

    private fun startInForeground(text: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_MIN)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, SettingsActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_MIN)
        }
        val notification = builder
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "DoorbellService"
        private const val CHANNEL = "service"
        private const val NOTIFICATION_ID = 1
        const val ACTION_TEST = "com.aistudio.eufytv.notifications.TEST_POPUP"
        const val ACTION_STOP = "com.aistudio.eufytv.notifications.STOP"
        const val ACTION_LIVE = "com.aistudio.eufytv.notifications.LIVE_VIEW"
        const val EXTRA_DELAY_MS = "delay_ms"
        const val EXTRA_SERIAL = "serial"
        const val EXTRA_LOOK = "look"

        @Volatile var status: String = "stopped"
            private set

        fun start(context: Context, action: String? = null, delayMs: Long = 0, serial: String? = null, look: String? = null) {
            val intent = Intent(context, DoorbellService::class.java)
                .setAction(action)
                .putExtra(EXTRA_DELAY_MS, delayMs)
            if (serial != null) intent.putExtra(EXTRA_SERIAL, serial)
            if (look != null) intent.putExtra(EXTRA_LOOK, look)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DoorbellService::class.java))
        }
    }
}
