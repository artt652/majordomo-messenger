package com.majordomo.messenger

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceResponse
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The last page of "Messages" as the server gave it: shown when the server cannot be reached.
 * It is served under its own address, so its scripts go on and catch up when the connection is back.
 */
@SuppressLint("StaticFieldLeak") // application context only
object PageCopy {
    enum class Result { SAVED, OTHER, FAILED }

    /** Set in the document of a copy, see [state]. */
    const val MARK = "__majordomoCopy"
    private const val HEAD = "<script>window.$MARK=true;addEventListener('error',function(e){" +
        "if(e.target&&e.target.tagName=='SCRIPT')window.${MARK}Broken=true},true)</script>"
    private const val CONNECT_TIMEOUT = 3_000
    private const val PROBE_TIMEOUT = 4_000L
    private const val MAX_SIZE = 20_000_000

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private val main = Handler(Looper.getMainLooper())
    private val threads = Executors.newCachedThreadPool()
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
    }
    private val file: File get() = File(context.noBackupFilesDir, "messages.html")

    fun init(from: Context) {
        if (::context.isInitialized) return
        context = from.applicationContext
        prefs = context.getSharedPreferences("page_copy", Context.MODE_PRIVATE)
    }

    val url: String get() = prefs.getString("url", "") ?: ""

    fun origin(url: String): String {
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase() ?: return ""
        val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
        return scheme + "://" + (uri.host ?: "").lowercase() + ":" + port
    }

    fun has(address: String): Boolean = url.isNotEmpty() && origin(url) == origin(address) && file.exists()

    fun delete() {
        prefs.edit().remove("url").apply()
        file.delete()
    }

    /** Is the server there? A quick check: WebView itself may wait for minutes. */
    fun reachable(address: String, done: (Boolean) -> Unit) {
        val uri = Uri.parse(address)
        val port = if (uri.port > 0) uri.port else if (uri.scheme == "https") 443 else 80
        if (!System.getProperty("http.proxyHost").isNullOrEmpty()) { main.post { done(true) }; return }
        var answered = false
        val answer = { ok: Boolean -> if (!answered) { answered = true; done(ok) } }
        main.postDelayed({ answer(false) }, PROBE_TIMEOUT) // a name may be looked up for long
        threads.execute {
            val ok = try {
                Socket().use { it.connect(InetSocketAddress((uri.host ?: "").trim('[', ']'), port), CONNECT_TIMEOUT) }
                true
            } catch (_: Exception) { false }
            main.post { answer(ok) }
        }
    }

    /** Take a fresh copy of the page. */
    fun fetch(address: String, userAgent: String, done: (Result) -> Unit = {}) {
        val page = clean(address)
        val cookie = CookieManager.getInstance().getCookie(page) ?: ""
        threads.execute {
            val result = try {
                val request = Request.Builder().url(page).header("User-Agent", userAgent).header("Cookie", cookie).build()
                client.newCall(request).execute().use { response ->
                    val html = if (response.isSuccessful) response.body?.string() ?: "" else null
                    when {
                        html == null -> Result.FAILED
                        isMessages(html) && html.length < MAX_SIZE -> { save(page, html); Result.SAVED }
                        else -> { if (clean(url) == page) delete(); Result.OTHER }
                    }
                }
            } catch (_: Exception) { Result.FAILED }
            main.post { done(result) }
        }
    }

    // not the page that asks for a key
    private fun isMessages(html: String) = html.contains("id=\"tm_list\"") && !html.contains("class=\"tg-lock\"")

    private fun clean(address: String): String {
        val uri = Uri.parse(address)
        val builder = uri.buildUpon().clearQuery().fragment(null)
        for (name in uri.queryParameterNames) if (name != "chat") uri.getQueryParameters(name).forEach { builder.appendQueryParameter(name, it) }
        return builder.build().toString()
    }

    @Synchronized private fun save(page: String, html: String) {
        val fresh = File(file.path + ".new")
        fresh.writeText(html)
        if (fresh.renameTo(file)) prefs.edit().putString("url", page).apply()
    }

    fun response(): WebResourceResponse? {
        val html = try { file.readText() } catch (_: Exception) { return null }
        val head = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(html) ?: Regex("<!doctype[^>]*>", RegexOption.IGNORE_CASE).find(html)
        val at = if (head == null) 0 else head.range.last + 1
        return WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"),
            (html.substring(0, at) + HEAD + html.substring(at)).byteInputStream())
    }
}
