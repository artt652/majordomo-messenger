package com.majordomo.messenger

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

private fun permitted(context: Context, name: String) = context.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

/** Position and satellites for the page, only while it asks: the "Location" chat or sharing a position. Main thread only. */
@SuppressLint("MissingPermission") // see problem()
class Geo(private val context: Context, private val send: (JSONObject) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private var running = false
    private var best: Location? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val old = best
            // a rough point of the network does not replace a fresh exact one
            if (old != null && location.accuracy > old.accuracy * 1.5f && location.elapsedRealtimeNanos - old.elapsedRealtimeNanos < 15_000_000_000L) return
            best = location
            send(JSONObject().put("fix", fix(location)))
        }
        @Deprecated("Deprecated in Java") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) { }
        override fun onProviderEnabled(provider: String) { }
        override fun onProviderDisabled(provider: String) { }
    }

    private val satellites: Any? = if (Build.VERSION.SDK_INT < 24) null else object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) = send(JSONObject().put("sats", sats(status)))
        override fun onFirstFix(ms: Int) = send(JSONObject().put("first", ms))
    }

    fun start() {
        val problem = problem(context)
        if (problem != null) {
            stop()
            send(JSONObject().put("state", problem))
            return
        }
        send(JSONObject().put("state", "ok"))
        if (running) return
        running = true
        best = null
        val manager = manager!!
        listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER).forEach {
            try { if (manager.allProviders.contains(it)) manager.requestLocationUpdates(it, 1000L, 0f, listener, Looper.getMainLooper()) } catch (_: Exception) { }
        }
        if (Build.VERSION.SDK_INT >= 24) try { manager.registerGnssStatusCallback(satellites as GnssStatus.Callback, main) } catch (_: Exception) { }
    }

    fun stop() {
        if (!running) return
        running = false
        try {
            manager?.removeUpdates(listener)
            if (Build.VERSION.SDK_INT >= 24) manager?.unregisterGnssStatusCallback(satellites as GnssStatus.Callback)
        } catch (_: Exception) { }
    }

    companion object {
        fun problem(context: Context): String? {
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (manager == null || manager.allProviders.none { it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER }) return "unsupported"
            if (!permitted(context, Manifest.permission.ACCESS_FINE_LOCATION)) return "permission"
            if (!Ble.locationOn(context)) return "location"
            return null
        }

        fun fix(l: Location): JSONObject {
            val json = JSONObject().put("lat", l.latitude).put("lon", l.longitude).put("at", l.time / 1000).put("provider", l.provider ?: "")
            if (l.hasAccuracy()) json.put("accuracy", Math.round(l.accuracy))
            if (l.hasAltitude()) json.put("alt", Math.round(l.altitude * 10) / 10.0)
            if (l.hasSpeed()) json.put("speed", Math.round(l.speed * 36) / 10.0) // km/h
            if (l.hasBearing()) json.put("bearing", Math.round(l.bearing))
            if (Build.VERSION.SDK_INT >= 26 && l.hasVerticalAccuracy()) json.put("alt_accuracy", Math.round(l.verticalAccuracyMeters))
            return json
        }

        @androidx.annotation.RequiresApi(24)
        fun sats(status: GnssStatus): JSONArray {
            val names = mapOf(GnssStatus.CONSTELLATION_GPS to "GPS", GnssStatus.CONSTELLATION_GLONASS to "GLONASS", GnssStatus.CONSTELLATION_BEIDOU to "BeiDou",
                GnssStatus.CONSTELLATION_GALILEO to "Galileo", GnssStatus.CONSTELLATION_QZSS to "QZSS", GnssStatus.CONSTELLATION_SBAS to "SBAS", 7 to "NavIC")
            val list = JSONArray()
            for (i in 0 until status.satelliteCount) list.put(JSONObject().put("system", names[status.getConstellationType(i)] ?: "").put("id", status.getSvid(i))
                .put("cn0", Math.round(status.getCn0DbHz(i) * 10) / 10.0).put("used", status.usedInFix(i)).put("elevation", Math.round(status.getElevationDegrees(i))).put("azimuth", Math.round(status.getAzimuthDegrees(i))))
            return list
        }
    }
}

/**
 * Marks the position of the user in MajorDoMo from time to time (optional, off by default): BackgroundSessionService keeps the app
 * alive, the point goes to "Messages" with the key of the page. Main thread only.
 */
@SuppressLint("StaticFieldLeak", "MissingPermission") // application context only; see Geo.problem()
object GeoMark {
    val PERIODS = listOf(5, 10, 15, 30, 60, 120)
    private const val WAIT = 40_000L
    private const val FRESH = 120_000L

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private val main = Handler(Looper.getMainLooper())
    private var active = false
    private var asking: LocationListener? = null
    private var awake: PowerManager.WakeLock? = null
    private var found: Location? = null
    private val tick = Runnable { mark() }
    private val limit = Runnable { answer() }
    var onChange: (() -> Unit)? = null

    fun init(from: Context) {
        if (::context.isInitialized) return
        context = from.applicationContext
        prefs = context.getSharedPreferences("geo", Context.MODE_PRIVATE)
    }

    val on: Boolean get() = prefs.getBoolean("on", false)
    val minutes: Int get() = prefs.getInt("minutes", 15)
    /** Satellites are used every time, not only when the network gives nothing. */
    val exact: Boolean get() = prefs.getBoolean("exact", false)
    val wanted: Boolean get() = on && Watch.url.isNotEmpty()

