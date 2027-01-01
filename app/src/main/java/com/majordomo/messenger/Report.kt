package com.majordomo.messenger

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Calendar

/**
 * Readings of the tools (Bluetooth sensors, pinned Wi-Fi networks and network devices, mobile network, the phone itself) for MajorDoMo and an MQTT broker.
 * On the screen the page gives them, this one only publishes them to the broker. With the app closed (optional, off by default)
 * BackgroundSessionService keeps it working: it reads everything itself from time to time, states of Bluetooth sensors go at once.
 * What to give is chosen on the page. A row: {tool, k: key, n: title, e: unit, v: value, s: 1 - the same for all devices}. Main thread only.
 */
@SuppressLint("StaticFieldLeak", "MissingPermission") // application context only; permissions are checked before every reading
object Report {
    val PERIODS = listOf(5, 10, 15, 30, 60, 120)
    private const val READ = 8_000L // sensors, cells and a search for networks answer in this time
    private const val SOON = 1_500L // values of one packet go together
    private const val PREFIX = "majordomo_message"

    private lateinit var context: Context
    private val main = Handler(Looper.getMainLooper())
    private var config = JSONObject()
    private var active = false
    private var awake: PowerManager.WakeLock? = null
    private var device: Device? = null
    private var cell: Cell? = null
    private var wifi: Wifi? = null
    private var networks: JSONArray? = null // the last search
    private var checks = 0 // the number of the current check of network devices, 0 - none
    private var last = 0
    private val read = LinkedHashMap<String, Any>()
    private val heard = HashMap<String, Pair<Any, Long>>() // Bluetooth: key to the value and when
    private val stamps = HashMap<String, String>()
    private val soon = LinkedHashMap<String, JSONObject>()
    private val tick = Runnable { run() }
    private val finish = Runnable { gathered() }
    private val hurry = Runnable { val rows = soon.values.toList(); soon.clear(); deliver(rows) }
    var onChange: (() -> Unit)? = null

    /** The app is on the screen: the page gives the readings. */
    var foreground = false
        set(value) {
            if (field == value) return
            field = value
            if (value) cancel() else if (active) plan(minutes * 60_000L)
        }

    private val file: File get() = File(context.noBackupFilesDir, "report.json") // has the password of the broker and the keys of the sensors

    fun init(from: Context) {
        if (::context.isInitialized) return
        context = from.applicationContext
        config = try { JSONObject(file.readText()) } catch (_: Exception) { JSONObject() }
    }

    private fun save() { try { file.writeText(config.toString()) } catch (_: java.io.IOException) { } }

    private fun has(list: String, tool: String): Boolean = config.optJSONArray(list)?.let { a -> (0 until a.length()).any { a.optString(it) == tool } } == true
    private val broker: JSONObject get() = config.optJSONObject("broker") ?: JSONObject()
    private val minutes: Int get() = config.optInt("minutes").takeIf { it in PERIODS } ?: 15
    private fun toServer(tool: String) = has("server", tool) && Watch.url.isNotEmpty()
    private fun toBroker(tool: String) = has("mqtt", tool) && broker.optString("host").isNotEmpty()
    private fun works(tool: String) = config.optBoolean("on") && has("back", tool) && (toServer(tool) || toBroker(tool))

    val period: Int get() = minutes
    val listens: Boolean get() = works("bluetooth")
    val wanted: Boolean get() = listOf("bluetooth", "wifi", "net", "cell", "device").any { works(it) }
    /** Android gives the network and the cells in the background only to a service that uses the location. */
    val located: Boolean get() = works("wifi") || works("cell") || (Build.VERSION.SDK_INT < 31 && listens)

    /** From the page: {minutes, back, server, mqtt: [tools], names: {"tool/key": {n, e}}, device, sensors: {mac: key}, people: [{name, w}, with sex, born, height if the body composition is to be given],
     *  wifi: [{bssid, ssid}], net: {"192.168.1.0/24": [{id: MAC or IP, ip}]}, sure: [networks that the server knows as its own]} */
    fun configure(json: JSONObject) {
        listOf("minutes", "back", "server", "mqtt", "names", "device", "sensors", "people", "wifi", "net", "sure").forEach { if (json.has(it)) config.put(it, json.get(it)) }
        config.put("on", (config.optJSONArray("back")?.length() ?: 0) > 0).remove("stopped")
        save()
        if (active && !foreground) plan(minutes * 60_000L)
    }

