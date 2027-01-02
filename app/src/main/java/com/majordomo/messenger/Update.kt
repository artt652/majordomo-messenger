package com.majordomo.messenger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** New versions of the app from the releases on GitHub. Nothing is loaded or installed without the user: Android asks too. */
object Update {
    enum class State { IDLE, CHECKING, LATEST, FOUND, LOADING, READY, FAILED }
    class Release(val version: String, val code: Long, val url: String, val size: Long, val sha256: String)

    private const val API = "https://api.github.com/repos/artt652/majordomo-messenger/releases/latest"
    private const val FILES = "https://github.com/artt652/majordomo-messenger/releases/download/"
    private const val PAGE = "https://github.com/artt652/majordomo-messenger/releases/tag/"
    private const val CHANNEL = "majordomo_new_versions"
    private const val NOTIFICATION = 7411
    const val NOTIFICATION_LOADING = 7412
    private const val DAY = 24L * 60 * 60 * 1000
    private const val HOUR = 60L * 60 * 1000
    private const val MAX_SIZE = 200_000_000L

    private lateinit var context: Context
    private val prefs: SharedPreferences by lazy { context.getSharedPreferences("update", Context.MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private val thread = Executors.newSingleThreadExecutor { Thread(it, "update").apply { isDaemon = true } }
    private val client by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).followSslRedirects(false).build()
    }

    var state = State.IDLE
        private set
    var release: Release? = null
        private set
    var percent = 0
        private set
    /** A string resource: why it has failed. */
    var error = 0
        private set
    var onChange: (() -> Unit)? = null
    @Volatile private var stopped = false

    var auto: Boolean
        get() = prefs.getBoolean("auto", true)
        set(value) { prefs.edit().putBoolean("auto", value).apply() }
    /** Kept on the disk for a few minutes: Android 11 closes the app when installing from it is allowed. */
    var installWanted: Boolean
        get() = System.currentTimeMillis() - prefs.getLong("install", 0) in 0 until 10 * 60_000L
        set(value) { prefs.edit().putLong("install", if (value) System.currentTimeMillis() else 0).commit() }
    val checked: Long get() = prefs.getLong("checked", 0)

    private val own: PackageInfo by lazy { context.packageManager.getPackageInfo(context.packageName, 0) }
    val version: String get() = own.versionName ?: ""
    private val code: Long get() = PackageInfoCompat.getLongVersionCode(own)

    fun init(context: Context) {
        if (this::context.isInitialized) return
        this.context = context.applicationContext
        val known = saved()
        if (known != null && newer(known, version, code)) {
            release = known
            state = if (file(known).let { it.length() > 0 && it.length() == known.size }) State.READY else State.FOUND
        } else {
            folder().deleteRecursively()
            prefs.edit().remove("version").apply()
            NotificationManagerCompat.from(this.context).cancel(NOTIFICATION) // installed
        }
    }

    /** When the app is opened or its service works: once a day. */
    fun checkSometimes() {
        val now = System.currentTimeMillis()
        // a clock set back must not stop the checks
        fun passed(key: String, time: Long) = now - prefs.getLong(key, 0) !in 0 until time
        if (auto && passed("checked", DAY) && passed("tried", HOUR)) check(false)
    }

    fun check(asked: Boolean) {
        if (state == State.CHECKING || state == State.LOADING) return
        val before = state
        prefs.edit().putLong("tried", System.currentTimeMillis()).apply()
        error = 0
        if (asked) set(State.CHECKING)
        thread.execute {
            val answer = try { Result.success(ask()) } catch (e: Exception) { Result.failure(e) }
            main.post {
                // the user has begun something meanwhile
                if (!asked && state != before) return@post
                val found = answer.getOrNull()
                when {
                    answer.isFailure -> if (asked) {
                        error = reason(answer.exceptionOrNull())
                        // what was found before is still there
                        set(if (before == State.READY || before == State.FOUND) before else State.FAILED)
                    }
                    found == null || !newer(found, version, code) -> {
                        checkedNow()
                        release = null
                        folder().deleteRecursively()
                        prefs.edit().remove("version").apply()
                        NotificationManagerCompat.from(context).cancel(NOTIFICATION)
                        set(State.LATEST)
                    }
                    else -> {
                        checkedNow()
                        val ready = before == State.READY && release?.version == found.version && file(found).exists()
                        if (!ready) folder().deleteRecursively()
                        release = found
                        save(found)
                        set(if (ready) State.READY else State.FOUND)
                        if (!asked) tell(found)
                    }
                }
            }
        }
    }

    /** From the settings; the notification starts the service itself. */
    fun load() {
        try { androidx.core.content.ContextCompat.startForegroundService(context, UpdateService.intent(context, UpdateService.ACTION_LOAD)) } catch (_: Exception) { begin() }
    }

