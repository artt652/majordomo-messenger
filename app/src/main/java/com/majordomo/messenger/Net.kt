package com.majordomo.messenger

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.IDN
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * The "Network" chat of the page: interfaces of the phone, devices of the local network, diagnostics.
 * Everything is started by the page and answers through [send] on the main thread; close() stops all of it.
 */
class Net(private val context: Context, private val send: (JSONObject) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newCachedThreadPool { Thread(it, "net").apply { isDaemon = true } }
    private val jobs = ConcurrentHashMap<String, Job>()
    private val vendors: Map<String, String> by lazy { vendors(context) }

    class Job(val id: String) {
        @Volatile var stopped = false
        @Volatile var process: Process? = null
        @Volatile var flow: Stall? = null
        fun stop() { stopped = true; process?.destroy(); flow?.close() }
    }

    private fun answer(json: JSONObject) { main.post { send(json) } }

    fun close() {
        jobs.values.forEach { it.stop() }
        jobs.clear()
    }

    fun stop(id: String) { jobs.remove(id)?.stop() }

    private fun run(id: String, work: (Job) -> Unit) {
        val job = Job(id)
        jobs.put(id, job)?.stop()
        pool.execute {
            val error = try { work(job); "" } catch (e: Exception) { reason(e) }
            if (!job.stopped) answer(JSONObject().put("tool", id).put("end", true).put("error", error))
            jobs.remove(id, job)
        }
    }

    private fun line(job: Job, json: JSONObject) { if (!job.stopped) answer(json.put("tool", job.id)) }

    // ---- interfaces

    private fun manager() = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Suppress("DEPRECATION")
    private fun networks(): List<Triple<Network, LinkProperties, NetworkCapabilities>> = manager().allNetworks.mapNotNull { network ->
        val link = manager().getLinkProperties(network) ?: return@mapNotNull null
        val can = manager().getNetworkCapabilities(network) ?: return@mapNotNull null
        Triple(network, link, can)
    }

    private fun kind(can: NetworkCapabilities) = when {
        can.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
        can.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        can.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
        can.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
        else -> ""
    }

    fun info() = pool.execute {
        val known = try { networks() } catch (_: Exception) { emptyList() }.associateBy { it.second.interfaceName }
        val active = try { manager().activeNetwork } catch (_: Exception) { null }
        val list = JSONArray()
        try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.filter { it.isUp && !it.isLoopback }?.forEach { face ->
                val ips = JSONArray()
                face.interfaceAddresses.forEach { ips.put(JSONObject().put("ip", text(it.address)).put("prefix", it.networkPrefixLength.toInt())) }
                val net = known[face.name]
                if (ips.length() == 0 && net == null) return@forEach
                val item = JSONObject().put("name", face.name).put("mtu", face.mtu).put("ips", ips)
                // Android 11 and later does not give it
                val mac = try { face.hardwareAddress } catch (_: Exception) { null }
                if (mac != null && mac.any { it.toInt() != 0 }) item.put("mac", mac(mac))
                if (net != null) {
                    val (network, link, can) = net
                    item.put("kind", kind(can)).put("active", network == active)
                    item.put("dns", JSONArray(link.dnsServers.map { text(it) }))
                    item.put("gateway", JSONArray(link.routes.filter { it.isDefaultRoute }.mapNotNull { it.gateway }.filter { !it.isAnyLocalAddress }.map { text(it) }.distinct()))
                    if (Build.VERSION.SDK_INT >= 28 && link.isPrivateDnsActive) item.put("private_dns", link.privateDnsServerName ?: "auto")
                }
                list.put(item)
            }
        } catch (_: Exception) { }
        val here = try { lan() } catch (_: Exception) { null }
        answer(JSONObject().put("faces", list).put("lan", here?.json() ?: JSONObject.NULL).put("smart", 1).put("stall", 2))
    }

    /** The addresses by which the internet sees the phone: outside services are asked. */
    fun external() {
        listOf("v4" to EXTERNAL4, "v6" to EXTERNAL6).forEach { (kind, urls) ->
            pool.execute {
                val ip = urls.firstNotNullOfOrNull { url ->
                    try { publicIp(read(URL(url), null, 5000), kind == "v6") } catch (_: Exception) { null }
                }
                answer(JSONObject().put("external", JSONObject().put(kind, ip ?: "")))
            }
        }
    }

    // ---- the local network

    /** [network] is null when a VPN does not let sockets past it: then they go where the system sends them. */
    class Lan(val network: Network?, val ip: Inet4Address, val prefix: Int, val gateway: String, val face: String, val dns: List<InetAddress>) {
        /** Not more than 1022 addresses: of a larger network only the part near the phone. */
        val bits = maxOf(prefix, 22)
        val first = number(ip) and mask(bits)
        val count = (1L shl (32 - bits)).toInt()
        fun hosts(): List<String> = (1 until count - 1).map { address(first + it).hostAddress!! }
        val broadcast get() = address((first + count - 1))
        fun json(): JSONObject = JSONObject().put("ip", ip.hostAddress).put("prefix", prefix).put("net", address(number(ip) and mask(prefix)).hostAddress + "/" + prefix)
            .put("gateway", gateway).put("part", bits != prefix).put("vpn", network == null)
    }

    /** Wi-Fi or Ethernet with an IPv4 address; a VPN does not count. */
    fun lan(): Lan? = networks().filter { kind(it.third) == "wifi" || kind(it.third) == "ethernet" }.firstNotNullOfOrNull { (network, link, _) ->
        val own = link.linkAddresses.firstOrNull { it.address is Inet4Address && it.prefixLength in 8..30 } ?: return@firstNotNullOfOrNull null
        val gateway = link.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress ?: ""
        Lan(if (free(network)) network else null, own.address as Inet4Address, own.prefixLength, gateway, link.interfaceName ?: "", link.dnsServers)
    }

    /** A VPN without "allow bypass" (WireGuard) forbids to use another network: EPERM. */
    private fun free(network: Network): Boolean {
        val socket = try { network.socketFactory.createSocket() } catch (_: Exception) { return false }
        try { socket.close() } catch (_: Exception) { }
        return true
    }

    /** The phone has not left the network and no VPN has appeared since: otherwise silence means nothing. */
    private fun still(lan: Lan): Boolean = try { lan().let { it != null && it.ip == lan.ip && it.network == lan.network } } catch (_: Exception) { false }

    /** Addresses of the phone itself on all its interfaces. */
    private fun own(): Set<String> = try {
        NetworkInterface.getNetworkInterfaces()?.toList()?.flatMap { it.inetAddresses.toList() }?.map { text(it) }?.toSet() ?: emptySet()
    } catch (_: Exception) { emptySet() }

    fun scan() = run("scan") { job ->
        val lan = lan() ?: throw IllegalStateException("no_lan")
        answer(JSONObject().put("scan", lan.json().put("total", lan.count - 2)))
        val workers = Executors.newFixedThreadPool(48) { Thread(it, "scan").apply { isDaemon = true } }
        val done = java.util.concurrent.atomic.AtomicInteger()
        val own = own()
        val others = java.util.concurrent.atomic.AtomicInteger()
        val found = { ip: String, json: JSONObject -> if (!job.stopped) answer(JSONObject().put("device", json.put("ip", ip))) }
        // devices that tell about themselves
        pool.execute { try { upnp(lan, job, found) } catch (_: Exception) { } }
        val face = try { NetworkInterface.getByName(lan.face) } catch (_: Exception) { null }
        for (n in 1 until lan.count - 1) workers.execute {
            if (job.stopped) return@execute
            try {
                val address = address(lan.first + n)
                val ip = address.hostAddress!!
                val ms = if (address == lan.ip) 0 else alive(lan, address, face)
                if (ms >= 0) {
                    if (ip !in own) others.incrementAndGet()
                    found(ip, JSONObject().put("ms", ms))
                    names(lan, address)?.let { found(ip, it) }
                }
            } catch (_: Exception) { }
            val ready = done.incrementAndGet()
            if (!job.stopped && ready % 16 == 0) answer(JSONObject().put("progress", ready))
        }
        workers.shutdown()
        while (!workers.awaitTermination(200, TimeUnit.MILLISECONDS)) if (job.stopped) { workers.shutdownNow(); return@run }
        // the last answers of UPnP
        Thread.sleep(1500)
        if (!still(lan)) throw IllegalStateException("changed")
        // everything went into the tunnel: it is not known who is here
        if (lan.network == null && others.get() == 0) throw IllegalStateException("vpn")
    }

    /** Milliseconds or -1. ICMP first; many phones and computers with Windows are silent, but answer or refuse a connection. */
    private fun alive(lan: Lan, address: InetAddress, face: NetworkInterface?): Int {
        val start = System.nanoTime()
        try { if (address.isReachable(face, 0, 900)) return ms(start) } catch (_: Exception) { }
        for (port in intArrayOf(80, 445, 62078, 22)) {
            val at = System.nanoTime()
            if (connect(lan.network, address, port, 250) != null) return ms(at)
        }
        return -1
    }

    /** Which of the addresses answer; sleeping phones are asked three times. null - not known: a VPN takes everything or the network has changed. */
    fun present(lan: Lan, ips: Set<String>, done: (Set<String>?) -> Unit) = pool.execute {
        val here = java.util.Collections.synchronizedSet(HashSet<String>())
        val face = try { NetworkInterface.getByName(lan.face) } catch (_: Exception) { null }
        val own = lan.ip.hostAddress
        val workers = Executors.newFixedThreadPool(24) { Thread(it, "present").apply { isDaemon = true } }
        val asked = if (lan.network == null) ips + lan.gateway else ips
        asked.filter { it.isNotEmpty() }.forEach { ip -> workers.execute {
            for (turn in 0 until 3) {
                if (turn > 0) try { Thread.sleep(1500) } catch (_: InterruptedException) { return@execute }
                if (ip == own || try { alive(lan, InetAddress.getByName(ip), face) >= 0 } catch (_: Exception) { false }) { here.add(ip); break }
            }
        } }
        workers.shutdown()
        try { workers.awaitTermination(25, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
        workers.shutdownNow()
        val found = synchronized(here) { here.toSet() }
        val known = still(lan) && (lan.network != null || (found - own()).isNotEmpty())
        main.post { done(if (known) found else null) }
    }

    /** true - open, false - refused (so the device is there), null - no answer. */
    private fun connect(network: Network?, address: InetAddress, port: Int, timeout: Int): Boolean? {
        val socket = try { network?.socketFactory?.createSocket() } catch (_: Exception) { null } ?: Socket()
        return try {
            socket.connect(InetSocketAddress(address, port), timeout)
            true
        } catch (e: java.net.ConnectException) {
            if (e.message?.contains("ECONNREFUSED") == true || e.message?.contains("refused") == true) false else null
        } catch (_: Exception) { null } finally { try { socket.close() } catch (_: Exception) { } }
    }

    private fun names(lan: Lan, address: InetAddress): JSONObject? {
        val json = JSONObject()
        val reverse = address.address.reversed().joinToString(".") { (it.toInt() and 255).toString() } + ".in-addr.arpa"
        val ask = { server: InetAddress, port: Int ->
            try { Dns.query(server, port, reverse, "PTR", 700) { lan.network?.bindSocket(it) }.firstOrNull { it.type == "PTR" }?.value } catch (_: Exception) { null }
        }
        ask(address, 5353)?.let { json.put("mdns", it.removeSuffix(".local")) }
        lan.dns.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.let { server -> ask(server, 53)?.let { json.put("dns", it) } }
        try {
            DatagramSocket().use { socket ->
                lan.network?.bindSocket(socket)
                netbios(socket, address, 137)?.let { (name, mac) ->
                    json.put("netbios", name)
                    if (mac.isNotEmpty()) json.put("mac", mac).put("vendor", vendor(mac))
                }
            }
        } catch (_: Exception) { }
        return if (json.length() > 0) json else null
    }

    private fun upnp(lan: Lan, job: Job, found: (String, JSONObject) -> Unit) {
        val ask = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: upnp:rootdevice\r\n\r\n".toByteArray()
        val seen = HashSet<String>()
        DatagramSocket().use { socket ->
            lan.network?.bindSocket(socket)
            socket.soTimeout = 500
            repeat(2) { socket.send(DatagramPacket(ask, ask.size, InetAddress.getByName("239.255.255.250"), 1900)) }
            val end = System.nanoTime() + 4_000_000_000L
            while (System.nanoTime() < end && !job.stopped) {
                val packet = DatagramPacket(ByteArray(2048), 2048)
                try { socket.receive(packet) } catch (_: SocketTimeoutException) { continue }
                val from = packet.address.hostAddress ?: continue
                val url = Regex("(?im)^location:\\s*(http://\\S+)").find(String(packet.data, 0, packet.length))?.groupValues?.get(1) ?: continue
                // only the device itself is asked about the device
                if (!seen.add(url) || try { URL(url).host } catch (_: Exception) { "" } != from) continue
                pool.execute {
                    try {
                        val about = about(read(URL(url), lan.network, 3000))
                        if (about.length() > 0) found(from, about)
                    } catch (_: Exception) { }
                }
            }
        }
    }

    /**
     * What the found devices are: {ips, ports, http: [[port, path, pattern]], udp: [[port, hex]], svc: [types of mDNS]}. What to ask and what
     * the answers mean is known to the page, so a new kind of device needs no new app. The answers: {device: {ip, ports, http, udp}} for
     * every address and {device: {ip, svc: [[type, name, [texts]]]}}. [pattern] in an answer - other paths of this port are not needed.
     */
    fun smart(json: JSONObject) = run("smart") { job ->
        val lan = lan() ?: throw IllegalStateException("no_lan")
        val list = { a: JSONArray? -> (0 until (a?.length() ?: 0)).mapNotNull { a!!.optJSONArray(it) } }
        val ips = json.optJSONArray("ips").let { a -> (0 until (a?.length() ?: 0)).map { a!!.optString(it) } }.filter { IP4.matches(it) && inside(lan, it) }.distinct().take(1022)
        val ports = json.optJSONArray("ports").let { a -> (0 until (a?.length() ?: 0)).map { a!!.optInt(it) } }.filter { it in 1..65535 }.distinct().take(200)
        val http = list(json.optJSONArray("http")).take(60)
        val udp = list(json.optJSONArray("udp")).take(20)
        val types = json.optJSONArray("svc").let { a -> (0 until (a?.length() ?: 0)).map { a!!.optString(it) } }.filter { it.matches(Regex("[A-Za-z0-9_.-]{3,80}")) }.take(60)
        val found = { ip: String, about: JSONObject -> if (!job.stopped) answer(JSONObject().put("device", about.put("ip", ip))) }
        val told = pool.submit { try { services(lan, job, types, ips.toSet(), found) } catch (_: Exception) { } }
        val workers = Executors.newFixedThreadPool(10) { Thread(it, "smart").apply { isDaemon = true } }
        val done = java.util.concurrent.atomic.AtomicInteger()
        ips.forEach { ip -> workers.execute {
            if (job.stopped) return@execute
            try { found(ip, look(lan, job, InetAddress.getByName(ip), ports, http, udp)) } catch (_: Exception) { }
            if (!job.stopped) answer(JSONObject().put("looked", done.incrementAndGet()).put("total", ips.size))
        } }
        workers.shutdown()
        while (!workers.awaitTermination(200, TimeUnit.MILLISECONDS)) if (job.stopped) { workers.shutdownNow(); return@run }
        try { told.get(6, TimeUnit.SECONDS) } catch (_: Exception) { }
        if (!still(lan)) throw IllegalStateException("changed")
    }

    private fun look(lan: Lan, job: Job, address: InetAddress, ports: List<Int>, http: List<JSONArray>, udp: List<JSONArray>): JSONObject {
        val open = java.util.Collections.synchronizedSet(java.util.TreeSet<Int>())
        // small devices take only a few connections at once
        val few = Executors.newFixedThreadPool(5) { Thread(it, "look").apply { isDaemon = true } }
        ports.forEach { port -> few.execute { if (!job.stopped && connect(lan.network, address, port, 600) == true) open.add(port) } }
        few.shutdown()
        while (!few.awaitTermination(200, TimeUnit.MILLISECONDS)) if (job.stopped) { few.shutdownNow(); break }
        val answers = JSONArray()
        val known = HashSet<Int>()
        for (ask in http) {
            val port = ask.optInt(0)
            if (job.stopped || port !in open || port in known) continue
            val got = try { page(URL("http", text(address), port, ask.optString(1)), lan.network) } catch (_: Exception) { null } ?: continue
            answers.put(got.put("port", port).put("path", ask.optString(1)))
            val pattern = ask.optString(2)
            if (pattern.isNotEmpty() && try { Regex(pattern).containsMatchIn(got.optString("body")) } catch (_: Exception) { false }) known.add(port)
        }
        val said = JSONObject()
        for (ask in udp) {
            if (job.stopped) break
            try { datagram(lan, address, ask.optInt(0), ask.optString(1))?.let { said.put(ask.optInt(0).toString(), it) } } catch (_: Exception) { }
        }
        return JSONObject().put("ports", JSONArray(synchronized(open) { open.toList() })).put("http", answers).put("udp", said)
    }

    private fun datagram(lan: Lan, address: InetAddress, port: Int, hex: String): String? {
        val ask = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        DatagramSocket().use { socket ->
            lan.network?.bindSocket(socket)
            socket.soTimeout = 400
            repeat(2) {
                socket.send(DatagramPacket(ask, ask.size, address, port))
                val packet = DatagramPacket(ByteArray(1024), 1024)
                try { socket.receive(packet) } catch (_: SocketTimeoutException) { return@repeat }
                if (packet.address == address) return packet.data.take(packet.length).joinToString("") { "%02x".format(it) }
            }
        }
        return null
    }

    /** Everybody in the network is asked at once which services they have; the answers come right to the socket that has asked. */
    private fun services(lan: Lan, job: Job, types: List<String>, ips: Set<String>, found: (String, JSONObject) -> Unit) {
        val group = InetAddress.getByName("224.0.0.251")
        val got = HashMap<String, LinkedHashMap<String, JSONArray>>()
        DatagramSocket().use { socket ->
            lan.network?.bindSocket(socket)
            socket.soTimeout = 300
            val asks = types.chunked(8).map { part -> Dns.question(part.map { "$it.local" }, "PTR") }
            for (turn in 0 until 2) {
                asks.forEach { socket.send(DatagramPacket(it, it.size, group, 5353)) }
                val end = System.nanoTime() + 2_000_000_000L
                while (System.nanoTime() < end && !job.stopped) {
                    val packet = DatagramPacket(ByteArray(9000), 9000)
                    try { socket.receive(packet) } catch (_: SocketTimeoutException) { continue }
                    val from = packet.address.hostAddress ?: continue
                    if (from !in ips) continue
                    val records = try { Dns.parse(packet.data.copyOf(packet.length), true) } catch (_: Exception) { continue }
                    records.filter { it.type == "PTR" }.forEach { ptr ->
                        val type = types.firstOrNull { ptr.name.equals("$it.local", true) } ?: return@forEach
                        val texts = records.firstOrNull { it.type == "TXT" && it.name.equals(ptr.value, true) }?.texts ?: emptyList()
                        val all = got.getOrPut(from) { LinkedHashMap() }
                        if (all.size < 40 && (ptr.value !in all || texts.isNotEmpty())) all[ptr.value] = JSONArray().put(type).put(ptr.value.removeSuffix(".$type.local")).put(JSONArray(texts.take(40)))
                    }
                }
            }
        }
        got.forEach { (ip, all) -> found(ip, JSONObject().put("svc", JSONArray(all.values))) }
    }

    fun vendor(mac: String): String = vendors[mac.replace(":", "").take(6).uppercase()] ?: ""

    /** Makers for a list of addresses: {mac: name}. */
    fun makers(macs: JSONArray) = pool.execute {
        val json = JSONObject()
        for (i in 0 until minOf(macs.length(), 1024)) macs.optString(i).let { if (MAC.matches(it)) json.put(it, vendor(it)) }
        answer(JSONObject().put("makers", json))
    }

    /** Magic packet to the whole network. */
    fun wake(mac: String) = run("wake") { job ->
        require(MAC.matches(mac)) { "mac" }
        val lan = lan() ?: throw IllegalStateException("no_lan")
        val packet = magic(mac)
        DatagramSocket().use { socket ->
            (lan.network ?: throw IllegalStateException("vpn")).bindSocket(socket)
            socket.broadcast = true
            val everyone = listOf(InetAddress.getByName("255.255.255.255"), address((number(lan.ip) and mask(lan.prefix)) + (1L shl (32 - lan.prefix)) - 1))
            repeat(3) { everyone.forEach { to -> intArrayOf(9, 7).forEach { port -> socket.send(DatagramPacket(packet, packet.size, to, port)) } }; Thread.sleep(100) }
        }
        line(job, JSONObject().put("sent", true))
    }

    // ---- diagnostics

    /** {tool, host, port, ports, type, server} */
    fun tool(json: JSONObject) {
        val name = json.optString("tool")
        run(name) { job ->
            val host = host(json.optString("host"))
            when (name) {
                "ping" -> ping(job, host)
                "trace" -> trace(job, host)
                "ports" -> ports(job, host, json.optJSONArray("ports") ?: JSONArray())
                "dns" -> dns(job, host, json.optString("type", "A"), json.optString("server"))
                "http" -> http(job, json.optString("host"))
                "tls" -> tls(job, host, json.optInt("port", 443))
                "stall" -> stall(job, json.optString("host"))
            }
        }
    }

    private fun command(job: Job, vararg args: String, each: (String) -> Unit) {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        job.process = process
        try {
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach { if (job.stopped) return; each(it) } }
        } catch (_: java.io.IOException) { } finally { process.destroy() }
    }

    private fun ping(job: Job, host: String) {
        val address = InetAddress.getByName(host)
        line(job, JSONObject().put("ip", text(address)))
        val times = ArrayList<Double>()
        var sent = 0
        command(job, pingOf(address), "-n", "-c", "10", "-W", "2", text(address)) { text ->
            PING.find(text)?.let {
                times.add(it.groupValues[2].toDouble())
                line(job, JSONObject().put("seq", it.groupValues[1].toInt()).put("ms", times.last()))
            }
            Regex("(\\d+) packets transmitted").find(text)?.let { sent = it.groupValues[1].toInt() }
        }
        line(job, JSONObject().put("sent", sent).put("got", times.size).put("min", times.minOrNull() ?: 0.0).put("avg", if (times.isEmpty()) 0.0 else times.average()).put("max", times.maxOrNull() ?: 0.0))
    }

    private fun trace(job: Job, host: String) {
        val address = InetAddress.getByName(host)
        val target = text(address)
        line(job, JSONObject().put("ip", target))
        var silent = 0
        for (hop in 1..30) {
            if (job.stopped) return
            var from = ""
            val start = System.nanoTime()
            var time = 0
            command(job, pingOf(address), "-n", "-c", "1", "-W", "2", "-t", hop.toString(), target) { text ->
                HOP.find(text)?.let { if (from.isEmpty()) { from = it.groupValues[1].trimEnd(':'); time = ms(start) } }
            }
            val name = if (from.isEmpty()) "" else try { InetAddress.getByName(from).canonicalHostName.takeIf { it != from } ?: "" } catch (_: Exception) { "" }
            line(job, JSONObject().put("hop", hop).put("from", from).put("name", name).put("ms", time))
            if (from == target) return
            silent = if (from.isEmpty()) silent + 1 else 0
            if (silent == 5) return
        }
    }

    private fun ports(job: Job, host: String, list: JSONArray) {
        val address = InetAddress.getByName(host)
        val ports = (0 until list.length()).map { list.optInt(it) }.filter { it in 1..65535 }.distinct().take(1024)
        line(job, JSONObject().put("ip", text(address)))
        val near = lan()?.takeIf { address is Inet4Address && number(address) and mask(it.prefix) == number(it.ip) and mask(it.prefix) }?.network
        val workers = Executors.newFixedThreadPool(24) { Thread(it, "ports").apply { isDaemon = true } }
        ports.forEach { port ->
            workers.execute {
                if (job.stopped) return@execute
                val open = connect(near, address, port, 1500)
                line(job, JSONObject().put("port", port).put("open", if (open == null) "silent" else if (open) "open" else "closed"))
            }
        }
        workers.shutdown()
        while (!workers.awaitTermination(200, TimeUnit.MILLISECONDS)) if (job.stopped) { workers.shutdownNow(); return }
    }

    private fun dns(job: Job, host: String, type: String, server: String) {
        val own = networks().firstOrNull { it.first == manager().activeNetwork }?.second?.dnsServers?.firstOrNull()
        val to = if (server.isEmpty()) own ?: throw IllegalStateException("no_dns") else InetAddress.getByName(host(server))
        val address = LITERAL.matches(host)
        val name = if (address && type == "PTR") reverse(InetAddress.getByName(host)) else host
        val start = System.nanoTime()
        val answers = Dns.query(to, 53, name, type, 4000)
        line(job, JSONObject().put("server", text(to)).put("ms", ms(start)))
        answers.forEach { line(job, JSONObject().put("record", it.type).put("name", it.name).put("value", it.value).put("ttl", it.ttl)) }
    }

    private fun http(job: Job, raw: String) {
        val text = raw.trim()
        val url = URL(if (text.contains("://")) text else "https://$text")
        require(url.protocol == "http" || url.protocol == "https") { "url" }
        host(url.host)
        val start = System.nanoTime()
        val c = (URL(url.protocol, IDN.toASCII(url.host), url.port, url.file).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 10_000; instanceFollowRedirects = false
            setRequestProperty("User-Agent", "Mozilla/5.0"); setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = c.responseCode
            line(job, JSONObject().put("code", code).put("message", c.responseMessage ?: "").put("ms", ms(start))
                .put("server", c.getHeaderField("Server") ?: "").put("content", c.contentType ?: "").put("location", c.getHeaderField("Location") ?: ""))
            // connections of some filters freeze after the first 16 KB
            var size = 0L
            (if (code >= 400) c.errorStream else c.inputStream)?.use { input ->
                val buffer = ByteArray(8192)
                try {
                    while (!job.stopped && size < 1_048_576) { val n = input.read(buffer); if (n < 0) break; size += n }
                } catch (e: java.io.IOException) {
                    line(job, JSONObject().put("size", size).put("total", ms(start)).put("broken", true))
                    throw e
                }
            }
            line(job, JSONObject().put("size", size).put("total", ms(start)))
        } finally { c.disconnect() }
    }

    /** Does a stream freeze after the first kilobytes: every address of the site twice, each time over a new connection. */
    private fun stall(job: Job, raw: String) {
        var url = parse(raw)
        var name = host(url.host)
        var moved = 0
        var list = addresses(name)
        var n = 0
        var first: JSONObject? = null
        while (n < list.size * 2 && !job.stopped) {
            val address = list[n / 2]
            val flow = Stall(url, name)
            job.flow = flow
            if (job.stopped) return
            if (n % 2 == 0) line(job, JSONObject().put("check", text(address)))
            val result = try { flow.check(address, n == 0 && moved < 4) } catch (e: Stall.Moved) {
                url = parse(URL(url, e.to).toString())
                name = host(url.host)
                list = addresses(name)
                moved++
                line(job, JSONObject().put("moved", url.toString()))
                continue
            }
            line(job, result.put("attempt", n % 2 + 1).put("at", text(address)))
            // it did not even connect: once more is of no use
            if (n % 2 == 0 && result.optString("stage") != "connect") { first = result; n++; continue }
            val broken = listOfNotNull(first, result).filter { it.optString("finish") in listOf("stall", "reset", "cut") }
            if (broken.size == 2 && !job.stopped) part(job, url, name, address, broken)
            line(job, JSONObject().put("judge", text(address)))
            first = null
            n = n / 2 * 2 + 2
        }
    }

    /** The control: 8 KB from behind the place where the stream broke, over a new connection. */
    private fun part(job: Job, url: URL, name: String, address: InetAddress, broken: List<JSONObject>) {
        val length = broken.maxOf { it.optLong("length", -1) }
        val got = broken.maxOf { it.optLong("bytes") }
        val from = when {
            length < 0 || length >= 73_728 -> 65_536L
            length - got >= 2048 -> maxOf(got, length - 8192)
            else -> return
        }
        val flow = Stall(url, name, from = from)
        job.flow = flow
        if (!job.stopped) line(job, flow.check(address, false).put("part", from))
    }

    private fun parse(raw: String): URL {
        val text = raw.trim()
        val url = URL(if (text.contains("://")) text else "https://$text")
        require(url.protocol == "http" || url.protocol == "https") { "url" }
        return url
    }

    private fun addresses(name: String): List<InetAddress> = InetAddress.getAllByName(name.trim('[', ']')).toList().let { all -> all.filter { it is Inet4Address }.take(2) + all.filter { it is Inet6Address }.take(1) }

    private fun tls(job: Job, host: String, port: Int) {
        val address = InetAddress.getByName(host)
        line(job, JSONObject().put("ip", text(address)))
        var trusted = true
        val problem = try { handshake(job, address, host, port, SSLContext.getDefault()); "" } catch (e: javax.net.ssl.SSLException) {
            if (generateSequence<Throwable>(e) { it.cause }.none { it is java.security.cert.CertificateException || it is java.security.cert.CertPathValidatorException }) throw e
            trusted = false
            reason(e)
        }
        // only to show the certificate that is not trusted: nothing is sent over this connection
        if (!trusted) handshake(job, address, host, port, SSLContext.getInstance("TLS").apply { init(null, arrayOf(ANY), null) }, problem)
    }

    private fun handshake(job: Job, address: InetAddress, host: String, port: Int, context: SSLContext, problem: String = "") {
        val start = System.nanoTime()
        Socket().use { plain ->
            plain.connect(InetSocketAddress(address, port), 8000)
            plain.soTimeout = 8000
            val tcp = ms(start)
            (context.socketFactory.createSocket(plain, host, port, true) as SSLSocket).use { socket ->
                if (!LITERAL.matches(host) && Build.VERSION.SDK_INT >= 24) socket.sslParameters = socket.sslParameters.apply { serverNames = listOf(SNIHostName(host)) }
                socket.startHandshake()
                val cert = socket.session.peerCertificates.first() as X509Certificate
                val names = try { cert.subjectAlternativeNames?.mapNotNull { it[1] as? String } } catch (_: Exception) { null } ?: emptyList()
                val fits = javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier().verify(host, socket.session)
                line(job, JSONObject().put("tcp", tcp).put("ms", ms(start)).put("version", socket.session.protocol).put("cipher", socket.session.cipherSuite)
                    .put("subject", cn(cert.subjectX500Principal.name)).put("issuer", cn(cert.issuerX500Principal.name)).put("names", JSONArray(names.take(20)))
                    .put("until", cert.notAfter.time / 1000).put("trusted", problem.isEmpty()).put("fits", fits))
            }
        }
    }

    companion object {
        private val IP4 = Regex("\\d{1,3}(\\.\\d{1,3}){3}")
        val MAC = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
        private val LITERAL = Regex("[0-9.]+|.*:.*")
        private val PING = Regex("icmp_seq=(\\d+).*time[=<]([\\d.]+)")
        private val HOP = Regex("[Ff]rom ([0-9A-Fa-f.:]+)")
        private val EXTERNAL4 = listOf("https://ipv4-internet.yandex.net/api/v0/ip", "https://api.ipify.org")
        private val EXTERNAL6 = listOf("https://ipv6-internet.yandex.net/api/v0/ip", "https://api6.ipify.org")
        var pingPath = "/system/bin/ping"

        private val ANY = @android.annotation.SuppressLint("CustomX509TrustManager") object : X509TrustManager {
            @android.annotation.SuppressLint("TrustAllX509TrustManager") override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) { }
            @android.annotation.SuppressLint("TrustAllX509TrustManager") override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) { }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        private fun pingOf(address: InetAddress) = if (address is Inet6Address) pingPath + "6" else pingPath
        private fun ms(start: Long) = ((System.nanoTime() - start) / 1_000_000).toInt()
        private fun inside(lan: Lan, ip: String) = try { number(InetAddress.getByName(ip)) and mask(lan.prefix) == number(lan.ip) and mask(lan.prefix) } catch (_: Exception) { false }
        fun number(ip: InetAddress): Long = ip.address.fold(0L) { sum, b -> sum shl 8 or (b.toLong() and 255) }
        fun mask(prefix: Int): Long = (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        fun address(n: Long): InetAddress = InetAddress.getByAddress(byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte()))
        fun text(address: InetAddress) = (address.hostAddress ?: "").substringBefore('%')
        fun mac(bytes: ByteArray) = bytes.joinToString(":") { "%02X".format(it) }

        /** A name or an address for a command or a query: nothing that could be an option. */
        fun host(raw: String): String {
            var text = raw.trim().substringAfter("://").substringBefore('/').trim('[', ']')
            if (!text.contains(':') || text.count { it == ':' } == 1) text = text.substringBefore(':')
            val name = if (LITERAL.matches(text)) text else IDN.toASCII(text)
            require(name.length in 1..253 && name.matches(Regex("[A-Za-z0-9_:][A-Za-z0-9._:-]*"))) { "host" }
            return name
        }

        fun reverse(ip: InetAddress): String = if (ip is Inet4Address) ip.address.reversed().joinToString(".") { (it.toInt() and 255).toString() } + ".in-addr.arpa"
            else ip.address.reversed().joinToString(".") { "%x.%x".format(it.toInt() and 15, it.toInt() shr 4 and 15) } + ".ip6.arpa"

        fun publicIp(text: String, six: Boolean): String? {
            val ip = text.trim().trim('"')
            if (!ip.matches(if (six) Regex("[0-9A-Fa-f:]*:[0-9A-Fa-f:]+") else Regex("\\d{1,3}(\\.\\d{1,3}){3}"))) return null
            val address = InetAddress.getByName(ip)
            return if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress || address.isAnyLocalAddress) null else text(address)
        }

        fun magic(mac: String): ByteArray {
            val bytes = mac.split(":").map { it.toInt(16).toByte() }.toByteArray()
            return ByteArray(6) { -1 } + (1..16).map { bytes }.reduce { a, b -> a + b }
        }

        /** Node status of NetBIOS (Windows, Samba): name and MAC; unlike the ARP table, Android does not hide it. */
        fun netbios(socket: DatagramSocket, address: InetAddress, port: Int): Pair<String, String>? {
            val ask = byteArrayOf(0x4d, 0x44, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0x20) + "CK".toByteArray() + ByteArray(30) { 'A'.code.toByte() } + byteArrayOf(0, 0, 0x21, 0, 1)
            socket.soTimeout = 700
            socket.send(DatagramPacket(ask, ask.size, address, port))
            val packet = DatagramPacket(ByteArray(1024), 1024)
            try { socket.receive(packet) } catch (_: SocketTimeoutException) { return null }
            val data = packet.data
            if (packet.address != address || packet.length < 57 || data[0] != ask[0] || data[1] != ask[1]) return null
            val count = data[56].toInt() and 255
            val end = 57 + count * 18
            if (packet.length < end + 6) return null
            val name = (0 until count).map { 57 + it * 18 }.firstOrNull { data[it + 15].toInt() == 0 && data[it + 16].toInt() and 0x80 == 0 }
                ?.let { String(data, it, 15, Charsets.ISO_8859_1).trim() } ?: return null
            val mac = data.copyOfRange(end, end + 6)
            return name to if (mac.all { it.toInt() == 0 }) "" else mac(mac) // Samba gives zeros
        }

        fun about(xml: String): JSONObject {
            val get = { tag: String -> Regex("<$tag>\\s*([^<]{1,200})</$tag>").find(xml)?.groupValues?.get(1)?.trim()
                ?.replace("&lt;", "<")?.replace("&gt;", ">")?.replace("&quot;", "\"")?.replace("&apos;", "'")?.replace("&amp;", "&") ?: "" }
            val json = JSONObject()
            mapOf("upnp" to "friendlyName", "maker" to "manufacturer", "model" to "modelName").forEach { (key, tag) -> get(tag).let { if (it.isNotEmpty()) json.put(key, it) } }
            return json
        }

        private fun read(url: URL, network: Network?, timeout: Int): String {
            val c = (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            c.connectTimeout = timeout; c.readTimeout = timeout; c.instanceFollowRedirects = false
            try {
                val out = ByteArrayOutputStream()
                c.inputStream.use { input -> val buffer = ByteArray(8192); while (out.size() < 65536) { val n = input.read(buffer); if (n < 0) break; out.write(buffer, 0, n) } }
                return out.toString("UTF-8")
            } finally { c.disconnect() }
        }

        /** The beginning of a page, also of an error: {code, server, body}. */
        private fun page(url: URL, network: Network?): JSONObject {
            val c = (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            c.connectTimeout = 1500; c.readTimeout = 2500; c.instanceFollowRedirects = false
            c.setRequestProperty("Accept-Encoding", "identity"); c.setRequestProperty("Connection", "close")
            try {
                val code = c.responseCode
                val out = ByteArrayOutputStream()
                try {
                    (if (code >= 400) c.errorStream else c.inputStream)?.use { input ->
                        val buffer = ByteArray(4096)
                        while (out.size() < 8192) { val n = input.read(buffer); if (n < 0) break; out.write(buffer, 0, n) }
                    }
                } catch (_: java.io.IOException) { } // what has come is enough
                return JSONObject().put("code", code).put("server", c.getHeaderField("Server") ?: "").put("body", out.toString("UTF-8").take(8192))
            } finally { c.disconnect() }
        }

        private fun cn(name: String) = Regex("(?:^|,)CN=((?:\\\\.|[^,])+)").find(name)?.groupValues?.get(1)?.replace("\\", "") ?: name

        /** A code the page has words for, or the text of the system. */
        fun reason(e: Throwable): String = when {
            e is java.net.UnknownHostException -> "unknown_host"
            e is SocketTimeoutException -> "timeout"
            e is java.net.ConnectException && e.message?.contains("refused", true) == true -> "refused"
            generateSequence(e) { it.cause }.any { it.message?.contains("ECONNRESET") == true || it.message?.contains("Connection reset") == true } -> "reset"
            e is IllegalArgumentException -> "input"
            e is IllegalStateException -> e.message ?: "error"
            else -> (e.message ?: e.javaClass.simpleName).take(200)
        }

        // the list of IEEE from the package oui-data (BSD-2-Clause, silverwind): "AABBCCName" by lines
        fun vendors(context: Context): Map<String, String> = try {
            GZIPInputStream(context.assets.open("oui.bin")).bufferedReader().useLines { lines -> lines.associate { it.take(6) to it.drop(6) } }
        } catch (_: Exception) { emptyMap() }
    }
}