    /** {host, port, tls, user, pass, prefix, name, retain}; without pass the old one stays, but only for the same broker and user. */
    fun setBroker(json: JSONObject) {
        val old = broker
        val new = JSONObject().put("host", json.optString("host").trim()).put("port", json.optInt("port").takeIf { it in 1..65535 } ?: if (json.optBoolean("tls")) 8883 else 1883)
            .put("tls", json.optBoolean("tls")).put("user", json.optString("user").trim()).put("retain", json.optBoolean("retain"))
            .put("prefix", clean(json.optString("prefix")).trim('/').ifEmpty { PREFIX }).put("name", clean(json.optString("name")).replace('/', '_').ifEmpty { model() })
        val pass = json.optString("pass")
        val same = listOf("host", "port", "user", "tls").all { old.opt(it) == new.opt(it) }
        new.put("pass", pass.ifEmpty { if (same) old.optString("pass") else "" })
        config.put("broker", new)
        save()
    }

    fun turnOff() {
        config.put("on", false).put("stopped", true)
        save()
    }

    /** For the page; the password stays here. */
    fun state(): JSONObject {
        val b = broker
        val shown = JSONObject().put("host", b.optString("host")).put("port", b.optInt("port", 1883)).put("tls", b.optBoolean("tls")).put("user", b.optString("user")).put("retain", b.optBoolean("retain", true))
            .put("prefix", b.optString("prefix", PREFIX)).put("name", b.optString("name", model())).put("has_pass", b.optString("pass").isNotEmpty())
        return JSONObject().put("broker", shown).put("minutes", minutes).put("periods", JSONArray(PERIODS)).put("stopped", config.optBoolean("stopped")).put("pins", 1).put("body", 1)
            .put("server", part("server_state")).put("mqtt", part("mqtt_state"))
    }

    private fun to(b: JSONObject, more: String) = Mqtt.Broker(b.getString("host"), b.getInt("port"), b.optBoolean("tls"), b.optString("user"), b.optString("pass"), "mm_" + config.optString("device", "app").ifEmpty { "app" } + more)

    /** The same broker for the "MQTT" chat. A client of its own name: the broker drops the one before with the same name. */
    fun mqttBroker(name: String): Mqtt.Broker? = broker.takeIf { it.optString("host").isNotEmpty() }?.let { to(it, "_" + name + (System.nanoTime() / 1000 % 100000)) }

    private fun part(name: String) = config.optJSONObject(name) ?: JSONObject()

    private fun model() = clean(Build.MODEL ?: "").replace('/', '_').lowercase().ifEmpty { "phone" }
    // signs that mean something in topics
    private fun clean(s: String) = s.trim().replace(Regex("[+#$\\u0000-\\u001F\\s]+"), "_")

    fun start() {
        if (active) return
        active = true
        // not at every start of the service: a restarted process goes on with the same schedule
        val passed = System.currentTimeMillis() / 1000 - config.optLong("tried")
        if (!foreground) plan(if (passed in 0 until minutes * 60L) minutes * 60_000L - passed * 1000 else 3_000L)
    }

    fun stop() {
        if (!active) return
        active = false
        cancel()
        heard.clear()
    }

    private fun cancel() {
        main.removeCallbacks(tick)
        main.removeCallbacks(finish)
        main.removeCallbacks(hurry)
        soon.clear()
        quiet()
        checks = 0
        alarms().cancel(alarm())
        if (awake?.isHeld == true) awake?.release()
    }

    private fun quiet() {
        device?.stop()
        device = null
        cell?.stop()
        cell = null
        wifi?.stop()
        wifi = null
    }