    /** Called by the service. */
    fun begin() {
        val what = release ?: return
        // an old notification: it is loaded already
        if (state == State.READY) { show(); return }
        if (state != State.FOUND && state != State.FAILED) return
        NotificationManagerCompat.from(context).cancel(NOTIFICATION)
        stopped = false
        percent = 0
        error = 0
        set(State.LOADING)
        thread.execute {
            val part = File(folder(), "loading")
            val problem = try {
                download(what, part)
                wrong(what, part).also { if (it == 0 && !part.renameTo(file(what))) throw IOException("rename") }
            } catch (e: Exception) { if (stopped) -1 else reason(e) }
            if (problem != 0) part.delete()
            main.post {
                when (problem) {
                    0 -> set(State.READY)
                    -1 -> set(State.FOUND)
                    else -> { error = problem; set(State.FAILED) }
                }
                if (problem != -1) show()
            }
        }
    }

    fun stop() { stopped = true }

    /** The window of Android with the question; the settings first if the app may not ask it. */
    fun install(activity: android.app.Activity): Boolean {
        val what = release ?: return false
        val file = file(what)
        if (state != State.READY || !file.exists()) return false
        if (Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()) {
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName)))
            return false
        }
        // Android 6 cannot read the file from a provider
        val uri = if (Build.VERSION.SDK_INT >= 24) FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file) else Uri.fromFile(file)
        activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        return true
    }

    fun page(): String = PAGE + (release?.version ?: version)

    private fun set(value: State) { state = value; onChange?.invoke(); UpdateService.refresh() }
    private fun checkedNow() { prefs.edit().putLong("checked", System.currentTimeMillis()).apply() }

    private fun reason(e: Throwable?) = when {
        e is Refused -> R.string.update_limit
        e is org.json.JSONException || e is NoFile -> R.string.update_no_file
        else -> R.string.update_no_connection
    }

    private class Refused : IOException()
    private class NoFile : IOException()

    private fun ask(): Release {
        val request = Request.Builder().url(API).header("Accept", "application/vnd.github+json").header("User-Agent", "MajordomoMessage/$version").build()
        client.newCall(request).execute().use { response ->
            // without an account GitHub answers 60 times an hour to one address
            if (response.code == 403 || response.code == 429) throw Refused()
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            return parse(JSONObject(response.body!!.string())) ?: throw NoFile()
        }
    }

    fun parse(json: JSONObject): Release? {
        val assets = json.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            val name = asset.optString("name")
            val url = asset.optString("browser_download_url")
            // a debug build has another key each time and cannot be installed over this one
            if (!name.endsWith(".apk") || name.endsWith("-debug.apk") || !url.startsWith(FILES)) continue
            val code = Regex("(?m)^versionCode: (\\d+)\\s*$").find(json.optString("body"))?.groupValues?.get(1)?.toLongOrNull() ?: 0
            return Release(json.getString("tag_name"), code, url, asset.optLong("size"), asset.optString("digest").removePrefix("sha256:").takeIf { it.length == 64 } ?: "")
        }
        return null
    }

    /** Android looks only at the code; releases made before it was written in them are compared by the date. */
    fun newer(release: Release, version: String, code: Long): Boolean {
        if (release.code > 0) return release.code > code
        val mine = parts(version) ?: return true
        val other = parts(release.version) ?: return false
        for (i in 0 until maxOf(mine.size, other.size)) {
            val a = other.getOrElse(i) { 1 }
            val b = mine.getOrElse(i) { 1 }
            if (a != b) return a > b
        }
        return false
    }

    private fun parts(version: String) = Regex("v\\.(\\d{4}(?:\\.\\d+)+)").matchEntire(version)?.groupValues?.get(1)?.split('.')?.map { it.toInt() }

    private fun download(what: Release, to: File) {
        to.parentFile!!.mkdirs()
        client.newCall(Request.Builder().url(what.url).header("User-Agent", "MajordomoMessage/$version").build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val input = response.body!!.byteStream()
            to.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var done = 0L
                while (true) {
                    if (stopped) throw IOException("stopped")
                    val n = input.read(buffer)
                    if (n < 0) break
                    done += n
                    if (done > MAX_SIZE) throw NoFile()
                    output.write(buffer, 0, n)
                    val now = if (what.size > 0) (done * 100 / what.size).toInt().coerceAtMost(100) else 0
                    if (now != percent) { percent = now; main.post { if (state == State.LOADING) { onChange?.invoke(); UpdateService.refresh() } } }
                }
            }
        }
    }

    /** 0 or a string resource: what is wrong with the file. Android checks the same, but says only "not installed". */
    private fun wrong(what: Release, file: File): Int {
        if (what.size > 0 && file.length() != what.size) return R.string.update_damaged
        if (what.sha256.isNotEmpty() && !sha256(file).equals(what.sha256, true)) return R.string.update_damaged
        val manager = context.packageManager
        @Suppress("DEPRECATION")
        val flag = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val info = manager.getPackageArchiveInfo(file.path, flag) ?: return R.string.update_damaged
        if (info.packageName != context.packageName) return R.string.update_damaged
        if (PackageInfoCompat.getLongVersionCode(info) < code) return R.string.update_older
        val theirs = keys(info)
        val mine = keys(manager.getPackageInfo(context.packageName, flag))
        if (theirs.isNotEmpty() && mine.isNotEmpty() && theirs.none { it in mine }) return R.string.update_other_key
        return 0
    }

    @Suppress("DEPRECATION")
    private fun keys(info: PackageInfo): Set<String> {
        val list = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory } else info.signatures
        return list?.map { it.toCharsString() }?.toSet() ?: emptySet()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun folder() = File(if (Build.VERSION.SDK_INT >= 24) context.cacheDir else context.externalCacheDir ?: context.cacheDir, "updates")
    private fun file(what: Release) = File(folder(), "MajordomoMessage-" + what.version.replace(Regex("[^A-Za-z0-9.]"), "_") + ".apk")

    private fun save(what: Release) {
        prefs.edit().putString("version", what.version).putLong("code", what.code).putString("url", what.url).putLong("size", what.size).putString("sha256", what.sha256).apply()
    }

    private fun saved(): Release? {
        val version = prefs.getString("version", null) ?: return null
        return Release(version, prefs.getLong("code", 0), prefs.getString("url", "") ?: "", prefs.getLong("size", 0), prefs.getString("sha256", "") ?: "")
    }

    /** A new version is told once; in a few days of silence nobody is reminded. */
    private fun tell(what: Release) {
        if (prefs.getString("told2", "") == what.version) return
        if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            prefs.edit().putString("told2", what.version).apply()
            show()
        }
    }

    /** The notification with the buttons for what can be done now. */
    private fun show() {
        val what = release ?: return
        val builder = builder()
        when {
            state == State.READY -> builder.setContentTitle(context.getString(R.string.update_ready, what.version)).setContentText(context.getString(R.string.update_tap_install))
                .setContentIntent(activity(MainActivity.ACTION_INSTALL)).setSilent(true).setAutoCancel(false) // until it is installed
                .addAction(0, context.getString(R.string.update_install), activity(MainActivity.ACTION_INSTALL)).addAction(news())
            state == State.FAILED -> builder.setContentTitle(context.getString(R.string.update_failed, what.version)).setContentText(context.getString(error))
                .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(error)))
                .setContentIntent(activity(MainActivity.ACTION_SETTINGS)).setSilent(true).addAction(0, context.getString(R.string.update_again), service(UpdateService.ACTION_LOAD))
            state == State.FOUND -> builder.setContentTitle(context.getString(R.string.update_found, what.version))
                .setContentText(context.getString(R.string.update_now, version) + if (what.size > 0) ", " + android.text.format.Formatter.formatShortFileSize(context, what.size) else "")
                .setContentIntent(activity(MainActivity.ACTION_SETTINGS))
                .addAction(0, context.getString(R.string.update_load_short), service(UpdateService.ACTION_LOAD)).addAction(news())
            else -> return
        }
        notify(NOTIFICATION, builder.build())
    }

    fun progress(): Notification = builder().setContentTitle(context.getString(R.string.update_loading_version, release?.version ?: "")).setContentText("$percent%")
        .setProgress(100, percent, percent == 0).setOngoing(true).setSilent(true).setContentIntent(activity(MainActivity.ACTION_SETTINGS))
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .addAction(0, context.getString(R.string.update_stop_short), service(UpdateService.ACTION_STOP)).build()

    private var progressShown = 0L

    // Android drops notifications that change too often
    fun showProgress() {
        val now = System.currentTimeMillis()
        if (now - progressShown in 0 until 500) return
        progressShown = now
        notify(NOTIFICATION_LOADING, progress())
    }

    private fun notify(id: Int, notification: Notification) {
        try { NotificationManagerCompat.from(context).notify(id, notification) } catch (_: SecurityException) { }
    }

    private fun builder(): NotificationCompat.Builder {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // the first channel was silent, and the importance of a channel cannot be raised
            manager.deleteNotificationChannel("majordomo_updates")
            manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.update_title), NotificationManager.IMPORTANCE_DEFAULT))
        }
        return NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification).setAutoCancel(true).setOnlyAlertOnce(true)
    }

    private fun activity(action: String): PendingIntent = PendingIntent.getActivity(context, 7,
        Intent(context, MainActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun service(action: String): PendingIntent {
        val intent = UpdateService.intent(context, action)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(context, 7, intent, flags) else PendingIntent.getService(context, 7, intent, flags)
    }

    private fun news() = NotificationCompat.Action.Builder(0, context.getString(R.string.update_news),
        PendingIntent.getActivity(context, 8, Intent(Intent.ACTION_VIEW, Uri.parse(page())), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build()
}
