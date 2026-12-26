package com.majordomo.messenger

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Bluetooth devices nearby for the "Bluetooth" chat of the page: raw advertisements, the page decodes them.
 * Listens only while the chat is open on the screen. All methods must be called on the main thread.
 */
class Ble(private val context: Context, private val send: (JSONObject) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val packets = LinkedHashMap<String, JSONObject>()
    private var scanning = false
    private var since = 0L
    private val flush = object : Runnable {
        override fun run() {
            if (!scanning) return
            if (packets.isNotEmpty()) {
                val list = JSONArray(packets.values)
                packets.clear()
                send(JSONObject().put("packets", list))
            }
            main.postDelayed(this, FLUSH)
        }
    }
    // Android silently refuses a scan started more than 5 times in 30 seconds: a short leave does not stop it
    private val halt = Runnable { stopNow() }

    private val callback = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) = add(result)
        override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach { add(it) }
        override fun onScanFailed(code: Int) {
            main.post {
                if (code == SCAN_FAILED_ALREADY_STARTED) return@post
                scanning = false
                BleLog.paused = false
                state("error")
            }
        }
    }

    @SuppressLint("MissingPermission") // see problem()
    fun start() {
        main.removeCallbacks(halt)
        val problem = problem()
        if (problem != null) { stopNow(); state(problem); return }
        // Android weakens a long scan, a new one hears everything again
        if (scanning && SystemClock.elapsedRealtime() - since > RENEW) stopNow()
        if (!scanning) {
            val adapter = adapter()
            try {
                adapter!!.bluetoothLeScanner.startScan(null, settings(adapter, ScanSettings.SCAN_MODE_LOW_LATENCY), callback)
            } catch (_: Exception) { state("error"); return }
            scanning = true
            BleLog.paused = true
            since = SystemClock.elapsedRealtime()
            packets.clear()
            main.postDelayed(flush, FLUSH)
        }
        state("ok")
    }

    fun stop() {
        main.removeCallbacks(halt)
        if (scanning) main.postDelayed(halt, GRACE)
    }

    @SuppressLint("MissingPermission")
    fun stopNow() {
        main.removeCallbacks(halt)
        main.removeCallbacks(flush)
        if (!scanning) return
        scanning = false
        try { adapter()?.bluetoothLeScanner?.stopScan(callback) } catch (_: Exception) { }
        BleLog.paused = false
    }

    private fun state(name: String) = send(JSONObject().put("state", name))

    private fun adapter() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    fun problem(): String? = problem(context)

    private fun add(result: ScanResult) {
        val packet = packet(result) ?: return
        main.post {
            if (!scanning) return@post
            // the same data again: only the signal is new
            packets[packet.getString("mac") + packet.optJSONObject("sd") + packet.optJSONObject("md")] = packet
        }
    }

    companion object {
        private const val FLUSH = 700L
        private const val GRACE = 5_000L
        private const val RENEW = 480_000L
        const val BASE_UUID = "-0000-1000-8000-00805f9b34fb"

        /** What prevents listening; null - nothing. */
        fun problem(context: Context): String? {
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return "unsupported"
            val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return "unsupported"
            if (permissions().any { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) return "permission"
            if (!adapter.isEnabled) return "off"
            if (Build.VERSION.SDK_INT < 31 && !locationOn(context)) return "location"
            return null
        }

        @Suppress("DEPRECATION")
        private fun locationOn(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= 28) (context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.isLocationEnabled == true
            else Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE, 0) != Settings.Secure.LOCATION_MODE_OFF

        fun settings(adapter: BluetoothAdapter?, mode: Int): ScanSettings {
            val settings = ScanSettings.Builder().setScanMode(mode)
            if (Build.VERSION.SDK_INT >= 26 && adapter?.isLeExtendedAdvertisingSupported == true) settings.setLegacy(false)
            return settings.build()
        }

        fun permissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

        fun packet(result: ScanResult): JSONObject? {
            val record = result.scanRecord ?: return null
            val service = JSONObject()
            record.serviceData?.forEach { (uuid, data) ->
                val id = uuid.toString().lowercase()
                service.put(if (id.startsWith("0000") && id.endsWith(BASE_UUID)) id.substring(4, 8) else id, hex(data))
            }
            val maker = JSONObject()
            record.manufacturerSpecificData?.let { for (i in 0 until it.size()) maker.put("%04x".format(it.keyAt(i)), hex(it.valueAt(i))) }
            return JSONObject().put("mac", result.device.address).put("rssi", result.rssi).put("name", record.deviceName ?: "")
                .put("sd", service).put("md", maker)
        }

        fun hex(data: ByteArray): String = data.joinToString("") { "%02x".format(it) }

        fun bytes(hex: String): ByteArray {
            require(hex.length % 2 == 0)
            return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }

        /** AES-CCM with a tag of 4 bytes, for encrypted sensors: Android has no such cipher of its own. "" - a wrong key. */
        fun decrypt(key: String, nonce: String, aad: String, data: String, tag: String): String = try {
            hex(decrypt(bytes(key), bytes(nonce), bytes(aad), bytes(data), bytes(tag)) ?: ByteArray(0))
        } catch (_: Exception) { "" }

        private fun decrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray, tag: ByteArray): ByteArray? {
            require(nonce.size in 7..13 && aad.size < 15 && data.size < 256 && tag.size == 4)
            val aes = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }
            val length = 15 - nonce.size
            fun counter(n: Int): ByteArray {
                val block = ByteArray(16)
                block[0] = (length - 1).toByte()
                nonce.copyInto(block, 1)
                block[15] = n.toByte()
                return aes.doFinal(block)
            }
            val plain = ByteArray(data.size)
            for (i in data.indices step 16) {
                val stream = counter(i / 16 + 1)
                for (j in i until minOf(i + 16, data.size)) plain[j] = (data[j].toInt() xor stream[j - i].toInt()).toByte()
            }
            var mac = ByteArray(16)
            mac[0] = ((if (aad.isNotEmpty()) 64 else 0) + 8 * ((tag.size - 2) / 2) + length - 1).toByte()
            nonce.copyInto(mac, 1)
            mac[15] = data.size.toByte()
            mac = aes.doFinal(mac)
            fun mix(block: ByteArray) {
                for (i in block.indices) mac[i] = (mac[i].toInt() xor block[i].toInt()).toByte()
                mac = aes.doFinal(mac)
            }
            if (aad.isNotEmpty()) mix(byteArrayOf(0, aad.size.toByte()) + aad)
            for (i in plain.indices step 16) mix(plain.copyOfRange(i, minOf(i + 16, plain.size)))
            val first = counter(0)
            return if (tag.indices.all { (mac[it].toInt() xor first[it].toInt()).toByte() == tag[it] }) plain else null
        }
    }
}