    private fun alarms() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private fun alarm(): PendingIntent = PendingIntent.getBroadcast(context, 5, Intent(context, ReportReceiver::class.java).setAction(ReportReceiver.ACTION_TICK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    // the handler does not run while the phone sleeps, the alarm wakes it
    private fun plan(delay: Long) {
        main.removeCallbacks(tick)
        main.postDelayed(tick, delay)
        alarms().setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delay, alarm())
    }

    /** Read everything and give it. */
    fun run() {
        if (!active || foreground || device != null || cell != null || wifi != null || checks != 0) return
        config.put("tried", System.currentTimeMillis() / 1000)
        save()
        plan(minutes * 60_000L)
        val lock = awake ?: (context.getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, context.packageName + ":Report")
            .apply { setReferenceCounted(false) }.also { awake = it }
        lock.acquire(READ + if (works("net")) 40_000L else 20_000L)
        read.clear()
        if (works("device")) device = Device(context) { deviceValues(it, read) }.also {
            it.start()
            if (known().any { key -> key.startsWith("device/me/s") }) it.sense(true)
        }
        if (works("cell") && Cell.problem(context) == null) cell = Cell(context) { cellValues(it, read) }.also { it.start() }
        networks = null
        if (works("wifi") && pins().isNotEmpty()) {
            connected()
            if (Wifi.problem(context) == null) wifi = Wifi(context) { json -> json.optJSONArray("list")?.let { networks = it } }.also { it.start() }
        }
        if (works("net")) devices()
        main.postDelayed(finish, READ)
    }

    private fun known(): List<String> = config.optJSONObject("names")?.keys()?.asSequence()?.toList() ?: emptyList()

    private fun pins(): Map<String, String> = config.optJSONArray("wifi")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) }.associate { it.optString("bssid") to it.optString("ssid") } } ?: emptyMap()

    /** Pinned networks in the results of a search. Android may refresh only a part of them or nothing: then what is not heard is unknown. */
    internal fun wifiValues(list: JSONArray, to: MutableMap<String, Any>) {
        val heard = (0 until list.length()).map { list.getJSONObject(it) }.filter { it.optLong("age") <= 30 }.associate { it.optString("bssid") to it.optInt("level") }
        val whole = heard.isNotEmpty() && heard.size * 2 >= list.length()
        pins().keys.forEach { bssid ->
            heard[bssid]?.let { to["wifi/$bssid/level"] = it }
            if (whole || bssid in heard) to["wifi/$bssid/presence"] = if (bssid in heard) 1 else 0
        }
    }

    @Suppress("DEPRECATION")
    private fun connected() {
        val pins = pins()
        val info = try { (context.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo } catch (_: Exception) { null } ?: return
        if (info.linkSpeed <= 0 || info.rssi <= -127) { // not connected
            pins.keys.forEach { read["wifi/$it/connected"] = 0 }
            return
        }
        // hidden by Android without the location
        val bssid = info.bssid?.takeIf { it != "02:00:00:00:00:00" } ?: return
        val ssid = info.ssid?.removeSurrounding("\"")?.takeIf { it != "<unknown ssid>" } ?: ""
        pins.keys.forEach { read["wifi/$it/connected"] = if (it == bssid) 1 else 0 }
        // the network may have several points of access
        if (bssid !in pins && (ssid.isEmpty() || ssid !in pins.values)) return
        read["wifi/me/level"] = info.rssi
        read["wifi/me/speed"] = info.linkSpeed
        if (ssid.isNotEmpty()) read["wifi/me/ssid"] = ssid
        read["wifi/me/bssid"] = bssid
    }

    /** Pinned devices of the network where the phone is. Android hides MAC addresses, the server tells them if it is in the same network. */
    private fun devices() {
        val net = Net(context) { }
        val lan = try { net.lan() } catch (_: Exception) { null } ?: return
        val name = lan.json().getString("net")
        val pinned = config.optJSONObject("net")?.optJSONArray(name)?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } } ?: return
        val own = lan.ip.hostAddress ?: return
        val sure = config.optJSONArray("sure")?.let { a -> (0 until a.length()).any { a.optString(it) == name } } == true
        checks = ++last
        val check = last
        val go = { macs: Map<String, String> ->
            if (check == checks) {
                val where = addresses(pinned.associate { it.getString("id") to it.optString("ip") }, macs)
                net.present(lan, where.values.flatten().toSet()) { here -> if (check == checks) {
                    checks = 0
                    if (here != null) deliver(pinned.map { p ->
                        val at = where[p.getString("id")]?.firstOrNull { it in here }
                        if (at != null) p.put("ip", at)
                        row("net/${p.getString("id")}/connected", if (at != null) 1 else 0)
                    })
                } }
            }
        }
        if (Watch.url.isEmpty()) { go(emptyMap()); return }
        // in a large network the server is not made to look through all of it
        val ask = if (lan.count <= 256) lan.hosts() else (pinned.map { it.optString("ip") } + own).filter { it.isNotEmpty() }
        Watch.post(mapOf("mode" to "net_arp", "ips" to ask.joinToString(","))) { json ->
            val list = json?.optJSONObject("list")
            when {
                list != null && json.optString("you") == own -> go(list.keys().asSequence().associateWith { list.getString(it) })
                // the server used to see the phone here: now it is in another network with the same addresses
                sure -> if (check == checks) checks = 0
                else -> go(emptyMap())
            }
        }
    }

    /** Where to look for the devices. [macs] - IP to MAC, may have old addresses too. An address that belongs to another device now is not theirs. */
    internal fun addresses(pinned: Map<String, String>, macs: Map<String, String>): Map<String, List<String>> = pinned.mapValues { (id, ip) ->
        if (':' !in id) listOf(id)
        else macs.filterValues { it == id }.keys.toList().ifEmpty { listOfNotNull(ip.takeIf { it.isNotEmpty() && it !in macs }) }
    }

    private var types = emptyMap<Int, Int>()

    /** The same keys as the page has. */
    internal fun deviceValues(json: JSONObject, to: MutableMap<String, Any>) {
        json.optJSONArray("sensors")?.let { list ->
            // a twin that also wakes the phone is not needed
            val all = (0 until list.length()).map { list.getJSONObject(it) }
            types = all.filter { s -> !s.optBoolean("once") && (!s.optBoolean("wake") || all.none { it !== s && !it.optBoolean("wake") && it.optInt("type") == s.optInt("type") }) }.associate { it.getInt("id") to it.getInt("type") }
        }
        json.optJSONObject("values")?.let { values -> values.keys().forEach { id -> types[id.toInt()]?.let { type -> to["device/me/s$type"] = values.getJSONArray(id).optDouble(0) } } }
        val live = json.optJSONObject("live") ?: return
        live.optJSONObject("battery")?.let { b ->
            to["device/me/battery"] = b.optInt("level")
            to["device/me/charging"] = if (b.optInt("plugged") != 0) 1 else 0
            to["device/me/temperature"] = b.optDouble("temp")
            b.optDouble("voltage", 0.0).takeIf { it > 0 }?.let { to["device/me/voltage"] = if (it > 1000) it / 1000 else it }
            Math.abs(b.optDouble("current", 0.0)).takeIf { it > 0 }?.let { to["device/me/current"] = Math.round(if (it >= 10000) it / 1000 else it) }
        }
        live.optJSONObject("memory")?.let { m -> if (m.optDouble("total", 0.0) > 0) to["device/me/memory"] = Math.round(m.optDouble("free") / m.optDouble("total") * 100) }
        live.optJSONArray("zones")?.let { z -> (0 until z.length()).map { z.getJSONArray(it).getDouble(1) }.maxOrNull()?.let { to["device/me/hottest"] = it } }
    }

    internal fun cellValues(json: JSONObject, to: MutableMap<String, Any>) {
        val all = json.optJSONArray("cells")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } } ?: return
        val sims = json.optJSONArray("sims")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } } ?: listOf(JSONObject().put("net", json.optJSONObject("net") ?: JSONObject()))
        sims.forEach { sim ->
            val slot = if (sim.has("slot")) sim.getInt("slot") else null
            val net = sim.optJSONObject("net") ?: JSONObject()
            val cells = all.filter { slot == null || !it.has("slot") || it.getInt("slot") == slot }
            val served = cells.filter { it.optBoolean("reg") }
            val best = served.firstOrNull { it.optString("mcc") + it.optString("mnc") == net.optString("code") } ?: served.firstOrNull() ?: return@forEach
            val key = "cell/sim" + (if (slot == null) "" else (slot + 1).toString())
            mapOf("dbm" to "level", "sinr" to "sinr", "rsrq" to "rsrq").forEach { (name, k) -> if (best.has(name)) to["$key/$k"] = best.getDouble(name) }
            if (best.has("cid")) to["$key/cell"] = best.get("cid").toString()
            val type = best.optString("type")
            val five = type != "NR" && cells.any { it.optString("type") == "NR" && (it.optBoolean("reg") || it.optBoolean("second")) }
            to["$key/net"] = listOf(net.optString("operator").ifEmpty { best.optString("name") }, (GENERATIONS[type] ?: "") + if (five) " + 5G" else "").filter { it.isNotEmpty() }.joinToString(" · ")
        }
    }

    private val GENERATIONS = mapOf("GSM" to "2G", "WCDMA" to "3G", "TDSCDMA" to "3G", "LTE" to "4G", "NR" to "5G")

    private fun gathered() {
        quiet()
        networks?.let { wifiValues(it, read) }
        val names = known().toSet()
        val fresh = SystemClock.elapsedRealtime() - minutes * 60_000L - 600_000L
        // sensors that the page has never shown have no name there
        val rows = read.filter { !it.key.startsWith("device/me/s") || it.key in names }.map { (k, v) -> row(k, v) } +
            heard.filter { it.value.second > fresh }.map { (k, v) -> row(k, v.first) }
        deliver(rows)
    }

    private fun row(key: String, v: Any): JSONObject {
        val tool = key.substringBefore('/')
        val name = config.optJSONObject("names")?.optJSONObject(key)
        return JSONObject().put("tool", tool).put("k", key.substringAfter('/')).put("n", name?.optString("n") ?: "").put("e", name?.optString("e") ?: "").put("v", if (v is Double) round(v) else v)
            .put("s", if (tool == "bluetooth" || tool == "net") 1 else 0)
    }

    private fun round(v: Double): Any = if (v.isNaN() || v.isInfinite()) 0 else BigDecimal(v).setScale(3, RoundingMode.HALF_UP).toDouble().let { if (it % 1 == 0.0) it.toLong() else it }

    /** A packet heard by BleLog. */
    fun packet(mac: String, data: Map<String, String>) {
        if (!active || foreground || !listens) return
        val keys = config.optJSONObject("sensors") ?: return
        if (!keys.has(mac)) return
        val reading = BleDecoder.decode(mac, data, keys.optString(mac)) ?: return
        val now = SystemClock.elapsedRealtime()
        // scales repeat the last weighing for a long time
        val scale = reading.stamp != null
        if (scale && stamps.put(mac, reading.stamp!! + reading.values.size) == reading.stamp + reading.values.size) return
        reading.values.forEach { (k, v) ->
            val key = "bluetooth/$mac/$k"
            val value: Any = if (k.substringBefore('#') in BleDecoder.STATES) (if (v != 0.0) 1 else 0) else v
            val old = heard[key]?.first
            if (scale) quick(row(key, value))
            else {
                heard[key] = value to now
                if (value is Int && value != old || k.startsWith("weight") && value != old) quick(row(key, value))
            }
            if (k.startsWith("weight") && (scale || value != old)) {
                val kg = if (k == "weight_lb") v * 0.45359237 else v
                person(kg)?.let { who ->
                    val name = who.optString("name")
                    quick(row("bluetooth/$mac/weight/$name", kg))
                    body(who, kg, reading.values["impedance"]).forEach { (kind, b) -> quick(row("bluetooth/$mac/$kind/$name", b)) }
                }
            }
        }
    }

    private fun quick(row: JSONObject) {
        soon[row.getString("k")] = row
        main.removeCallbacks(hurry)
        main.postDelayed(hurry, SOON)
    }

    /** Whose weight it is, by the rule of the page: the closest last weight, 8% at most. */
    private fun person(kg: Double): JSONObject? {
        val list = config.optJSONArray("people") ?: return null
        val people = (0 until list.length()).map { list.getJSONObject(it) }
        val found = people.filter { it.optDouble("w", 0.0) > 0 && Math.abs(it.getDouble("w") - kg) / it.getDouble("w") <= 0.08 }.minByOrNull { Math.abs(it.getDouble("w") - kg) / it.getDouble("w") }
            ?: people.firstOrNull { it.optDouble("w", 0.0) <= 0 } ?: return null
        found.put("w", kg)
        return found.takeIf { it.optString("name").isNotEmpty() }
    }

    /** The page tells sex, year and height only if its owner lets the body composition out. */
    internal fun body(who: JSONObject, kg: Double, ohm: Double?): Map<String, Double> {
        if (!who.has("born") || !who.has("height")) return emptyMap()
        val body = Body.of(who.optString("sex") == "m", Calendar.getInstance().get(Calendar.YEAR) - who.optInt("born"), who.optInt("height"), kg, ohm)
        return (if (body.isNotEmpty() && ohm != null && ohm > 0) body + ("impedance" to ohm) else body).mapValues { (k, v) -> Body.round(k, v) }
    }

    private fun deliver(rows: List<JSONObject>) {
        val server = rows.filter { toServer(it.getString("tool")) }
        if (server.isNotEmpty()) Watch.post(mapOf("mode" to "tool_values", "device" to config.optString("device"), "model" to (Build.MODEL ?: ""), "rows" to JSONArray(server).toString())) { json ->
            note("server_state", if (json == null) "no_server" else if (json.optInt("ok") == 1) "" else json.optString("error", "no_access"))
        }
        publish(rows.filter { toBroker(it.getString("tool")) })
    }

    /** To the broker, from the page too; no rows and [check] - only try to connect. */
    fun publish(rows: List<JSONObject>, check: Boolean = false, done: (String) -> Unit = {}) {
        val b = broker
        if (rows.isEmpty() && !check) return
        if (b.optString("host").isEmpty()) { done("no_broker"); return }
        // the phone may fall asleep before the answer
        val lock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, context.packageName + ":Mqtt").apply { setReferenceCounted(false) }
        lock.acquire(40_000L)
        val to = to(b, "")
        Mqtt.send(to, rows.map { topic(b, it) to it.get("v").toString() }, b.optBoolean("retain")) { error ->
            main.post {
                if (lock.isHeld) lock.release()
                note("mqtt_state", error)
                done(error)
            }
        }
    }

    /** prefix/phone/tool/what, for common sensors prefix/tool/address/what. */
    internal fun topic(b: JSONObject, row: JSONObject): String {
        val key = clean(row.getString("k").replace(":", ""))
        val tool = row.getString("tool")
        return b.getString("prefix") + "/" + if (row.optInt("s") == 1) "$tool/$key" else b.getString("name") + "/" + tool + "/" + key.removePrefix("me/")
    }

    /** A mark of the position made by GeoMark. */
    fun geo(fields: Map<String, String>) {
        if (!toBroker("geo")) return
        val rows = ArrayList<JSONObject>()
        val add = { k: String, v: String? -> if (!v.isNullOrEmpty()) rows.add(JSONObject().put("tool", "geo").put("k", k).put("v", v)) }
        add("place", fields["lat"] + "," + fields["lon"])
        listOf("accuracy", "speed", "battery", "charging").forEach { add(it, fields[it]) }
        publish(rows)
    }

    private fun note(name: String, error: String) {
        val state = JSONObject().put("at", if (error.isEmpty()) System.currentTimeMillis() / 1000 else part(name).optLong("at")).put("error", error)
        try { config.put(name, state) } catch (_: JSONException) { }
        save()
        onChange?.invoke()
    }
}

/** Time to read; "stop" in the notification of the service. */
class ReportReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_TICK = "com.majordomo.messenger.action.REPORT_TICK"
        const val ACTION_STOP = "com.majordomo.messenger.action.REPORT_STOP"
    }

    override fun onReceive(context: Context, intent: Intent) {
        Watch.init(context)
        Report.init(context)
        if (intent.action == ACTION_STOP) Report.turnOff() else Report.run()
        BackgroundSessionService.update(context)
    }
}