/** A query to a chosen server: Android itself asks only the servers of the network. */
object Dns {
    class Record(val name: String, val type: String, val ttl: Long, val value: String, val texts: List<String> = emptyList())
    private val types = mapOf("A" to 1, "NS" to 2, "CNAME" to 5, "SOA" to 6, "PTR" to 12, "MX" to 15, "TXT" to 16, "AAAA" to 28, "SRV" to 33)

    /** One packet with several questions of mDNS. */
    fun question(names: List<String>, type: String): ByteArray {
        val out = ByteArrayOutputStream()
        fun short(n: Int) { out.write(n shr 8); out.write(n and 255) }
        short(0); short(0); short(names.size); short(0); short(0); short(0)
        names.forEach { name ->
            name.split('.').forEach { label -> out.write(label.length); out.write(label.toByteArray()) }
            out.write(0); short(types.getValue(type)); short(1)
        }
        return out.toByteArray()
    }

    fun query(server: InetAddress, port: Int, name: String, type: String, timeout: Int, bind: (DatagramSocket) -> Unit = { }): List<Record> {
        val number = types[type] ?: throw IllegalArgumentException("type")
        val id = (Math.random() * 65536).toInt()
        val out = ByteArrayOutputStream()
        fun short(n: Int) { out.write(n shr 8); out.write(n and 255) }
        short(id); short(0x0100); short(1); short(0); short(0); short(0)
        name.trimEnd('.').split('.').forEach { label ->
            require(label.length in 1..63) { "host" }
            out.write(label.length); out.write(label.toByteArray())
        }
        out.write(0); short(number); short(1)
        DatagramSocket().use { socket ->
            bind(socket)
            val ask = out.toByteArray()
            val end = System.nanoTime() + timeout * 1_000_000L
            socket.send(DatagramPacket(ask, ask.size, server, port))
            while (true) {
                val left = ((end - System.nanoTime()) / 1_000_000).toInt()
                if (left <= 0) throw SocketTimeoutException()
                socket.soTimeout = left
                val packet = DatagramPacket(ByteArray(4096), 4096)
                socket.receive(packet)
                // mDNS answers may have a zero id
                val got = (packet.data[0].toInt() and 255 shl 8) or (packet.data[1].toInt() and 255)
                if (packet.address == server && packet.length >= 12 && (got == id || port == 5353)) return parse(packet.data.copyOf(packet.length))
            }
        }
    }

