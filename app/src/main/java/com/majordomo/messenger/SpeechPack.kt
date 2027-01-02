package com.majordomo.messenger

import android.content.Context
import android.os.Handler
import android.os.Looper
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/** Engines of speech on the device. They are not in the APK: loaded by the user's button, each file checked by its sum. */
object SpeechPack {
    /** [size] and [sha256] are of the file as it is loaded; ".gz" is unpacked. */
    private class Item(val name: String, val url: String, val size: Int, val sha256: String)
    private class Pack(val id: String, val items: List<Item>) {
        var loading = false
        var done = 0L
        /** A string resource: why it has failed. */
        var error = 0
        val size get() = items.sumOf { it.size.toLong() }
    }

    private const val RAW = "https://raw.githubusercontent.com/"
    private val packs = listOf(
        Pack("stt", listOf(
            Item("tinyasr.wasm", RAW + "dkaraush/tinyasr/1aeee83863b9fd795a8b994965d379735dfdab67/web/tinyasr.wasm", 1_087_561, "5affc51b68e54fbfe0038413557565fa387c620930b450ea6370bdfc7f7953a7"),
            Item("tinyasr-relaxed.wasm", RAW + "dkaraush/tinyasr/1aeee83863b9fd795a8b994965d379735dfdab67/web/tinyasr-relaxed.wasm", 1_082_719, "6e5703984f7df7751ee7a5e937fe02cfc422d8df75a2dde40fbc4f4ad2548e15"),
            Item("vad.onnx", RAW + "dkaraush/tinyasr/1aeee83863b9fd795a8b994965d379735dfdab67/models/silero_vad.onnx.gz", 1_936_861, "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13"),
            Item("model.tzf", RAW + "dkaraush/tinyasr/1aeee83863b9fd795a8b994965d379735dfdab67/models/en-ru-uk.tzf.gz", 33_400_935, "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53"),
        )),
        Pack("tts", listOf(
            Item("voice.wasm", RAW + "artt652/majordomo-messenger/5b7ea691e02f21a8305cab90c3289f54a174f9fb/speech/voice.wasm", 33_000, "fe9cb52208bf43b048c37b28dcd6a9b124b47f75d6a87528d6c070119eff6541"),
            Item("voice-relaxed.wasm", RAW + "artt652/majordomo-messenger/5b7ea691e02f21a8305cab90c3289f54a174f9fb/speech/voice-relaxed.wasm", 32_937, "fbd8b2d750be4b3976814ed84dc115a95b684cb9aae3d58412aee644601f7b2d"),
            Item("snt_g2p.js", RAW + "artt652/majordomo-messenger/5b7ea691e02f21a8305cab90c3289f54a174f9fb/speech/snt_g2p.js", 72_608, "3a4ada6f01bb2110e921d4920c2b8b48311d171c8ee891af7a53907556334b06"),
            Item("snt_g2p.wasm", RAW + "artt652/majordomo-messenger/5b7ea691e02f21a8305cab90c3289f54a174f9fb/speech/snt_g2p.wasm", 346_363, "abc3af633f3822bf211116435fed97c8f716b1c5a3f33c7c2745256ebf6c58e3"),
            Item("snt_g2p.data", RAW + "artt652/majordomo-messenger/5b7ea691e02f21a8305cab90c3289f54a174f9fb/speech/snt_g2p.data.gz", 1_424_311, "563f7d369bf4239432e16abc677066470b973dd388e9f6e1ddd29c49e93f62cf"),
            Item("ru_dict", RAW + "artt652/majordomo-messenger/5b7ea691e02f21a8305cab90c3289f54a174f9fb/speech/ru_dict.gz", 4_822_128, "ab46500f29757283d0446615162e201624655c7db22d7fe101137f2cf7fc9e97"),
            Item("front_f16.bin", RAW + "artt652/sanotts-engine/42c0cb7828761b94d6f4a880a19c2f4a1cdcbfb2/voices/irina/front_f16.bin", 1_672_654, "3db732e4193df20f450e8b4e861f89fcb9af824ce4293dac1a878c0ee8cc3625"),
            Item("dec_f16.bin", RAW + "artt652/sanotts-engine/42c0cb7828761b94d6f4a880a19c2f4a1cdcbfb2/voices/irina/dec_f16.bin", 2_001_058, "d2f408e7a4c5bdf3686d104a3468851fefd943fa963e6907c8426cebeece4cf1"),
        )),
    )

