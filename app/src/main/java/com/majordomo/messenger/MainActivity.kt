package com.majordomo.messenger

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaMetadataRetriever
import android.view.Gravity
import android.widget.SeekBar
import android.widget.VideoView
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.AudioFormat
import android.app.DownloadManager
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.database.Cursor
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import android.view.View
import android.webkit.CookieManager
import android.webkit.ConsoleMessage
import android.webkit.DownloadListener
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Button
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.zxing.ResultPoint
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.camera.CameraSettings

class MainActivity : Activity() {
    private lateinit var launcher: WebView
    private lateinit var site: WebView
    private lateinit var page: SitePage // site and what works without the activity
    private lateinit var root: FrameLayout
    private var mediaDiagnosticsPanel: LinearLayout? = null
    private var mediaDiagnosticsToggleButton: Button? = null
    @Volatile private var mediaDiagnosticsEnabled = false
    private var mediaDiagnosticsText: TextView? = null
    private val mediaDiagnosticsLines = java.util.ArrayDeque<String>()
    private var qrScannerOverlay: FrameLayout? = null
    private var qrBarcodeView: DecoratedBarcodeView? = null
    private var qrCameraSelector: Spinner? = null
    private var selectedQrCameraIndex: Int = -1
    private var chooser: ValueCallback<Array<Uri>>? = null
    private var pendingChooserParams: WebChromeClient.FileChooserParams? = null
    private var pendingUploadLimitBytes: Long? = null
    private var pendingNativeVoiceRecording = false
    private var activeVoiceRecorder: MediaRecorder? = null
    private var activeVoiceFile: File? = null
    private var activeVoiceDialog: AlertDialog? = null
    private val activeVoiceAnimations = mutableListOf<android.animation.Animator>()
    private var pendingCaptureUri: Uri? = null
    @Volatile private var pendingNativeCameraMimeType: String? = null
    private var pendingCaptureFile: File? = null
    private data class PendingMediaRequest(
        val request: PermissionRequest,
        val resources: Array<String>
    )
    private val queuedMediaRequests = java.util.ArrayDeque<PendingMediaRequest>()
    private var pendingRequest: PermissionRequest? = null
    private var pendingResources = emptyArray<String>()
    private var pendingAndroidPermissions = emptyList<String>()
    private var permissionRequestInProgress = false
    @Volatile private var activeSiteUrl: String = ""
    private val sitePrefs by lazy { getSharedPreferences("site", Context.MODE_PRIVATE) }
    // the server that has opened at least once: from then on the start page is only the settings
    private var address: String
        get() = sitePrefs.getString("address", "") ?: ""
        set(value) { sitePrefs.edit().putString("address", value).apply() }
    private var pendingAddress: String? = null // chosen in the settings, has not opened yet
    private var opening = 0
    private var failedUrl: String? = null
    @Volatile private var copyWanted = false
    private var copyShown = false
    private var copyCode = "" // version of the page code in the shown copy
    private var serverBack = false // the server has answered while the copy was opening
    private var clearHistory = false
    private var started = false
    private var cover: LinearLayout? = null
    private var coverTitle: TextView? = null
    private var coverNote: TextView? = null
    private var coverRetry: Button? = null
    private var covered = false
    // background of "Messages" at the last start: the cover and the empty WebView have the same one
    private var look: Int
        get() = sitePrefs.getInt("look", Color.rgb(24, 26, 32))
        set(value) { sitePrefs.edit().putInt("look", value).apply() }
    private var revealing = false
    private var sharing = false
    private var loadingFiles = false
    private val ble by lazy { Ble(applicationContext, ::sendBle) }
    private var bleWanted = false
    private var bleAsked = false
    private val wifi by lazy { Wifi(applicationContext, ::sendWifi) }
    private var wifiWanted = false
    private var wifiAsked = false
    private val mqttWatch by lazy { MqttWatch({ Report.init(applicationContext); Report.mqttBroker(it) }, ::sendMqtt) }
    private var mqttWanted = false
    private val net by lazy { Net(applicationContext, ::sendNet) }
    private var netWanted = false
    private val cell by lazy { Cell(applicationContext, ::sendCell) }
    private var cellWanted = false
    private val geo by lazy { Geo(applicationContext, ::sendGeo) }
    private var geoWanted = false
    private val device by lazy { Device(applicationContext, ::sendDevice) }
    private var deviceWanted = false
    private var stepsAsked = false
    private var alwaysAsked = false
    private var shareReopened = false
    private var opened = false // there is a page worth returning to
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val retry = Runnable { reconnect() }
    private val copyPage = Runnable { takeCopy() }
    private val permissionRequestCode = 301
    private val qrCameraPermissionRequestCode = 302
    private val fileChooserCode = 401
    private val cameraCaptureCode = 402
    private val notificationPermissionRequestCode = 501
    private val voiceRecordingPermissionRequestCode = 303
    private val blePermissionRequestCode = 304
    private val wifiPermissionRequestCode = 305
    private val cellPermissionRequestCode = 306
    private val geoPermissionRequestCode = 307
    private val stepsPermissionRequestCode = 308
    private var pendingUnreadCount: Int? = null
    private var notificationsAsked = false

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION") // Keep status/navigation bar colors for devices below API 35.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Resize the app's usable area when the soft keyboard appears, as browsers do.
        @Suppress("DEPRECATION")
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        // Let Android resize the activity for the IME. Do not also apply IME
        // insets as root padding: on some devices this double-shrinks the content.
        WindowCompat.setDecorFitsSystemWindows(window, true)
        window.statusBarColor = Color.rgb(17, 19, 24)
        window.navigationBarColor = Color.rgb(17, 19, 24)
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = false

        CookieManager.getInstance().setAcceptCookie(true)
        PageCopy.init(this)
        UnreadNotifications.init(this)
        val taken = SitePage.take(this) // plays since the app was swiped away
        page = taken ?: SitePage(this)
        site = page.view
        UnreadNotifications.page = page.command
        val app = applicationContext // the page may outlive the activity
        UnreadNotifications.onLive = {
            BackgroundSessionService.update(app)
            if (UnreadNotifications.live) Push.connect() // the address and the key are known for certain now
        }
        Push.onState = { showWatch() }
        Update.init(this)
        Update.onChange = { showUpdate() }

