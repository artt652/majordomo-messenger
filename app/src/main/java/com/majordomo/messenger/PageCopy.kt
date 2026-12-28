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
import okhttp3.Cache
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The last page of "Messages" as the server gave it: shown when the server cannot be reached.
 * It is served under its own address, so its scripts go on and catch up when the connection is back.
 * Its scripts and styles are kept too: a page waits for them, and a silent network would hold it for minutes.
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
    private const val MAX_PARTS = 80

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private val main = Handler(Looper.getMainLooper())
    private val threads = Executors.newCachedThreadPool()
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
    }
    // not in the cache directory: the system clears it when it likes
    private val parts: OkHttpClient by lazy {
        client.newBuilder().cache(Cache(File(context.noBackupFilesDir, "page_parts"), 30_000_000))
            // what the server says about keeping is for browsers: here a file is always kept and always checked
            .addNetworkInterceptor { chain ->
                chain.proceed(chain.request()).newBuilder().removeHeader("Pragma").removeHeader("Expires").removeHeader("Vary").header("Cache-Control", "max-age=0").build()
            }.build()
    }
    private val keeping = Any()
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
        prefs.edit().remove("url").remove("code").apply()
        file.delete()
        threads.execute { try { parts.cache?.evictAll() } catch (_: Exception) { } }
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
                        isMessages(html) && html.length < MAX_SIZE -> { save(page, html); threads.execute { keepParts(page, html, userAgent, cookie) }; Result.SAVED }
                        else -> { if (clean(url) == page) delete(); Result.OTHER }
                    }
                }
            } catch (_: Exception) { Result.FAILED }
            main.post { done(result) }
        }
    }

    /** Version of the page code in the saved copy; empty with an older module. */
    val code: String get() = prefs.getString("code", "") ?: ""

    /** Scripts and styles of the page, and fonts of the styles. What has not changed is not loaded again. */
    private fun keepParts(page: String, html: String, userAgent: String, cookie: String): Unit = synchronized(keeping) {
        val base = page.toHttpUrlOrNull() ?: return
        val seen = HashSet<HttpUrl>()
        fun keep(from: HttpUrl, link: String): String? {
            val url = from.resolve(link.replace("&amp;", "&")) ?: return null
            if (seen.size >= MAX_PARTS || !seen.add(url)) return null
            return try {
                val request = Request.Builder().url(url).header("User-Agent", userAgent)
                if (origin(url.toString()) == origin(page)) request.header("Cookie", cookie)
                parts.newCall(request.build()).execute().use { it.body?.string() } // read to the end, else it is not kept
            } catch (_: Exception) { null }
        }
        // a style may bring other styles, and scripts wait for all of them
        fun keepStyle(from: HttpUrl, link: String) {
            val text = keep(from, link) ?: return
            val at = from.resolve(link.replace("&amp;", "&")) ?: return
            IMPORT.findAll(text).forEach { keepStyle(at, it.groupValues[1]) }
            FONT.findAll(text).forEach { keep(at, it.groupValues[1]) }
        }
        TAG.findAll(html).forEach { tag ->
            val style = tag.groupValues[1].equals("link", true)
            if (style && !tag.value.contains("stylesheet", true)) return@forEach
            val link = LINK.find(tag.value)?.groupValues?.get(2) ?: return@forEach
            if (style) keepStyle(base, link) else keep(base, link)
        }
    }

    /** A part of the page kept with the copy; null - there is no such, WebView looks for it itself. A script or a style must not be waited for. */
    fun part(address: String): WebResourceResponse? = kept(address) ?: if (Uri.parse(address).path?.let { it.endsWith(".js") || it.endsWith(".css") } == true && partsKept())
        WebResourceResponse("text/plain", "utf-8", 504, "Not kept", mapOf("Cache-Control" to "no-store"), ByteArray(0).inputStream()) else null

    // a copy made by an older version has no parts: they may be in the cache of WebView
    private fun partsKept() = try { parts.cache?.urls()?.hasNext() == true } catch (_: Exception) { false }

    private fun kept(address: String): WebResourceResponse? = try {
        parts.newCall(Request.Builder().url(address).cacheControl(CacheControl.FORCE_CACHE).build()).execute().use { response ->
            val body = response.body
            if (!response.isSuccessful || body == null) null
            else WebResourceResponse(body.contentType()?.let { it.type + "/" + it.subtype } ?: "application/octet-stream", body.contentType()?.charset()?.name() ?: "utf-8",
                200, "OK", mapOf("Cache-Control" to "no-store", "Access-Control-Allow-Origin" to "*"), body.bytes().inputStream())
        }
    } catch (_: Exception) { null }

    /** There is no network at all: nothing to wait for. */
    fun noNetwork(): Boolean = try {
        (context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).activeNetwork == null
    } catch (_: Exception) { false }

    // not the page that asks for a key
    private fun isMessages(html: String) = html.contains("id=\"tm_list\"") && !html.contains("class=\"tg-lock\"")

    private fun clean(address: String): String {
        val uri = Uri.parse(address)
        val builder = uri.buildUpon().clearQuery().fragment(null)
        for (name in uri.queryParameterNames) if (name != "chat") uri.getQueryParameters(name).forEach { builder.appendQueryParameter(name, it) }
        return builder.build().toString()
    }

    private val TAG = Regex("<(script|link)\\s[^>]*>", RegexOption.IGNORE_CASE)
    private val LINK = Regex("\\s(src|href)\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
    private val FONT = Regex("url\\([\"']?([^)\"']+\\.woff2[^)\"']*)[\"']?\\)")
    private val IMPORT = Regex("@import\\s+(?:url\\(\\s*)?[\"']?([^\"')\\s;]+)")
    private val CODE = Regex("data-code=\"([^\"]*)\"")

    @Synchronized private fun save(page: String, html: String) {
        val fresh = File(file.path + ".new")
        fresh.writeText(html)
        if (fresh.renameTo(file)) prefs.edit().putString("url", page).putString("code", CODE.find(html)?.groupValues?.get(1) ?: "").apply()
    }

    fun response(): WebResourceResponse? {
        val html = try { file.readText() } catch (_: Exception) { return null }
        val head = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(html) ?: Regex("<!doctype[^>]*>", RegexOption.IGNORE_CASE).find(html)
        val at = if (head == null) 0 else head.range.last + 1
        return WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"),
            (html.substring(0, at) + HEAD + html.substring(at)).byteInputStream())
    }
}
