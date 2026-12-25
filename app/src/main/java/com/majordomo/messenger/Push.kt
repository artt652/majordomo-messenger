package com.majordomo.messenger

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Notifications after closing through Google (Firebase Cloud Messaging). The Firebase project belongs to the server of the user:
 * "Messages" gives its settings (mode=app_push). A push is only a signal, the messages are asked from the server.
 */
object Push {
    enum class State { OFF, CONNECTING, OK, NO_SERVICES, NO_CONFIG, NO_SERVER, NO_ACCESS, NO_GOOGLE }

    var state = State.OFF
        private set
    var onState: (() -> Unit)? = null
    private lateinit var context: Context
    private val main = Handler(Looper.getMainLooper())
    private var attempt = 0

    private fun prefs() = context.getSharedPreferences("push", Context.MODE_PRIVATE)

    /** Start of the process: Firebase must be ready before a push comes. */
    fun init(from: Context) {
        context = from.applicationContext
        if (Watch.mode != Watch.Mode.GOOGLE) return
        val config = prefs().getString("config", null) ?: return
        try { firebase(JSONObject(config)) } catch (_: Exception) { /* connects anew when the app is opened */ }
    }

    /** Connect or check the connection: when Google is chosen and when the app is opened. */
    fun connect() {
        if (Watch.mode != Watch.Mode.GOOGLE || state == State.CONNECTING) return
        if (Watch.url.isEmpty()) { report(State.OFF); return }
        if (GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context) != ConnectionResult.SUCCESS) { report(State.NO_SERVICES); return }
        report(State.CONNECTING)
        val now = ++attempt
        Watch.push(null) { json ->
            if (now != attempt) return@push
            val config = json?.optJSONObject("config")
            when {
                json == null -> report(State.NO_SERVER)
                json.optInt("ok") == 0 -> report(State.NO_ACCESS)
                config == null -> report(State.NO_CONFIG)
                else -> try {
                    firebase(config)
                    prefs().edit().putString("config", config.toString()).apply()
                    val messaging = FirebaseMessaging.getInstance()
                    messaging.isAutoInitEnabled = true // the token may change
                    // installation IDs, that replace tokens, are not delivered on some phones yet (firebase-android-sdk#8874)
                    @Suppress("DEPRECATION")
                    messaging.token.addOnCompleteListener { task ->
                        if (now != attempt) return@addOnCompleteListener
                        if (task.isSuccessful) register(task.result) else report(State.NO_GOOGLE)
                    }
                    main.postDelayed({ if (now == attempt && state == State.CONNECTING) report(State.NO_GOOGLE) }, 60_000)
                } catch (_: Exception) {
                    report(State.NO_GOOGLE)
                }
            }
        }
    }

    /** Tell the server where to send. */
    fun register(token: String) {
        if (Watch.mode != Watch.Mode.GOOGLE) return
        prefs().edit().putString("token", token).apply()
        Watch.push(mapOf("push_token" to token, "device" to "${Build.MANUFACTURER} ${Build.MODEL}")) { json ->
            if (Watch.mode != Watch.Mode.GOOGLE) return@push
            report(if (json == null) State.NO_SERVER else if (json.optInt("ok") == 1) State.OK else State.NO_CONFIG)
        }
    }

    /** Another way is chosen. */
    fun disconnect() {
        attempt++
        prefs().getString("token", null)?.let { Watch.push(mapOf("push_token" to it, "remove" to "1")) {} }
        prefs().edit().clear().apply()
        try {
            val messaging = FirebaseMessaging.getInstance()
            messaging.isAutoInitEnabled = false
            @Suppress("DEPRECATION")
            messaging.deleteToken()
        } catch (_: IllegalStateException) {
            // Firebase has not been started.
        }
        report(State.OFF)
    }

    private fun report(now: State) {
        state = now
        onState?.invoke()
    }

    @Throws(JSONException::class)
    private fun firebase(config: JSONObject) {
        val options = FirebaseOptions.Builder().setProjectId(config.getString("project_id")).setApplicationId(config.getString("app_id"))
            .setApiKey(config.getString("api_key")).setGcmSenderId(config.getString("sender_id")).build()
        val old = FirebaseApp.getApps(context).firstOrNull { it.name == FirebaseApp.DEFAULT_APP_NAME }
        if (old?.options == options) return
        old?.delete()
        FirebaseApp.initializeApp(context, options)
    }
}

class PushService : FirebaseMessagingService() {
    @Deprecated("Deprecated in Java") // see Push.connect()
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onNewToken(token: String) {
        Handler(Looper.getMainLooper()).post { Push.register(token) }
    }

    // Runs in a thread of its own; Google gives it about 20 seconds
    override fun onMessageReceived(message: RemoteMessage) {
        val ready = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { receive(message.data) { ready.countDown() } }
        ready.await(18, TimeUnit.SECONDS)
    }

    private fun receive(data: Map<String, String>, done: () -> Unit) {
        UnreadNotifications.init(this)
        if (Watch.mode != Watch.Mode.GOOGLE) return done()
        if (data["type"] == "test") { UnreadNotifications.simple(getString(R.string.push_test)); return done() }
        if (UnreadNotifications.live) return done()
        Watch.once { ok ->
            // the server is not available from here: at least that there is something
            if (!ok && data["new"] == "1" && Watch.state != Watch.State.NO_ACCESS) UnreadNotifications.simple(getString(R.string.new_message))
            done()
        }
    }
}

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Watch.init(this)
        Push.init(this)
    }
}
