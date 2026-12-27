package com.majordomo.messenger

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * The "MQTT" chat right from the phone: subscribed to the broker while the chat is on the screen. The page gets
 * {on}, {m: [[topic, payload, retained, 1, length, binary, ms ago, cut]]}, {error} and {id, ok, error, row} - an answer to a command.
 */
class MqttWatch(private val broker: (String) -> Mqtt.Broker?, private val send: (JSONObject) -> Unit) {
    private class Row(val topic: String, val payload: ByteArray, val retained: Boolean, val at: Long = SystemClock.elapsedRealtime())

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "mqtt-do").apply { isDaemon = true } }
    private var turn = 0 // the number of the current opening
    @Volatile private var link: Mqtt.Link? = null
    private var rows = ArrayList<Row>()
    private var posted = false

    fun open(topics: List<String>) {
        close()
        val mine = turn
        val to = broker("w") ?: run { send(JSONObject().put("error", "no_broker")); return }
        thread(isDaemon = true, name = "mqtt-watch") {
            while (alive(mine)) {
                var pinger: Thread? = null
                var own: Mqtt.Link? = null
                try {
                    val open = Mqtt.Link(to, LIMIT).also { own = it }
                    synchronized(this) { if (mine == turn) link = open else throw IOException("closed") }
                    open.silence(PING * 3)
                    val all = topics + "\$SYS/#"
                    open.subscribe(all)
                    say(mine, JSONObject().put("on", 1))
                    pinger = thread(isDaemon = true, name = "mqtt-ping") {
                        var n = 0
                        try {
                            while (true) {
                                Thread.sleep(PING.toLong())
                                open.write(0xC0, ByteArray(0))
                                // the broker sends again what it keeps: the only way to learn that it has begun to keep something
                                if (++n % 3 == 0) open.subscribe(all)
                            }
                        } catch (_: Exception) { }
                    }
                    while (alive(mine)) {
                        val (head, body) = open.read()
                        row(head, body)?.let { add(mine, it) }
                    }
                } catch (e: Exception) {
                    if (alive(mine)) say(mine, JSONObject().put("on", 0).put("error", if (link != null && Mqtt.reason(e) == "no_server") "lost" else Mqtt.reason(e)))
                } finally {
                    pinger?.interrupt()
                    own?.close()
                    synchronized(this) { if (mine == turn) link = null }
                }
                try { Thread.sleep(5000) } catch (_: InterruptedException) { }
            }
        }
    }

    fun close() {
        val old = synchronized(this) { turn++; rows = ArrayList(); link.also { link = null } } ?: return
        worker.execute { old.close() } // not on the main thread: it writes to the network
    }

    private fun alive(mine: Int) = synchronized(this) { mine == turn }
    private fun say(mine: Int, json: JSONObject) { main.post { if (mine == turn) send(json) } }

    private fun row(head: Int, body: ByteArray): Row? {
        if (head shr 4 != 3 || body.size < 2) return null
        val size = (body[0].toInt() and 255 shl 8) or (body[1].toInt() and 255)
        val from = 2 + size + if (head and 6 != 0) 2 else 0
        if (from > body.size) return null
        return Row(text(body, 2, size) ?: return null, body.copyOfRange(from, body.size), head and 1 == 1)
    }

    /** A burst goes to the page in portions. */
    private fun add(mine: Int, row: Row) {
        synchronized(this) {
            if (mine != turn) return
            rows.add(row)
            if (posted) return
            posted = true
        }
        main.postDelayed({ flush(mine) }, 300)
    }

    private fun flush(mine: Int) {
        val part = synchronized(this) {
            posted = false
            if (mine != turn) return
            val n = minOf(rows.size, PORTION)
            val part = ArrayList(rows.subList(0, n))
            rows.subList(0, n).clear()
            if (rows.isNotEmpty()) { posted = true; main.postDelayed({ flush(mine) }, 50) }
            part
        }
        if (part.isNotEmpty()) send(JSONObject().put("m", JSONArray().apply { part.forEach { put(json(it, CUT)) } }))
    }

    private fun text(b: ByteArray, from: Int, size: Int): String? =
        try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b, from, size)).toString() } catch (_: CharacterCodingException) { null }

    private fun json(row: Row, limit: Int): JSONArray {
        val whole = text(row.payload, 0, row.payload.size)
        val shown = whole?.let { if (it.length > limit) it.take(limit).trimEnd { c -> c.isHighSurrogate() } else it } ?: row.payload.take(256).joinToString("") { "%02x".format(it) }
        return JSONArray().put(row.topic).put(shown).put(if (row.retained) 1 else 0).put(1).put(row.payload.size).put(if (whole == null) 1 else 0)
            .put(SystemClock.elapsedRealtime() - row.at).put(if (whole != null && whole.length > limit) 1 else 0)
    }

    /** {do: publish, topic, payload, qos, retain | clear, topics | get, topic; id} */
    fun command(json: JSONObject) {
        val answer = JSONObject().put("id", json.optString("id"))
        val to = broker("p") ?: run { send(answer.put("ok", 0).put("error", "none")); return }
        worker.execute {
            var link: Mqtt.Link? = null
            try {
                val open = Mqtt.Link(to, LIMIT).also { link = it }
                when (json.optString("do")) {
                    "publish" -> open.publish(topic(json.optString("topic")), json.optString("payload").toByteArray(), json.optInt("qos").coerceIn(0, 2), json.optInt("retain") == 1)
                    "clear" -> json.optJSONArray("topics")?.let { list -> (0 until list.length()).forEach { open.publish(topic(list.getString(it)), ByteArray(0), 0, true) } }
                    "get" -> {
                        open.silence(4000)
                        open.subscribe(listOf(topic(json.optString("topic"))))
                        var found: Row? = null
                        try { while (found == null) { val (head, body) = open.read(); found = row(head, body) } } catch (_: java.net.SocketTimeoutException) { }
                        if (found == null) answer.put("error", "gone") else answer.put("row", json(found, 1_000_000))
                    }
                }
                if (json.optString("do") != "get") open.done()
                if (!answer.has("error")) answer.put("ok", 1)
            } catch (e: IllegalArgumentException) {
                answer.put("error", "topic")
            } catch (e: Exception) {
                answer.put("error", if (link == null) Mqtt.reason(e) else "answer")
            } finally {
                link?.close()
            }
            main.post { send(answer) }
        }
    }

    private fun topic(s: String): String {
        require(s.isNotEmpty() && s.length <= 1000 && s[0] != '$' && s.none { it == '+' || it == '#' || it == '\u0000' })
        return s
    }

    private companion object {
        const val LIMIT = 8_000_000
        const val CUT = 20_000
        const val PING = 40_000 // ms
        const val PORTION = 500
    }
}
