package com.majordomo.messenger

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Keeps the app alive while an update is loading and shows how far it is. Started by the buttons of the notification and of the settings. */
class UpdateService : Service() {
    companion object {
        const val ACTION_LOAD = "com.majordomo.messenger.action.UPDATE_LOAD"
        const val ACTION_STOP = "com.majordomo.messenger.action.UPDATE_STOP"
        private var running: UpdateService? = null

        fun intent(context: Context, action: String): Intent = Intent(context, UpdateService::class.java).setAction(action)

        /** The state of the update has changed. */
        fun refresh() {
            val service = running ?: return
            if (Update.state == Update.State.LOADING) Update.showProgress() else service.end()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Update.init(this)
        running = this
        try {
            // Android demands the notification from every start, even if there is nothing to do any more
            val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            androidx.core.app.ServiceCompat.startForeground(this, Update.NOTIFICATION_LOADING, Update.progress(), type)
        } catch (_: Exception) {
            // it is loaded without the service, as long as the app lives
        }
        if (intent?.action == ACTION_STOP) Update.stop() else if (intent?.action == ACTION_LOAD) Update.begin()
        if (Update.state != Update.State.LOADING) end()
        return START_NOT_STICKY
    }

    // Android 15 limits the time of such services
    override fun onTimeout(startId: Int, fgsType: Int) { Update.stop(); end() }

    private fun end() {
        running = null
        androidx.core.app.ServiceCompat.stopForeground(this, androidx.core.app.ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running === this) running = null
        super.onDestroy()
    }
}