        root = FrameLayout(this)
        // Keep the system bars clear of the WebView. Soft-keyboard resizing is
        // handled by SOFT_INPUT_ADJUST_RESIZE, not by adding the IME height again.
        root.setBackgroundColor(Color.rgb(24, 26, 32))
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val statusTop = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val navigationBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            // Android 15+ enforces edge-to-edge for targetSdk 35. In that mode
            // adjustResize alone may not shrink the content area for the IME.
            // Apply the IME inset to the root so the WebView itself is resized,
            // instead of allowing the focused input to pan the whole page upward.
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            view.setPadding(0, statusTop, 0, maxOf(navigationBottom, imeBottom))
            insets
        }
        launcher = WebView(this)

        configureWebView(launcher)
        configureWebView(site)
        site.setBackgroundColor(look)
        CookieManager.getInstance().setAcceptThirdPartyCookies(launcher, true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(site, true)

        launcher.addJavascriptInterface(PageBridge(this), "MajordomoApp")
        if (taken == null && !page.installControls()) addMediaDiagnostic("MediaControls: WebView is too old (no DOCUMENT_START_SCRIPT)")
        launcher.webChromeClient = createMediaWebChromeClient(launcher)
        launcher.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                fillSettings()
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (uri.scheme == "http" || uri.scheme == "https") {
                    openSite(uri.toString())
                    return true
                }
                if (uri.scheme == "file") return false
                return try { startActivity(Intent(Intent.ACTION_VIEW, uri)); true }
                catch (_: Exception) { true }
            }
        }

        site.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (uri.scheme == "http" || uri.scheme == "https") return false
                if (uri.scheme == "file") return false
                return try { startActivity(Intent(Intent.ACTION_VIEW, uri)); true }
                catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Не удалось открыть ссылку", Toast.LENGTH_SHORT).show()
                    true
                }
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!url.isNullOrBlank() && url.startsWith("http")) activeSiteUrl = url
                UnreadNotifications.pageStarted()
                bleScan(false)
                wifiScan(false)
                netOpen(false)
                cellOpen(false)
                geoOpen(false)
                deviceOpen(false)
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): android.webkit.WebResourceResponse? =
                when {
                    copyWanted && request.isForMainFrame && request.method == "GET" -> PageCopy.response()
                    copyWanted && request.method == "GET" -> PageCopy.part(request.url.toString())
                    request.url.path?.startsWith(Share.PATH) == true && known(request.url.toString()) -> Share.response(applicationContext, request.url)
                    else -> null
                }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                super.onReceivedError(view, request, error)
                if (request.isForMainFrame &&
                    error.errorCode != -3 &&
                    error.errorCode != WebViewClient.ERROR_UNSUPPORTED_SCHEME) {
                    pageFailed(request.url.toString(), error.description?.toString() ?: getString(R.string.page_no_connection), true)
                }
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: android.webkit.WebResourceResponse) {
                super.onReceivedHttpError(view, request, response)
                // Do not intercept 401/403: some sites use them during authentication.
                // Ignore subresource errors such as a missing image or script.
                if (request.isForMainFrame && response.statusCode >= 400 &&
                    response.statusCode != 401 && response.statusCode != 403) {
                    pageFailed(request.url.toString(), getString(R.string.page_http_error, response.statusCode), response.statusCode >= 500)
                }
            }

            override fun onReceivedSslError(view: WebView, handler: android.webkit.SslErrorHandler, error: android.net.http.SslError) {
                handler.cancel()
                if (covered) pageFailed(error.url, getString(R.string.page_ssl_error), false)
            }

            override fun onPageCommitVisible(view: WebView, url: String?) {
                super.onPageCommitVisible(view, url)
                checkPage(false)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                if (!url.isNullOrBlank() && url.startsWith("http")) {
                    if (mediaDiagnosticsEnabled) installMediaJavaScriptDiagnostics(view)
                    installNativeVoiceRecordingHook(view)
                    installNativeCameraButtonHook(view)
                    checkPage(true)
                }
            }
        }

        site.webChromeClient = createMediaWebChromeClient(site)

        site.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            try {
                val filename = android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType)
                val request = DownloadManager.Request(Uri.parse(url)).setMimeType(mimeType)
                    .addRequestHeader("User-Agent", userAgent)
                    .addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url) ?: "")
                    .setTitle(filename).setDescription("Загрузка файла")
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
                (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
                Toast.makeText(this, "Загрузка началась", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Ошибка загрузки: ${e.message}", Toast.LENGTH_LONG).show()
            }
        })

        root.addView(launcher, FrameLayout.LayoutParams(-1, -1))
        root.addView(site, FrameLayout.LayoutParams(-1, -1))
        createCover()
        createQrScannerOverlay()
        createMediaDiagnosticsUi()
        addMediaDiagnostic("Диагностика запущена. Нажмите «Диагностика», затем повторите запрос камеры или микрофона.")
        logMediaEnvironment()
        site.visibility = View.GONE
        setContentView(root)

        val launcherState = savedInstanceState?.getBundle("launcher_state")
        val siteState = savedInstanceState?.getBundle("site_state")
        if (siteState != null && taken == null) site.restoreState(siteState)
        if (taken != null) {
            activeSiteUrl = site.url ?: ""
            opened = true
            launcher.loadUrl(START_PAGE + "#wait")
            if (!openFromNotification(intent)) showSite()
            if (intent.action == ACTION_SETTINGS) showSettings()
            share()
        } else if (site.url != null) {
            activeSiteUrl = site.url ?: ""
            if (launcherState == null || launcher.restoreState(launcherState) == null) launcher.loadUrl(START_PAGE + "#wait")
            showSite()
            // the page is loaded anew: it has nothing to show yet
            if (activeSiteUrl.startsWith("http")) {
                showCover(getString(R.string.page_connecting), "", false)
                if (known(activeSiteUrl)) seek(activeSiteUrl) { }
            }
            if (!savedInstanceState!!.getBoolean("showing_site", false)) showSettings()
        } else {
            val opened = openFromNotification(intent)
            // without a known server the start page is shown; it opens the last address of older versions by itself
            launcher.loadUrl(START_PAGE + if (opened || address.isNotEmpty()) "#wait" else "")
            if (!opened) {
                if (address.isNotEmpty()) openSite(address) else BackgroundSessionService.update(this)
            }
            if (intent.action == ACTION_SETTINGS && address.isNotEmpty()) showSettings()
        }
        if (savedInstanceState == null) installFromNotification(intent)
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION") // Keep legacy WebView database setting for older WebView versions.
    private fun configureWebView(view: WebView) {
        view.setBackgroundColor(Color.rgb(24, 26, 32))
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
    }

    private fun createMediaWebChromeClient(owner: WebView): WebChromeClient {
        return object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) {
                super.onReceivedTitle(view, title)
                if (!title.isNullOrBlank()) updateUnreadBadge(parseUnreadCount(title))
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                val message = "JS console: ${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})"
                addMediaDiagnostic(message)
                return super.onConsoleMessage(consoleMessage)
            }

            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                chooser?.onReceiveValue(null)
                chooser = callback
                pendingChooserParams = params
                resolveUploadLimitBytes(view) { limitBytes ->
                    pendingUploadLimitBytes = limitBytes
                    if (pendingNativeVoiceRecording) {
                        pendingNativeVoiceRecording = false
                        startNativeVoiceRecording()
                        return@resolveUploadLimitBytes
                    }
                    val forcedCameraMime = pendingNativeCameraMimeType
                    pendingNativeCameraMimeType = null
                    if (forcedCameraMime != null && launchCameraCapture(forcedCameraMime)) {
                        return@resolveUploadLimitBytes
                    }
                    if (params.isCaptureEnabled) {
                        val mime = captureMimeType(params.acceptTypes)
                        if (mime != null && launchCameraCapture(mime)) return@resolveUploadLimitBytes
                    }
                    if (!launchFileChooser()) finishFileChooser(null)
                }
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    addMediaDiagnostic(
                        "Запрос WebView: view=${if (owner === site) "site" else if (owner === launcher) "launcher" else "unknown"}\nСтраница: ${owner.url}\nOrigin: ${request.origin}\nРесурсы: ${request.resources.joinToString()}"
                    )
                    // Chromium only permits getUserMedia on secure origins:
                    // HTTPS, plus loopback addresses which Chromium treats as trustworthy.
                    val originUri = Uri.parse(request.origin.toString())
                    val originHost = originUri.host?.lowercase()
                    val secureOrigin = originUri.scheme == "https" ||
                        (originUri.scheme == "http" &&
                            (originHost == "localhost" || originHost == "127.0.0.1" || originHost == "::1"))
                    if (!secureOrigin) {
                        addMediaDiagnostic("ОТКАЗ: небезопасный origin. origin=${request.origin}; страница=${owner.url}; схема=${originUri.scheme}; host=$originHost")
                        request.deny()
                        Toast.makeText(
                            this@MainActivity,
                            "Для микрофона и камеры откройте сервер по HTTPS. Android WebView блокирует их на обычном HTTP.",
                            Toast.LENGTH_LONG
                        ).show()
                        return@runOnUiThread
                    }
                    val resources = request.resources.filter {
                        it == PermissionRequest.RESOURCE_AUDIO_CAPTURE ||
                            it == PermissionRequest.RESOURCE_VIDEO_CAPTURE
                    }.toTypedArray()
                    if (resources.isEmpty()) {
                        addMediaDiagnostic("ОТКАЗ: нет поддерживаемых ресурсов. Запрошено: ${request.resources.joinToString()}")
                        request.deny()
                        return@runOnUiThread
                    }
                    val needed = mutableListOf<String>()
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in resources &&
                        checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                        needed.add(Manifest.permission.CAMERA)
                    }
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in resources &&
                        checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        needed.add(Manifest.permission.RECORD_AUDIO)
                    }
                    if (needed.isEmpty()) {
                        grantMediaRequest(request, resources)
                    } else if (permissionRequestInProgress) {
                        // Pages can request audio and video separately. Queue the second
                        // request instead of rejecting it while Android's dialog is visible.
                        queuedMediaRequests.addLast(PendingMediaRequest(request, resources))
                    } else {
                        startAndroidMediaPermissionRequest(request, resources, needed)
                    }
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                val iterator = queuedMediaRequests.iterator()
                while (iterator.hasNext()) {
                    if (iterator.next().request === request) iterator.remove()
                }
                if (pendingRequest === request) {
                    // Keep the Android-dialog-in-progress flag until its result arrives;
                    // otherwise another request could launch a competing system dialog.
                    pendingRequest = null
                    pendingResources = emptyArray()
                    pendingAndroidPermissions = emptyList()
                }
            }

            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                callback.invoke(origin, false, false)
            }
        }
    }

    private fun grantMediaRequest(request: PermissionRequest, resources: Array<String>) {
        try {
            request.grant(resources)
            addMediaDiagnostic("РАЗРЕШЕНО WebView: ${resources.joinToString()}")
        } catch (error: Exception) {
            addMediaDiagnostic("ОШИБКА выдачи разрешения: ${error.javaClass.simpleName}: ${error.message}")
            try { request.deny() } catch (_: Exception) {}
        }
    }

    private fun startAndroidMediaPermissionRequest(
        request: PermissionRequest,
        resources: Array<String>,
        needed: List<String>
    ) {
        pendingRequest = request
        pendingResources = resources
        pendingAndroidPermissions = needed
        permissionRequestInProgress = true
        addMediaDiagnostic("Запрос разрешений Android: origin=${request.origin}; ресурсы=${resources.joinToString()}; не хватает=${needed.joinToString()}")
        requestPermissions(needed.toTypedArray(), permissionRequestCode)
    }

    private fun processQueuedMediaRequests() {
        if (permissionRequestInProgress) return
        while (!queuedMediaRequests.isEmpty()) {
            val queued = queuedMediaRequests.removeFirst()
            val needed = mutableListOf<String>()
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in queued.resources &&
                checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.CAMERA)
            }
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in queued.resources &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.RECORD_AUDIO)
            }
            if (needed.isEmpty()) {
                grantMediaRequest(queued.request, queued.resources)
            } else {
                startAndroidMediaPermissionRequest(queued.request, queued.resources, needed)
                return
            }
        }
    }

    private fun logMediaEnvironment() {
        val provider = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WebView.getCurrentWebViewPackage()?.let { "${it.packageName} ${it.versionName} (versionCode=${if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else @Suppress("DEPRECATION") it.versionCode.toLong()})" }
                ?: "provider unavailable"
        } else {
            "Android API < 26; provider API unavailable"
        }
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val inputDevices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).joinToString {
            "type=${it.type}, product=${it.productName}"
        }.ifBlank { "(none reported)" }
        addMediaDiagnostic(
            "Среда: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}); " +
                "device=${Build.MANUFACTURER} ${Build.MODEL}; targetSdk=${applicationInfo.targetSdkVersion}; WebView=$provider"
        )
        addMediaDiagnostic(
            "Аудиосреда: mode=${audioManager.mode}; micMute=${audioManager.isMicrophoneMute}; " +
                "входы=[${inputDevices}]"
        )
    }

    private fun runNativeMicrophoneTest() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            addMediaDiagnostic("Native AudioRecord: ОТКАЗ — RECORD_AUDIO не выдан Android")
            return
        }
        Thread {
            var recorder: AudioRecord? = null
            try {
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                addMediaDiagnostic(
                    "Native audio state: mode=${audioManager.mode}; micMute=${audioManager.isMicrophoneMute}; " +
                        "musicActive=${audioManager.isMusicActive}; activeRecordings=${audioManager.activeRecordingConfigurations.map { config -> "source=${config.clientAudioSource}, session=${config.clientAudioSessionId}" }}"
                )
                val sampleRate = 16000
                val minBuffer = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuffer <= 0) {
                    addMediaDiagnostic("Native AudioRecord: getMinBufferSize вернул $minBuffer")
                    return@Thread
                }
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer, sampleRate / 2)
                )
                addMediaDiagnostic("Native AudioRecord: state=${recorder.state} (STATE_INITIALIZED=1), buffer=$minBuffer")
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    addMediaDiagnostic("Native AudioRecord: ОШИБКА — не удалось инициализировать запись")
                    return@Thread
                }
                recorder.startRecording()
                addMediaDiagnostic("Native AudioRecord: recordingState=${recorder.recordingState} (RECORDSTATE_RECORDING=3)")
                val buffer = ShortArray(maxOf(minBuffer / 2, 1024))
                val read = recorder.read(buffer, 0, buffer.size)
                addMediaDiagnostic(
                    if (read > 0) "Native AudioRecord: УСПЕХ — прочитано $read аудиосэмплов. Звук не сохранялся."
                    else "Native AudioRecord: ОШИБКА чтения, код=$read"
                )
            } catch (e: SecurityException) {
                addMediaDiagnostic("Native AudioRecord SecurityException: ${e.message}")
            } catch (e: Exception) {
                addMediaDiagnostic("Native AudioRecord ERROR: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                try { recorder?.stop() } catch (_: Exception) {}
                try { recorder?.release() } catch (_: Exception) {}
            }
        }.start()
    }

    private fun installMediaJavaScriptDiagnostics(view: WebView) {
        val script = """
            (function() {
              try {
                if (window.__majordomoMediaDiagInstalled) {
                  console.log('[MediaDiag] instrumentation already installed');
                  return;
                }
                window.__majordomoMediaDiagInstalled = true;
                console.log('[MediaDiag] installed; url=' + location.href +
                  '; secureContext=' + window.isSecureContext +
                  '; mediaDevices=' + !!(navigator.mediaDevices) +
                  '; getUserMedia=' + !!(navigator.mediaDevices && navigator.mediaDevices.getUserMedia));
                if (navigator.permissions && navigator.permissions.query) {
                  ['microphone', 'camera'].forEach(function(name) {
                    navigator.permissions.query({name:name}).then(function(p) {
                      console.log('[MediaDiag] permission ' + name + '=' + p.state);
                      p.onchange = function() { console.log('[MediaDiag] permission changed ' + name + '=' + p.state); };
                    }).catch(function(e) {
                      console.log('[MediaDiag] permission query ' + name + ' failed: ' + e.name + ': ' + e.message);
                    });
                  });
                }
                if (navigator.mediaDevices && navigator.mediaDevices.getUserMedia) {
                  var originalGum = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
                  navigator.mediaDevices.getUserMedia = function(constraints) {
                    console.log('[MediaDiag] getUserMedia called; constraints=' + JSON.stringify(constraints));
                    var started = Date.now();
                    return originalGum(constraints).then(function(stream) {
                      var tracks = stream.getTracks().map(function(t) {
                        return {kind:t.kind, enabled:t.enabled, muted:t.muted, readyState:t.readyState, label:t.label};
                      });
                      console.log('[MediaDiag] getUserMedia SUCCESS after ' + (Date.now()-started) +
                        'ms; tracks=' + JSON.stringify(tracks));
                      stream.getTracks().forEach(function(t) {
                        t.onended = function() { console.log('[MediaDiag] track ended; kind=' + t.kind); };
                        t.onmute = function() { console.log('[MediaDiag] track muted; kind=' + t.kind); };
                        t.onunmute = function() { console.log('[MediaDiag] track unmuted; kind=' + t.kind); };
                      });
                      return stream;
                    }).catch(function(e) {
                      console.log('[MediaDiag] getUserMedia FAILED after ' + (Date.now()-started) +
                        'ms; name=' + e.name + '; message=' + e.message + '; constraint=' + (e.constraint || ''));
                      throw e;
                    });
                  };
                }
                if (navigator.mediaDevices && navigator.mediaDevices.enumerateDevices) {
                  navigator.mediaDevices.enumerateDevices().then(function(devices) {
                    console.log('[MediaDiag] enumerateDevices=' + JSON.stringify(devices.map(function(d) {
                      return {kind:d.kind, label:d.label, deviceIdPresent:!!d.deviceId};
                    })));
                  }).catch(function(e) {
                    console.log('[MediaDiag] enumerateDevices FAILED: ' + e.name + ': ' + e.message);
                  });
                }
                window.addEventListener('unhandledrejection', function(event) {
                  var e = event.reason || {};
                  console.log('[MediaDiag] unhandledrejection: ' + (e.name || '') + ': ' + (e.message || String(event.reason)));
                });
              } catch (e) {
                console.log('[MediaDiag] instrumentation ERROR: ' + e.name + ': ' + e.message);
              }
            })();
        """.trimIndent()
        view.evaluateJavascript(script, null)
        addMediaDiagnostic("Установлена JS-диагностика страницы: " + (view.url ?: "(URL неизвестен)"))
    }

    private fun addMediaDiagnostic(message: String) {
        if (!mediaDiagnosticsEnabled) return
        val timestamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        val line = "$timestamp  $message"
        android.util.Log.d("MajordomoMedia", line)
        runOnUiThread {
            mediaDiagnosticsLines.addLast(line)
            while (mediaDiagnosticsLines.size > 150) mediaDiagnosticsLines.removeFirst()
            mediaDiagnosticsText?.text = mediaDiagnosticsLines.joinToString("\n\n")
        }
    }

    private fun createMediaDiagnosticsUi() {
        val density = resources.displayMetrics.density
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((14 * density).toInt(), (12 * density).toInt(), (14 * density).toInt(), (10 * density).toInt())
            setBackgroundColor(Color.rgb(25, 28, 35))
            visibility = View.GONE
            elevation = 30f
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Диагностика камеры и микрофона"
            setTextColor(Color.WHITE)
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        val close = Button(this).apply {
            text = "Закрыть"
            setOnClickListener { panel.visibility = View.GONE }
        }
        header.addView(close)
        panel.addView(header)

        val scroll = ScrollView(this)
        val logText = TextView(this).apply {
            text = "Ожидание событий…"
            setTextColor(Color.rgb(230, 233, 240))
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
        }
        mediaDiagnosticsText = logText
        scroll.addView(logText)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        actions.addView(Button(this).apply {
            text = "Тест микрофона"
            setOnClickListener { runNativeMicrophoneTest() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(Button(this).apply {
            text = "Копировать"
            setOnClickListener {
                val text = mediaDiagnosticsLines.joinToString("\n\n")
                if (text.isBlank()) {
                    Toast.makeText(this@MainActivity, "Диагностика пока пуста", Toast.LENGTH_SHORT).show()
                } else {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Majordomo media diagnostics", text))
                    Toast.makeText(this@MainActivity, "Диагностика скопирована", Toast.LENGTH_SHORT).show()
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(Button(this).apply {
            text = "Очистить"
            setOnClickListener {
                mediaDiagnosticsLines.clear()
                mediaDiagnosticsText?.text = "Журнал очищен. Повторите действие с камерой или микрофоном."
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(actions)

        root.addView(panel, FrameLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.72f).toInt(), android.view.Gravity.BOTTOM).apply {
            leftMargin = (8 * density).toInt()
            rightMargin = (8 * density).toInt()
            bottomMargin = (8 * density).toInt()
        })
        mediaDiagnosticsPanel = panel

        val toggle = Button(this).apply {
            text = "Диагностика"
            visibility = View.GONE
            setOnClickListener {
                panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                if (panel.visibility == View.VISIBLE) {
                    mediaDiagnosticsText?.text = if (mediaDiagnosticsLines.isEmpty()) "Журнал пуст. Повторите действие с камерой или микрофоном." else mediaDiagnosticsLines.joinToString("\n\n")
                }
            }
            elevation = 35f
        }
        mediaDiagnosticsToggleButton = toggle
        root.addView(toggle, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.END).apply {
            topMargin = (8 * density).toInt()
            marginEnd = (8 * density).toInt()
        })
    }

    private fun updateMediaDiagnosticsVisibility(enabled: Boolean) {
        mediaDiagnosticsEnabled = enabled
        mediaDiagnosticsToggleButton?.visibility = if (enabled) View.VISIBLE else View.GONE
        if (!enabled) {
            mediaDiagnosticsPanel?.visibility = View.GONE
            return
        }
        addMediaDiagnostic("Диагностика включена на главной странице")
        logMediaEnvironment()
        if (::site.isInitialized && site.url?.startsWith("http") == true) {
            installMediaJavaScriptDiagnostics(site)
        }
    }

    private fun createQrScannerOverlay() {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(220, 8, 10, 14))
            visibility = View.GONE
            isClickable = true
        }
        val card = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(28, 30, 36))
            elevation = 12f
        }
        val scanner = DecoratedBarcodeView(this).apply {
            setStatusText("Наведите камеру на QR-код")
            setBackgroundColor(Color.BLACK)
        }
        qrBarcodeView = scanner

        val cameraSelector = Spinner(this).apply {
            setBackgroundColor(Color.rgb(42, 45, 54))
            setPadding((8 * resources.displayMetrics.density).toInt(), 0, (8 * resources.displayMetrics.density).toInt(), 0)
        }
        qrCameraSelector = cameraSelector
        refreshQrCameraOptions()

        val cancel = android.widget.Button(this).apply {
            text = "Закрыть"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(55, 58, 68))
            setOnClickListener { hideQrScanner() }
        }
        card.addView(cameraSelector, FrameLayout.LayoutParams(-1, (resources.displayMetrics.density * 48).toInt()).apply {
            gravity = android.view.Gravity.TOP
            leftMargin = (resources.displayMetrics.density * 12).toInt()
            rightMargin = (resources.displayMetrics.density * 12).toInt()
            topMargin = (resources.displayMetrics.density * 8).toInt()
        })
        card.addView(scanner, FrameLayout.LayoutParams(-1, 0).apply {
            height = (resources.displayMetrics.density * 310).toInt()
            gravity = android.view.Gravity.TOP
            topMargin = (resources.displayMetrics.density * 56).toInt()
        })
        card.addView(cancel, FrameLayout.LayoutParams(-1, (resources.displayMetrics.density * 48).toInt()).apply {
            gravity = android.view.Gravity.BOTTOM
            leftMargin = (resources.displayMetrics.density * 12).toInt()
            rightMargin = (resources.displayMetrics.density * 12).toInt()
            bottomMargin = (resources.displayMetrics.density * 10).toInt()
        })
        val cardParams = FrameLayout.LayoutParams(-1, (resources.displayMetrics.density * 430).toInt()).apply {
            gravity = android.view.Gravity.CENTER
            leftMargin = (resources.displayMetrics.density * 24).toInt()
            rightMargin = (resources.displayMetrics.density * 24).toInt()
        }
        overlay.addView(card, cardParams)
        overlay.setOnClickListener { hideQrScanner() }
        card.setOnClickListener { /* Keep taps inside the scanner card from closing it. */ }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        qrScannerOverlay = overlay
    }

    private fun refreshQrCameraOptions() {
        val selector = qrCameraSelector ?: return
        val options = try {
            val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            manager.cameraIdList.mapIndexed { index, cameraId ->
                val characteristics = manager.getCameraCharacteristics(cameraId)
                val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
                val facingName = when (facing) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "Фронтальная"
                    CameraCharacteristics.LENS_FACING_BACK -> "Основная"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "Внешняя"
                    else -> "Камера"
                }
                Pair(index, "$facingName · ${index + 1}")
            }
        } catch (error: Exception) {
            addMediaDiagnostic("QR: не удалось получить список камер: ${error.message}")
            emptyList()
        }

        if (options.isEmpty()) {
            selector.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Камеры не найдены"))
            selector.isEnabled = false
            return
        }

        selector.isEnabled = true
        selector.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, options.map { it.second }).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        val selectedPosition = options.indexOfFirst { it.first == selectedQrCameraIndex }
            .takeIf { it >= 0 } ?: 0
        selectedQrCameraIndex = options[selectedPosition].first
        selector.setSelection(selectedPosition, false)
        selector.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val cameraIndex = options.getOrNull(position)?.first ?: return
                if (cameraIndex == selectedQrCameraIndex) return
                selectedQrCameraIndex = cameraIndex
                val scanner = qrBarcodeView ?: return
                val wasVisible = qrScannerOverlay?.visibility == View.VISIBLE
                scanner.pause()
                scanner.barcodeView.cameraSettings = CameraSettings().apply {
                    requestedCameraId = cameraIndex
                }
                if (wasVisible) scanner.resume()
                addMediaDiagnostic("QR: выбрана камера ${options[position].second} (индекс $cameraIndex)")
            }
        }
        qrBarcodeView?.barcodeView?.cameraSettings = CameraSettings().apply {
            requestedCameraId = selectedQrCameraIndex
        }
    }

    private fun showQrScanner() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), qrCameraPermissionRequestCode)
            return
        }
        val scanner = qrBarcodeView ?: return
        val overlay = qrScannerOverlay ?: return
        overlay.visibility = View.VISIBLE
        scanner.resume()
        scanner.decodeSingle(object : BarcodeCallback {
            override fun barcodeResult(result: BarcodeResult?) {
                val value = result?.text?.takeIf { it.isNotBlank() } ?: return
                runOnUiThread {
                    hideQrScanner()
                    launcher.evaluateJavascript(
                        "window.majordomoQrResult && window.majordomoQrResult(" +
                            org.json.JSONObject.quote(value) + ")",
                        null
                    )
                }
            }

            override fun possibleResultPoints(resultPoints: MutableList<ResultPoint>?) = Unit
        })
    }

    private fun hideQrScanner() {
        qrBarcodeView?.pause()
        qrScannerOverlay?.visibility = View.GONE
    }

    private fun parseUnreadCount(title: String): Int {
        // Common title formats: "(3) Majordomo", "Majordomo (3)", "3 - Majordomo",
        // "[3] Majordomo", or "3 непрочитанных сообщения".
        val patterns = listOf(
            Regex("[\\[(](\\d{1,5})\\+?[\\])]"), // count anywhere in (3), [3] or (99+)
            Regex("^\\s*(\\d{1,5})\\s*[-:|—–]\\s*"),
            Regex("^\\s*(\\d{1,5})\\s+(?:непрочитан|unread)", RegexOption.IGNORE_CASE)
        )
        for (pattern in patterns) {
            val match = pattern.find(title) ?: continue
            return match.groupValues[1].toIntOrNull()?.coerceAtMost(99999) ?: 0
        }
        return 0
    }

    private fun updateUnreadBadge(count: Int) {
        runOnUiThread {
            if (count > 0) requestNotifications(count)
            UnreadNotifications.titleCount(count)
        }
    }

    // asked once, when there is something to show
    private fun requestNotifications(count: Int) {
        if (UnreadNotifications.allowed()) return
        pendingUnreadCount = count
        if (notificationsAsked || Build.VERSION.SDK_INT < 33) return
        notificationsAsked = true
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), notificationPermissionRequestCode)
    }

    // a tap on a notification
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        when (intent.action) {
            ACTION_SETTINGS -> showSettings()
            ACTION_INSTALL -> installFromNotification(intent)
            Share.ACTION -> {
                if (known(site.url ?: "") || covered) showSite()
                else if (address.isNotEmpty()) openSite(address)
                share()
            }
            else -> openFromNotification(intent)
        }
    }

    private fun openFromNotification(intent: Intent): Boolean {
        if (!intent.hasExtra(UnreadNotifications.EXTRA_CHAT) || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return false
        val chat = intent.getStringExtra(UnreadNotifications.EXTRA_CHAT)
        if (chat != null) UnreadNotifications.opened(chat)
        if (UnreadNotifications.live) {
            showSite()
            if (chat != null) page.command(org.json.JSONObject().put("id", "").put("action", "open").put("chat", chat))
            return true
        }
        if (Watch.url.isEmpty()) return false
        openSite(Watch.url + (if (chat != null) "?chat=" + Uri.encode(chat) else ""))
        return true
    }

    // "Notifications after closing" on the start page; the texts are in the resources
    private fun watchSettings(): org.json.JSONObject {
        val power = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val mode = Watch.mode
        val limited = mode == Watch.Mode.SERVICE && !power.isIgnoringBatteryOptimizations(packageName)
        val modes = org.json.JSONArray()
        listOf(
            Triple(Watch.Mode.OFF, R.string.watch_off, R.string.watch_off_note),
            Triple(Watch.Mode.SERVICE, R.string.watch_service, R.string.watch_service_note),
            Triple(Watch.Mode.GOOGLE, R.string.watch_google, R.string.watch_google_note)
        ).forEach { (id, title, note) -> modes.put(org.json.JSONObject().put("id", id.name).put("title", getString(title)).put("note", getString(note))) }
        val status = when {
            mode == Watch.Mode.OFF -> 0
            Watch.url.isEmpty() -> R.string.watch_open_first
            mode == Watch.Mode.SERVICE -> 0
            else -> when (Push.state) {
                Push.State.OFF, Push.State.CONNECTING -> R.string.push_connecting
                Push.State.OK -> R.string.push_ok
                Push.State.NO_SERVICES -> R.string.push_no_services
                Push.State.NO_CONFIG -> R.string.push_no_config
                Push.State.NO_SERVER -> R.string.watch_no_server
                Push.State.NO_ACCESS -> R.string.watch_no_access
                Push.State.NO_GOOGLE -> R.string.push_no_google
            }
        }
        return org.json.JSONObject()
            .put("title", getString(R.string.watch_title))
            .put("modes", modes)
            .put("mode", mode.name)
            .put("status", if (status == 0) "" else getString(status))
            .put("battery", if (limited) getString(R.string.watch_battery) else "")
    }

    private fun showUpdate() = launcher.evaluateJavascript("window.majordomoUpdate && window.majordomoUpdate()", null)

    private fun updateSettings(): org.json.JSONObject {
        val found = Update.release
        val status = when {
            Update.error != 0 -> getString(Update.error)
            Update.state == Update.State.CHECKING -> getString(R.string.update_checking)
            Update.state == Update.State.LOADING -> getString(R.string.update_loading, Update.percent)
            found != null && Update.state == Update.State.READY -> getString(R.string.update_ready, found.version)
            found != null -> getString(R.string.update_found, found.version) + if (found.size > 0) ", " + android.text.format.Formatter.formatShortFileSize(this, found.size) else ""
            Update.state == Update.State.LATEST -> getString(R.string.update_latest)
            Update.checked > 0 -> getString(R.string.update_checked, android.text.format.DateUtils.getRelativeTimeSpanString(Update.checked))
            else -> ""
        }
        val (action, button) = when {
            Update.state == Update.State.CHECKING -> "" to 0
            Update.state == Update.State.LOADING -> "stop" to R.string.update_stop
            found != null && Update.state == Update.State.READY -> "install" to R.string.update_install
            found != null -> "load" to R.string.update_load
            else -> "check" to R.string.update_check
        }
        return org.json.JSONObject().put("title", getString(R.string.update_title)).put("version", getString(R.string.update_version, Update.version)).put("status", status)
            .put("action", action).put("button", if (button == 0) "" else getString(button)).put("news", if (found != null) getString(R.string.update_news) else "")
            .put("auto", Update.auto).put("autoTitle", getString(R.string.update_auto))
    }

    // the button of the notification; not when the app is opened from the list of recent ones with the old intent.
    // Done in onResume, which comes next and would take the page of the permission for a return from it
    private var installAsked = false
    private fun installFromNotification(intent: Intent) {
        if (intent.action == ACTION_INSTALL && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) installAsked = true
    }

    private fun installUpdate() {
        try {
            if (!Update.install(this) && Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
                Update.installWanted = true
                android.widget.Toast.makeText(this, R.string.update_allow, android.widget.Toast.LENGTH_LONG).show()
            }
        } catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(this, R.string.update_no_installer, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun updateDo(action: String) {
        when (action) {
            "check" -> Update.check(true)
            "load" -> Update.load()
            "stop" -> Update.stop()
            "install" -> installUpdate()
            "auto" -> { Update.auto = true; requestNotifications(0); Update.checkSometimes() }
            "manual" -> Update.auto = false
            "news" -> try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Update.page()))) } catch (_: Exception) {}
        }
    }

    private fun showWatch() = launcher.evaluateJavascript("window.majordomoWatch && window.majordomoWatch()", null)

    private fun chooseWatch(mode: Watch.Mode) {
        val old = Watch.mode
        if (mode == old) { Push.connect(); return }
        Watch.mode = mode
        if (old == Watch.Mode.GOOGLE) Push.disconnect()
        if (mode != Watch.Mode.OFF) requestNotifications(0)
        if (mode == Watch.Mode.GOOGLE) Push.connect()
        BackgroundSessionService.update(this)
        if (!Watch.follows && !UnreadNotifications.live) UnreadNotifications.clear()
        showWatch()
    }

    @SuppressLint("BatteryLife") // the user asks for it with a button
    private fun askBattery() {
        try {
            startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            try { startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {}
        }
    }

    private fun normalizeUrl(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        val url = if (value.contains("://")) value else "https://$value"
        val uri = Uri.parse(url)
        if (uri.scheme != "http" && uri.scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return uri.toString()
    }

    private fun openSite(rawUrl: String) {
        val url = normalizeUrl(rawUrl)
        if (url == null) {
            launcher.evaluateJavascript("window.majordomoInvalidUrl && window.majordomoInvalidUrl()", null)
            return
        }
        activeSiteUrl = url
        handler.removeCallbacks(retry)
        showSite()
        showCover(getString(R.string.page_connecting), "", false)
        opening++
        if (!known(url)) { loadPage(url); return }
        seek(url) { loadPage(url) }
    }

    /** Is the server there? The copy does not wait for the answer longer than [COPY_WAIT]; it catches up when the answer comes. */
    private fun seek(url: String, found: () -> Unit) {
        val id = opening
        var copy = 0
        if (PageCopy.has(url)) handler.postDelayed({
            if (id == opening && covered && !opened && !isDestroyed) { openCopy(chatOf(url)); copy = opening }
        }, if (PageCopy.noNetwork()) 0 else COPY_WAIT)
        PageCopy.reachable(url) { ok ->
            if (isDestroyed) return@reachable
            if (copy != 0 && copy == opening) {
                if (ok && copyShown && !copyWanted) reconnect() else serverBack = ok
            } else if (id == opening) {
                if (ok) { found(); watchLoad(url) } else if (covered && !opened) pageFailed(url, getString(R.string.page_no_connection), true)
            }
        }
    }

    // The server takes connections but gives no page: the copy is shown meanwhile
    private fun watchLoad(url: String) {
        val id = opening
        if (PageCopy.has(url)) handler.postDelayed({
            if (id == opening && covered && !opened && failedUrl == null && !isDestroyed) { openCopy(chatOf(url)); serverBack = true }
        }, PAGE_WAIT)
    }

    private fun chatOf(url: String): String? = Uri.parse(url).getQueryParameter("chat")

    private fun loadPage(url: String) {
        opening++
        copyWanted = false
        copyShown = false
        opened = false
        failedUrl = null
        clearHistory = true
        site.settings.cacheMode = WebSettings.LOAD_DEFAULT
        site.loadUrl(url)
    }

    private fun openCopy(chat: String?) {
        opening++
        copyWanted = true
        copyShown = false
        copyCode = PageCopy.code
        serverBack = false
        opened = false
        failedUrl = null
        clearHistory = true
        site.settings.cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK // pictures and scripts of the copy
        val url = Uri.parse(PageCopy.url).buildUpon()
        if (chat != null) url.appendQueryParameter("chat", chat)
        site.loadUrl(url.build().toString())
    }

    private fun known(url: String): Boolean {
        val origin = PageCopy.origin(url)
        return (address.isNotEmpty() && PageCopy.origin(address) == origin) || (Watch.url.isNotEmpty() && PageCopy.origin(Watch.url) == origin)
    }

    /** An error page of the browser is never shown: the copy of the chats, or a note until the server answers. */
    private fun pageFailed(url: String, reason: String, network: Boolean) {
        if (isDestroyed) return
        failedUrl = url
        opened = false
        if (!known(url)) {
            if (pendingAddress != null || address.isEmpty()) {
                returnHomeAfterError(url, reason)
            } else {
                // a link to another site
                Toast.makeText(this, R.string.page_link_failed, Toast.LENGTH_SHORT).show()
                openSite(address)
            }
            return
        }
        showCover(getString(R.string.page_connecting), "", false)
        if (network && !copyWanted && PageCopy.has(url)) {
            openCopy(chatOf(url))
            return
        }
        copyWanted = false
        copyShown = false
        showCover(if (network) getString(R.string.page_no_connection) else reason, getString(R.string.page_retrying), true)
        retryLater()
    }

    // what is on the screen: a page of the server, the copy or an error
    private fun checkPage(finished: Boolean) {
        site.evaluateJavascript("[location.href,!!window.${PageCopy.MARK}]") { value ->
            if (isDestroyed) return@evaluateJavascript
            val page = try { org.json.JSONArray(value) } catch (_: org.json.JSONException) { return@evaluateJavascript }
            if (!page.optString(0).startsWith("http")) return@evaluateJavascript
            val copy = page.optBoolean(1)
            if (!copy && (copyWanted || failedUrl != null)) return@evaluateJavascript
            if (clearHistory) { clearHistory = false; site.clearHistory() }
            opened = true
            reveal()
            if (finished) share()
            if (copy) {
                copyShown = true
                failedUrl = null
                if (finished) {
                    copyWanted = false
                    site.settings.cacheMode = WebSettings.LOAD_DEFAULT
                    if (serverBack) { serverBack = false; reconnect() } else retryLater()
                }
                return@evaluateJavascript
            }
            copyShown = false
            pendingAddress?.let { address = it }
            pendingAddress = null
            if (finished) {
                handler.removeCallbacks(copyPage)
                handler.postDelayed(copyPage, COPY_DELAY)
            }
        }
    }

    /**
     * The cover stays until the page is drawn: right after the start of loading WebView may still show an empty
     * background. Not longer than [REVEAL_LIMIT] - slow scripts must not hide a page that is already there.
     */
    private fun reveal() {
        if (!covered || revealing) return
        revealing = true
        val id = opening
        val until = android.os.SystemClock.uptimeMillis() + REVEAL_LIMIT
        fun current() = !isDestroyed && covered && id == opening && failedUrl == null
        fun finish() {
            if (!revealing) return
            revealing = false
            if (current()) hideCover()
        }
        fun ask() {
            site.evaluateJavascript("document.readyState") { state ->
                if (!revealing) return@evaluateJavascript
                if (!current()) { revealing = false; return@evaluateJavascript }
                if (state == "\"loading\"" && android.os.SystemClock.uptimeMillis() < until) {
                    handler.postDelayed({ ask() }, 50)
                    return@evaluateJavascript
                }
                rememberLook()
                site.postVisualStateCallback(id.toLong(), object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) = finish()
                })
                handler.postDelayed({ finish() }, 500) // nothing is drawn while the app is not on the screen
            }
        }
        ask()
    }

    private fun rememberLook() {
        site.evaluateJavascript("document.getElementById('tg_app')?getComputedStyle(document.documentElement).backgroundColor:''") { value ->
            val rgb = Regex("^\"rgb\\((\\d+), (\\d+), (\\d+)\\)\"$").find(value ?: "") ?: return@evaluateJavascript
            val (red, green, blue) = rgb.destructured
            val color = Color.rgb(red.toInt(), green.toInt(), blue.toInt())
            if (color == look) return@evaluateJavascript
            look = color
            site.setBackgroundColor(color)
        }
    }

    // Shared by other apps: once the page is ready, it asks for a chat
    private fun share(tries: Int = 0) {
        if (!Share.waiting || sharing || !opened || isDestroyed) return
        site.evaluateJavascript("document.readyState=='loading'?'wait':(window.tmAppShare?'ready':(window.tmAppCommand?'old':'other'))") { value ->
            if (!Share.waiting || sharing || isDestroyed) return@evaluateJavascript
            when (value?.trim('"')) {
                "ready" -> prepareShared()
                "wait" -> if (tries < 60) handler.postDelayed({ share(tries + 1) }, 250)
                "other" -> if (!shareReopened && address.isNotEmpty()) { shareReopened = true; openSite(address) } else shareFailed()
                else -> shareFailed()
            }
        }
    }

    private fun shareFailed() {
        Share.waiting = false
        shareReopened = false
        Toast.makeText(this, R.string.share_not_ready, Toast.LENGTH_LONG).show()
    }

    private fun prepareShared() {
        sharing = true
        shareReopened = false
        val items = Share.items
        val prepared = ArrayList<Share.Item>()
        fun give() {
            sharing = false
            if (isDestroyed) return
            if (Share.items !== items) { share(); return } // shared again meanwhile
            Share.waiting = false
            if (prepared.isEmpty() && Share.text.isEmpty()) return
            site.evaluateJavascript("window.tmAppShare(${Share.message(this, prepared)})") { if (it != "true") shareFailed() }
        }
        resolveUploadLimitBytes(site) { limit ->
            fun next(index: Int) {
                val item = items.getOrNull(index) ?: run { give(); return }
                val keep = item.name.endsWith(".gif", true) || (limit == null && isVideoUri(item.uri))
                if (keep) { prepared.add(item); next(index + 1); return }
                prepareMediaForUpload(item.uri, limit) { uri ->
                    if (uri == item.uri) prepared.add(item)
                    else if (uri != null) prepared.add(Share.Item(uri, item.name.substringBeforeLast('.') + "." + (uri.lastPathSegment ?: "").substringAfterLast('.', "bin")))
                    next(index + 1)
                }
            }
            next(0)
        }
    }

    // files of a message for other apps
    private fun shareFiles(json: String) {
        val data = try { org.json.JSONObject(json) } catch (_: org.json.JSONException) { return }
        val list = data.optJSONArray("items") ?: org.json.JSONArray()
        val items = (0 until list.length()).mapNotNull { list.optJSONObject(it) }.map { it.optString("url") to it.optString("name") }
        // the cookies are for the own server only
        if (loadingFiles || !known(site.url ?: "") || items.any { !known(it.first) }) return
        val text = data.optString("text")
        if (items.isEmpty() && text.isEmpty()) return
        if (items.isNotEmpty()) Toast.makeText(this, R.string.share_loading, Toast.LENGTH_SHORT).show()
        loadingFiles = true
        val userAgent = site.settings.userAgentString
        val app = applicationContext
        Thread {
            val uris = Share.load(app, items, { CookieManager.getInstance().getCookie(it) ?: "" }, userAgent)
            runOnUiThread {
                loadingFiles = false
                if (isDestroyed) return@runOnUiThread
                if (uris == null) Toast.makeText(this, R.string.share_not_loaded, Toast.LENGTH_LONG).show()
                else startActivity(Share.intent(this, uris, text))
            }
        }.start()
    }

    // The "Bluetooth" chat: only pages of the own server may listen
    private fun bleScan(on: Boolean) {
        bleWanted = on && known(site.url ?: "")
        if (bleWanted && started) ble.start() else ble.stop()
    }

    private fun sendBle(json: org.json.JSONObject) {
        if (!isDestroyed && bleWanted && known(site.url ?: "")) site.evaluateJavascript("window.tmAppBle && window.tmAppBle($json)", null)
    }

    // Recording in the background: the page chooses the sensors and takes what was recorded
    private fun bleBackground(json: String) {
        if (!known(site.url ?: "")) return
        BleLog.init(this)
        if (json.isNotEmpty()) {
            val was = BleLog.on
            try { BleLog.configure(org.json.JSONObject(json)) } catch (_: org.json.JSONException) { return }
            if (BleLog.on && !was) requestNotifications(0)
            BackgroundSessionService.update(this)
        }
        sendBle(org.json.JSONObject().put("background", BleLog.on))
    }

    private fun bleLog(offset: Long) {
        if (!known(site.url ?: "")) return
        BleLog.init(this)
        sendBle(org.json.JSONObject().put("log", BleLog.part(offset)))
    }

    private fun bleLogDone(offset: Long) {
        if (!known(site.url ?: "")) return
        BleLog.init(this)
        BleLog.done(offset)
    }

    /** The button of the chat: ask for what is missing. */
    private fun bleFix() {
        if (!known(site.url ?: "")) return
        val intent = when (ble.problem()) {
            "permission" -> {
                // after two refusals Android does not ask any more
                if (bleAsked && Ble.permissions().none { shouldShowRequestPermissionRationale(it) })
                    Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                else { bleAsked = true; requestPermissions(Ble.permissions(), blePermissionRequestCode); return }
            }
            "off" -> Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)
            "location" -> Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            else -> { if (bleWanted) ble.start(); return }
        }
        try { startActivity(intent) } catch (_: Exception) { }
    }

    // The "WiFi" chat, the same way
    private fun wifiScan(on: Boolean) {
        wifiWanted = on && known(site.url ?: "")
        if (wifiWanted && started) wifi.start() else wifi.stop()
    }

    private fun sendWifi(json: org.json.JSONObject) {
        if (!isDestroyed && wifiWanted && known(site.url ?: "")) site.evaluateJavascript("window.tmAppWifi && window.tmAppWifi($json)", null)
    }

    private fun wifiFix() {
        if (!known(site.url ?: "")) return
        val intent = when (Wifi.problem(this)) {
            "permission" -> {
                if (wifiAsked && Wifi.permissions().none { shouldShowRequestPermissionRationale(it) })
                    Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                else { wifiAsked = true; requestPermissions(Wifi.permissions(), wifiPermissionRequestCode); return }
            }
            "off" -> Intent(if (Build.VERSION.SDK_INT >= 29) android.provider.Settings.Panel.ACTION_WIFI else android.provider.Settings.ACTION_WIFI_SETTINGS)
            "location" -> Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            else -> { if (wifiWanted) wifi.start(); return }
        }
        try { startActivity(intent) } catch (_: Exception) { }
    }

    // The "Network" chat: only pages of the own server may use the tools, and only while the chat is open
    private fun netOpen(on: Boolean) {
        val was = netWanted
        netWanted = on && known(site.url ?: "")
        if (netWanted) net.info() else if (was) net.close()
    }

    private fun sendNet(json: org.json.JSONObject) {
        // pages of devices may have both signs that end a line in a script
        val text = json.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        if (!isDestroyed && netWanted && known(site.url ?: "")) site.evaluateJavascript("window.tmAppNet && window.tmAppNet($text)", null)
    }

    private fun netDo(raw: String) {
        if (!netWanted || !known(site.url ?: "")) return
        val json = try { org.json.JSONObject(raw) } catch (_: org.json.JSONException) { return }
        when (json.optString("do")) {
            "info" -> net.info()
            "external" -> net.external()
            "scan" -> net.scan()
            "smart" -> net.smart(json)
            "wake" -> net.wake(json.optString("mac"))
            "makers" -> json.optJSONArray("macs")?.let { net.makers(it) }
            "tool" -> net.tool(json)
            "stop" -> net.stop(json.optString("tool"))
            "open" -> { // in the browser, the page stays
                val uri = Uri.parse(json.optString("url"))
                if (uri.scheme == "http" || uri.scheme == "https") try { startActivity(Intent(Intent.ACTION_VIEW, uri)) } catch (_: Exception) {
                    Toast.makeText(this, R.string.page_link_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // The "Mobile network" chat
    private fun cellOpen(on: Boolean) {
        cellWanted = on && known(site.url ?: "")
        if (cellWanted && started) cell.start() else cell.stop()
    }

    private fun sendCell(json: org.json.JSONObject) {
        if (!isDestroyed && cellWanted && known(site.url ?: "")) site.evaluateJavascript("window.tmAppCell && window.tmAppCell($json)", null)
    }

    private fun cellDo(raw: String) {
        if (!cellWanted || !known(site.url ?: "")) return
        val json = try { org.json.JSONObject(raw) } catch (_: org.json.JSONException) { return }
        when (json.optString("do")) {
            "fix" -> cellFix()
            "locate" -> cell.locate()
            "time" -> cell.time()
            "tower" -> cell.tower(json)
            "map" -> showMap(json)
        }
    }

    // The "This device" chat
    private fun deviceOpen(on: Boolean) {
        deviceWanted = on && known(site.url ?: "")
        if (deviceWanted && started) device.start() else device.stop()
    }

    private fun sendDevice(json: org.json.JSONObject) {
        if (!isDestroyed && deviceWanted && known(site.url ?: "")) site.evaluateJavascript("window.tmAppDevice && window.tmAppDevice($json)", null)
    }

    private fun deviceDo(raw: String) {
        if (!deviceWanted || !started || !known(site.url ?: "")) return
        val json = try { org.json.JSONObject(raw) } catch (_: org.json.JSONException) { return }
        when (json.optString("do")) {
            "sensors" -> device.sense(json.optBoolean("on"))
            "steps" -> if (Build.VERSION.SDK_INT >= 29) {
                val name = Manifest.permission.ACTIVITY_RECOGNITION
                if (stepsAsked && !shouldShowRequestPermissionRationale(name))
                    try { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) } catch (_: Exception) { }
                else { stepsAsked = true; requestPermissions(arrayOf(name), stepsPermissionRequestCode) }
            }
        }
    }

    // Readings of the tools for an MQTT broker and with the app closed: what and where is chosen on the page
    private fun giveDo(raw: String) {
        if (!known(site.url ?: "")) return
        val json = try { org.json.JSONObject(raw) } catch (_: org.json.JSONException) { return }
        Report.init(this)
        Report.onChange = { sendGive(org.json.JSONObject().put("state", Report.state())) }
        when (json.optString("do")) {
            "set" -> {
                val was = Report.wanted
                Report.configure(json)
                if (Report.wanted && !was) requestNotifications(0)
                BackgroundSessionService.update(this)
            }
            "broker" -> {
                Report.setBroker(json)
                BackgroundSessionService.update(this)
                if (json.optString("host").isNotBlank()) Report.publish(emptyList(), check = true) { sendGive(org.json.JSONObject().put("checked", it.ifEmpty { "ok" })) }
            }
            "mqtt" -> {
                val rows = json.optJSONArray("rows") ?: return
                Report.publish((0 until rows.length()).mapNotNull { rows.optJSONObject(it) }) { sendGive(org.json.JSONObject().put("given", it.ifEmpty { "ok" })) }
                return
            }
        }
        sendGive(org.json.JSONObject().put("state", Report.state()))
    }

    // The "MQTT" chat right from the phone, only while the chat is on the screen
    private fun mqttOpen(raw: String) {
        val json = try { org.json.JSONObject(raw) } catch (_: org.json.JSONException) { return }
        val was = mqttWanted
        mqttWanted = json.optBoolean("on") && known(site.url ?: "")
        val topics = json.optJSONArray("topics")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() } }.orEmpty().ifEmpty { listOf("#") }
        if (mqttWanted) mqttWatch.open(topics) else if (was) mqttWatch.close()
    }

    private fun mqttDo(raw: String) {
        if (!mqttWanted || !known(site.url ?: "")) return
        mqttWatch.command(try { org.json.JSONObject(raw) } catch (_: org.json.JSONException) { return })
    }

    private fun sendMqtt(json: org.json.JSONObject) {
        // both signs end a line in a script
        val text = json.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        if (!isDestroyed && known(site.url ?: "")) site.evaluateJavascript("window.tmAppMqtt && window.tmAppMqtt($text)", null)
    }

    private fun sendGive(json: org.json.JSONObject) {
        if (!isDestroyed && known(site.url ?: "")) site.evaluateJavascript("window.tmAppGive && window.tmAppGive($json)", null)
    }

    // The "Location" chat and sharing a position
    private fun geoOpen(on: Boolean) {
        geoWanted = on && known(site.url ?: "")
        if (geoWanted && started) geo.start() else geo.stop()
        GeoMark.onChange = if (geoWanted) ({ sendGeo(org.json.JSONObject().put("back", GeoMark.state())) }) else null
    }

    private fun sendGeo(json: org.json.JSONObject) {
        if (!isDestroyed && geoWanted && known(site.url ?: "")) site.evaluateJavascript("window.tmAppGeo && window.tmAppGeo($json)", null)
    }

    private fun geoDo(raw: String) {
        if (!known(site.url ?: "")) return
        val json = try { org.json.JSONObject(raw) } catch (_: org.json.JSONException) { return }
        GeoMark.init(this)
        when (json.optString("do")) {
            "fix" -> geoFix()
            "map" -> showMap(json)
            "always" -> if (Build.VERSION.SDK_INT >= 29) askAlways()
            "back" -> {
                if (json.has("on")) {
                    val was = GeoMark.on
                    GeoMark.configure(json)
                    if (GeoMark.on && !was) requestNotifications(0)
                    BackgroundSessionService.update(this)
                }
                sendGeo(org.json.JSONObject().put("back", GeoMark.state()))
            }
        }
    }

    // Android 11 and later opens its settings itself, "always" is chosen there
    @androidx.annotation.RequiresApi(29)
    private fun askAlways() {
        if (alwaysAsked) {
            try { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) } catch (_: Exception) { }
        } else { alwaysAsked = true; requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), geoPermissionRequestCode) }
    }

    private fun geoFix() {
        val intent = when (Geo.problem(this)) {
            "permission" -> {
                if (wifiAsked && Wifi.permissions().none { shouldShowRequestPermissionRationale(it) })
                    Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                else { wifiAsked = true; requestPermissions(Wifi.permissions(), geoPermissionRequestCode); return }
            }
            "location" -> Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            else -> { if (geoWanted) geo.start(); return }
        }
        try { startActivity(intent) } catch (_: Exception) { }
    }

    private fun showMap(json: org.json.JSONObject) {
        val at = "${json.optDouble("lat")},${json.optDouble("lon")}"
        val label = Uri.encode(json.optString("label").replace(Regex("[()]"), ""))
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:$at?q=$at($label)"))) } catch (_: Exception) {
            val web = "https://www.openstreetmap.org/?mlat=${json.optDouble("lat")}&mlon=${json.optDouble("lon")}#map=15/${at.replace(',', '/')}"
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(web))) } catch (_: Exception) { }
        }
    }

    private fun cellFix() {
        val intent = when (Cell.problem(this)) {
            "permission" -> {
                if (wifiAsked && Wifi.permissions().none { shouldShowRequestPermissionRationale(it) })
                    Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                else { wifiAsked = true; requestPermissions(Wifi.permissions(), cellPermissionRequestCode); return }
            }
            "off" -> Intent(android.provider.Settings.ACTION_AIRPLANE_MODE_SETTINGS)
            "location" -> Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            else -> { cell.start(); return }
        }
        try { startActivity(intent) } catch (_: Exception) { }
    }

    private fun takeCopy() {
        val url = site.url ?: return
        if (copyShown || covered || !known(url)) return
        // other pages of the server are not requested twice
        site.evaluateJavascript("!!document.getElementById('tm_list')") { if (it == "true") PageCopy.fetch(url, site.settings.userAgentString) }
    }

    private fun retryLater() {
        handler.removeCallbacks(retry)
        if (started) handler.postDelayed(retry, RETRY_DELAY)
    }

    private fun reconnect() {
        handler.removeCallbacks(retry)
        val id = opening
        if (copyShown) {
            PageCopy.fetch(PageCopy.url, site.settings.userAgentString) { result ->
                if (id != opening || !copyShown || isDestroyed) return@fetch
                when (result) {
                    PageCopy.Result.FAILED -> retryLater()
                    PageCopy.Result.OTHER -> loadPage(address.ifEmpty { Watch.url })
                    PageCopy.Result.SAVED -> { copyShown = false; catchUp() }
                }
            }
        } else if (covered && failedUrl != null) {
            val url = failedUrl ?: return
            PageCopy.reachable(url) { ok ->
                if (id != opening || !covered || isDestroyed) return@reachable
                if (ok) { loadPage(url); watchLoad(url) } else retryLater()
            }
        }
    }

    // The scripts of the copy work on: get the news and the pictures that have not loaded.
    // A new page only if a script is missing or the code of the page is new, and no chat is open
    private fun catchUp() {
        val old = copyCode != PageCopy.code
        site.evaluateJavascript(
            "(function(){var app=document.getElementById('tg_app');" +
                "if((window.${PageCopy.MARK}Broken||$old)&&!(app&&app.classList.contains('tg-open'))&&!document.querySelector('.tg-show'))return true;" +
                "document.querySelectorAll('img').forEach(function(i){if(i.complete&&!i.naturalWidth&&i.getAttribute('src'))i.src=i.src});" +
                "if(window.tmRefresh)tmRefresh();return false})()"
        ) { reload -> if (reload == "true" && !isDestroyed) loadPage(address.ifEmpty { Watch.url }) }
    }

    private fun createCover() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setPadding(dp(32), dp(24), dp(32), dp(24))
            setBackgroundColor(Color.rgb(24, 26, 32))
            isClickable = true
            visibility = View.GONE
        }
        fun text(size: Float, color: Int) = TextView(this).apply {
            textSize = size
            setTextColor(color)
            gravity = android.view.Gravity.CENTER
            box.addView(this, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }
        fun button(title: Int, action: () -> Unit) = Button(this).apply {
            setText(title)
            setOnClickListener { action() }
            box.addView(this, LinearLayout.LayoutParams(dp(220), -2).apply { topMargin = dp(8) })
        }
        coverTitle = text(18f, Color.WHITE)
        coverNote = text(14f, Color.rgb(174, 182, 194))
        coverRetry = button(R.string.page_retry) { reconnect() }
        button(R.string.app_settings) { showSettings() }
        cover = box
        root.addView(box, FrameLayout.LayoutParams(-1, -1))
    }

    private fun showCover(title: String, note: String, failed: Boolean) {
        val box = cover ?: return
        val light = Color.red(look) * 0.299 + Color.green(look) * 0.587 + Color.blue(look) * 0.114 > 140
        box.setBackgroundColor(look)
        coverTitle?.setTextColor(if (light) Color.rgb(24, 26, 32) else Color.WHITE)
        coverNote?.setTextColor(if (light) Color.rgb(90, 98, 110) else Color.rgb(174, 182, 194))
        coverTitle?.text = title
        coverNote?.text = note
        coverRetry?.visibility = if (failed) View.VISIBLE else View.GONE
        // a quick start: nothing blinks
        for (i in 0 until box.childCount) box.getChildAt(i).apply {
            animate().cancel()
            if (failed) alpha = 1f
            else if (!covered) { alpha = 0f; animate().alpha(1f).setStartDelay(800).setDuration(200).start() }
        }
        covered = true
        revealing = false
        box.visibility = site.visibility
    }

    private fun hideCover() {
        covered = false
        revealing = false
        cover?.visibility = View.GONE
    }

    private fun showSite() {
        launcher.visibility = View.GONE
        site.visibility = View.VISIBLE
        cover?.visibility = if (covered) View.VISIBLE else View.GONE
        setBackgroundSession(true)
    }

    private fun showSettings() {
        site.visibility = View.GONE
        cover?.visibility = View.GONE
        launcher.visibility = View.VISIBLE
        fillSettings()
        showWatch()
        showUpdate()
    }

    private fun closeSettingsPage() {
        launcher.evaluateJavascript("window.majordomoCancelRetry && window.majordomoCancelRetry()", null)
        pendingAddress = null
        if (opened || (covered && failedUrl?.let { known(it) } == true)) showSite() else openSite(address)
    }

    private fun fillSettings() {
        if (address.isEmpty()) return
        val json = org.json.JSONObject().put("address", address).put("back", getString(R.string.settings_back))
        launcher.evaluateJavascript("window.majordomoSettings && window.majordomoSettings($json)", null)
    }

    private fun setBackgroundSession(open: Boolean) {
        Watch.session = open
        BackgroundSessionService.update(this)
    }

    private fun returnHomeAfterError(url: String, reason: String) {
        runOnUiThread {
            // The callback is already restricted to main-frame failures / HTTP errors.
            // Do not compare against site.url here: during HTTP redirects WebView may
            // still report the previous URL, causing the fallback to be silently skipped.
            if (site.visibility != View.VISIBLE) return@runOnUiThread
            site.stopLoading()
            pendingAddress = null
            hideCover()
            showSettings()
            setBackgroundSession(false)
            launcher.evaluateJavascript(
                "window.majordomoShowError && window.majordomoShowError(" +
                    org.json.JSONObject.quote(url) + "," + org.json.JSONObject.quote(reason) + ")",
                null
            )
        }
    }

    // WebView has no Media Session API: give one to the pages and show their player in the system
    /** What the page can call. Without the activity only the player and the unread chats work. */
    class PageBridge(@Volatile var owner: MainActivity?) {
        var controls: MediaControls? = null
        private val main = android.os.Handler(android.os.Looper.getMainLooper())

        private fun ui(action: MainActivity.() -> Unit) {
            main.post { owner?.action() }
        }

        @android.webkit.JavascriptInterface
        fun mediaSession(json: String) {
            main.post { controls?.update(json) }
        }

        @android.webkit.JavascriptInterface
        fun unread(json: String) {
            main.post {
                UnreadNotifications.update(json)
                if (UnreadNotifications.hasUnread()) owner?.requestNotifications(0)
            }
        }

        @android.webkit.JavascriptInterface
        fun watch(): String = (owner?.watchSettings() ?: org.json.JSONObject()).toString()

        @android.webkit.JavascriptInterface
        fun setWatch(mode: String) {
            val value = Watch.Mode.values().firstOrNull { it.name == mode } ?: return
            ui { if (launcher.visibility == View.VISIBLE) chooseWatch(value) }
        }

        @android.webkit.JavascriptInterface
        fun update(): String = (owner?.updateSettings() ?: org.json.JSONObject()).toString()

        // only from the settings of the app, not from a site
        @android.webkit.JavascriptInterface
        fun updateDo(action: String) {
            ui { if (launcher.visibility == View.VISIBLE) updateDo(action) }
        }

        @android.webkit.JavascriptInterface
        fun speech(): String = owner?.getString(R.string.speech_open) ?: ""

        @android.webkit.JavascriptInterface
        fun speechOpen() {
            ui { if (launcher.visibility == View.VISIBLE) startActivity(Intent(this, SpeechActivity::class.java)) }
        }

        @android.webkit.JavascriptInterface
        fun allowBackground() {
            ui { if (launcher.visibility == View.VISIBLE) askBattery() }
        }

        @android.webkit.JavascriptInterface
        fun unreadDone(id: String, ok: Boolean) {
            main.post { UnreadNotifications.done(id, ok) }
        }

        @android.webkit.JavascriptInterface
        fun openSite(url: String) {
            ui {
                pendingAddress = if (launcher.visibility == View.VISIBLE) url else null
                this.openSite(url)
            }
        }

        @android.webkit.JavascriptInterface
        fun mqttOpen(json: String) {
            ui { mqttOpen(json) }
        }

        @android.webkit.JavascriptInterface
        fun mqttDo(json: String) {
            ui { mqttDo(json) }
        }

        @android.webkit.JavascriptInterface
        fun giveDo(json: String) {
            ui { giveDo(json) }
        }

        @android.webkit.JavascriptInterface
        fun deviceOpen(on: Boolean) {
            ui { deviceOpen(on) }
        }

        @android.webkit.JavascriptInterface
        fun deviceDo(json: String) {
            ui { deviceDo(json) }
        }

        @android.webkit.JavascriptInterface
        fun geoOpen(on: Boolean) {
            ui { geoOpen(on) }
        }

        @android.webkit.JavascriptInterface
        fun geoDo(json: String) {
            ui { geoDo(json) }
        }

        @android.webkit.JavascriptInterface
        fun cellOpen(on: Boolean) {
            ui { cellOpen(on) }
        }

        @android.webkit.JavascriptInterface
        fun cellDo(json: String) {
            ui { cellDo(json) }
        }

        @android.webkit.JavascriptInterface
        fun netOpen(on: Boolean) {
            ui { netOpen(on) }
        }

        @android.webkit.JavascriptInterface
        fun netDo(json: String) {
            ui { netDo(json) }
        }

        @android.webkit.JavascriptInterface
        fun wifiScan(on: Boolean) {
            ui { wifiScan(on) }
        }

        @android.webkit.JavascriptInterface
        fun wifiFix() {
            ui { wifiFix() }
        }

        @android.webkit.JavascriptInterface
        fun bleScan(on: Boolean) {
            ui { bleScan(on) }
        }

        @android.webkit.JavascriptInterface
        fun bleFix() {
            ui { bleFix() }
        }

        @android.webkit.JavascriptInterface
        fun bleBackground(json: String) {
            ui { bleBackground(json) }
        }

        // offsets are less than 8 MB: a number of JavaScript fits
        @android.webkit.JavascriptInterface
        fun bleLog(offset: Int) {
            ui { bleLog(offset.toLong()) }
        }

        @android.webkit.JavascriptInterface
        fun bleLogDone(offset: Int) {
            ui { bleLogDone(offset.toLong()) }
        }

        @android.webkit.JavascriptInterface
        fun bleDecrypt(key: String, nonce: String, aad: String, data: String, tag: String): String = Ble.decrypt(key, nonce, aad, data, tag)

        @android.webkit.JavascriptInterface
        fun shareFiles(json: String) {
            ui { shareFiles(json) }
        }

        @android.webkit.JavascriptInterface
        fun openSettings() {
            ui { showSettings() }
        }

        @android.webkit.JavascriptInterface
        fun closeSettings() {
            ui { if (launcher.visibility == View.VISIBLE && address.isNotEmpty()) closeSettingsPage() }
        }

        @android.webkit.JavascriptInterface
        fun forgetSite(url: String) {
            ui { if (launcher.visibility == View.VISIBLE && url == address) { address = ""; PageCopy.delete() } }
        }

        @android.webkit.JavascriptInterface
        fun scanQr() {
            ui { showQrScanner() }
        }

        @android.webkit.JavascriptInterface
        fun startNativeVoiceRecording() {
            ui { requestNativeVoiceRecording() }
        }

        @android.webkit.JavascriptInterface
        fun openNativeCamera(kind: String) {
            val mime = when (kind.lowercase()) {
                "image" -> "image/jpeg"
                "video" -> "video/mp4"
                else -> return
            }
            ui {
                if (site.visibility != View.VISIBLE) return@ui
                pendingNativeCameraMimeType = mime
                val labelId = if (kind.equals("video", ignoreCase = true)) "tm_cam_video_btn" else "tm_cam_photo"
                site.evaluateJavascript(
                    "(function(){var label=document.getElementById('$labelId');var input=label&&label.querySelector('input[type=file]');if(input)input.click();})()",
                    null
                )
            }
        }

        @android.webkit.JavascriptInterface
        fun setMediaDiagnosticsEnabled(enabled: Boolean) {
            ui { updateMediaDiagnosticsVisibility(enabled) }
        }
    }

    private fun requestNativeVoiceRecording() {
        if (site.visibility != View.VISIBLE) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), voiceRecordingPermissionRequestCode)
            return
        }
        requestAudioFileChooser()
    }

    /**
     * Open the page's existing file input, but route its chooser callback to the native recorder.
     * This lets the site's own input/change handler upload the resulting file as usual.
     */
    private fun requestAudioFileChooser() {
        if (site.visibility != View.VISIBLE) {
            Toast.makeText(this, "Сначала откройте чат MajorDoMo", Toast.LENGTH_SHORT).show()
            return
        }
        pendingNativeVoiceRecording = true
        site.evaluateJavascript(
            "window.__majordomoTriggerAudioFileSelection && window.__majordomoTriggerAudioFileSelection()"
        ) { result ->
            if (result != "true" && pendingNativeVoiceRecording) {
                pendingNativeVoiceRecording = false
                Toast.makeText(this, "Не найден элемент выбора файла на странице. Запись не запущена.", Toast.LENGTH_LONG).show()
                addMediaDiagnostic("NativeVoice: на странице не найден input[type=file] для передачи записи")
            }
        }
    }

    private fun startNativeVoiceRecording() {
        if (chooser == null) {
            Toast.makeText(this, "Страница не подготовила загрузку голосового сообщения", Toast.LENGTH_LONG).show()
            addMediaDiagnostic("NativeVoice: chooser callback отсутствует")
            return
        }

        val directory = File(cacheDir, "voice-recordings").apply { mkdirs() }
        directory.listFiles()?.filter {
            System.currentTimeMillis() - it.lastModified() > 24L * 60 * 60 * 1000
        }?.forEach { it.delete() }

        val output = try {
            File.createTempFile("voice_", ".m4a", directory)
        } catch (error: Exception) {
            addMediaDiagnostic("NativeVoice: не удалось создать файл: ${error.message}")
            finishFileChooser(null)
            return
        }

        val recorder = try {
            val instance = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else MediaRecorder()
            instance.setAudioSource(MediaRecorder.AudioSource.MIC)
            instance.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            instance.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            instance.setAudioSamplingRate(16000)
            instance.setAudioEncodingBitRate(24000)
            instance.setAudioChannels(1)
            instance.setOutputFile(output.absolutePath)
            instance.prepare()
            instance.start()
            instance
        } catch (error: Exception) {
            output.delete()
            addMediaDiagnostic("NativeVoice: запуск записи не удался: ${error.javaClass.simpleName}: ${error.message}")
            Toast.makeText(this, "Не удалось начать запись голосового сообщения", Toast.LENGTH_LONG).show()
            finishFileChooser(null)
            return
        }

        activeVoiceRecorder = recorder
        activeVoiceFile = output
        addMediaDiagnostic("NativeVoice: запись началась, формат AAC/M4A, mono, 16 kHz, 24 kbps")

        // Custom recording UI: a pulsing red indicator and animated waveform make recording state obvious.
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(8), dp(24), dp(12))
        }
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val recordingDot = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.rgb(230, 45, 55))
            }
            alpha = 1f
        }
        statusRow.addView(recordingDot, LinearLayout.LayoutParams(dp(12), dp(12)).apply {
            marginEnd = dp(9)
        })
        statusRow.addView(TextView(this).apply {
            text = "ИДЁТ ЗАПИСЬ"
            setTextColor(Color.rgb(210, 35, 45))
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            letterSpacing = 0.08f
        })
        content.addView(statusRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)
        ))

        val waveform = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val barHeights = intArrayOf(12, 22, 34, 18, 28, 40, 20, 32, 14, 26, 36, 16, 30, 20, 12)
        val bars = mutableListOf<View>()
        barHeights.forEachIndexed { index, height ->
            val bar = View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(3).toFloat()
                    setColor(Color.rgb(230, 45, 55))
                }
                pivotY = dp(height).toFloat()
            }
            bars.add(bar)
            waveform.addView(bar, LinearLayout.LayoutParams(dp(4), dp(height)).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            })
            val animator = android.animation.ObjectAnimator.ofFloat(bar, View.SCALE_Y, 0.25f, 1.0f, 0.4f).apply {
                duration = (430L + (index % 5) * 115L)
                startDelay = index * 45L
                repeatCount = android.animation.ValueAnimator.INFINITE
                repeatMode = android.animation.ValueAnimator.REVERSE
                interpolator = android.view.animation.LinearInterpolator()
            }
            activeVoiceAnimations.add(animator)
        }
        content.addView(waveform, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(58)
        ).apply {
            topMargin = dp(12)
        })
        content.addView(TextView(this).apply {
            text = "Нажмите «Готово», чтобы отправить сообщение"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.DKGRAY)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(8)
        })

        val pulse = android.animation.ObjectAnimator.ofFloat(recordingDot, View.ALPHA, 1f, 0.25f, 1f).apply {
            duration = 900L
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
        }
        activeVoiceAnimations.add(pulse)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Голосовое сообщение")
            .setView(content)
            .setPositiveButton("Готово", null)
            .setNegativeButton("Отмена") { _, _ -> finishNativeVoiceRecording(false) }
            .create()
        activeVoiceDialog = dialog
        dialog.setOnShowListener {
            activeVoiceAnimations.forEach { it.start() }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                finishNativeVoiceRecording(true)
            }
        }
        dialog.setOnCancelListener { finishNativeVoiceRecording(false) }
        dialog.show()
    }

    private fun finishNativeVoiceRecording(save: Boolean) {
        val recorder = activeVoiceRecorder
        val output = activeVoiceFile
        activeVoiceRecorder = null
        activeVoiceFile = null
        val dialog = activeVoiceDialog
        activeVoiceDialog = null
        activeVoiceAnimations.forEach { animator ->
            try { animator.cancel() } catch (_: Exception) {}
        }
        activeVoiceAnimations.clear()
        try { recorder?.stop() } catch (error: Exception) {
            addMediaDiagnostic("NativeVoice: stop завершился ошибкой: ${error.javaClass.simpleName}: ${error.message}")
        } finally {
            try { recorder?.reset() } catch (_: Exception) {}
            try { recorder?.release() } catch (_: Exception) {}
        }
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()

        if (!save || output == null || !output.exists() || output.length() <= 0L) {
            output?.delete()
            finishFileChooser(null)
            addMediaDiagnostic("NativeVoice: запись отменена или получен пустой файл")
            return
        }

        val limit = pendingUploadLimitBytes
        val outputSize = output.length()
        if (limit != null && outputSize > limit) {
            output.delete()
            Toast.makeText(this, "Запись превышает лимит загрузки страницы. Запишите более короткое сообщение.", Toast.LENGTH_LONG).show()
            addMediaDiagnostic("NativeVoice: файл $outputSize байт превышает лимит $limit")
            finishFileChooser(null)
            return
        }

        val uri = try {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", output)
        } catch (error: Exception) {
            output.delete()
            addMediaDiagnostic("NativeVoice: FileProvider error: ${error.message}")
            finishFileChooser(null)
            return
        }
        addMediaDiagnostic("NativeVoice: готов файл ${output.length()} байт; передаём через штатный file chooser")
        finishFileChooser(arrayOf(uri))
    }

    /**
     * Install a narrow click hook for common microphone/voice controls. The native recorder
     * then returns its M4A through the existing file input, so the site's upload handler remains
     * responsible for sending the message.
     */

    /**
     * The terminals page uses capture file inputs for camera buttons. Some Android WebView
     * versions report isCaptureEnabled=false and open the gallery instead. Route those
     * explicit camera buttons through the native camera intents, while leaving gallery
     * and ordinary attachment inputs untouched.
     */
    private fun installNativeCameraButtonHook(view: WebView) {
        val script = """
            (function() {
              try {
                if (window.__majordomoNativeCameraHookInstalled) return;
                window.__majordomoNativeCameraHookInstalled = true;
                document.addEventListener('click', function(event) {
                  var target = event.target;
                  if (!target || !target.closest) return;
                  var label = target.closest('#tm_cam_photo, #tm_cam_video_btn');
                  if (!label || target.tagName === 'INPUT') return;
                  if (!window.MajordomoApp ||
                      typeof window.MajordomoApp.openNativeCamera !== 'function') return;
                  event.preventDefault();
                  event.stopPropagation();
                  if (event.stopImmediatePropagation) event.stopImmediatePropagation();
                  window.MajordomoApp.openNativeCamera(
                    label.id === 'tm_cam_video_btn' ? 'video' : 'image'
                  );
                }, true);
              } catch (e) {
                console.log('[NativeCamera] hook error: ' + e.name + ': ' + e.message);
              }
            })();
        """.trimIndent()
        view.evaluateJavascript(script, null)
    }

    private fun installNativeVoiceRecordingHook(view: WebView) {
        val script = """
            (function() {
              try {
                if (window.__majordomoNativeVoiceHookInstalled) return;
                window.__majordomoNativeVoiceHookInstalled = true;
                window.__majordomoTriggerAudioFileSelection = function() {
                  var inputs = Array.prototype.slice.call(document.querySelectorAll('input[type="file"]'));
                  var input = inputs.find(function(el) { return /audio|voice|sound/i.test(el.accept || ''); });
                  if (!input) input = inputs.find(function(el) { return !/image|video/i.test(el.accept || ''); });
                  if (!input) input = inputs[0];
                  if (!input) return false;
                  input.click();
                  return true;
                };
                document.addEventListener('click', function(event) {
                  var target = event.target;
                  if (!target || !target.closest) return;
                  var sendButton = target.closest('#tm_send');
                  if (!sendButton) return;

                  var micMode = false;
                  try {
                    if (typeof tmMicMode === 'function') micMode = !!tmMicMode();
                    else if (typeof window.tmMicMode === 'function') micMode = !!window.tmMicMode();
                    else {
                      console.log('[NativeVoice] #tm_send clicked, but tmMicMode() is not globally accessible');
                      return;
                    }
                  } catch (e) {
                    console.log('[NativeVoice] tmMicMode() check failed: ' + e.name + ': ' + e.message);
                    return;
                  }
                  console.log('[NativeVoice] #tm_send clicked; micMode=' + micMode);
                  if (!micMode) return;

                  // Prefer the page's own recorder on secure origins when the browser
                  // APIs it needs are available. Use native Android recording only as
                  // a fallback for HTTP/insecure contexts or missing recording APIs.
                  var browserRecordingAvailable = !!(
                    window.isSecureContext &&
                    navigator.mediaDevices &&
                    typeof navigator.mediaDevices.getUserMedia === 'function' &&
                    typeof window.MediaRecorder === 'function'
                  );
                  console.log('[NativeVoice] recording capability: secureContext=' +
                    !!window.isSecureContext +
                    '; getUserMedia=' + !!(navigator.mediaDevices &&
                      typeof navigator.mediaDevices.getUserMedia === 'function') +
                    '; MediaRecorder=' + (typeof window.MediaRecorder === 'function') +
                    '; browserRecordingAvailable=' + browserRecordingAvailable);
                  if (browserRecordingAvailable) {
                    console.log('[NativeVoice] using the page browser recorder');
                    return;
                  }

                  if (!window.MajordomoApp || typeof window.MajordomoApp.startNativeVoiceRecording !== 'function') {
                    console.log('[NativeVoice] bridge startNativeVoiceRecording is unavailable');
                    return;
                  }

                  event.preventDefault();
                  event.stopPropagation();
                  if (event.stopImmediatePropagation) event.stopImmediatePropagation();
                  console.log('[NativeVoice] browser recording unavailable; starting native recorder');
                  window.MajordomoApp.startNativeVoiceRecording();
                }, true);
                console.log('[NativeVoice] hook installed');
              } catch (e) {
                console.log('[NativeVoice] hook error: ' + e.name + ': ' + e.message);
              }
            })();
        """.trimIndent()
        view.evaluateJavascript(script, null)
        addMediaDiagnostic("Установлен перехватчик кнопки голосовой записи: ${view.url ?: "(URL неизвестен)"}")
    }

    /**
     * Read tmMaxFile from the active page. The server substitutes its effective
     * PHP upload limit into this variable; 50 MiB is only our hard ceiling.
     * A small margin is reserved for multipart request overhead.
     */
    private fun resolveUploadLimitBytes(view: WebView, callback: (Long?) -> Unit) {
        val script = """
            (function() {
                try {
                    var html = document.documentElement ? document.documentElement.innerHTML : '';
                    if (html.indexOf('[#MAX_FILE_MB#]') !== -1) return null;
                    if (typeof tmMaxFile !== 'undefined') {
                        var n = Number(tmMaxFile);
                        if (isFinite(n) && n > 0) return n;
                    }
                    var match = html.match(/tmMaxFile\s*=\s*parseFloat\(\s*['"]([^'"]+)['"]\s*\)/);
                    if (match) {
                        var parsed = parseFloat(match[1]);
                        if (isFinite(parsed) && parsed > 0) return parsed;
                    }
                } catch (e) {}
                return null;
            })()
        """.trimIndent()
        view.evaluateJavascript(script) { result ->
            val mb = result?.trim()?.removeSurrounding("\"")?.toDoubleOrNull()
            val limit = mb
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?.let { (it * 1024.0 * 1024.0 * 0.95).toLong() }
                ?.coerceAtMost(MAX_UPLOAD_VIDEO_BYTES)
                ?.takeIf { it > 0L }
            if (limit == null) {
                addMediaDiagnostic("Не удалось прочитать tmMaxFile со страницы ${view.url}")
            } else {
                addMediaDiagnostic("Лимит загрузки со страницы: %.2f МиБ".format(
                    java.util.Locale.getDefault(), limit / (1024.0 * 1024.0)
                ))
            }
            callback(limit)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        when (requestCode) {
            cameraCaptureCode -> {
                val outputUri = pendingCaptureUri
                val outputFile = pendingCaptureFile
                val capturedUri = when {
                    resultCode != RESULT_OK -> null
                    data?.data != null -> data.data
                    outputUri != null && outputFile?.exists() == true && outputFile.length() > 0L -> outputUri
                    else -> null
                }

                if (capturedUri != null) {
                    prepareMediaForUpload(capturedUri, pendingUploadLimitBytes) { uploadUri ->
                        if (uploadUri != null) {
                            chooser?.onReceiveValue(arrayOf(uploadUri))
                            clearPendingCapture(deleteFile = uploadUri != capturedUri || capturedUri != outputUri)
                        } else {
                            chooser?.onReceiveValue(null)
                            clearPendingCapture(deleteFile = true)
                        }
                        chooser = null
                        pendingChooserParams = null
                    }
                } else {
                    // Some camera apps return RESULT_CANCELED or do not write the output URI.
                    // Fall back to the normal picker so the user can still select an existing file.
                    clearPendingCapture(deleteFile = true)
                    if (!launchFileChooser()) finishFileChooser(null)
                }
            }
            fileChooserCode -> {
                val result = if (resultCode == RESULT_OK) WebChromeClient.FileChooserParams.parseResult(resultCode, data) else null
                if (result.isNullOrEmpty()) {
                    finishFileChooser(null)
                } else {
                    // Prepare selected images and oversized videos before returning them to WebView.
                    prepareMediaBatch(result, pendingUploadLimitBytes) { prepared ->
                        finishFileChooser(prepared)
                    }
                }
            }
        }
    }


    /**
     * Prepare an item before returning it through WebView's file chooser.
     * Photos keep the existing compression path; videos over the current page limit
     * are sent to the native trimming dialog. Other files are untouched.
     */
    private fun prepareMediaForUpload(uri: Uri, maxBytes: Long?, callback: (Uri?) -> Unit) {
        when {
            isImageUri(uri) -> Thread {
                val prepared = prepareImageForUpload(uri)
                runOnUiThread { callback(prepared) }
            }.start()
            isVideoUri(uri) -> {
                if (maxBytes == null) {
                    Toast.makeText(this, "Не удалось определить лимит загрузки сервера. Обновите страницу и попробуйте снова.", Toast.LENGTH_LONG).show()
                    callback(null)
                    return
                }
                Thread {
                    val initialSize = getUriSize(uri)
                    val measured = if (initialSize > 0L) Pair(uri, initialSize) else copyVideoToCache(uri)
                    runOnUiThread {
                        if (measured == null || measured.second <= 0L) {
                            Toast.makeText(this, "Не удалось определить размер видео", Toast.LENGTH_LONG).show()
                            callback(null)
                        } else if (measured.second <= maxBytes) {
                            callback(measured.first)
                        } else {
                            showVideoTrimDialog(measured.first, maxBytes, callback)
                        }
                    }
                }.start()
            }
            else -> callback(uri)
        }
    }

    private fun prepareMediaBatch(uris: Array<Uri>, maxBytes: Long?, callback: (Array<Uri>?) -> Unit) {
        val prepared = ArrayList<Uri>(uris.size)
        fun next(index: Int) {
            if (index >= uris.size) {
                callback(prepared.toTypedArray())
                return
            }
            prepareMediaForUpload(uris[index], maxBytes) { uri ->
                if (uri == null) {
                    callback(null)
                } else {
                    prepared.add(uri)
                    next(index + 1)
                }
            }
        }
        next(0)
    }

    private fun isVideoUri(uri: Uri): Boolean {
        val mime = try { contentResolver.getType(uri) } catch (_: Exception) { null }
        if (mime?.startsWith("video/", ignoreCase = true) == true) return true
        val name = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) { null }
        val extension = (name ?: uri.lastPathSegment ?: "").substringAfterLast('.', "").lowercase()
        return extension in setOf("mp4", "m4v", "mov", "3gp", "webm", "mkv")
    }

    private fun copyVideoToCache(uri: Uri): Pair<Uri, Long>? {
        val directory = File(cacheDir, "video-trim").apply { mkdirs() }
        val output = File.createTempFile("source_", ".mp4", directory)
        return try {
            val input = contentResolver.openInputStream(uri) ?: throw IllegalStateException("Cannot open video URI")
            input.use { source ->
                output.outputStream().use { destination -> source.copyTo(destination) }
            }
            if (output.length() <= 0L) {
                output.delete()
                null
            } else {
                Pair(FileProvider.getUriForFile(this, "$packageName.fileprovider", output), output.length())
            }
        } catch (error: Exception) {
            output.delete()
            addMediaDiagnostic("Не удалось скопировать видео для проверки размера: ${error.javaClass.simpleName}: ${error.message}")
            null
        }
    }

    private fun getUriSize(uri: Uri): Long {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    val size = cursor.getLong(0)
                    if (size > 0L) return size
                }
            }
        } catch (_: Exception) { }
        return try {
            if (uri.scheme == "file") File(uri.path ?: return -1L).length() else -1L
        } catch (_: Exception) { -1L }
    }

    private fun showVideoTrimDialog(uri: Uri, maxBytes: Long, callback: (Uri?) -> Unit) {
        val durationMs = try {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(this, uri)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } finally {
                retriever.release()
            }
        } catch (_: Exception) { 0L }

        if (durationMs < 1000L) {
            Toast.makeText(this, "Не удалось определить длительность видео для обрезки", Toast.LENGTH_LONG).show()
            callback(null)
            return
        }

        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val preview = VideoView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(210))
            setVideoURI(uri)
            setOnPreparedListener { player ->
                player.isLooping = true
                start()
            }
        }
        rootLayout.addView(preview)

        val sizeMb = getUriSize(uri).toDouble() / (1024.0 * 1024.0)
        val info = TextView(this).apply {
            text = "Размер: %.1f МБ. Лимит: %.0f МБ. Выберите фрагмент видео.".format(
                java.util.Locale.getDefault(), sizeMb, maxBytes / (1024.0 * 1024.0)
            )
            setPadding(0, dp(8), 0, dp(8))
        }
        rootLayout.addView(info)

        val startLabel = TextView(this).apply { text = "Начало: 00:00" }
        val startBar = SeekBar(this).apply {
            max = 1000
            progress = 0
        }
        val endLabel = TextView(this).apply { text = "Конец: " + formatVideoTime(durationMs) }
        val endBar = SeekBar(this).apply {
            max = 1000
            progress = 1000
        }
        rootLayout.addView(startLabel)
        rootLayout.addView(startBar)
        rootLayout.addView(endLabel)
        rootLayout.addView(endBar)

        var startMs = 0L
        var endMs = durationMs
        startBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                startMs = durationMs * progress / 1000L
                if (startMs >= endMs - 1000L) {
                    startMs = (endMs - 1000L).coerceAtLeast(0L)
                    startBar.progress = (startMs * 1000L / durationMs).toInt()
                }
                startLabel.text = "Начало: " + formatVideoTime(startMs)
                preview.seekTo(startMs.toInt())
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        endBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                endMs = durationMs * progress / 1000L
                if (endMs <= startMs + 1000L) {
                    endMs = (startMs + 1000L).coerceAtMost(durationMs)
                    endBar.progress = (endMs * 1000L / durationMs).toInt()
                }
                endLabel.text = "Конец: " + formatVideoTime(endMs)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val dialog = AlertDialog.Builder(this)
            .setTitle("Обрезка видео")
            .setView(rootLayout)
            .setNegativeButton("Отмена") { _, _ ->
                preview.stopPlayback()
                callback(null)
            }
            .setPositiveButton("Обрезать") { _, _ ->
                preview.stopPlayback()
                Toast.makeText(this, "Обрезаем видео…", Toast.LENGTH_SHORT).show()
                Thread {
                    val output = try { trimVideo(uri, startMs, endMs) } catch (error: Exception) {
                        addMediaDiagnostic("Обрезка видео не удалась: ${error.javaClass.simpleName}: ${error.message}")
                        null
                    }
                    runOnUiThread {
                        if (output == null) {
                            Toast.makeText(this, "Не удалось обрезать видео. Попробуйте другой файл.", Toast.LENGTH_LONG).show()
                            callback(null)
                        } else {
                            val outputUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", output)
                            if (output.length() > maxBytes) {
                                Toast.makeText(this, "Фрагмент всё ещё больше лимита. Выберите более короткий.", Toast.LENGTH_LONG).show()
                                showVideoTrimDialog(outputUri, maxBytes, callback)
                            } else {
                                callback(outputUri)
                            }
                        }
                    }
                }.start()
            }
            .create()
        dialog.setOnDismissListener { preview.stopPlayback() }
        dialog.show()
    }

    private fun trimVideo(uri: Uri, requestedStartMs: Long, requestedEndMs: Long): File {
        val directory = File(cacheDir, "video-trim").apply { mkdirs() }
        directory.listFiles()?.filter {
            System.currentTimeMillis() - it.lastModified() > 24L * 60 * 60 * 1000
        }?.forEach { it.delete() }
        val output = File.createTempFile("trim_", ".mp4", directory)
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            extractor = MediaExtractor()
            extractor.setDataSource(this, uri, null)
            val retriever = MediaMetadataRetriever()
            val rotation = try {
                retriever.setDataSource(this, uri)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            } finally {
                retriever.release()
            }
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation != 0) muxer.setOrientationHint(rotation)

            val trackMap = HashMap<Int, Int>()
            var videoTrackFound = false
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    val muxerTrack = muxer.addTrack(format)
                    trackMap[i] = muxerTrack
                    extractor.selectTrack(i)
                    if (mime.startsWith("video/")) videoTrackFound = true
                }
            }
            if (!videoTrackFound || trackMap.isEmpty()) throw IllegalArgumentException("No supported audio/video tracks")
            muxer.start()
            muxerStarted = true

            val startUs = requestedStartMs * 1000L
            val endUs = requestedEndMs * 1000L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val firstSampleTime = extractor.sampleTime.coerceAtLeast(0L)
            val buffer = java.nio.ByteBuffer.allocate(2 * 1024 * 1024)
            val sampleInfo = MediaCodec.BufferInfo()
            while (true) {
                val sourceTrack = extractor.sampleTrackIndex
                if (sourceTrack < 0) break
                val sampleTime = extractor.sampleTime
                if (sampleTime > endUs) break
                val outputTrack = trackMap[sourceTrack]
                if (outputTrack != null) {
                    buffer.clear()
                    val sampleSize = extractor.readSampleData(buffer, 0)
                    if (sampleSize < 0) break
                    sampleInfo.set(
                        0,
                        sampleSize,
                        (sampleTime - firstSampleTime).coerceAtLeast(0L),
                        extractor.sampleFlags
                    )
                    muxer.writeSampleData(outputTrack, buffer, sampleInfo)
                }
                if (!extractor.advance()) break
            }
            muxer.stop()
            muxerStarted = false
            return output
        } catch (error: Exception) {
            output.delete()
            throw error
        } finally {
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { extractor?.release() } catch (_: Exception) {}
        }
    }

    private fun formatVideoTime(ms: Long): String {
        val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0) "%02d:%02d:%02d".format(hours, minutes, seconds)
        else "%02d:%02d".format(minutes, seconds)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()


    companion object {
        const val ACTION_SETTINGS = "com.majordomo.messenger.SETTINGS"
        const val ACTION_INSTALL = "com.majordomo.messenger.INSTALL_UPDATE"
        private const val START_PAGE = "file:///android_asset/index.html"
        private const val RETRY_DELAY = 10_000L
        private const val REVEAL_LIMIT = 3_000L
        private const val COPY_WAIT = 400L
        private const val PAGE_WAIT = 4_000L
        private const val COPY_DELAY = 3_000L
        const val MAX_UPLOAD_PHOTO_BYTES = 1_800_000L
        // Matches the current MajorDoMo media page's 50 MiB file/video limit.
        const val MAX_UPLOAD_VIDEO_BYTES = 50L * 1024L * 1024L
        const val MAX_UPLOAD_PHOTO_DIMENSION = 1920
        const val MIN_UPLOAD_PHOTO_DIMENSION = 640
    }

    /**
     * Return a cache-backed JPEG URI for images that can be decoded. Non-images and
     * any image that cannot be processed are returned unchanged to avoid breaking uploads.
     */
    private fun prepareImageForUpload(uri: Uri): Uri {
        if (!isImageUri(uri)) return uri

        var decoded: Bitmap? = null
        var oriented: Bitmap? = null
        var working: Bitmap? = null
        try {
            val directory = File(cacheDir, "camera-capture").apply { mkdirs() }
            // Cache is temporary; remove prepared photos older than a day.
            directory.listFiles()?.filter {
                it.name.startsWith("upload_") && System.currentTimeMillis() - it.lastModified() > 24L * 60 * 60 * 1000
            }?.forEach { it.delete() }

            val orientation = try {
                contentResolver.openInputStream(uri)?.use { input ->
                    ExifInterface(input).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                } ?: ExifInterface.ORIENTATION_NORMAL
            } catch (_: Exception) {
                ExifInterface.ORIENTATION_NORMAL
            }

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return uri

            val sample = calculateInSampleSize(bounds.outWidth, bounds.outHeight, MAX_UPLOAD_PHOTO_DIMENSION)
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            decoded = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                ?: return uri
            oriented = orientBitmap(decoded!!, orientation)
            if (oriented !== decoded) decoded?.recycle()
            decoded = null
            working = oriented
            oriented = null

            // First cap dimensions, then lower JPEG quality; if still oversized, scale
            // down gradually until the result fits the server's 2 MB limit with margin.
            working = scaleToMaxDimension(working!!, MAX_UPLOAD_PHOTO_DIMENSION)
            var bytes: ByteArray
            var quality: Int
            while (true) {
                quality = 88
                bytes = ByteArrayOutputStream().use { output ->
                    while (true) {
                        output.reset()
                        working!!.compress(Bitmap.CompressFormat.JPEG, quality, output)
                        if (output.size().toLong() <= MAX_UPLOAD_PHOTO_BYTES || quality <= 50) break
                        quality -= 7
                    }
                    output.toByteArray()
                }
                if (bytes.size.toLong() <= MAX_UPLOAD_PHOTO_BYTES) break
                val current = working!!
                val nextWidth = (current.width * 0.85f).toInt().coerceAtLeast(1)
                val nextHeight = (current.height * 0.85f).toInt().coerceAtLeast(1)
                if (current.width <= MIN_UPLOAD_PHOTO_DIMENSION && current.height <= MIN_UPLOAD_PHOTO_DIMENSION) {
                    // Very unusual image; return original rather than produce an oversized result.
                    return uri
                }
                val smaller = Bitmap.createScaledBitmap(current, nextWidth, nextHeight, true)
                if (smaller !== current) current.recycle()
                working = smaller
            }

            val outputFile = File.createTempFile("upload_", ".jpg", directory)
            outputFile.outputStream().use { it.write(bytes) }
            return FileProvider.getUriForFile(this, "$packageName.fileprovider", outputFile)
        } catch (error: Exception) {
            addMediaDiagnostic("Фото не удалось сжать, отправляем оригинал: ${error.javaClass.simpleName}")
            return uri
        } finally {
            decoded?.recycle()
            oriented?.recycle()
            working?.recycle()
        }
    }

    private fun isImageUri(uri: Uri): Boolean {
        val mime = try { contentResolver.getType(uri) } catch (_: Exception) { null }
        if (mime?.startsWith("image/", ignoreCase = true) == true) return true
        val name = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) { null }
        val extension = (name ?: uri.lastPathSegment ?: "").substringAfterLast('.', "").lowercase()
        return extension in setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "bmp", "gif")
    }

    private fun calculateInSampleSize(width: Int, height: Int, maxDimension: Int): Int {
        var sample = 1
        while (width / (sample * 2) >= maxDimension && height / (sample * 2) >= maxDimension) {
            sample *= 2
        }
        while (maxOf(width / sample, height / sample) > maxDimension * 2) sample *= 2
        return sample.coerceAtLeast(1)
    }

    private fun scaleToMaxDimension(bitmap: Bitmap, maxDimension: Int): Bitmap {
        val largest = maxOf(bitmap.width, bitmap.height)
        if (largest <= maxDimension) return bitmap
        val ratio = maxDimension.toFloat() / largest
        val scaled = Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * ratio).toInt().coerceAtLeast(1),
            (bitmap.height * ratio).toInt().coerceAtLeast(1),
            true
        )
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    private fun orientBitmap(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postScale(-1f, 1f)
                matrix.postRotate(90f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postScale(-1f, 1f)
                matrix.postRotate(270f)
            }
            else -> return bitmap
        }
        return try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun captureMimeType(acceptTypes: Array<String>): String? {
        val types = acceptTypes.map { it.substringBefore(';').trim().lowercase() }.filter { it.isNotEmpty() }
        return when {
            types.any { it == "image/*" || it.startsWith("image/") } -> "image/jpeg"
            types.any { it == "video/*" || it.startsWith("video/") } -> "video/mp4"
            else -> null
        }
    }

    private fun launchCameraCapture(mimeType: String): Boolean {
        val action = if (mimeType.startsWith("video/")) Intent(MediaStore.ACTION_VIDEO_CAPTURE) else Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        return try {
            val directory = File(cacheDir, "camera-capture").apply { mkdirs() }
            val extension = if (mimeType.startsWith("video/")) ".mp4" else ".jpg"
            val outputFile = File.createTempFile("capture_", extension, directory)
            val outputUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", outputFile)
            action.putExtra(MediaStore.EXTRA_OUTPUT, outputUri)
            action.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            action.clipData = android.content.ClipData.newUri(contentResolver, "capture", outputUri)
            if (action.resolveActivity(packageManager) == null) {
                outputFile.delete()
                return false
            }
            pendingCaptureUri = outputUri
            pendingCaptureFile = outputFile
            startActivityForResult(action, cameraCaptureCode)
            true
        } catch (_: android.content.ActivityNotFoundException) {
            clearPendingCapture(deleteFile = true)
            false
        } catch (_: Exception) {
            clearPendingCapture(deleteFile = true)
            false
        }
    }

    private fun launchFileChooser(): Boolean {
        val params = pendingChooserParams
        return try {
            if (params == null) {
                finishFileChooser(null)
                false
            } else {
                startActivityForResult(params.createIntent(), fileChooserCode)
                true
            }
        } catch (_: Exception) {
            finishFileChooser(null)
            false
        }
    }

    private fun finishFileChooser(result: Array<Uri>?) {
        chooser?.onReceiveValue(result)
        chooser = null
        pendingChooserParams = null
        clearPendingCapture(deleteFile = result == null)
    }

    private fun clearPendingCapture(deleteFile: Boolean) {
        if (deleteFile) pendingCaptureFile?.let { try { it.delete() } catch (_: Exception) { } }
        pendingCaptureUri = null
        pendingCaptureFile = null
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == voiceRecordingPermissionRequestCode) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                requestAudioFileChooser()
            } else {
                Toast.makeText(this, "Для записи голосового сообщения нужен доступ к микрофону", Toast.LENGTH_LONG).show()
            }
            return
        }
        if (requestCode == stepsPermissionRequestCode) {
            if (deviceWanted) device.again()
            return
        }
        if (requestCode == geoPermissionRequestCode) {
            GeoMark.init(this)
            if (geoWanted) { geo.start(); sendGeo(org.json.JSONObject().put("back", GeoMark.state())) }
            if (GeoMark.wanted) BackgroundSessionService.update(this) // now the service may ask for the position
            return
        }
        if (requestCode == cellPermissionRequestCode) {
            if (cellWanted) cell.start()
            return
        }
        if (requestCode == wifiPermissionRequestCode) {
            if (wifiWanted) wifi.start()
            return
        }
        if (requestCode == blePermissionRequestCode) {
            if (bleWanted) ble.start()
            return
        }
        if (requestCode == notificationPermissionRequestCode) {
            val count = pendingUnreadCount
            pendingUnreadCount = null
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED && count != null) {
                if (UnreadNotifications.hasUnread()) UnreadNotifications.refresh() else UnreadNotifications.titleCount(count)
            }
            return
        }
        if (requestCode == qrCameraPermissionRequestCode) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                showQrScanner()
            } else {
                Toast.makeText(this, "Для сканирования QR-кода нужен доступ к камере", Toast.LENGTH_LONG).show()
            }
            return
        }
        if (requestCode == permissionRequestCode) {
            val request = pendingRequest
            if (request != null) {
                val granted = pendingResources.filter { resource ->
                    when (resource) {
                        PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                        PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                        else -> false
                    }
                }.toTypedArray()
                addMediaDiagnostic("Результат Android: ${permissions.zip(grantResults.toList())}; разрешено WebView=${granted.joinToString()}; CAMERA=${checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED}; RECORD_AUDIO=${checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED}")
                if (granted.isNotEmpty()) grantMediaRequest(request, granted) else {
                    try { request.deny() } catch (_: Exception) {}
                }
            }
            pendingRequest = null
            pendingResources = emptyArray()
            pendingAndroidPermissions = emptyList()
            permissionRequestInProgress = false
            processQueuedMediaRequests()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::launcher.isInitialized) {
            val launcherState = Bundle()
            launcher.saveState(launcherState)
            outState.putBundle("launcher_state", launcherState)
        }
        if (::site.isInitialized) {
            val siteState = Bundle()
            site.saveState(siteState)
            outState.putBundle("site_state", siteState)
        }
        outState.putBoolean("showing_site", ::site.isInitialized && site.visibility == View.VISIBLE)
        super.onSaveInstanceState(outState)
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION") // Preserve existing back-navigation behavior on all supported API levels.
    override fun onBackPressed() {
        if (!::site.isInitialized) { super.onBackPressed(); return }
        when {
            site.visibility != View.VISIBLE -> if (address.isNotEmpty()) closeSettingsPage() else super.onBackPressed()
            pendingAddress != null && covered -> { // the first connection is cancelled
                opening++
                site.stopLoading()
                pendingAddress = null
                hideCover()
                showSettings()
                setBackgroundSession(false)
            }
            !covered && site.canGoBack() -> site.goBack()
            else -> moveTaskToBack(true) // the page stays open
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        Report.init(this)
        Report.foreground = true
        if (copyShown || (covered && failedUrl != null)) reconnect()
        Update.checkSometimes()
    }

    override fun onStop() {
        started = false
        Report.foreground = false
        if (bleWanted) ble.stop()
        if (wifiWanted) wifi.stop()
        if (cellWanted) cell.stop()
        if (geoWanted) geo.stop()
        if (deviceWanted) device.stop()
        handler.removeCallbacks(retry)
        handler.removeCallbacks(copyPage)
        takeCopy() // with the latest messages
        if (!covered) rememberLook() // the theme may have been changed
        super.onStop()
    }

    override fun onPause() {
        // Persist session cookies when leaving the app; deliberately do not pause
        // WebView timers so supported web sessions can continue while backgrounded.
        CookieManager.getInstance().flush()
        UnreadNotifications.foreground = false
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        UnreadNotifications.foreground = true
        if (bleWanted) ble.start() // the settings may have been changed
        if (wifiWanted) wifi.start()
        if (cellWanted) cell.start()
        GeoMark.init(this)
        if (deviceWanted) device.start()
        if (geoWanted) { geo.start(); sendGeo(org.json.JSONObject().put("back", GeoMark.state())) }
        // started by a restart of the phone the service had no right to the position, with the app on the screen it has
        if (GeoMark.wanted) BackgroundSessionService.update(this)
        showWatch()
        // back from the settings where installing is allowed
        if (installAsked) {
            installAsked = false
            Update.installWanted = false
            installUpdate()
        } else if (Update.installWanted) {
            Update.installWanted = false
            if (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()) installUpdate()
        }
        if (::site.isInitialized && site.visibility == View.VISIBLE) {
            site.onResume()
            site.resumeTimers()
        }
    }

    override fun onDestroy() {
        bleWanted = false
        ble.stopNow()
        wifiWanted = false
        wifi.stop()
        if (mqttWanted) { mqttWanted = false; mqttWatch.close() }
        netWanted = false
        net.close()
        cellWanted = false
        cell.stop()
        geoWanted = false
        Report.onChange = null
        geo.stop()
        deviceWanted = false
        device.stop()
        GeoMark.onChange = null
        handler.removeCallbacksAndMessages(null)
        chooser?.onReceiveValue(null)
        clearPendingCapture(deleteFile = true)
        pendingChooserParams = null
        pendingRequest?.deny()
        while (!queuedMediaRequests.isEmpty()) {
            try { queuedMediaRequests.removeFirst().request.deny() } catch (_: Exception) {}
        }
        pendingRequest = null
        pendingResources = emptyArray()
        pendingAndroidPermissions = emptyList()
        permissionRequestInProgress = false
        CookieManager.getInstance().flush()
        if (::page.isInitialized) {
            if (UnreadNotifications.page === page.command) {
                Push.onState = null
                Update.onChange = null
                // swiped away or recreated while the page plays: it goes on
                if (page.playing && opened && !covered && !copyShown) page.keep()
                else {
                    page.release()
                    if (isChangingConfigurations) UnreadNotifications.page = null else page.gone()
                }
            } else page.release() // another activity has a page of its own
        }
        if (::launcher.isInitialized) launcher.destroy()
        super.onDestroy()
    }
}
