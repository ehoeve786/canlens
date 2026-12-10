package com.ehoeve.canlens

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

/**
 * Keeps a live stream and its recording going with the app in the background or the screen off: a foreground
 * service with a notification that shows how far it got and can stop it, and a wake lock so the CPU keeps reading.
 * The stream itself stays in [LiveState]; this only keeps the process awake and visible.
 */
class LiveService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    /** What the notification last said: posted again only when that changes, and at most every [REFRESH_MS]. */
    private var shown = ""
    private val refresh = object : Runnable {
        override fun run() {
            val text = "${title?.invoke()}\n${status?.invoke()}"
            if (text != shown) { shown = text; getSystemService(NotificationManager::class.java).notify(ID, notification()) }
            // renewed while the service runs: should it ever be left behind, the lock still ends by itself
            wakeLock?.acquire(WAKE_LOCK_MS)
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stop?.invoke(); return START_NOT_STICKY }
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "Live stream", NotificationManager.IMPORTANCE_LOW))
        // location too when the phone's GPS may be read: Android stops its updates in the background otherwise
        val gps = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        // Started from the background (a remote start), Android 14+ refuses the location type: the stream goes on
        // without it, and the phone's GPS stays quiet until the app is opened
        val device = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        try {
            try { startForeground(ID, notification(), if (gps) device or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else device) }
            catch (e: SecurityException) { if (gps) startForeground(ID, notification(), device) else throw e }
        } catch (e: Exception) {
            // refused after all (Android's background rules): the stream ends instead of the app crashing
            stop?.invoke()
            stopSelf()
            return START_NOT_STICKY
        }
        // not counted: each acquire only moves its end on, one release ends it
        if (wakeLock == null) wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "canlens:live").apply { setReferenceCounted(false) }
        wakeLock?.acquire(WAKE_LOCK_MS)
        handler.removeCallbacks(refresh)
        handler.postDelayed(refresh, REFRESH_MS)
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val end = PendingIntent.getService(this, 1, Intent(this, LiveService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title?.invoke() ?: "Live stream")
            .setContentText(status?.invoke() ?: "")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Stop", end).build())
            .build()
    }

    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "live"
        private const val ID = 1
        private const val ACTION_STOP = "stop"
        /** The wake lock's time, renewed every [REFRESH_MS] while the service runs. */
        private const val WAKE_LOCK_MS = 10 * 60 * 1000L
        /** How often the notification may change (and the wake lock is renewed): each post wakes the system UI. */
        private const val REFRESH_MS = 10_000L
        /** Set by [LiveState] while a stream runs: the notification's two lines, and what its Stop button does. */
        @Volatile var title: (() -> String)? = null
        @Volatile var status: (() -> String)? = null
        @Volatile var stop: (() -> Unit)? = null

        fun begin(context: Context) { context.startForegroundService(Intent(context, LiveService::class.java)) }
        fun end(context: Context) { context.stopService(Intent(context, LiveService::class.java)) }
    }
}
