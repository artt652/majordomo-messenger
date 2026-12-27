package com.majordomo.messenger

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Publishing to an MQTT 3.1.1 broker, every message is confirmed by it (QoS 1). The connection is kept for a minute after the last message. */
object Mqtt {
    data class Broker(val host: String, val port: Int, val tls: Boolean, val user: String, val password: String, val client: String)
    class Refused(val code: Int) : IOException("refused $code")

    private const val TIMEOUT = 10_000
    private const val IDLE = 60L
    private const val KEEP = 180 // seconds; more than the connection is ever silent
    private const val MAX = 100

    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "mqtt").apply { isDaemon = true } }
    private var link: Link? = null
    private var closing: ScheduledFuture<*>? = null

    private class Link(val broker: Broker) {
        private val socket: Socket
        private val input: DataInputStream
        private var id = 0

        init {
            var open = Socket()
            try {
                open.connect(InetSocketAddress(broker.host, broker.port), TIMEOUT)
                open.soTimeout = TIMEOUT
                open.tcpNoDelay = true
                if (broker.tls) {
                    val safe = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(open, broker.host, broker.port, true) as SSLSocket
                    open = safe
                    safe.startHandshake()
                    if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(broker.host, safe.session)) throw SSLException("host")
                }
                socket = open
                input = DataInputStream(open.getInputStream().buffered())
                val body = ByteArrayOutputStream()
                body.text("MQTT")
                body.write(4)
                body.write(2 or (if (broker.user.isNotEmpty()) 0x80 else 0) or (if (broker.user.isNotEmpty() && broker.password.isNotEmpty()) 0x40 else 0))
                body.short(KEEP)
                body.text(broker.client)
                if (broker.user.isNotEmpty()) { body.text(broker.user); if (broker.password.isNotEmpty()) body.text(broker.password) }
                write(0x10, body.toByteArray())
                val (type, answer) = read()
                if (type != 2 || answer.size < 2) throw IOException("answer")
                if (answer[1].toInt() != 0) throw Refused(answer[1].toInt())
            } catch (e: Exception) {
                try { open.close() } catch (_: IOException) { }
                throw e
            }
        }

        private fun ByteArrayOutputStream.short(v: Int) { write(v shr 8); write(v and 255) }
        private fun ByteArrayOutputStream.text(s: String) { val b = s.toByteArray(); short(b.size); write(b) }

        private fun write(head: Int, body: ByteArray) {
            val out = ByteArrayOutputStream()
            out.write(head)
            var size = body.size
            do { val b = size and 127; size = size shr 7; out.write(if (size > 0) b or 128 else b) } while (size > 0)
            out.write(body)
            socket.getOutputStream().apply { write(out.toByteArray()); flush() }
        }

        private fun read(): Pair<Int, ByteArray> {
            val type = input.readUnsignedByte() shr 4
            var size = 0
            var shift = 0
            while (true) {
                val b = input.readUnsignedByte()
                size = size or (b and 127 shl shift)
                if (b < 128) break
                shift += 7
                if (shift > 21) throw IOException("size")
            }
            if (size > 65536) throw IOException("size")
            return type to ByteArray(size).also { input.readFully(it) }
        }

        fun publish(messages: List<Pair<String, String>>, retain: Boolean) = messages.chunked(MAX).forEach { part ->
            val wait = HashSet<Int>()
            part.forEach { (topic, value) ->
                id = id % 65535 + 1
                wait.add(id)
                val body = ByteArrayOutputStream()
                body.text(topic)
                body.short(id)
                body.write(value.toByteArray())
                write(if (retain) 0x33 else 0x32, body.toByteArray())
            }
            while (wait.isNotEmpty()) {
                val (type, body) = read()
                if (type == 4 && body.size >= 2) wait.remove((body[0].toInt() and 255 shl 8) or (body[1].toInt() and 255))
            }
        }

        fun close() {
            try { write(0xE0, ByteArray(0)) } catch (_: IOException) { }
            try { socket.close() } catch (_: IOException) { }
        }
    }

    /** No messages - only check the connection. [done] is called on a thread of its own with "" or what is wrong. */
    fun send(broker: Broker, messages: List<Pair<String, String>>, retain: Boolean, done: (String) -> Unit) {
        worker.execute {
            closing?.cancel(false)
            done(try { attempt(broker, messages, retain); "" } catch (e: Refused) { if (e.code == 4 || e.code == 5) "login" else "refused" } catch (_: SSLException) { "tls" } catch (_: Exception) { "no_server" })
            closing = worker.schedule({ drop() }, IDLE, TimeUnit.SECONDS)
        }
    }

    private fun attempt(broker: Broker, messages: List<Pair<String, String>>, retain: Boolean) {
        val old = link
        if (old != null && old.broker == broker && messages.isNotEmpty()) {
            // the broker or the network may have closed it meanwhile
            try { old.publish(messages, retain); return } catch (_: IOException) { }
        }
        drop()
        try { Link(broker).also { link = it }.publish(messages, retain) } catch (e: Exception) { drop(); throw e }
    }

    private fun drop() { link?.close(); link = null }
}