    fun configure(json: JSONObject) {
        prefs.edit().putBoolean("on", json.optBoolean("on")).putInt("minutes", json.optInt("minutes").takeIf { it in PERIODS } ?: 15).putBoolean("exact", json.optBoolean("exact")).apply()
        if (active) { cancel(); mark() }
    }

    fun turnOff() = prefs.edit().putBoolean("on", false).apply()

    /** always: Android gives the position also after a restart of the phone, when nobody has opened the app. */
    fun state(): JSONObject = JSONObject().put("on", on).put("minutes", minutes).put("exact", exact).put("periods", JSONArray(PERIODS))
        .put("always", Build.VERSION.SDK_INT < 29 || permitted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        .put("at", prefs.getLong("at", 0)).put("error", prefs.getString("error", ""))

    fun start() {
        if (active) return
        active = true
        // not at every start of the service: a restarted process goes on with the same schedule
        val passed = System.currentTimeMillis() / 1000 - prefs.getLong("tried", 0)
        if (passed !in 0 until minutes * 60L) mark() else plan(minutes * 60_000L - passed * 1000)
    }

    fun stop() {
        if (!active) return
        active = false
        cancel()
        alarms().cancel(alarm())
    }

    private fun cancel() {
        main.removeCallbacks(tick)
        main.removeCallbacks(limit)
        asking?.let { try { manager()?.removeUpdates(it) } catch (_: Exception) { } }
        asking = null
        if (awake?.isHeld == true) awake?.release()
    }

    private fun manager() = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private fun alarms() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private fun alarm(): PendingIntent = PendingIntent.getBroadcast(context, 1, Intent(context, GeoReceiver::class.java).setAction(GeoReceiver.ACTION_TICK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    // the handler does not run while the phone sleeps, the alarm wakes it
    private fun plan(delay: Long) {
        main.removeCallbacks(tick)
        main.postDelayed(tick, delay)
        alarms().setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delay, alarm())
    }

    /** Find the position and tell it to the server. */
    fun mark() {
        if (!active || asking != null) return
        prefs.edit().putLong("tried", System.currentTimeMillis() / 1000).apply()
        plan(minutes * 60_000L)
        val problem = Geo.problem(context)
        if (problem != null) { done(problem); return }
        val manager = manager()!!
        val lock = awake ?: (context.getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, context.packageName + ":Position")
            .apply { setReferenceCounted(false) }.also { awake = it }
        lock.acquire(WAIT + 30_000L)
        found = null
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) = take(location)
            @Deprecated("Deprecated in Java") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) { }
            override fun onProviderEnabled(provider: String) { }
            override fun onProviderDisabled(provider: String) { }
        }
        asking = listener
        // somebody has just asked for the position: nothing to do
        manager.allProviders.mapNotNull { try { manager.getLastKnownLocation(it) } catch (_: Exception) { null } }
            .filter { SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < FRESH * 1_000_000 && it.accuracy <= 50f }.minByOrNull { it.accuracy }?.let { found = it; answer(); return }
        val network = try { manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { false }
        val providers = if (exact || !network) listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER) else listOf(LocationManager.NETWORK_PROVIDER)
        providers.forEach { try { if (manager.allProviders.contains(it)) manager.requestLocationUpdates(it, 0L, 0f, listener, Looper.getMainLooper()) } catch (_: Exception) { } }
        main.postDelayed(limit, WAIT)
    }

    private fun take(location: Location) {
        if (asking == null) return
        if (found.let { it == null || location.accuracy <= it.accuracy }) found = location
        // the network answers once; satellites get better with time
        if (location.accuracy <= 25f || (!exact && location.provider == LocationManager.NETWORK_PROVIDER)) answer()
    }

    private fun answer() {
        main.removeCallbacks(limit)
        asking?.let { try { manager()?.removeUpdates(it) } catch (_: Exception) { } }
        asking = null
        val place = found
        if (place == null) { done("no_place"); return }
        val fields = fields(place)
        Report.init(context)
        Report.geo(fields)
        Watch.post(fields) { json -> done(if (json == null) "no_server" else if (json.optInt("ok") == 1) "" else json.optString("error", "no_access")) }
    }

    private fun fields(l: Location): Map<String, String> {
        val json = Geo.fix(l)
        val battery = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.let { it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / maxOf(1, it.getIntExtra(BatteryManager.EXTRA_SCALE, 100)) } ?: -1
        val fields = LinkedHashMap<String, String>()
        fields["mode"] = "geo_mark"
        json.keys().forEach { fields[it] = json.get(it).toString() }
        if (level >= 0) { fields["battery"] = level.toString(); fields["charging"] = if ((battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0) "1" else "0" }
        return fields
    }

    private fun done(error: String) {
        val edit = prefs.edit().putString("error", error)
        if (error.isEmpty()) edit.putLong("at", System.currentTimeMillis() / 1000)
        edit.apply()
        if (awake?.isHeld == true) awake?.release()
        onChange?.invoke()
    }
}

/** Time to mark the position; "stop" in the notification of the service. */
class GeoReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_TICK = "com.majordomo.messenger.action.GEO_TICK"
        const val ACTION_STOP = "com.majordomo.messenger.action.GEO_STOP"
    }

    override fun onReceive(context: Context, intent: Intent) {
        GeoMark.init(context)
        if (intent.action == ACTION_STOP) GeoMark.turnOff() else GeoMark.mark()
        BackgroundSessionService.update(context)
    }
}
