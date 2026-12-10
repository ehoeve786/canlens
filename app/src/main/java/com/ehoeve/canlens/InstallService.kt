package com.ehoeve.canlens

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import android.os.SystemClock
import com.ehoeve.canlens.core.EspImage
import com.ehoeve.canlens.core.InstallSteps

/**
 * Keeps an install of DashKit firmware through the comma going with the app in the background or the screen off: a
 * foreground service whose notification shows the step and the upload's progress, and a wake lock while it runs. The
 * install itself runs in [LiveState]; at its end the notification is replaced by one with the result.
 */
class InstallService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(ID, notification(this, latest, app), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (wakeLock == null) wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "canlens:install").apply { setReferenceCounted(false) }
        // an install takes a few minutes at most: the lock ends by itself should the service ever be left behind
        wakeLock?.acquire(WAKE_LOCK_MS)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "install"
        private const val ID = 2
        private const val RESULT_ID = 3
        private const val WAKE_LOCK_MS = 5 * 60 * 1000L
        /** How often the progress notification may change: each post wakes the system UI. */
        private const val REFRESH_MS = 1_000L
        @Volatile private var latest: InstallSteps.Snapshot? = null
        @Volatile private var app: EspImage.App? = null
        private var postedAt = 0L

        fun begin(context: Context) {
            latest = null
            app = null
            context.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, "Firmware install", NotificationManager.IMPORTANCE_LOW))
            context.getSystemService(NotificationManager::class.java).cancel(RESULT_ID)
            context.startForegroundService(Intent(context, InstallService::class.java))
        }

        /** The install's progress, posted at most every [REFRESH_MS] unless its step changed. Main thread. */
        fun show(context: Context, snapshot: InstallSteps.Snapshot, firmware: EspImage.App) {
            val stepChanged = latest?.active?.step != snapshot.active?.step
            latest = snapshot
            app = firmware
            val now = SystemClock.elapsedRealtime()
            if (!stepChanged && now - postedAt < REFRESH_MS) return
            postedAt = now
            context.getSystemService(NotificationManager::class.java).notify(ID, notification(context, snapshot, firmware))
        }

        /** Ends the service and leaves the result as a notification of its own. Main thread. */
        fun finish(context: Context, snapshot: InstallSteps.Snapshot, firmware: EspImage.App) {
            latest = snapshot
            context.stopService(Intent(context, InstallService::class.java))
            context.getSystemService(NotificationManager::class.java).notify(RESULT_ID, notification(context, snapshot, firmware))
        }

        private fun notification(context: Context, snapshot: InstallSteps.Snapshot?, firmware: EspImage.App?): Notification {
            val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            val what = firmware?.let { "${it.project} ${it.version}".trim() }.orEmpty()
            val builder = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
            if (snapshot == null || !snapshot.finished) {
                val row = snapshot?.active
                builder.setOngoing(true)
                    .setContentTitle("Installing DashKit firmware" + if (what.isNotEmpty()) " · $what" else "")
                    .setContentText(row?.let { "${it.step.title}${if (it.detail.isNotEmpty()) ": ${it.detail}" else ""}" } ?: "Starting")
                if (snapshot != null && row?.step == InstallSteps.Step.UPLOAD && snapshot.total > 0) builder.setProgress(1000, (snapshot.fraction * 1000).toInt(), false)
                else builder.setProgress(0, 0, true)
            } else {
                val failed = snapshot.failed
                builder.setAutoCancel(true)
                    .setContentTitle(if (failed == null) "DashKit firmware installed" else "DashKit firmware not installed")
                    .setContentText(if (failed == null) snapshot.summary(firmware?.version.orEmpty()) else "${failed.title}: ${snapshot.rows[failed.ordinal].detail}")
            }
            return builder.build()
        }
    }
}