    /** [all] - also what a server adds to the answers. */
    fun parse(data: ByteArray, all: Boolean = false): List<Record> {
        fun u8(at: Int) = data[at].toInt() and 255
        fun u16(at: Int) = u8(at) shl 8 or u8(at + 1)
        fun name(from: Int): Pair<String, Int> {
            val labels = ArrayList<String>()
            var at = from
            var next = -1
            var jumps = 0
            while (true) {
                val length = u8(at)
                if (length == 0) { if (next < 0) next = at + 1; break }
                if (length and 0xC0 == 0xC0) {
                    if (next < 0) next = at + 2
                    if (++jumps > 20) throw IllegalStateException("bad_answer")
                    at = length and 0x3F shl 8 or u8(at + 1)
                    continue
                }
                labels.add(String(data, at + 1, length))
                at += length + 1
            }
            return labels.joinToString(".") to next
        }
        when (u8(3) and 15) { 0 -> { } 3 -> throw IllegalStateException("no_name"); else -> throw IllegalStateException("dns_error") }
        var at = 12
        repeat(u16(4)) { at = name(at).second + 4 }
        val list = ArrayList<Record>()
        repeat(u16(6) + if (all) u16(8) + u16(10) else 0) {
            val (owner, start) = name(at)
            val type = u16(start)
            val ttl = (u16(start + 4).toLong() shl 16) or u16(start + 6).toLong()
            val length = u16(start + 8)
            val body = start + 10
            val value = when (type) {
                1, 28 -> Net.text(InetAddress.getByAddress(data.copyOfRange(body, body + length)))
                2, 5, 12 -> name(body).first
                15 -> "${u16(body)} ${name(body + 2).first}"
                16 -> { val text = StringBuilder(); var p = body; while (p < body + length) { val n = u8(p); text.append(String(data, p + 1, n)); p += n + 1 }; text.toString() }
                33 -> "${u16(body)} ${u16(body + 2)} ${u16(body + 4)} ${name(body + 6).first}"
                6 -> { val (first, second) = name(body); first + " " + name(second).first }
                else -> ""
            }
            val title = types.entries.firstOrNull { it.value == type }?.key
            val texts = ArrayList<String>()
            if (type == 16) { var p = body; while (p < body + length) { val n = u8(p); if (n > 0) texts.add(String(data, p + 1, n)); p += n + 1 } }
            if (title != null) list.add(Record(owner, title, ttl, value, texts))
            at = body + length
        }
        return list
    }
}
