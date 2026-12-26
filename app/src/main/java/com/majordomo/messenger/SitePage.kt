package com.majordomo.messenger

import android.annotation.SuppressLint
import android.content.MutableContextWrapper
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

/**
 * The page of the server with what it needs without the activity: media controls and buttons of the notifications.
 * When the app is swiped away while the page plays, the page stays in [kept] under BackgroundSessionService,
 * and the next activity takes it back as it is. All methods must be called on the main thread.
 */
class SitePage(activity: MainActivity) {
    @SuppressLint("StaticFieldLeak") // a kept page has the application context
    companion object {
        private const val PAUSED_LIMIT = 10 * 60_000L // paused: may be continued from the notification
        private const val SILENT_LIMIT = 10_000L // nothing to play: the page may be changing tracks
        private var kept: SitePage? = null

        /** The page that plays without an activity, now of this one. */
        fun take(activity: MainActivity): SitePage? {
            val page = kept ?: return null
            kept = null
            page.main.removeCallbacks(page.finish)
            page.context.baseContext = activity
            page.bridge.owner = activity
            return page
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val app = activity.applicationContext
    private val context = MutableContextWrapper(activity)
    private val finish = Runnable { release(); gone() }
    val view = WebView(context)
    val bridge = MainActivity.PageBridge(activity)

    /** Command from a notification to the page. */
    val command: (JSONObject) -> Boolean = { json ->
        view.evaluateJavascript("window.tmAppCommand ? (window.tmAppCommand($json), true) : false") { result ->
            if (result != "true") UnreadNotifications.done(json.optString("id"), false)
        }
        true
    }

    val playing: Boolean get() = bridge.controls?.playing == true

    /** false - WebView is too old. */
    fun installControls(): Boolean {
        view.addJavascriptInterface(bridge, "MajordomoApp")
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return false
        bridge.controls = MediaControls(app) { frame, action, time ->
            view.evaluateJavascript(
                "window.__majordomoMediaCommand && window.__majordomoMediaCommand(" +
                    JSONObject.quote(frame) + "," + JSONObject.quote(action) + "," + time + ")",
                null
            )
        }.also { it.onChange = ::check }
        val script = app.resources.openRawResource(R.raw.media_session).bufferedReader().use { it.readText() }
        WebViewCompat.addDocumentStartJavaScript(view, script, setOf("*"))
        return true
    }

    /** The activity is being destroyed: the page plays on without it. */
    fun keep() {
        (view.parent as? ViewGroup)?.removeView(view)
        bridge.owner = null
        view.setDownloadListener(null)
        view.webChromeClient = WebChromeClient()
        view.webViewClient = object : WebViewClient() {
            // nobody to open other apps for
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.scheme != "http" && request.url.scheme != "https"

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                main.removeCallbacks(finish)
                finish.run()
                return true
            }
        }
        context.baseContext = app
        kept = this
        check()
    }

    // without the activity the page is needed only while it plays
    private fun check() {
        main.removeCallbacks(finish)
        if (kept !== this || playing) return
        main.postDelayed(finish, if (bridge.controls?.active == true) PAUSED_LIMIT else SILENT_LIMIT)
    }

    fun release() {
        if (kept === this) kept = null
        main.removeCallbacks(finish)
        bridge.owner = null
        bridge.controls?.release()
        bridge.controls = null
        view.destroy()
    }

    /** Nobody has the page any more: the notifications and the service go on without it or stop. */
    fun gone() {
        if (UnreadNotifications.page !== command) return
        Watch.session = false
        UnreadNotifications.pageGone()
        BackgroundSessionService.update(app)
    }
}
