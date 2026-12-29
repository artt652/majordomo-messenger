package com.majordomo.messenger

import android.os.Build
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * One connection that is read until enough has come or until it goes silent: some filters let the first 16-24 KB through
 * and drop everything after them. Small pages are asked again over the same connection, the data of all answers is counted.
 * With [from] only 8 KB beginning there are asked: they come if the server is well and only long connections are cut.
 */
class Stall(private val url: URL, private val host: String, private val quiet: Int = 10_000, private val enough: Long = 131_072, private val from: Long = -1) {
    @Volatile private var socket: Socket? = null
    @Volatile private var closed = false
    private var got = 0L

    /** Another address the first answer sends to. */
    class Moved(val to: String) : Exception()
    private class Counted(from: InputStream, val add: (Int) -> Unit) : FilterInputStream(from) {
        override fun read(): Int = super.read().also { if (it >= 0) add(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) add(it) }
    }

    fun close() { closed = true; try { socket?.close() } catch (_: IOException) { } }

    /** {bytes, requests, ms, end}: enough - all is well, over - the server had no more, stall, reset, cut; stage and error - it did not come to data. */
    fun check(address: InetAddress, follow: Boolean): JSONObject {
        val start = System.nanoTime()
        val port = if (url.port > 0) url.port else url.defaultPort
        val result = JSONObject()
        var stage = "connect"
        var requests = 0
        var end: String
        try {
            Socket().use { plain ->
                socket = plain
                if (closed) throw IOException("closed")
                plain.connect(InetSocketAddress(address, port), 8000)
                plain.soTimeout = quiet
                stage = "tls"
                (if (url.protocol == "https") secure(plain, port) else plain).use { wire ->
                    stage = "data"
                    val input = BufferedInputStream(Counted(wire.getInputStream()) { got += it }, 4096)
                    val file = url.file.ifEmpty { "/" }
                    val name = (if (host.contains(':')) "[$host]" else host) + if (port == url.defaultPort) "" else ":$port"
                    var more = true
                    while (more && got < enough && requests < 100) {
                        wire.getOutputStream().apply {
                            write("GET $file HTTP/1.1\r\nHost: $name\r\nUser-Agent: Mozilla/5.0\r\nAccept: */*\r\nAccept-Encoding: identity\r\nConnection: keep-alive\r\n${if (from < 0) "" else "Range: bytes=$from-${from + 8191}\r\n"}\r\n".toByteArray())
                            flush()
                        }
                        requests++
                        more = answer(input, result, follow && requests == 1, start) && from < 0
                    }
                    end = if (got >= enough || requests >= 100) "enough" else "over"
                }
            }
        } catch (e: Moved) { throw e } catch (e: Exception) {
            end = when {
                stage != "data" -> { result.put("stage", stage).put("error", Net.reason(e)); "error" }
                e is SocketTimeoutException -> "stall"
                // a server may close a connection between two answers
                e is EOFException && e.message == "between" -> if (requests > 1) "over" else "cut"
                e is EOFException -> "cut"
                Net.reason(e) == "reset" -> "reset"
                else -> { result.put("error", Net.reason(e)); "error" }
            }
        }
        return result.put("bytes", got).put("requests", requests).put("spent", ((System.nanoTime() - start) / 1_000_000).toInt()).put("finish", end)
    }

    private fun secure(plain: Socket, port: Int): Socket {
        val socket = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, host, port, true) as SSLSocket
        if (Build.VERSION.SDK_INT >= 24 && !Regex("[0-9.]+|.*:.*").matches(host)) {
            val parameters: SSLParameters = socket.sslParameters
            parameters.serverNames = listOf(SNIHostName(host))
            socket.sslParameters = parameters
        }
        socket.startHandshake()
        return socket
    }

    private fun line(input: InputStream): String {
        val out = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) throw EOFException(if (out.isEmpty()) "between" else "inside")
            if (c == 10) return out.toString().trimEnd('\r')
            if (out.length < 16_384) out.append(c.toChar())
        }
    }

    /** Reads one answer; false - nothing more can be asked over this connection. */
    private fun answer(input: InputStream, result: JSONObject, follow: Boolean, start: Long): Boolean {
        var status = line(input)
        val headers = HashMap<String, String>()
        while (true) {
            while (true) { val l = try { line(input) } catch (e: EOFException) { throw EOFException("inside") }; if (l.isEmpty()) break; headers[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':', "").trim() }
            if (status.split(' ').getOrNull(1)?.startsWith("1") != true) break
            headers.clear(); status = line(input)
        }
        if (!status.startsWith("HTTP/1.")) throw IllegalStateException("not_http")
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
        if (follow && code in 300..399 && code != 304) headers["location"]?.takeIf { it.isNotEmpty() }?.let { throw Moved(it) }
        if (!result.has("status")) result.put("status", code).put("server", headers["server"] ?: "")
        val close = headers["connection"].equals("close", true) || status.startsWith("HTTP/1.0")
        val length = headers["content-length"]?.toLongOrNull()
        if (length != null && !result.has("length")) result.put("length", length)
        if (from >= 0 && code != 206) return false // the server gives no parts
        when {
            code == 204 || code == 304 -> { }
            headers["transfer-encoding"]?.contains("chunked", true) == true -> while (true) {
                val size = line(input).substringBefore(';').trim().toLongOrNull(16) ?: throw IllegalStateException("not_http")
                if (size == 0L) { while (line(input).isNotEmpty()) { }; break }
                if (!skip(input, size, start)) return false
                line(input)
            }
            length != null -> if (!skip(input, length, start)) return false
            else -> { skip(input, -1, start); return false }
        }
        return !close
    }

    /** Reads this many bytes, -1 - all; false - enough has come. */
    private fun skip(input: InputStream, count: Long, start: Long): Boolean {
        val buffer = ByteArray(4096)
        var left = count
        while (left != 0L) {
            // a slow line may take a minute, but what comes is not a silent one
            if (got >= enough) return false
            if (System.nanoTime() - start > 60_000_000_000L) throw IllegalStateException("slow")
            val n = input.read(buffer, 0, if (left < 0) buffer.size else minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) { if (left < 0) return true; throw EOFException("inside") }
            if (left > 0) left -= n
        }
        return true
    }
}
