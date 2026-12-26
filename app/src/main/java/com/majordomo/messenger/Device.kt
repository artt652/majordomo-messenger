package com.majordomo.messenger

import android.Manifest
import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.UiModeManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.media.MediaCodecList
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * What this device is, for the "This device" chat: system, hardware, sensors. Only while the chat is on the screen; nothing that
 * identifies the owner (serial numbers, Android ID, accounts) is read. Main thread only, reading goes to its own thread.
 */
class Device(private val context: Context, private val send: (JSONObject) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private var worker: ExecutorService? = null
    private var sensing = false
    private val values = LinkedHashMap<Int, FloatArray>()
    private val sensors: List<Sensor> by lazy { manager?.getSensorList(Sensor.TYPE_ALL) ?: emptyList() }

    private val live = object : Runnable {
        override fun run() {
            work { JSONObject().put("live", live()) }
            main.postDelayed(this, LIVE)
        }
    }
    private val flush = object : Runnable {
        override fun run() {
            if (values.isNotEmpty()) {
                val json = JSONObject()
                values.forEach { (id, v) -> json.put(id.toString(), JSONArray().apply { v.forEach { put(if (it.isNaN() || it.isInfinite()) 0.0 else Math.round(it * 10000.0) / 10000.0) } }) }
                values.clear()
                send(JSONObject().put("values", json))
            }
            main.postDelayed(this, FLUSH)
        }
    }
    private val listeners = ArrayList<SensorEventListener>()

    fun start() {
        if (worker != null) return
        worker = Executors.newSingleThreadExecutor()
        work { JSONObject().put("info", info()) }
        main.post(live)
    }

    fun stop() {
        sense(false)
        main.removeCallbacks(live)
        worker?.shutdownNow()
        worker = null
    }

    private fun work(read: () -> JSONObject) {
        val mine = worker ?: return
        try {
            mine.execute {
                val json = try { read() } catch (_: Exception) { return@execute }
                main.post { if (worker === mine) send(json) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { }
    }

    /** Readings of all sensors, only while the page shows them. */
    fun sense(on: Boolean) {
        if (!on || worker == null) {
            sensing = false
            listeners.forEach { manager?.unregisterListener(it) }
            listeners.clear()
            values.clear()
            main.removeCallbacks(flush)
            return
        }
        send(JSONObject().put("sensors", list()))
        if (sensing) return
        sensing = true
        sensors.forEachIndexed { id, sensor ->
            if (sensor.reportingMode == Sensor.REPORTING_MODE_ONE_SHOT || locked(sensor)) return@forEachIndexed
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) { values[id] = event.values.clone() }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) { }
            }
            if (try { manager!!.registerListener(listener, sensor, RATE_US, main) } catch (_: Exception) { false }) listeners.add(listener)
        }
        main.postDelayed(flush, FLUSH)
    }

    /** After a permission has been given. */
    fun again() { if (sensing) { sense(false); sense(true) } }

    private fun granted(name: String) = context.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

    private fun locked(sensor: Sensor) = when (sensor.type) {
        Sensor.TYPE_STEP_COUNTER, Sensor.TYPE_STEP_DETECTOR -> Build.VERSION.SDK_INT >= 29 && !granted(Manifest.permission.ACTIVITY_RECOGNITION)
        Sensor.TYPE_HEART_RATE, Sensor.TYPE_HEART_BEAT -> true // needs access to health data, not asked for
        else -> false
    }

    private fun list(): JSONArray {
        val list = JSONArray()
        sensors.forEachIndexed { id, s ->
            list.put(JSONObject().put("id", id).put("type", s.type).put("kind", s.stringType ?: "").put("name", s.name ?: "").put("vendor", s.vendor ?: "")
                .put("max", number(s.maximumRange)).put("step", number(s.resolution)).put("power", number(s.power)).put("delay", s.minDelay)
                .put("wake", s.isWakeUpSensor).put("once", s.reportingMode == Sensor.REPORTING_MODE_ONE_SHOT).put("locked", locked(s)))
        }
        return list
    }

    private fun number(v: Float): Double = if (v.isNaN() || v.isInfinite()) 0.0 else v.toDouble()

    private fun read(path: String): String = try { File(path).readText().trim() } catch (_: Exception) { "" }

    private inline fun part(json: JSONObject, name: String, fill: JSONObject.() -> Unit) {
        // makers change Android in many ways: what fails is left out, the rest is shown
        val part = JSONObject()
        try { part.fill() } catch (_: Exception) { }
        if (part.length() > 0) json.put(name, part)
    }

    private fun live(): JSONObject {
        val json = JSONObject().put("up", SystemClock.elapsedRealtime() / 1000).put("awake", SystemClock.uptimeMillis() / 1000)
        part(json, "memory") {
            val info = ActivityManager.MemoryInfo()
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
            put("total", info.totalMem).put("free", info.availMem).put("low", info.lowMemory)
            val swap = Regex("(SwapTotal|SwapFree):\\s+(\\d+)").findAll(read("/proc/meminfo")).associate { it.groupValues[1] to it.groupValues[2].toLong() * 1024 }
            swap["SwapTotal"]?.takeIf { it > 0 }?.let { put("swap", it).put("swap_free", swap["SwapFree"] ?: 0) }
        }
        val clocks = JSONArray()
        for (n in 0 until Runtime.getRuntime().availableProcessors()) clocks.put(read("/sys/devices/system/cpu/cpu$n/cpufreq/scaling_cur_freq").toLongOrNull() ?: 0)
        json.put("clocks", clocks)
        part(json, "battery") {
            val b = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))!!
            val scale = maxOf(1, b.getIntExtra(BatteryManager.EXTRA_SCALE, 100))
            if (!b.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)) return@part
            put("level", b.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale).put("status", b.getIntExtra(BatteryManager.EXTRA_STATUS, 1))
            put("plugged", b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)).put("health", b.getIntExtra(BatteryManager.EXTRA_HEALTH, 1))
            put("temp", b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0).put("voltage", b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)).put("tech", b.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY) ?: "")
            if (Build.VERSION.SDK_INT >= 34) b.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, 0).takeIf { it > 0 }?.let { put("cycles", it) }
            val m = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            m.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).takeIf { it != Int.MIN_VALUE && it != 0 }?.let { put("current", it) }
            m.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER).takeIf { it > 0 }?.let { put("charge", it) }
        }
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        json.put("saver", power.isPowerSaveMode)
        if (Build.VERSION.SDK_INT >= 29) json.put("thermal", power.currentThermalStatus)
        val zones = JSONArray()
        (File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") } ?: emptyArray()).sortedBy { it.name.length * 1000 + (it.name.takeLast(2).filter(Char::isDigit).toIntOrNull() ?: 0) }.forEach {
            val t = read("${it.path}/temp").toDoubleOrNull() ?: return@forEach
            val c = if (t > 1000 || t < -1000) t / 1000 else t
            if (c in 1.0..150.0 && zones.length() < 40) zones.put(JSONArray().put(read("${it.path}/type")).put(Math.round(c * 10) / 10.0))
        }
        if (zones.length() > 0) json.put("zones", zones)
        return json
    }

    private fun setting(name: String) = Settings.Global.getInt(context.contentResolver, name, 0) == 1

    private fun version(name: String): String = try { context.packageManager.getPackageInfo(name, 0).versionName ?: "" } catch (_: Exception) { "" }

    private fun info(): JSONObject {
        val json = JSONObject()
        val pm = context.packageManager
        part(json, "os") {
            put("release", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT).put("patch", Build.VERSION.SECURITY_PATCH).put("build", Build.DISPLAY).put("built", Build.TIME / 1000)
            put("type", Build.TYPE + " / " + Build.TAGS).put("print", Build.FINGERPRINT).put("kernel", System.getProperty("os.version") ?: "").put("boot", Build.BOOTLOADER)
            try { put("radio", Build.getRadioVersion() ?: "") } catch (_: Exception) { }
            put("vm", (System.getProperty("java.vm.name") ?: "") + " " + (System.getProperty("java.vm.version") ?: ""))
            if (Build.VERSION.SDK_INT >= 26) android.webkit.WebView.getCurrentWebViewPackage()?.let { put("webview", it.versionName + " (" + it.packageName + ")") }
            put("play", version("com.google.android.gms"))
            put("dev", setting(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED)).put("adb", setting(Settings.Global.ADB_ENABLED))
            put("secure", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isDeviceSecure)
            put("crypt", (context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager).storageEncryptionStatus >= DevicePolicyManager.ENCRYPTION_STATUS_ACTIVE)
            put("root", Build.TAGS?.contains("test-keys") == true || (System.getenv("PATH") ?: "").split(':').plus(listOf("/system/bin", "/system/xbin", "/sbin", "/su/bin")).any { File(it, "su").exists() })
        }
        part(json, "app") {
            val p = pm.getPackageInfo(context.packageName, 0)
            put("version", p.versionName).put("installed", p.firstInstallTime / 1000).put("updated", p.lastUpdateTime / 1000).put("target", context.applicationInfo.targetSdkVersion)
            put("free", (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName))
        }
        part(json, "device") {
            put("maker", Build.MANUFACTURER).put("brand", Build.BRAND).put("model", Build.MODEL).put("code", Build.DEVICE).put("product", Build.PRODUCT).put("board", Build.BOARD).put("hardware", Build.HARDWARE)
            if (Build.VERSION.SDK_INT >= 31) put("soc", (Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL).replace(Build.UNKNOWN, "").trim())
            val mode = (context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).currentModeType
            put("kind", if (mode == Configuration.UI_MODE_TYPE_TELEVISION) "tv" else if (context.resources.configuration.smallestScreenWidthDp >= 600) "tablet" else "phone")
        }
        part(json, "cpu") {
            val text = read("/proc/cpuinfo")
            val cores = JSONArray()
            for (n in 0 until Runtime.getRuntime().availableProcessors()) {
                val own = Regex("processor\\s*:\\s*$n\\n([\\s\\S]*?)(?:\\n\\n|$)").find(text)?.groupValues?.get(1) ?: ""
                val field = { name: String -> Regex("$name\\s*:\\s*(\\S+)").find(own)?.groupValues?.get(1) ?: "" }
                val path = "/sys/devices/system/cpu/cpu$n/cpufreq"
                cores.put(JSONObject().put("maker", field("CPU implementer")).put("part", field("CPU part")).put("min", read("$path/cpuinfo_min_freq").toLongOrNull() ?: 0).put("max", read("$path/cpuinfo_max_freq").toLongOrNull() ?: 0))
            }
            put("cores", cores).put("abi", Build.SUPPORTED_ABIS.joinToString(", ")).put("name", Regex("(?:Hardware|model name)\\s*:\\s*(.+)").find(text)?.groupValues?.get(1) ?: "")
            put("features", Regex("(?:Features|flags)\\s*:\\s*(.+)").find(text)?.groupValues?.get(1) ?: "")
        }
        part(json, "graphics") {
            val gl = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).deviceConfigurationInfo.reqGlEsVersion
            put("gles", "${gl shr 16}.${gl and 0xffff}")
            pm.systemAvailableFeatures.firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION }?.let { put("vulkan", "${it.version shr 22}.${(it.version shr 12) and 0x3ff}") }
        }
        part(json, "display") {
            val d = (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)
            val m = android.util.DisplayMetrics()
            @Suppress("DEPRECATION") d.getRealMetrics(m)
            put("width", d.mode.physicalWidth).put("height", d.mode.physicalHeight).put("dpi", m.densityDpi).put("scale", m.density.toDouble()).put("xdpi", number(m.xdpi)).put("ydpi", number(m.ydpi))
            put("rate", Math.round(d.mode.refreshRate)).put("rates", JSONArray(d.supportedModes.map { Math.round(it.refreshRate) }.distinct().sorted()))
            if (Build.VERSION.SDK_INT >= 24) {
                val names = mapOf(1 to "Dolby Vision", 2 to "HDR10", 3 to "HLG", 4 to "HDR10+")
                @Suppress("DEPRECATION") put("hdr", (d.hdrCapabilities?.supportedHdrTypes ?: IntArray(0)).toList().mapNotNull { names[it] }.joinToString(", "))
            }
            if (Build.VERSION.SDK_INT >= 26) put("wide", d.isWideColorGamut)
        }
        val disks = JSONArray()
        (listOf(context.filesDir) + context.getExternalFilesDirs(null).filterNotNull().drop(1)).forEachIndexed { n, dir ->
            try { val s = StatFs(dir.path); disks.put(JSONObject().put("card", n > 0).put("total", s.totalBytes).put("free", s.availableBytes)) } catch (_: Exception) { }
        }
        json.put("disks", disks)
        val cameras = JSONArray()
        try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            cm.cameraIdList.forEach { id ->
                try {
                    val c = cm.getCameraCharacteristics(id)
                    val size = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                    cameras.put(JSONObject().put("side", when (c.get(CameraCharacteristics.LENS_FACING)) { CameraCharacteristics.LENS_FACING_FRONT -> "front"; CameraCharacteristics.LENS_FACING_BACK -> "back"; else -> "other" })
                        .put("width", size?.width ?: 0).put("height", size?.height ?: 0).put("flash", c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true)
                        .put("focal", JSONArray((c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: FloatArray(0)).map { Math.round(it * 100) / 100.0 }))
                        .put("aperture", JSONArray((c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES) ?: FloatArray(0)).map { Math.round(it * 100) / 100.0 }))
                        .put("ois", (c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)).any { it != 0 }))
                } catch (_: Exception) { }
            }
        } catch (_: Exception) { }
        json.put("cameras", cameras)
        // in hardware or not, by the decoders of the usual video formats
        val codecs = JSONObject()
        try {
            val names = mapOf("video/avc" to "H.264", "video/hevc" to "H.265", "video/x-vnd.on2.vp9" to "VP9", "video/av01" to "AV1", "video/dolby-vision" to "Dolby Vision")
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }.forEach { codec ->
                val hard = if (Build.VERSION.SDK_INT >= 29) codec.isHardwareAccelerated else !codec.name.startsWith("OMX.google.") && !codec.name.startsWith("c2.android.")
                codec.supportedTypes.forEach { t -> names[t.lowercase()]?.let { codecs.put(it, codecs.optBoolean(it) || hard) } }
            }
        } catch (_: Exception) { }
        json.put("codecs", codecs)
        val features = JSONObject()
        mapOf("nfc" to "android.hardware.nfc", "hce" to "android.hardware.nfc.hce", "ble" to "android.hardware.bluetooth_le", "finger" to "android.hardware.fingerprint", "face" to "android.hardware.biometrics.face",
            "ir" to "android.hardware.consumerir", "uwb" to "android.hardware.uwb", "esim" to "android.hardware.telephony.euicc", "telephony" to "android.hardware.telephony", "gps" to "android.hardware.location.gps",
            "rtt" to "android.hardware.wifi.rtt", "direct" to "android.hardware.wifi.direct", "otg" to "android.hardware.usb.host", "strongbox" to "android.hardware.strongbox_keystore").forEach { (key, name) -> features.put(key, pm.hasSystemFeature(name)) }
        json.put("features", features)
        return json
    }

    companion object {
        private const val LIVE = 2000L
        private const val FLUSH = 500L
        private const val RATE_US = 200_000
    }
}
