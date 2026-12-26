package com.majordomo.messenger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * System media controls (notification shade, lock screen, headset) for the player of a web page.
 * The page describes itself through media_session.js; [command] passes the buttons back to it.
 * All methods must be called on the main thread.
 */
class MediaControls(private val context: Context, private val command: (frame: String, action: String, time: Double) -> Unit) {
    private companion object {
        const val NOTIFICATION_ID = 7303
        const val CHANNEL_ID = "majordomo_media"
        const val ACTION = "com.majordomo.messenger.action.MEDIA"
        const val EXTRA_COMMAND = "command"
        const val MAX_COVER_SIZE = 512
        const val MAX_COVER_BYTES = 4 * 1024 * 1024
    }

    private val main = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor()
    private val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private var session: MediaSession? = null
    private var state = JSONObject()
    private var frame = ""
    private var actions = emptySet<String>()
    private var coverUrl = ""
    private var cover: Bitmap? = null

    /** There is a player, also a paused one. */
    val active: Boolean get() = frame.isNotEmpty()
    val playing: Boolean get() = active && state.optString("state") == "playing"
    /** Something has started, stopped or gone. */
    var onChange: (() -> Unit)? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            intent.getStringExtra(EXTRA_COMMAND)?.let { send(it) }
        }
    }

    init {
        // may be left from a process that was killed
        notifications.cancel(NOTIFICATION_ID)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, context.getString(R.string.media_channel), NotificationManager.IMPORTANCE_LOW)
            channel.setShowBadge(false)
            notifications.createNotificationChannel(channel)
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun update(json: String) {
        val next = try { JSONObject(json) } catch (_: Exception) { return }
        val id = next.optString("id")
        if (next.optString("state", "none") == "none") {
            // another frame has nothing to say about the player that is shown
            if (id == frame) { clear(); onChange?.invoke() }
            return
        }
        // a paused player in another frame does not replace the one that plays
        if (frame.isNotEmpty() && id != frame && next.optString("state") != "playing") return
        frame = id
        state = next
        val list = next.optJSONArray("actions")
        actions = (0 until (list?.length() ?: 0)).map { list!!.optString(it) }.toSet()
        loadCover(next.optString("artwork"))
        show()
        onChange?.invoke()
    }

    fun clear() {
        frame = ""
        coverUrl = ""
        cover = null
        session?.let {
            it.isActive = false
            it.release()
        }
        session = null
        notifications.cancel(NOTIFICATION_ID)
    }

    fun release() {
        clear()
        loader.shutdownNow()
        try { context.unregisterReceiver(receiver) } catch (_: IllegalArgumentException) {}
    }

    private fun send(action: String, time: Double = 0.0) {
        if (frame.isNotEmpty()) command(frame, action, time)
    }

    private fun show() {
        val current = session ?: MediaSession(context, "MajordomoMedia").also {
            it.setCallback(object : MediaSession.Callback() {
                override fun onPlay() = send("play")
                override fun onPause() = send("pause")
                override fun onStop() = send("stop")
                override fun onSkipToNext() = send("nexttrack")
                override fun onSkipToPrevious() = send("previoustrack")
                override fun onSeekTo(pos: Long) = send("seekto", pos / 1000.0)
            }, main)
            session = it
        }
        val playing = state.optString("state") == "playing"
        val duration = (state.optDouble("duration", 0.0) * 1000).toLong()
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, state.optString("title"))
            .putString(MediaMetadata.METADATA_KEY_ARTIST, state.optString("artist"))
            .putString(MediaMetadata.METADATA_KEY_ALBUM, state.optString("album"))
        if (duration > 0) metadata.putLong(MediaMetadata.METADATA_KEY_DURATION, duration)
        cover?.let { metadata.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
        current.setMetadata(metadata.build())

        var allowed = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE
        if ("nexttrack" in actions) allowed = allowed or PlaybackState.ACTION_SKIP_TO_NEXT
        if ("previoustrack" in actions) allowed = allowed or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if ("stop" in actions) allowed = allowed or PlaybackState.ACTION_STOP
        if ("seekto" in actions && duration > 0) allowed = allowed or PlaybackState.ACTION_SEEK_TO
        current.setPlaybackState(
            PlaybackState.Builder()
                .setActions(allowed)
                .setState(
                    if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    (state.optDouble("position", 0.0) * 1000).toLong(),
                    if (playing) state.optDouble("rate", 1.0).toFloat() else 0f
                )
                .build()
        )
        current.isActive = true
        notifications.notify(NOTIFICATION_ID, notification(current, playing))
    }

    @Suppress("DEPRECATION") // Builder without a channel and icons by resource are for API 23-25.
    private fun notification(current: MediaSession, playing: Boolean): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(context, CHANNEL_ID)
            else Notification.Builder(context).setPriority(Notification.PRIORITY_LOW)
        val buttons = mutableListOf<Notification.Action>()
        if ("previoustrack" in actions) buttons += button(1, android.R.drawable.ic_media_previous, R.string.media_previous, "previoustrack")
        val main = buttons.size
        buttons += if (playing) button(2, android.R.drawable.ic_media_pause, R.string.media_pause, "pause")
            else button(3, android.R.drawable.ic_media_play, R.string.media_play, "play")
        if ("nexttrack" in actions) buttons += button(4, android.R.drawable.ic_media_next, R.string.media_next, "nexttrack")
        buttons.forEach { builder.addAction(it) }
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 3, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setLargeIcon(cover)
            .setContentTitle(state.optString("title"))
            .setContentText(state.optString("artist"))
            .setContentIntent(open)
            .setDeleteIntent(pending(5, "stop"))
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(current.sessionToken)
                    .setShowActionsInCompactView(*(if (buttons.size == 3) intArrayOf(0, 1, 2) else intArrayOf(main)))
            )
            .build()
    }

    private fun pending(code: Int, action: String): PendingIntent = PendingIntent.getBroadcast(
        context, code,
        Intent(ACTION).setPackage(context.packageName).putExtra(EXTRA_COMMAND, action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    @Suppress("DEPRECATION")
    private fun button(code: Int, icon: Int, title: Int, action: String): Notification.Action =
        Notification.Action.Builder(icon, context.getString(title), pending(code, action)).build()

    private fun loadCover(url: String) {
        if (url == coverUrl) return
        coverUrl = url
        cover = null
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        val cookies = CookieManager.getInstance().getCookie(url)
        loader.execute {
            val image = try { download(url, cookies) } catch (_: Exception) { null }
            if (image != null) main.post {
                if (coverUrl == url && session != null) {
                    cover = image
                    show()
                }
            }
        }
    }

    private fun download(url: String, cookies: String?): Bitmap? {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            // the cookies belong to the address they were asked for
            if (cookies != null) {
                connection.setRequestProperty("Cookie", cookies)
                connection.instanceFollowRedirects = false
            }
            if (connection.responseCode != 200 || connection.contentLength > MAX_COVER_BYTES) return null
            val data = connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (out.size() <= MAX_COVER_BYTES) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            if (data.size > MAX_COVER_BYTES) return null
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
            var sample = 1
            while (maxOf(options.outWidth, options.outHeight) / (sample * 2) >= MAX_COVER_SIZE) sample *= 2
            return BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } finally {
            connection.disconnect()
        }
    }
}
