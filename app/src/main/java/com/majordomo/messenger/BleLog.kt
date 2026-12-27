package com.majordomo.messenger

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/**
 * Bluetooth sensors in the background (optional, off by default): BackgroundSessionService listens to the sensors chosen
 * on the page and keeps their raw packets in a file; the page takes and decodes them when its chat is opened.
 * A line of the file: "time mac rssi uuid:hex,uuid:hex". Idle while the chat itself listens. Main thread only.
 */
@SuppressLint("StaticFieldLeak", "MissingPermission") // application context only; see Ble.problem()
object BleLog {
    const val MAX_SIZE = 8L * 1024 * 1024
    private const val CHUNK = 128 * 1024
    private const val SAME = 300_000L // the same data again: a sign that the sensor is still heard
    private const val RETRY = 60_000L

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private val main = Handler(Looper.getMainLooper())
    private val last = HashMap<String, Pair<String, Long>>()
    private var steps = emptyMap<String, Long>()
    private var uuids = emptyList<String>()
    private var active = false // the service wants it
    private var scanning = false
    private val again = Runnable { scan() }

    /** The chat is open and listens itself. */
    var paused = false
        set(value) {
            if (field == value) return
            field = value
            if (value) halt() else scan()
        }

    fun init(from: Context) {
        if (::context.isInitialized) return
        context = from.applicationContext
        prefs = context.getSharedPreferences("ble", Context.MODE_PRIVATE)
        Report.init(from)
        read()
    }

    val on: Boolean get() = prefs.getBoolean("on", false)
    val count: Int get() = steps.size
    private val chosen: Boolean get() = steps.isNotEmpty() && uuids.isNotEmpty()
    /** The packets go to the file. */
    val recording: Boolean get() = on && chosen
    /** The sensors are listened to: for the file or for Report. */
    val wanted: Boolean get() = (on || Report.listens) && chosen
    private val file: File get() = File(context.noBackupFilesDir, "ble.log")

    /** {on, sensors: {mac: seconds between records}, uuids: [service data to listen to]} */
    fun configure(json: JSONObject) {
        prefs.edit().putBoolean("on", json.optBoolean("on")).putString("sensors", (json.optJSONObject("sensors") ?: JSONObject()).toString())
            .putString("uuids", (json.optJSONArray("uuids") ?: JSONArray()).toString()).apply()
        read()
        if (active) { halt(); scan() }
    }

    fun turnOff() = prefs.edit().putBoolean("on", false).apply()

    private fun read() {
        try {
            val sensors = JSONObject(prefs.getString("sensors", null) ?: "{}")
            steps = sensors.keys().asSequence().associate { it.uppercase() to sensors.optLong(it) * 1000 }
            val list = JSONArray(prefs.getString("uuids", null) ?: "[]")
            uuids = (0 until list.length()).map { list.getString(it) }.filter { it.matches(Regex("[0-9a-f]{4}")) }
        } catch (_: Exception) { steps = emptyMap(); uuids = emptyList() }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { halt(); scan() }
    }

    fun start() {
        if (active) return
        active = true
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        filter.addAction(LocationManager.MODE_CHANGED_ACTION)
        context.registerReceiver(receiver, filter)
        scan()
    }

    fun stop() {
        if (!active) return
        active = false
        context.unregisterReceiver(receiver)
        halt()
        last.clear()
    }

    private fun adapter() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun scan() {
        main.removeCallbacks(again)
        if (!active || paused || scanning || !wanted || Ble.problem(context) != null) return
        // with the screen off Android gives results only to scans with filters; an address filter misses random addresses
        val filters = uuids.map { ScanFilter.Builder().setServiceData(ParcelUuid.fromString("0000$it" + Ble.BASE_UUID), ByteArray(0)).build() }
        try {
            adapter()!!.bluetoothLeScanner.startScan(filters, Ble.settings(adapter(), ScanSettings.SCAN_MODE_LOW_POWER), callback)
            scanning = true
        } catch (_: Exception) { main.postDelayed(again, RETRY) }
    }

    private fun halt() {
        main.removeCallbacks(again)
        if (!scanning) return
        scanning = false
        try { adapter()?.bluetoothLeScanner?.stopScan(callback) } catch (_: Exception) { }
    }

    private val callback = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) { main.post { add(result) } }
        override fun onBatchScanResults(results: MutableList<ScanResult>) { main.post { results.forEach { add(it) } } }
        override fun onScanFailed(code: Int) {
            main.post {
                scanning = false
                main.postDelayed(again, RETRY)
            }
        }
    }

    private fun add(result: ScanResult) {
        if (!scanning) return
        val mac = result.device.address
        val step = steps[mac] ?: return
        val data = Ble.packet(result)?.optJSONObject("sd") ?: return
        val parts = data.keys().asSequence().filter { it in uuids }.map { "$it:" + data.getString(it) }.toList()
        if (parts.isEmpty()) return
        val text = parts.joinToString(",")
        // packets of one sensor with different contents have different lengths
        val key = mac + parts.joinToString(",") { it.substring(0, 4) + it.length }
        val now = System.currentTimeMillis()
        last[key]?.let { (was, at) -> if (now >= at && now - at < (if (was == text) SAME else step)) return }
        last[key] = text to now
        if (on) write("${now / 1000} $mac ${result.rssi} $text\n")
        Report.packet(mac, parts.associate { it.substringBefore(':') to it.substringAfter(':') })
    }

    private fun write(line: String) {
        try {
            if (file.length() + line.length > MAX_SIZE) cut(file.length() / 2)
            file.appendText(line)
        } catch (_: Exception) { }
    }

    /** Drop the beginning up to the end of the line at [from]. */
    private fun cut(from: Long) {
        val rest = File(file.path + ".new")
        RandomAccessFile(file, "r").use { input ->
            if (from > 0) { input.seek(from - 1); while (true) { val b = input.read(); if (b < 0 || b == 10) break } }
            rest.outputStream().use { output ->
                val buffer = ByteArray(65536)
                while (true) { val n = input.read(buffer); if (n < 0) break; output.write(buffer, 0, n) }
            }
        }
        rest.renameTo(file)
    }

    /** Whole lines from [offset]: {text, next}; an empty text - the end. */
    fun part(offset: Long): JSONObject {
        var text = ""
        try {
            if (offset in 0 until file.length()) RandomAccessFile(file, "r").use {
                it.seek(offset)
                val bytes = ByteArray(minOf(CHUNK.toLong(), it.length() - offset).toInt())
                it.readFully(bytes)
                text = String(bytes, Charsets.US_ASCII).let { s -> s.substring(0, s.lastIndexOf('\n') + 1) }
            }
        } catch (_: Exception) { }
        return JSONObject().put("text", text).put("next", offset + text.length)
    }

    /** The page has everything up to [offset]. */
    fun done(offset: Long) {
        try { if (offset >= file.length()) file.delete() else if (offset > 0) cut(offset) } catch (_: Exception) { }
    }
}

/** "Stop" in the notification of the service. */
class BleStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        BleLog.init(context)
        BleLog.turnOff()
        BackgroundSessionService.update(context)
    }
}
