package com.majordomo.messenger

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoTdscdma
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrength
import android.telephony.CellSignalStrengthNr
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.TimeZone
import kotlin.concurrent.thread

/**
 * The "Mobile network" chat of the page: cells and their signals, position and time by the network, towers.
 * Works only while the chat is open on the screen. Main thread only.
 */
@SuppressLint("MissingPermission") // see problem()
class Cell(private val context: Context, private val send: (JSONObject) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val phone = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private var running = false
    private var cancel: CancellationSignal? = null
    private val poll = object : Runnable {
        override fun run() {
            if (!running) return
            try { ask() } catch (_: Exception) { }
            main.postDelayed(this, POLL)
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
        poll.run()
    }

    fun stop() {
        running = false
        main.removeCallbacks(poll)
        cancel?.cancel()
        cancel = null
    }

    /** A SIM card in use: the number of its slot and the phone that speaks for it. */
    private class Sim(val slot: Int, val id: Int, val phone: TelephonyManager)
    private val answers = HashMap<Int, List<CellInfo>>()

    // Before Android 10 the cards are not known without the permission for calls: the cells of both come together
    private fun sims(): List<Sim> {
        val phone = phone ?: return emptyList()
        if (Build.VERSION.SDK_INT < 29) return emptyList()
        return try {
            @Suppress("DEPRECATION")
            val slots = if (Build.VERSION.SDK_INT >= 30) phone.supportedModemCount else phone.phoneCount
            (0 until slots).mapNotNull { slot ->
                val id = card(context, slot)
                if (id >= 0 && id != Int.MAX_VALUE) Sim(slot, id, phone.createForSubscriptionId(id)) else null
            }
        } catch (_: Exception) { emptyList() }
    }

    private fun ask() {
        val phone = phone ?: return
        val sims = sims()
        val all = { try { phone.allCellInfo } catch (_: Exception) { null } ?: emptyList<CellInfo>() }
        if (Build.VERSION.SDK_INT < 29) { answers.clear(); answers[-1] = all(); cells(sims); return }
        // an update is asked from every card: one request tells only about one of them
        val list = sims.ifEmpty { listOf(Sim(-1, -1, phone)) }
        answers.keys.retainAll(list.map { it.slot }.toSet())
        list.forEach { sim ->
            val take = { found: List<CellInfo> -> answers[sim.slot] = found; if (answers.size == list.size) cells(sims) }
            try {
                sim.phone.requestCellInfoUpdate(context.mainExecutor, object : TelephonyManager.CellInfoCallback() {
                    override fun onCellInfo(list: MutableList<CellInfo>) = take(list)
                    // the common list has the cells of all cards, foreign ones are removed below
                    override fun onError(code: Int, detail: Throwable?) = take(all())
                })
            } catch (_: Exception) { take(emptyList()) }
        }
    }

    // a card may be turned off and the permission taken away at any moment
    private fun cells(sims: List<Sim>) = try { if (running) read(sims) else Unit } catch (_: Exception) { }

    private fun read(sims: List<Sim>) {
        val now = SystemClock.elapsedRealtimeNanos()
        val codes = sims.associate { it.slot to (it.phone.networkOperator ?: "") }
        val cells = JSONArray()
        answers.toSortedMap().forEach { (slot, list) ->
            list.mapNotNull { cell(it, now) }.filter { sims.size < 2 || !foreign(it, slot, codes) }.forEach { cells.put(if (slot >= 0) it.put("slot", slot) else it) }
        }
        val json = JSONObject().put("cells", cells).put("net", net(phone!!))
        if (sims.isNotEmpty()) json.put("sims", JSONArray(sims.map {
            JSONObject().put("slot", it.slot).put("data", it.id == SubscriptionManager.getDefaultDataSubscriptionId()).put("net", net(it.phone))
        }))
        send(json)
    }

    private fun net(phone: TelephonyManager): JSONObject {
        val json = JSONObject().put("operator", phone.networkOperatorName ?: "").put("code", phone.networkOperator ?: "").put("sim", phone.simOperatorName ?: "")
            .put("country", phone.networkCountryIso ?: "").put("roaming", phone.isNetworkRoaming).put("no_sim", phone.simState == TelephonyManager.SIM_STATE_ABSENT)
        // before Android 13 the type needs the permission for calls, it is not asked for
        if (Build.VERSION.SDK_INT >= 33) try { json.put("data", phone.dataNetworkType) } catch (_: Exception) { }
        return json
    }

    /** Position by cells and Wi-Fi, without satellites. */
    @Suppress("DEPRECATION")
    fun locate() {
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val fail = { error: String -> send(JSONObject().put("place", JSONObject().put("error", error))) }
        if (problem(context) != null) { fail("location"); return }
        if (manager == null || !manager.allProviders.contains(LocationManager.NETWORK_PROVIDER)) { fail("no_provider"); return }
        var done = false
        val answer = { place: Location? ->
            if (!done) {
                done = true
                if (place == null) fail("no_place") else send(JSONObject().put("place", place(place)))
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                cancel?.cancel()
                val signal = CancellationSignal().also { cancel = it }
                manager.getCurrentLocation(LocationManager.NETWORK_PROVIDER, signal, context.mainExecutor) { answer(it) }
            } else {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) = answer(location)
                    @Deprecated("Deprecated in Java") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) { }
                    override fun onProviderEnabled(provider: String) { }
                    override fun onProviderDisabled(provider: String) { }
                }
                manager.requestSingleUpdate(LocationManager.NETWORK_PROVIDER, listener, Looper.getMainLooper())
                main.postDelayed({ if (!done) { manager.removeUpdates(listener); answer(null) } }, 30_000)
            }
        } catch (_: Exception) { fail("no_place") }
    }

    /** Difference between the clock of the phone and the time in the network. */
    fun time() {
        val zone = TimeZone.getDefault()
        val json = JSONObject().put("zone", zone.id).put("shift", zone.getOffset(System.currentTimeMillis()) / 60000)
            .put("auto", Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME, 0) == 1)
            .put("auto_zone", Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME_ZONE, 0) == 1)
        thread(isDaemon = true) {
            for (server in TIME) {
                try {
                    val (offset, delay) = ntp(InetAddress.getByName(server), 123)
                    json.put("server", server).put("offset", offset).put("delay", delay)
                    break
                } catch (_: Exception) { }
            }
            main.post { send(JSONObject().put("time", json)) }
        }
    }

    /** Where the cell is, by the public base of beaconDB: only the numbers of this cell are sent. {id, type, mcc, mnc, area, cid} */
    fun tower(cell: JSONObject) {
        val id = cell.optString("id")
        thread(isDaemon = true) {
            val answer = JSONObject().put("id", id)
            try {
                val c = URL(TOWERS).openConnection() as HttpURLConnection
                try {
                    c.connectTimeout = 10_000; c.readTimeout = 10_000; c.requestMethod = "POST"; c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.setRequestProperty("User-Agent", "MajordomoMessage (Android; github.com/artt652/majordomo-messenger)")
                    c.outputStream.use { it.write(question(cell).toString().toByteArray()) }
                    val code = c.responseCode
                    if (code == 200) found(JSONObject(c.inputStream.bufferedReader().use { it.readText() }), answer)
                    else answer.put("error", if (code == 404) "not_found" else "HTTP $code")
                } finally { c.disconnect() }
            } catch (_: java.io.IOException) { answer.put("error", "no_answer") } catch (_: Exception) { answer.put("error", "not_found") }
            main.post { send(JSONObject().put("tower", answer)) }
        }
    }

    companion object {
        private const val POLL = 2_000L
        private const val TOWERS = "https://api.beacondb.net/v1/geolocate"
        private val TIME = listOf("time.android.com", "ru.pool.ntp.org", "pool.ntp.org")

        /** What prevents reading the cells; null - nothing. The permission is the same as for Wi-Fi. */
        fun problem(context: Context): String? {
            val phone = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            if (phone == null || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) || phone.phoneType == TelephonyManager.PHONE_TYPE_NONE) return "unsupported"
            if (Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1) return "off"
            if (context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return "permission"
            if (!Ble.locationOn(context)) return "location"
            return null
        }

        /** The number of the card in a slot, less than 0 - none; needs no permission. */
        internal var card: (Context, Int) -> Int = { context, slot ->
            val id = if (Build.VERSION.SDK_INT >= 34) SubscriptionManager.getSubscriptionId(slot) else -1
            @Suppress("DEPRECATION")
            if (id >= 0 || Build.VERSION.SDK_INT < 29) id
            else (context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager).getSubscriptionIds(slot)?.firstOrNull() ?: -1
        }

        /** A serving cell of another card: some phones answer with the cells of both. */
        fun foreign(cell: JSONObject, slot: Int, codes: Map<Int, String>): Boolean {
            val code = cell.optString("mcc") + cell.optString("mnc")
            return code.isNotEmpty() && cell.optBoolean("reg") && code != codes[slot] && codes.any { it.key != slot && it.value == code }
        }

        // unknown values are left out
        private fun JSONObject.known(key: String, value: Int) { if (value != Int.MAX_VALUE) put(key, value) }
        private fun JSONObject.common(s: CellSignalStrength) { known("dbm", s.dbm); known("asu", s.asuLevel); put("level", s.level) }
        private fun JSONObject.operator(mcc: String?, mnc: String?, name: CharSequence?) {
            if (!mcc.isNullOrEmpty() && !mnc.isNullOrEmpty()) put("mcc", mcc).put("mnc", mnc)
            if (!name.isNullOrEmpty()) put("name", name.toString())
        }
        @Suppress("DEPRECATION")
        private fun number(value: Int) = if (value == Int.MAX_VALUE || value < 0) null else value.toString().padStart(2, '0')

        /** One cell; null - a kind that is not used any more. */
        @Suppress("DEPRECATION")
        fun cell(info: CellInfo, now: Long): JSONObject? {
            val json = JSONObject().put("reg", info.isRegistered)
            if (Build.VERSION.SDK_INT >= 28) json.put("second", info.cellConnectionStatus == CellInfo.CONNECTION_SECONDARY_SERVING)
            val at = if (Build.VERSION.SDK_INT >= 30) info.timestampMillis * 1_000_000 else info.timeStamp
            json.put("age", maxOf(0L, now - at) / 1_000_000_000)
            val new = Build.VERSION.SDK_INT >= 28
            when {
                info is CellInfoLte -> {
                    val i = info.cellIdentity
                    val s = info.cellSignalStrength
                    json.put("type", "LTE").operator(if (new) i.mccString else number(i.mcc), if (new) i.mncString else number(i.mnc), if (new) i.operatorAlphaShort else null)
                    json.known("area", i.tac); json.known("cid", i.ci); json.known("pci", i.pci)
                    if (Build.VERSION.SDK_INT >= 24) json.known("arfcn", i.earfcn)
                    if (new) json.known("bw", i.bandwidth)
                    if (Build.VERSION.SDK_INT >= 30) json.put("bands", JSONArray(i.bands.toList()))
                    json.common(s); json.known("ta", s.timingAdvance)
                    if (Build.VERSION.SDK_INT >= 26) {
                        json.known("rsrp", s.rsrp); json.known("rsrq", s.rsrq); json.known("cqi", s.cqi)
                        // some phones give tenths of a decibel
                        if (s.rssnr != Int.MAX_VALUE) json.put("sinr", if (s.rssnr < -30 || s.rssnr > 40) s.rssnr / 10.0 else s.rssnr)
                    }
                    if (Build.VERSION.SDK_INT >= 29) json.known("rssi", s.rssi)
                }
                info is CellInfoWcdma -> {
                    val i = info.cellIdentity
                    json.put("type", "WCDMA").operator(if (new) i.mccString else number(i.mcc), if (new) i.mncString else number(i.mnc), if (new) i.operatorAlphaShort else null)
                    json.known("area", i.lac); json.known("cid", i.cid); json.known("pci", i.psc)
                    if (Build.VERSION.SDK_INT >= 24) json.known("arfcn", i.uarfcn)
                    json.common(info.cellSignalStrength)
                    if (Build.VERSION.SDK_INT >= 30) json.known("ecno", info.cellSignalStrength.ecNo)
                }
                info is CellInfoGsm -> {
                    val i = info.cellIdentity
                    json.put("type", "GSM").operator(if (new) i.mccString else number(i.mcc), if (new) i.mncString else number(i.mnc), if (new) i.operatorAlphaShort else null)
                    json.known("area", i.lac); json.known("cid", i.cid)
                    if (Build.VERSION.SDK_INT >= 24) { json.known("arfcn", i.arfcn); json.known("bsic", i.bsic) }
                    json.common(info.cellSignalStrength)
                    if (Build.VERSION.SDK_INT >= 26) json.known("ta", info.cellSignalStrength.timingAdvance)
                }
                Build.VERSION.SDK_INT >= 29 && info is CellInfoTdscdma -> {
                    val i = info.cellIdentity
                    json.put("type", "TDSCDMA").operator(i.mccString, i.mncString, i.operatorAlphaShort)
                    json.known("area", i.lac); json.known("cid", i.cid); json.known("arfcn", i.uarfcn); json.common(info.cellSignalStrength)
                }
                Build.VERSION.SDK_INT >= 29 && info is CellInfoNr -> {
                    val i = info.cellIdentity as CellIdentityNr
                    val s = info.cellSignalStrength as CellSignalStrengthNr
                    json.put("type", "NR").operator(i.mccString, i.mncString, i.operatorAlphaShort)
                    json.known("area", i.tac); json.known("pci", i.pci); json.known("arfcn", i.nrarfcn)
                    if (i.nci in 1..68_719_476_735L && i.nci != Int.MAX_VALUE.toLong()) json.put("cid", i.nci)
                    if (Build.VERSION.SDK_INT >= 30) json.put("bands", JSONArray(i.bands.toList()))
                    json.common(s); json.known("rsrp", s.ssRsrp); json.known("rsrq", s.ssRsrq); json.known("sinr", s.ssSinr)
                    if (Build.VERSION.SDK_INT >= 34) json.known("ta_us", s.timingAdvanceMicros)
                }
                else -> return null
            }
            return json
        }

        fun place(l: Location): JSONObject = JSONObject().put("lat", l.latitude).put("lon", l.longitude).put("accuracy", if (l.hasAccuracy()) l.accuracy.toInt() else 0).put("at", l.time / 1000)

        /** The format of the Mozilla Location Service; no guesses by the IP address or by the area. */
        fun question(cell: JSONObject): JSONObject = JSONObject().put("considerIp", false).put("fallbacks", JSONObject().put("ipf", false).put("lacf", false))
            .put("cellTowers", JSONArray().put(JSONObject().put("radioType", cell.getString("type").lowercase())
                .put("mobileCountryCode", cell.getString("mcc").toInt()).put("mobileNetworkCode", cell.getString("mnc").toInt())
                .put("locationAreaCode", cell.getInt("area")).put("cellId", cell.getLong("cid"))))

        fun found(json: JSONObject, answer: JSONObject) {
            val place = json.optJSONObject("location")
            if (place == null || json.has("fallback")) answer.put("error", "not_found")
            else answer.put("lat", place.getDouble("lat")).put("lon", place.getDouble("lng")).put("accuracy", json.optDouble("accuracy", 0.0).toInt())
        }

        /** SNTP: offset of the clock and delay, milliseconds. */
        fun ntp(server: InetAddress, port: Int): Pair<Long, Long> = DatagramSocket().use { socket ->
            socket.soTimeout = 3000
            val data = ByteArray(48).also { it[0] = 0x23 }
            val sent = System.currentTimeMillis()
            val start = SystemClock.elapsedRealtime()
            socket.send(DatagramPacket(data, 48, server, port))
            val packet = DatagramPacket(ByteArray(48), 48)
            socket.receive(packet)
            val delay = SystemClock.elapsedRealtime() - start
            if (packet.length < 48 || packet.data[1].toInt() == 0) throw java.io.IOException("ntp")
            val stamp = { at: Int ->
                val part = { from: Int -> (0..3).fold(0L) { sum, i -> sum shl 8 or (packet.data[from + i].toLong() and 255) } }
                (part(at) - 2_208_988_800L) * 1000 + (part(at + 4) * 1000 shr 32)
            }
            val received = stamp(32)
            val answered = stamp(40)
            ((received - sent) + (answered - (sent + delay))) / 2 to delay - (answered - received)
        }
    }
}
