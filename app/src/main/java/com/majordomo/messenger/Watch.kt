package com.majordomo.messenger

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.webkit.CookieManager
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Notifications while the page is closed (optional): BackgroundSessionService asks the server for the unread chats itself.
 * The websocket of MajorDoMo tells about new messages at once, without it the server is polled.
 * While the page is open it does everything, and this one is idle.
 * With Google (Push) there is no service: the server is asked once when a push comes.
 */
@SuppressLint("StaticFieldLeak") // application context only
object Watch {
    enum class Mode { OFF, SERVICE, GOOGLE }
    enum class State { OFF, OK, NO_NETWORK, NO_SERVER, NO_ACCESS }

    const val POLL_WIFI = 60_000L
    const val POLL_MOBILE = 5 * 60_000L
    const val POLL_SOCKET = 10 * 60_000L
    private const val RETRY_SOCKET = 60_000L

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private val main = Handler(Looper.getMainLooper())
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .pingInterval(60, TimeUnit.SECONDS).followRedirects(false).build()
    }
    private var socket: WebSocket? = null
    private var socketOpen = false
    private var socketTried = 0L
    private var me = emptySet<String>()
    private var socketUrl = ""
    private var network = true
    private var metered = false
    private var active: Network? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var awake: PowerManager.WakeLock? = null // for the time of a request
    private var polling: PowerManager.WakeLock? = null // for frequent polling
    private var asking = false
    private var again = false
    private val tick = Runnable { check() }

    var running = false
        private set
    var state = State.OFF
        private set
    /** The page is open in the activity: the service keeps the phone awake for it, as before. */
    var session = false
    var onState: (() -> Unit)? = null

    fun init(from: Context) {
        if (::context.isInitialized) return
        context = from.applicationContext
        prefs = context.getSharedPreferences("watch", Context.MODE_PRIVATE)
        UnreadNotifications.init(context)
    }

    /** Who tells about new messages while the page is closed. */
    var mode: Mode
        get() = Mode.values().firstOrNull { it.name == prefs.getString("mode", null) }
            ?: if (prefs.getBoolean("enabled", false)) Mode.SERVICE else Mode.OFF // version 1.4.0
        set(value) { prefs.edit().putString("mode", value.name).apply() }
    val url: String get() = prefs.getString("url", "") ?: ""
    /** Notifications go on without the page. */
    val follows: Boolean get() = mode != Mode.OFF && url.isNotEmpty() && !UnreadNotifications.live
    /** The service must watch the server. */
    val wanted: Boolean get() = follows && mode == Mode.SERVICE
    /** Requests that have not been answered yet. */
    var requests = 0
        private set

    /** Address of "Messages" and how its page sends, told by the page itself. */
    fun remember(json: JSONObject) {
        val address = json.optString("url")
        if (!address.startsWith("http://") && !address.startsWith("https://")) return
        prefs.edit().putString("url", address).putString("from", json.optString("from")).putString("voice", json.optString("voice", "1")).apply()
    }

    fun start() {
        if (running) return
        running = true
        state = State.OK
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        readNetwork(manager)
        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()
            override fun onLost(network: Network) = changed()
            private fun changed() {
                // the active network is not always new at this very moment
                main.postDelayed({
                    if (!running) return@postDelayed
                    val was = Triple(network, metered, active)
                    readNetwork(manager)
                    if (was == Triple(network, metered, active) && socketOpen) return@postDelayed
                    closeSocket()
                    socketTried = 0
                    check()
                }, 300)
            }
        }.also {
            // the default network changes with a VPN too
            try {
                if (Build.VERSION.SDK_INT >= 24) manager.registerDefaultNetworkCallback(it)
                else manager.registerNetworkCallback(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), it)
            } catch (_: Exception) { }
        }
        check()
    }

    fun stop() {
        if (!running) return
        running = false
        state = State.OFF
        networkCallback?.let {
            try { (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) } catch (_: IllegalArgumentException) {}
        }
        networkCallback = null
        closeSocket()
        main.removeCallbacks(tick)
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(alarm())
        polling?.let { if (it.isHeld) it.release() }
    }

    private fun readNetwork(manager: ConnectivityManager) {
        // a local network without the internet is enough: the server may be there
        @Suppress("DEPRECATION")
        try { // Android 11 sometimes answers with a SecurityException
            network = manager.activeNetworkInfo?.isConnected == true || manager.allNetworks.isNotEmpty()
            metered = manager.isActiveNetworkMetered
            active = manager.activeNetwork
        } catch (_: Exception) { }
    }

    /** Ask the server now. */
    fun check() {
        if (!running) return
        if (!network) { report(State.NO_NETWORK); plan(); return }
        if (asking) { again = true; return }
        asking = true
        fetch { json ->
            asking = false
            if (!running) return@fetch
            if (json != null) {
                me = (json.optJSONArray("me") ?: JSONArray()).let { list -> (0 until list.length()).map { list.getString(it) }.toSet() }
                socketUrl = socketAddress(url, json.optInt("ws_port"), json.optString("ws_external"))
                connect()
            }
            if (again) { again = false; check() } else plan()
        }
    }

    private fun address(mode: String): String {
        val from = prefs.getString("from", "") ?: ""
        return Uri.parse(url).buildUpon().appendQueryParameter("ajax", "1").appendQueryParameter("mode", mode)
            .apply { if (from.isNotEmpty()) appendQueryParameter("from", from) }.build().toString()
    }

    // Unread chats of the server go to the notifications; null - there is no list
    private fun fetch(done: (JSONObject?) -> Unit) = request(address("app_unread"), null) { json ->
        val good = json?.optJSONArray("chats") != null
        if (follows) when {
            good -> { report(State.OK); UnreadNotifications.update(json.toString(), page = false) }
            json == null -> report(State.NO_SERVER)
            else -> { report(State.NO_ACCESS); UnreadNotifications.clear() }
        }
        done(if (good) json else null)
    }

    /** Ask the server once, without the service. */
    fun once(done: (Boolean) -> Unit = {}) {
        if (!follows) done(false) else if (running) { check(); done(true) } else fetch { done(it != null) }
    }

    /** Settings and devices of Google notifications on the server. */
    fun push(fields: Map<String, String>?, done: (JSONObject?) -> Unit) = request(address("app_push"), fields, done)

    /** A command to the server with the key of the page. */
    fun post(fields: Map<String, String>, done: (JSONObject?) -> Unit) = request(url, fields, done)

    /** For receivers: the process may be stopped after them, so they wait for the answers. */
    fun whenDone(limit: Long = 9_000L, done: () -> Unit) {
        if (requests == 0 || limit <= 0) done() else main.postDelayed({ whenDone(limit - 200, done) }, 200)
    }

    private fun report(now: State) {
        if (state == now) return
        state = now
        onState?.invoke()
    }

    // When to ask next. The handler does not run while the phone sleeps, so there is an alarm too:
    // it is not exact, but it wakes the phone. Frequent polling keeps the phone awake
    private fun plan() {
        if (!running) return
        val delay = if (socketOpen) POLL_SOCKET else if (metered || !network || state == State.NO_ACCESS) POLL_MOBILE else POLL_WIFI
        main.removeCallbacks(tick)
        main.postDelayed(tick, delay)
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
            .setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delay, alarm())
        val lock = polling ?: newLock("Polling").also { polling = it }
        if (delay == POLL_WIFI) { if (!lock.isHeld) @SuppressLint("WakelockTimeout") lock.acquire() } else if (lock.isHeld) lock.release()
    }

    private fun alarm(): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, WatchReceiver::class.java).setAction(WatchReceiver.ACTION_TICK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun newLock(name: String): PowerManager.WakeLock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, context.packageName + ":" + name).apply { setReferenceCounted(false) }

    private fun connect() {
        if (socket != null || socketUrl.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (socketTried > 0 && now - socketTried < RETRY_SOCKET) return
        socketTried = now
        val request = try { Request.Builder().url(socketUrl).build() } catch (_: IllegalArgumentException) { return }
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("{\"action\":\"Subscribe\",\"data\":{\"TYPE\":\"events\",\"EVENTS\":\"TERMINAL_MESSAGE\"}}")
                // a message could come between the request and the subscription
                main.post { if (socket === webSocket) { socketOpen = true; check() } }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!concerns(text, me)) return
                stayAwake()
                main.post { if (socket === webSocket) check() }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); lost(webSocket) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(webSocket)
            private fun lost(webSocket: WebSocket) {
                main.post {
                    if (socket !== webSocket) return@post
                    socket = null
                    if (!socketOpen) return@post
                    socketOpen = false
                    check() // connects again and polls until then
                }
            }
        })
    }

    private fun closeSocket() {
        socket?.cancel()
        socket = null
        socketOpen = false
    }

    /** Is the event about these terminal and user (the same rule as on the page). */
    fun concerns(text: String, me: Set<String>): Boolean = try {
        val message = JSONObject(text)
        val event = if (message.optString("action") == "events") nested(message, "data")?.optJSONObject("EVENT_DATA") else null
        if (event?.optString("NAME") != "TERMINAL_MESSAGE") false else {
            val value = nested(event, "VALUE")
            val to = value?.optJSONArray("TO")
            val names = if (to != null) (0 until to.length()).map { to.optString(it) } else listOf(value?.optString("TO") ?: "")
            value == null || (names + value.optString("FROM")).any { it.isNotEmpty() && it in me }
        }
    } catch (_: JSONException) { false }

    private fun nested(json: JSONObject, name: String): JSONObject? =
        json.optJSONObject(name) ?: try { JSONObject(json.optString(name)) } catch (_: JSONException) { null }

    private val localHost = Regex(
        "^(localhost|127\\.|10\\.|192\\.168\\.|172\\.(1[6-9]|2\\d|3[01])\\.|169\\.254\\.|\\[?::1]?$|\\[?f[cd]).*|.*\\.(local|lan|home|internal)$|^[^.]+$",
        RegexOption.IGNORE_CASE
    )

    /** The port of MajorDoMo in the local network, the address from the settings of "Messages" outside of it. */
    fun socketAddress(page: String, port: Int, external: String): String {
        val uri = Uri.parse(page)
        val scheme = if (uri.scheme == "https") "wss:" else "ws:"
        val host = uri.host ?: return ""
        if (port <= 0) return ""
        if (external.isNotEmpty() && !localHost.matches(host)) return if (external.startsWith("/")) scheme + "//" + uri.encodedAuthority + external else external
        return scheme + "//" + (if (':' in host && !host.startsWith("[")) "[$host]" else host) + ":" + port + "/majordomo"
    }

    /** Buttons of the notifications without the page; the same commands as tmAppCommand() has. */
    fun command(command: JSONObject, keys: List<String>): Boolean {
        if (!follows) return false
        val id = command.optString("id")
        val chat = command.optString("chat")
        val finish = { ok: Boolean -> UnreadNotifications.done(id, ok); once() }
        if (command.optString("action") == UnreadNotifications.ACTION_REPLY) {
            val fields = mapOf("mode" to "send_message", "chat" to chat, "message" to command.optString("text"), "voice" to (prefs.getString("voice", "1") ?: "1"))
            request(url, fields) { json ->
                if (json == null || json.optInt("sent") == 0) finish(false) else read(listOf(chat)) { finish(true) }
            }
        } else {
            read(if (chat.isEmpty()) keys else listOf(chat), finish)
        }
        return true
    }

    private fun read(keys: List<String>, then: (Boolean) -> Unit) {
        val key = keys.firstOrNull() ?: return then(true)
        request(url, mapOf("mode" to "mark_read", "chat" to key)) { json ->
            if (json == null || json.optInt("ok") == 0) then(false) else read(keys.drop(1), then)
        }
    }

    private fun stayAwake() {
        val lock = synchronized(this) { awake ?: newLock("Request").also { awake = it } }
        lock.acquire(40_000L)
    }

    // Cookies are common with the WebView: the key of the user is there. null - no answer or it is not JSON
    private fun request(address: String, fields: Map<String, String>?, done: (JSONObject?) -> Unit) {
        val builder = try { Request.Builder().url(address) } catch (_: IllegalArgumentException) { done(null); return }
        stayAwake()
        requests++
        CookieManager.getInstance().getCookie(url)?.let { builder.header("Cookie", it) }
        if (fields != null) {
            val from = prefs.getString("from", "") ?: ""
            val body: RequestBody = MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("from", from)
                .apply { fields.forEach { (name, value) -> addFormDataPart(name, value) } }.build()
            builder.post(body)
        }
        client.newCall(builder.build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { finish(null) }
            override fun onResponse(call: Call, response: Response) {
                val json = try {
                    response.use {
                        val cookies = it.headers("Set-Cookie")
                        cookies.forEach { cookie -> CookieManager.getInstance().setCookie(url, cookie) }
                        if (cookies.isNotEmpty()) CookieManager.getInstance().flush()
                        if (it.isSuccessful) JSONObject(it.body?.string() ?: "") else null
                    }
                } catch (_: IOException) { null } catch (_: JSONException) { null }
                finish(json)
            }
            private fun finish(json: JSONObject?) {
                main.post {
                    requests--
                    done(json)
                    if (requests == 0 && awake?.isHeld == true) awake?.release()
                }
            }
        })
    }
}

/** Alarm of the next request, start of the phone, update of the app. */
class WatchReceiver : BroadcastReceiver() {
    companion object { const val ACTION_TICK = "com.majordomo.messenger.action.WATCH_TICK" }

    override fun onReceive(context: Context, intent: Intent) {
        Watch.init(context)
        if (Watch.running) Watch.check() else BackgroundSessionService.update(context)
        // no service with Google: show what has come while the phone was off
        if (Watch.mode == Watch.Mode.GOOGLE) {
            val result = goAsync()
            Watch.once { result.finish() }
        }
    }
}