    private lateinit var folder: File
    private val main = Handler(Looper.getMainLooper())
    private val thread = Executors.newSingleThreadExecutor { Thread(it, "speech").apply { isDaemon = true } }
    private val client by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).followSslRedirects(false).build()
    }
    @Volatile private var stopped = false
    @Volatile private var call: Call? = null
    var onChange: (() -> Unit)? = null

    fun init(context: Context) {
        // can be loaded again, so it is not for a backup
        if (!this::folder.isInitialized) folder = File(context.applicationContext.noBackupFilesDir, "speech")
    }

    /** A loaded file for the page; the name comes from the page, so only known ones. */
    fun file(name: String): File? = packs.flatMap { it.items }.firstOrNull { it.name == name }?.let { ready(it) }

    // another sum in the name after an update of the app: the old file is not taken
    private fun target(item: Item) = File(folder, item.sha256.take(12) + "-" + item.name)
    private fun ready(item: Item) = target(item).takeIf { it.isFile }

    fun state(): JSONArray = JSONArray().apply {
        for (pack in packs) put(JSONObject().put("id", pack.id).put("size", pack.size).put("loading", pack.loading)
            .put("ready", pack.items.all { ready(it) != null }).put("done", pack.done).put("error", pack.error))
    }

    fun load(id: String) {
        val pack = packs.firstOrNull { it.id == id } ?: return
        if (packs.any { it.loading }) return
        stopped = false
        pack.loading = true
        pack.error = 0
        pack.done = 0
        onChange?.invoke()
        thread.execute {
            val error = try { loadAll(pack); 0 } catch (_: Damaged) { R.string.speech_damaged } catch (e: IOException) {
                if (stopped) 0 else if (folder.usableSpace < 100_000_000L) R.string.speech_no_space else R.string.speech_no_connection
            }
            main.post { pack.loading = false; pack.error = error; onChange?.invoke() }
        }
    }

    fun stop() { stopped = true; call?.cancel() }

    fun remove(id: String) {
        val pack = packs.firstOrNull { it.id == id && !it.loading } ?: return
        for (item in pack.items) { target(item).delete(); part(item).delete() }
        pack.error = 0
        onChange?.invoke()
    }

    private class Damaged : IOException()
    private fun part(item: Item) = File(folder, item.sha256.take(12) + ".part")

    private fun loadAll(pack: Pack) {
        folder.mkdirs()
        // files of older versions of the app
        val known = packs.flatMap { it.items }.flatMap { listOf(target(it).name, part(it).name) }.toSet()
        folder.listFiles()?.forEach { if (it.name !in known) it.delete() }
        var before = 0L
        for (item in pack.items) {
            if (ready(item) == null) loadOne(item) { progress(pack, before + it) }
            before += item.size
            progress(pack, before)
        }
    }

    private var told = 0L
    private fun progress(pack: Pack, done: Long) {
        pack.done = done
        val now = System.currentTimeMillis()
        if (now - told in 0 until 300) return
        told = now
        main.post { onChange?.invoke() }
    }

    private fun loadOne(item: Item, progress: (Long) -> Unit) {
        val part = part(item)
        if (part.length() > item.size) part.delete()
        if (part.length() < item.size) download(item, part, progress)
        if (part.length() != item.size.toLong() || sum(part) != item.sha256) { part.delete(); throw Damaged() }
        val target = target(item)
        if (item.url.endsWith(".gz")) {
            val open = File(folder, part.name + ".open")
            GZIPInputStream(part.inputStream().buffered(65536), 65536).use { input -> open.outputStream().use { input.copyTo(it, 65536) } }
            if (!open.renameTo(target)) throw IOException("rename")
            part.delete()
        } else if (!part.renameTo(target)) throw IOException("rename")
    }

    private fun download(item: Item, part: File, progress: (Long) -> Unit) {
        if (stopped) throw IOException("stopped")
        val from = part.length()
        val request = Request.Builder().url(item.url).header("Accept-Encoding", "identity")
        if (from > 0) request.header("Range", "bytes=$from-")
        val call = client.newCall(request.build()).also { this.call = it }
        call.execute().use { response ->
            if (!response.isSuccessful) { if (response.code == 416) part.delete(); throw IOException("HTTP ${response.code}") }
            val more = response.code == 206
            var done = if (more) from else 0L
            FileOutputStream(part, more).use { output ->
                val input = response.body!!.byteStream()
                val buffer = ByteArray(65536)
                while (true) {
                    if (stopped) throw IOException("stopped")
                    val n = input.read(buffer)
                    if (n < 0) break
                    done += n
                    if (done > item.size) { output.close(); part.delete(); throw Damaged() }
                    output.write(buffer, 0, n)
                    progress(done)
                }
            }
        }
    }

    private fun sum(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
