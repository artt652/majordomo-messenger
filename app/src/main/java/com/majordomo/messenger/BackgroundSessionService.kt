package com.majordomo.messenger

import android.annotation.SuppressLint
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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/** Keeps the app alive in the background: for the open page (Watch.session) or to watch the server without it (Watch.wanted). */
class BackgroundSessionService : Service() {
    companion object {
        private const val CHANNEL_ID = "majordomo_background_session"
        private const val NOTIFICATION_ID = 7302
        private var alive = false // started or being started

        /** Start or stop the service, or change what it does. */
        fun update(context: Context) {
            val intent = Intent(context, BackgroundSessionService::class.java)
            val needed = Watch.session || Watch.wanted
            if (!needed && !alive) return
            try {
                // a running service stops by itself: stopping one that has not shown its notification yet is a crash
                if (needed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
                alive = true
            } catch (_: Exception) {
                // The system may not let it start from the background.
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:MajordomoBackground")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            if (lock.isHeld) lock.release()
        }
        wakeLock = null
    }

    override fun onCreate() {
        super.onCreate()
        alive = true
        Watch.init(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, getString(R.string.background_channel), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.background_channel_note)
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
        Watch.onState = { (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification()) }
    }

    // also without an intent: the system starts the service again after it has killed the process
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIFICATION_ID, notification())
        if (Watch.session) acquireWakeLock() else releaseWakeLock()
        if (Watch.wanted) Watch.start() else Watch.stop()
        if (!Watch.session && !Watch.wanted) {
            if (!UnreadNotifications.live && !Watch.follows) UnreadNotifications.clear()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification())
        return START_STICKY
    }

    private fun notification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(getString(R.string.app_name))
        .setContentText(getString(when (Watch.state) {
            Watch.State.OFF -> R.string.background_session
            Watch.State.OK -> R.string.watch_ok
            Watch.State.NO_NETWORK -> R.string.watch_no_network
            Watch.State.NO_SERVER -> R.string.watch_no_server
            Watch.State.NO_ACCESS -> R.string.watch_no_access
        }))
        .setContentIntent(packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 2, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        })
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .build()

    override fun onDestroy() {
        alive = false
        Watch.onState = null
        Watch.stop()
        releaseWakeLock()
        super.onDestroy()
    }
}
