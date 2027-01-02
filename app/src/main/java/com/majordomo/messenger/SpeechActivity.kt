package com.majordomo.messenger

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream

/** A check of speech on the device: how fast this phone speaks and recognizes, with the engines in a page of the app. */
class SpeechActivity : Activity() {
    companion object {
        // an address of its own: the engines are not in reach of sites
        private const val HOST = "speech.majordomo.invalid"
        private const val ASSETS = "speech/"
        private const val MICROPHONE = 701
        /** The first WebView with SIMD, which both engines need. */
        private const val WEBVIEW = 91
    }

    private lateinit var page: WebView
    private var asked: PermissionRequest? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val version = androidx.webkit.WebViewCompat.getCurrentWebViewPackage(this)?.versionName?.substringBefore('.')?.toIntOrNull()
        if (version != null && version < WEBVIEW) {
            Toast.makeText(this, getString(R.string.speech_old_webview, version, WEBVIEW), Toast.LENGTH_LONG).show()
            finish()
            return
        }
        SpeechPack.init(this)
        page = WebView(this)
        page.setBackgroundColor(Color.rgb(24, 26, 32))
        page.settings.javaScriptEnabled = true
        page.settings.allowFileAccess = false
        page.settings.allowContentAccess = false
        page.settings.mediaPlaybackRequiresUserGesture = false
        page.addJavascriptInterface(Bridge(), "Speech")
        page.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse = answer(request)
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Toast.makeText(this@SpeechActivity, R.string.speech_gone, Toast.LENGTH_LONG).show()
                finish()
                return true
            }
        }
        page.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) = runOnUiThread {
                if (request.origin.host != HOST || PermissionRequest.RESOURCE_AUDIO_CAPTURE !in request.resources) request.deny()
                else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                else {
                    asked = request
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
                }
            }
        }
        // Android 15 and later draw under the system bars
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(page) { view, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout() or androidx.core.view.WindowInsetsCompat.Type.ime())
            (view.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { it.setMargins(bars.left, bars.top, bars.right, bars.bottom); view.layoutParams = it }
            androidx.core.view.WindowInsetsCompat.CONSUMED
        }
        setContentView(page)
        SpeechPack.onChange = { page.evaluateJavascript("window.speechPacks&&speechPacks()", null) }
        page.loadUrl("https://$HOST/index.html")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != MICROPHONE) return
        val request = asked ?: return
        asked = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) else request.deny()
    }

    override fun onDestroy() {
        if (::page.isInitialized) {
            SpeechPack.onChange = null
            page.destroy()
        }
        super.onDestroy()
    }

    /** Nothing goes to the network from this page. */
    private fun answer(request: WebResourceRequest): WebResourceResponse {
        val path = request.url.path.orEmpty().removePrefix("/")
        val input: InputStream? = if (request.url.host != HOST) null else try {
            if (path.startsWith("files/")) SpeechPack.file(path.removePrefix("files/"))?.inputStream() else assets.open(ASSETS + path)
        } catch (_: java.io.IOException) { null }
        val type = when (path.substringAfterLast('.')) {
            "html" -> "text/html"
            "js" -> "text/javascript"
            "wasm" -> "application/wasm"
            else -> "application/octet-stream"
        }
        // the last two give a page threads, if WebView can do it
        val headers = mapOf("Cache-Control" to "no-store", "Cross-Origin-Opener-Policy" to "same-origin", "Cross-Origin-Embedder-Policy" to "require-corp")
        return if (input != null) WebResourceResponse(type, "utf-8", 200, "OK", headers, input)
        else WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers, ByteArrayInputStream(ByteArray(0)))
    }

    private inner class Bridge {
        /** All texts of the page: the strings whose names begin with "speech_". */
        @JavascriptInterface
        fun texts(): String {
            val texts = JSONObject()
            for (field in R.string::class.java.fields) if (field.name.startsWith("speech_")) texts.put(field.name.removePrefix("speech_"), getString(field.getInt(null)))
            return texts.toString()
        }

        @JavascriptInterface
        fun packs(): String {
            val packs = SpeechPack.state()
            for (i in 0 until packs.length()) packs.getJSONObject(i).let { if (it.getInt("error") != 0) it.put("error", getString(it.getInt("error"))) else it.put("error", "") }
            return packs.toString()
        }

        @JavascriptInterface fun load(id: String) = runOnUiThread { SpeechPack.load(id) }
        @JavascriptInterface fun stop() = SpeechPack.stop()
        @JavascriptInterface fun remove(id: String) = runOnUiThread { SpeechPack.remove(id) }

        @JavascriptInterface
        fun device(): String {
            val web = androidx.webkit.WebViewCompat.getCurrentWebViewPackage(this@SpeechActivity)
            val memory = android.app.ActivityManager.MemoryInfo().also { (getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(it) }
            return JSONObject().put("model", Build.MANUFACTURER + " " + Build.MODEL).put("android", Build.VERSION.RELEASE).put("abi", Build.SUPPORTED_ABIS.firstOrNull() ?: "")
                .put("chip", if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE)
                .put("webview", web?.versionName ?: "").put("memory", memory.totalMem).put("version", packageManager.getPackageInfo(packageName, 0).versionName ?: "").toString()
        }

        /** What changes under load: the temperature of the battery, its charge, free memory, how hot Android thinks the phone is. */
        @JavascriptInterface
        fun strain(): String {
            val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val memory = android.app.ActivityManager.MemoryInfo().also { (getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(it) }
            return JSONObject().put("temperature", (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0)
                .put("charge", battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0).put("plugged", (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0)
                .put("free", memory.availMem).put("heat", if (Build.VERSION.SDK_INT >= 29) (getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus else -1).toString()
        }

        @JavascriptInterface
        fun copy(text: String) = runOnUiThread {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(getString(R.string.speech_title), text))
            Toast.makeText(this@SpeechActivity, R.string.speech_copied, Toast.LENGTH_SHORT).show()
        }

        @JavascriptInterface
        fun keepOn(on: Boolean) = runOnUiThread { page.keepScreenOn = on }

        @JavascriptInterface fun close() = runOnUiThread { finish() }
    }
}
