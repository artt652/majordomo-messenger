package com.majordomo.messenger

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/** Keeps the app alive in the background: for the open page (Watch.session), to watch the server without it (Watch.wanted), for Bluetooth sensors (BleLog.wanted), to give readings (Report.wanted). */
class BackgroundSessionService : Service() {
    companion object {
        private const val CHANNEL_ID = "majordomo_background_session"
        private const val NOTIFICATION_ID = 7302
        private var alive = false // started or being started

        /** Start or stop the service, or change what it does. */
        fun update(context: Context) {
            val intent = Intent(context, BackgroundSessionService::class.java)
            Watch.init(context)
            BleLog.init(context)
            GeoMark.init(context)
            val needed = Watch.session || Watch.wanted || BleLog.wanted || GeoMark.wanted || Report.wanted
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

    private val hourly = android.os.Handler(android.os.Looper.getMainLooper())
    private val checkUpdate = object : Runnable {
        override fun run() { Update.checkSometimes(); hourly.postDelayed(this, 3_600_000) }
    }

    override fun onCreate() {
        super.onCreate()
        alive = true
        Update.init(this)
        hourly.postDelayed(checkUpdate, 60_000)
        Watch.init(this)
        BleLog.init(this)
        GeoMark.init(this)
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
        if (Build.VERSION.SDK_INT >= 29) {
            // the position in the background is given only to a service of this type; so are Bluetooth results in Android 10 and 11
            val location = (GeoMark.wanted || Report.located || (Build.VERSION.SDK_INT < 31 && BleLog.wanted)) && checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val base = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            try {
                startForeground(NOTIFICATION_ID, notification(), if (location) base or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else base)
            } catch (_: Exception) {
                // started from the background without the permission "always", or the permission has just been taken away
                try { startForeground(NOTIFICATION_ID, notification(), base) } catch (_: Exception) {
                    // Android 12 and later may not let a restarted process show the notification: the next opening of the app starts it
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        } else startForeground(NOTIFICATION_ID, notification())
        if (Watch.session) acquireWakeLock() else releaseWakeLock()
        if (Watch.wanted) Watch.start() else Watch.stop()
        if (BleLog.wanted) BleLog.start() else BleLog.stop()
        if (GeoMark.wanted) GeoMark.start() else GeoMark.stop()
        if (Report.wanted) Report.start() else Report.stop()
        if (!Watch.session && !Watch.wanted && !UnreadNotifications.live && !Watch.follows) UnreadNotifications.clear()
        if (!Watch.session && !Watch.wanted && !BleLog.wanted && !GeoMark.wanted && !Report.wanted) {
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
        .setContentText(listOfNotNull(when (Watch.state) {
            Watch.State.OFF -> if (Watch.session || !(BleLog.wanted || GeoMark.wanted || Report.wanted)) R.string.background_session else null
            Watch.State.OK -> R.string.watch_ok
            Watch.State.NO_NETWORK -> R.string.watch_no_network
            Watch.State.NO_SERVER -> R.string.watch_no_server
            Watch.State.NO_ACCESS -> R.string.watch_no_access
        }?.let { getString(it) }, if (BleLog.recording) getString(R.string.ble_recording, BleLog.count) else null,
            if (GeoMark.wanted) getString(R.string.geo_marking, GeoMark.minutes) else null,
            if (Report.wanted) getString(R.string.report_giving, Report.period) else null).joinToString(" · "))
        .apply {
            if (BleLog.recording) addAction(0, getString(R.string.ble_stop), PendingIntent.getBroadcast(this@BackgroundSessionService, 3,
                Intent(this@BackgroundSessionService, BleStopReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            if (GeoMark.wanted) addAction(0, getString(R.string.geo_stop), PendingIntent.getBroadcast(this@BackgroundSessionService, 4,
                Intent(this@BackgroundSessionService, GeoReceiver::class.java).setAction(GeoReceiver.ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            if (Report.wanted) addAction(0, getString(R.string.report_stop), PendingIntent.getBroadcast(this@BackgroundSessionService, 6,
                Intent(this@BackgroundSessionService, ReportReceiver::class.java).setAction(ReportReceiver.ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
        .setContentIntent(packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 2, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        })
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .build()

    override fun onDestroy() {
        hourly.removeCallbacks(checkUpdate)
        alive = false
        Watch.onState = null
        Watch.stop()
        BleLog.stop()
        GeoMark.stop()
        Report.stop()
        releaseWakeLock()
        super.onDestroy()
    }
}
