package com.majordomo.messenger

import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** What other apps have shared: waits for the page, which asks for a chat and reads the files by [PATH]. */
object Share {
    class Item(val uri: Uri, val name: String)

    const val ACTION = "com.majordomo.messenger.SHARE"
    const val PATH = "/__majordomo_shared/"
    private const val KEEP = 24L * 60 * 60 * 1000
    private const val MAX_ITEMS = 30

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    }

    var text = ""
        private set
    var items: List<Item> = emptyList()
        private set
    var waiting = false
    @Volatile private var ready: Map<String, Item> = emptyMap()

    fun put(text: String, items: List<Item>) {
        this.text = text
        this.items = items
        waiting = text.isNotEmpty() || items.isNotEmpty()
    }

    /** For tmAppShare() of the page; [prepared] - the items after compressing and trimming. */
    fun message(context: Context, prepared: List<Item>): JSONObject {
        val list = JSONArray()
        val map = HashMap<String, Item>()
        for (item in prepared) {
            val key = UUID.randomUUID().toString()
            map[key] = item
            list.put(JSONObject().put("path", PATH + key).put("name", item.name)
                .put("type", type(context, item)).put("size", size(context, item.uri)))
        }
        ready = map
        return JSONObject().put("text", text).put("items", list)
    }

    fun response(context: Context, uri: Uri): WebResourceResponse {
        val item = ready[uri.lastPathSegment ?: ""]
        val stream = try { item?.let { context.contentResolver.openInputStream(it.uri) } } catch (_: Exception) { null }
        if (item == null || stream == null) return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), "".byteInputStream())
        return WebResourceResponse(type(context, item), null, 200, "OK", mapOf("Cache-Control" to "no-store"), stream)
    }

    private fun type(context: Context, item: Item): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(item.name.substringAfterLast('.', "").lowercase())
            ?: context.contentResolver.getType(item.uri) ?: "application/octet-stream"

    private fun size(context: Context, uri: Uri): Long = try {
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
    } catch (_: Exception) { -1L }

    fun textOf(intent: Intent, files: Boolean): String {
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim() ?: ""
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim() ?: ""
        return if (files || subject.isEmpty() || text.contains(subject)) text else if (text.isEmpty()) subject else "$subject\n$text"
    }

    /** Only files of other apps: a link to a private file of this app must not be sent anywhere. */
    fun streams(context: Context, intent: Intent): List<Uri> {
        val list = if (intent.action == Intent.ACTION_SEND_MULTIPLE)
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList<Uri>()
        else listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        return list.filter {
            it.scheme == ContentResolver.SCHEME_CONTENT && (it.authority ?: "").substringAfterLast('@').startsWith(context.packageName + ".").not()
        }.take(MAX_ITEMS)
    }

    /** The permission to read the files ends with the activity that got them: they are copied. */
    fun copy(context: Context, uris: List<Uri>): List<Item> {
        val folder = folder(context)
        return uris.mapIndexedNotNull { index, uri ->
            val name = nameOf(context, uri, index)
            val file = File(File(folder, index.toString()).apply { mkdirs() }, name)
            try {
                context.contentResolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it) } }
                Item(FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file), name)
            } catch (_: Exception) {
                file.delete()
                null
            }
        }
    }

    private fun folder(context: Context): File {
        val root = File(context.cacheDir, "shared")
        root.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > KEEP }?.forEach { it.deleteRecursively() }
        return File(root, UUID.randomUUID().toString())
    }

    private fun safe(name: String, index: Int): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim('.', ' ').takeLast(80).ifEmpty { "file_${index + 1}" }

    /** Files of a message for other apps: [items] - url and name. null - not all of them could be loaded. */
    fun load(context: Context, items: List<Pair<String, String>>, cookie: (String) -> String, userAgent: String): List<Uri>? {
        val folder = folder(context)
        return try {
            items.mapIndexed { index, (url, name) ->
                val file = File(File(folder, index.toString()).apply { mkdirs() }, safe(name, index))
                val request = Request.Builder().url(url).header("Cookie", cookie(url)).header("User-Agent", userAgent).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code}")
                    response.body!!.byteStream().use { input -> file.outputStream().use { input.copyTo(it) } }
                }
                FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            }
        } catch (_: Exception) {
            folder.deleteRecursively()
            null
        }
    }

    fun intent(context: Context, uris: List<Uri>, text: String): Intent {
        val types = uris.map { context.contentResolver.getType(it) ?: "application/octet-stream" }
        val type = when {
            types.isEmpty() -> "text/plain"
            types.distinct().size == 1 -> types[0]
            types.map { it.substringBefore('/') }.distinct().size == 1 -> types[0].substringBefore('/') + "/*"
            else -> "*/*"
        }
        val send = Intent(if (uris.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).setType(type)
        if (uris.size > 1) send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        else if (uris.isNotEmpty()) send.putExtra(Intent.EXTRA_STREAM, uris[0])
        if (text.isNotEmpty()) send.putExtra(Intent.EXTRA_TEXT, text)
        if (uris.isNotEmpty()) {
            send.clipData = ClipData.newUri(context.contentResolver, null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, null).apply {
            if (Build.VERSION.SDK_INT >= 24) putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, ShareActivity::class.java)))
        }
    }

    private fun nameOf(context: Context, uri: Uri, index: Int): String {
        val given = try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: Exception) { null }
        val name = safe(given ?: "", index)
        if (name.substringAfterLast('.', "").length in 1..5) return name
        val type = try { context.contentResolver.getType(uri) } catch (_: Exception) { null }
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(type) ?: return name
        return "$name.$extension"
    }
}

/** "Share" of other apps. Hands the files over to the only MainActivity, not to a second one in the task of that app. */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(FrameLayout(this).apply {
            addView(ProgressBar(this@ShareActivity), FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        })
        val uris = Share.streams(this, intent)
        val text = Share.textOf(intent, uris.isNotEmpty())
        if (uris.isEmpty()) { open(text, emptyList(), 0); return }
        Thread {
            val items = Share.copy(applicationContext, uris)
            runOnUiThread { if (!isFinishing && !isDestroyed) open(text, items, uris.size - items.size) }
        }.start()
    }

    private fun open(text: String, items: List<Share.Item>, lost: Int) {
        if (lost > 0 || (text.isEmpty() && items.isEmpty())) Toast.makeText(this, R.string.share_unreadable, Toast.LENGTH_LONG).show()
        if (text.isNotEmpty() || items.isNotEmpty()) {
            Share.put(text, items)
            startActivity(Intent(this, MainActivity::class.java).setAction(Share.ACTION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        }
        finish()
    }
}
