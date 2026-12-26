package com.majordomo.messenger

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Wi-Fi networks nearby for the "WiFi" chat of the page, only while the chat is open on the screen.
 * Android allows 4 scans in 2 minutes, the signal of the connected network is read every second. Main thread only.
 */
@Suppress("DEPRECATION") // there is no other way to ask for a scan
@SuppressLint("MissingPermission") // see problem()
class Wifi(private val context: Context, private val send: (JSONObject) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var running = false
    private val scan = object : Runnable {
        override fun run() {
            if (!running) return
            val wait = lastScan + STEP - SystemClock.elapsedRealtime()
            if (lastScan > 0 && wait > 0) { main.postDelayed(this, wait); return }
            lastScan = SystemClock.elapsedRealtime()
            // a refusal is not an error: the results of the system's own scans are shown
            try { manager?.startScan() } catch (_: Exception) { }
            main.postDelayed(this, STEP)
        }
    }
    private val poll = object : Runnable {
        override fun run() {
            if (!running) return
            send(JSONObject().put("me", me()))
            main.postDelayed(this, POLL)
        }
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!running) return
            if (intent.action == WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) results() else start()
        }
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
        val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
        context.registerReceiver(receiver, filter)
        results()
        scan.run()
        poll.run()
    }

    fun stop() {
        if (!running) return
        running = false
        main.removeCallbacks(scan)
        main.removeCallbacks(poll)
        context.unregisterReceiver(receiver)
    }

    private fun results() {
        val list = try { manager?.scanResults } catch (_: SecurityException) { null } ?: return
        val now = SystemClock.elapsedRealtime()
        val networks = JSONArray()
        list.forEach { networks.put(network(it, now)) }
        send(JSONObject().put("list", networks).put("me", me()))
    }

    /** The connected network or null. */
    private fun me(): Any {
        val info = try { manager?.connectionInfo } catch (_: SecurityException) { null }
        val bssid = info?.bssid
        if (info == null || info.networkId == -1 || bssid == null || bssid == "02:00:00:00:00:00") return JSONObject.NULL
        return JSONObject().put("bssid", bssid).put("ssid", info.ssid?.removeSurrounding("\"") ?: "").put("level", info.rssi)
            .put("speed", info.linkSpeed).put("freq", info.frequency)
    }

    companion object {
        private const val STEP = 31_000L
        private const val POLL = 1_000L
        private var lastScan = 0L // the limit of Android is for the app, not for a chat

        /** Android gives the networks only with the exact location; the app itself does not ask where the phone is. */
        fun permissions() = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

        /** What prevents scanning; null - nothing. */
        fun problem(context: Context): String? {
            val manager = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (manager == null || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI)) return "unsupported"
            if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return "permission"
            if (!manager.isWifiEnabled && !manager.isScanAlwaysAvailable) return "off"
            if (!Ble.locationOn(context)) return "location"
            return null
        }

        /** freq, center: MHz; width: MHz; age: seconds. */
        fun network(r: ScanResult, now: Long): JSONObject = JSONObject().put("ssid", r.SSID ?: "").put("bssid", r.BSSID ?: "").put("level", r.level)
            .put("freq", r.frequency).put("center", if (r.centerFreq0 > 0) r.centerFreq0 else r.frequency)
            .put("width", when (r.channelWidth) {
                ScanResult.CHANNEL_WIDTH_40MHZ -> 40
                ScanResult.CHANNEL_WIDTH_80MHZ, ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ -> 80
                ScanResult.CHANNEL_WIDTH_160MHZ -> 160
                5 -> 320 // CHANNEL_WIDTH_320MHZ, Android 13
                else -> 20
            })
            .put("caps", r.capabilities ?: "").put("std", if (Build.VERSION.SDK_INT >= 30) r.wifiStandard else 0)
            .put("age", maxOf(0L, now - r.timestamp / 1000) / 1000)
    }
}
