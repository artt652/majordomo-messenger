package com.majordomo.messenger

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Unread chats in the notification shade: one notification per chat with "Reply" and "Mark as read".
 * The page tells what is unread (MajordomoApp.unread) and carries out the buttons (tmAppCommand); without the page - Watch.
 * Lives as long as the process: a recreated activity must not alert about known messages again.
 */
@SuppressLint("StaticFieldLeak") // application context only
object UnreadNotifications {
    const val CHANNEL_ID = "majordomo_messages"
    const val COUNT_CHANNEL_ID = "majordomo_unread_messages"
    const val COUNT_ID = 7301
    const val SUMMARY_ID = 7310
    const val EXTRA_CHAT = "chat"
    const val EXTRA_LAST = "last"
    const val KEY_TEXT = "text"
    const val ACTION_READ = "read"
    const val ACTION_READ_ALL = "read_all"
    const val ACTION_REPLY = "reply"
    const val ACTION_DISMISS = "dismiss"
    private const val GROUP = "majordomo_chats"
    private const val COMMAND_TIMEOUT = 20_000L
    private const val TITLE_DELAY = 5_000L

    private class Message(val id: Long, val from: String, val text: String, val time: Long)
    private class Chat(
        val key: String, val title: String, val count: Int, val group: Boolean, val reply: Boolean,
        val icon: String, val color: String, val messages: List<Message>
    ) {
        val last: Long get() = messages.lastOrNull()?.id ?: 0
    }
    private class Command(val action: String, val chat: String, val text: String, val hidden: Map<String, Long>)

    /** Runs a command on the page; false - there is no page. */
    var page: ((JSONObject) -> Boolean)? = null
    /** The app is on the screen: notifications are updated without a sound. */
    var foreground = false

    private lateinit var context: Context
    private val main = Handler(Looper.getMainLooper())
    private var chats = emptyList<Chat>()
    private var fromPage = false
    /** The page is open and tells about its chats. */
    val live: Boolean get() = fromPage && page != null
    /** The page has appeared or gone. */
    var onLive: (() -> Unit)? = null
    private val alerted = HashMap<String, Long>() // the newest message there was a sound for
    private val dismissed = HashMap<String, Long>() // swiped away or being marked as read
    private val failed = HashMap<String, String>() // replies that were not sent
    private val replied = HashMap<String, String>() // replies on their way
    private val commands = HashMap<String, Command>()
    private var commandId = 0
    private val shown = HashMap<String, String>() // what each notification shows: the same is not sent again
    private val forget = Runnable {
        // not a page of "Messages": the server is watched without it
        onLive?.invoke()
        if (!Watch.follows) { chats = emptyList(); show() } else if (!Watch.wanted) Watch.once()
    }

    fun init(from: Context) {
        if (::context.isInitialized) return
        context = from.applicationContext
        Watch.init(context)
        restore()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.messages_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                    description = context.getString(R.string.messages_channel_note)
                    setShowBadge(true)
                }
            )
            manager.createNotificationChannel(
                NotificationChannel(COUNT_CHANNEL_ID, context.getString(R.string.unread_channel), NotificationManager.IMPORTANCE_LOW).apply {
                    description = context.getString(R.string.unread_channel_note)
                    setShowBadge(true)
                    setSound(null, null)
                }
            )
        }
        // the text is hidden while the phone is locked
        ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (chats.isNotEmpty()) show(silent = true)
            }
        }, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun allowed(): Boolean = Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun hasUnread(): Boolean = chats.isNotEmpty()

    /** List of unread chats from the page. */
    fun update(json: String, page: Boolean = true) {
        val list = try { parse(json) } catch (_: JSONException) { return }
        if (page) {
            main.removeCallbacks(forget)
            Watch.remember(JSONObject(json))
            val was = fromPage
            fromPage = true
            if (!was) onLive?.invoke()
        } else if (live) return
        chats = list
        NotificationManagerCompat.from(context).cancel(COUNT_ID)
        val keys = list.map { it.key }.toSet()
        failed.keys.retainAll(keys)
        dismissed.keys.retainAll(keys)
        show()
    }

    fun refresh() = show(silent = true)

    /** Something new, but the chats are not known. The next list of chats takes it away. */
    fun simple(text: String) = notify(COUNT_ID, base().setContentTitle(context.getString(R.string.app_name)).setContentText(text).setContentIntent(open(null)))

    /** Tapped: the system has removed it, it comes back if the chat stays unread. */
    fun opened(key: String) { if (key in shown) shown[key] = "" }

    /** Another page is being opened: until it tells about its chats, only its title is known. */
    fun pageStarted() { fromPage = false }

    /** Number from the title of the page: all that older versions of "Messages" tell. */
    fun titleCount(count: Int) {
        if (fromPage) return
        val manager = NotificationManagerCompat.from(context)
        main.removeCallbacks(forget)
        // a page of "Messages" that is loading tells about the chats a little later
        if (chats.isNotEmpty() || Watch.follows) main.postDelayed(forget, TITLE_DELAY)
        if (count <= 0 || chats.isNotEmpty()) { manager.cancel(COUNT_ID); return }
        notify(COUNT_ID, NotificationCompat.Builder(context, COUNT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.unread_count, count))
            .setNumber(count)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(open(null)))
    }

    /** The page is gone. Nobody updates the notifications or answers their buttons, unless the server is watched. */
    fun pageGone() {
        main.removeCallbacks(forget)
        fromPage = false
        page = null
        commands.keys.toList().forEach { done(it, false) }
        onLive?.invoke()
        if (!Watch.follows) clear()
    }

    fun clear() {
        main.removeCallbacks(forget)
        chats = emptyList()
        commands.clear()
        replied.clear()
        failed.clear()
        show()
        val manager = NotificationManagerCompat.from(context)
        manager.cancel(COUNT_ID)
        manager.cancel(SUMMARY_ID)
    }

    // The process was killed and has started again: its notifications are still there,
    // and there must be no sound for the messages that are already known
    private fun restore() {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).activeNotifications
            .filter { it.tag != null && it.id == SUMMARY_ID }.forEach { shown[it.tag] = "" }
        listOf("alerted" to alerted, "dismissed" to dismissed).forEach { (name, map) ->
            val json = try { JSONObject(prefs().getString(name, "{}") ?: "{}") } catch (_: JSONException) { JSONObject() }
            json.keys().forEach { map[it] = json.optLong(it) }
        }
    }

    private fun save() {
        prefs().edit().putString("alerted", JSONObject(alerted as Map<*, *>).toString())
            .putString("dismissed", JSONObject(dismissed as Map<*, *>).toString()).apply()
    }

    private fun prefs() = context.getSharedPreferences("unread", Context.MODE_PRIVATE)

    /** Buttons of the notifications. */
    fun action(action: String, key: String, last: Long, text: String) {
        when (action) {
            ACTION_DISMISS -> { dismissed[key] = last; shown.remove(key); save() }
            ACTION_READ -> read(listOf(key), key)
            ACTION_READ_ALL -> read(chats.map { it.key }, "")
            ACTION_REPLY -> {
                if (text.isBlank()) { show(silent = true, only = key); return }
                failed.remove(key)
                replied[key] = text
                show(silent = true, only = key) // stops the progress in the field
                send(Command(ACTION_REPLY, key, text, emptyMap()))
            }
        }
    }

    private fun read(keys: List<String>, chat: String) {
        val hidden = chats.filter { it.key in keys }.associate { it.key to it.last }
        dismissed.putAll(hidden)
        show(silent = true)
        send(Command(ACTION_READ, chat, "", hidden))
    }

    private fun send(command: Command) {
        val id = (++commandId).toString()
        commands[id] = command
        val json = JSONObject().put("id", id).put("action", command.action).put("chat", command.chat).put("text", command.text)
        val accepted = if (live) page?.invoke(json) == true else Watch.command(json, chats.map { it.key })
        if (!accepted) { done(id, false); return }
        main.postDelayed({ done(id, false) }, COMMAND_TIMEOUT)
    }

    /** Result of a command from the page. */
    fun done(id: String, ok: Boolean) {
        val command = commands.remove(id) ?: return
        if (command.action == ACTION_REPLY) {
            replied.remove(command.chat)
            if (!ok) {
                failed[command.chat] = command.text
                Toast.makeText(context, R.string.reply_failed, Toast.LENGTH_LONG).show()
                show(silent = true, only = command.chat)
            } else {
                // the system may keep an answered notification that was removed too early
                main.postDelayed({ if (chats.none { it.key == command.chat }) cancel(command.chat) }, 2000)
            }
        } else if (!ok) {
            command.hidden.forEach { (key, last) -> if (dismissed[key] == last) dismissed.remove(key) }
            Toast.makeText(context, R.string.read_failed, Toast.LENGTH_LONG).show()
            show(silent = true)
        }
    }

    private fun parse(json: String): List<Chat> {
        val list = JSONObject(json).optJSONArray("chats") ?: JSONArray()
        return (0 until minOf(list.length(), 20)).map { i ->
            val chat = list.getJSONObject(i)
            val messages = chat.optJSONArray("messages") ?: JSONArray()
            Chat(
                chat.getString("key"), chat.optString("title").take(100), chat.optInt("count", 1), chat.optBoolean("group"),
                chat.optBoolean("reply"), chat.optString("icon"), chat.optString("color"),
                (0 until minOf(messages.length(), 10)).map { n ->
                    val m = messages.getJSONObject(n)
                    Message(m.optLong("id"), m.optString("from").take(100), m.optString("text").take(500), m.optLong("time"))
                }
            )
        }
    }

    private fun locked(): Boolean {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return keyguard.isKeyguardSecure && keyguard.isKeyguardLocked
    }

    private fun show(silent: Boolean = false, only: String? = null) {
        val visible = chats.filter { chat -> chat.last > (dismissed[chat.key] ?: -1L) }
        (shown.keys - visible.map { it.key }.toSet()).forEach { cancel(it) }
        val manager = NotificationManagerCompat.from(context)
        if (visible.isEmpty()) { manager.cancel(SUMMARY_ID); return }
        manager.cancel(COUNT_ID)
        if (!allowed()) return
        val locked = locked()
        // Android 6 shows only the summary of a group: one chat goes without it, to keep its buttons
        val grouped = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N || visible.size > 1
        for (chat in visible) {
            if (only != null && chat.key != only) continue
            val state = listOf(locked, visible.size > 1, chat.title, chat.count, chat.last, chat.messages.map { it.text }, chat.icon, chat.color, chat.reply,
                replied[chat.key], failed[chat.key]).toString()
            if (only == null && shown[chat.key] == state) continue
            val fresh = chat.last > (alerted[chat.key] ?: -1L)
            val quiet = silent || foreground || !fresh
            if (fresh && !silent) alerted[chat.key] = chat.last
            val builder = if (locked) hidden(chat.count) else full(chat, visible.size > 1)
            builder.setSilent(quiet)
                .setNumber(chat.count)
                .setContentIntent(open(chat.key))
                .setDeleteIntent(button(ACTION_DISMISS, chat, false))
            if (grouped) builder.setGroup(GROUP).setGroupAlertBehavior(
                if (quiet) NotificationCompat.GROUP_ALERT_SUMMARY else NotificationCompat.GROUP_ALERT_CHILDREN)
            notify(SUMMARY_ID, builder, chat.key)
            shown[chat.key] = state
        }
        if (grouped) summary(visible, locked) else manager.cancel(SUMMARY_ID)
        save()
    }

    private fun base(): NotificationCompat.Builder = NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setColor(ContextCompat.getColor(context, R.color.accent))
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setDefaults(NotificationCompat.DEFAULT_ALL)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setAutoCancel(true)

    private fun hidden(count: Int): NotificationCompat.Builder = base()
        .setContentTitle(context.getString(R.string.app_name))
        .setContentText(if (count > 1) context.getString(R.string.unread_count, count) else context.getString(R.string.new_message))

    private fun full(chat: Chat, several: Boolean): NotificationCompat.Builder {
        val icon = avatar(chat)
        val me = Person.Builder().setName(context.getString(R.string.you)).build()
        val style = NotificationCompat.MessagingStyle(me).setGroupConversation(chat.group)
        if (chat.group) style.setConversationTitle(chat.title)
        chat.messages.forEach { m ->
            val person = Person.Builder().setName(m.from.ifBlank { chat.title }).setKey(m.from)
            if (!chat.group) person.setIcon(IconCompat.createWithBitmap(icon))
            style.addMessage(m.text, m.time, person.build())
        }
        replied[chat.key]?.let { style.addMessage(it, System.currentTimeMillis(), null as Person?) }
        failed[chat.key]?.let { style.addMessage(context.getString(R.string.not_sent, it), System.currentTimeMillis(), null as Person?) }
        val builder = base()
            .setContentTitle(chat.title)
            .setContentText(chat.messages.lastOrNull()?.text)
            .setLargeIcon(icon)
            .setStyle(style)
            .setWhen(chat.messages.lastOrNull()?.time ?: 0)
            .setShowWhen(true)
        if (chat.count > 1) builder.setSubText(context.getString(R.string.unread_count, chat.count))
        if (chat.reply) builder.addAction(
            NotificationCompat.Action.Builder(0, context.getString(R.string.reply), button(ACTION_REPLY, chat, true))
                .addRemoteInput(RemoteInput.Builder(KEY_TEXT).setLabel(context.getString(R.string.reply_hint)).build())
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                .setShowsUserInterface(false)
                .build()
        )
        builder.addAction(
            NotificationCompat.Action.Builder(0, context.getString(R.string.mark_read), button(ACTION_READ, chat, false))
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
                .setShowsUserInterface(false)
                .build()
        )
        // the system does not show buttons of a group itself
        if (several) builder.addAction(0, context.getString(R.string.mark_all_read), button(ACTION_READ_ALL, null, false))
        return builder
    }

    private fun summary(visible: List<Chat>, locked: Boolean) {
        val total = context.getString(R.string.unread_count, visible.sumOf { it.count })
        val builder = base()
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(total)
            .setSubText(total)
            .setGroup(GROUP)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setSilent(true)
            .setContentIntent(open(null))
        if (!locked) {
            val style = NotificationCompat.InboxStyle()
            visible.forEach { chat -> style.addLine(context.getString(R.string.chat_line, chat.title, chat.messages.lastOrNull()?.text ?: "")) }
            builder.setStyle(style)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                builder.addAction(0, context.getString(R.string.mark_all_read), button(ACTION_READ_ALL, null, false))
            }
        }
        notify(SUMMARY_ID, builder)
    }

    private fun notify(id: Int, builder: NotificationCompat.Builder, tag: String? = null) {
        if (!allowed()) return
        try {
            @SuppressLint("MissingPermission")
            NotificationManagerCompat.from(context).notify(tag, id, builder.build())
        } catch (_: SecurityException) {
            // Notifications may be disabled by the user or device policy.
        }
    }

    private fun cancel(key: String) {
        NotificationManagerCompat.from(context).cancel(key, SUMMARY_ID)
        shown.remove(key)
    }

    private fun open(key: String?): PendingIntent = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java)
            .setData(Uri.fromParts("majordomo-chat", key ?: "", null)) // different chats need different intents
            .putExtra(EXTRA_CHAT, key)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun button(action: String, chat: Chat?, input: Boolean): PendingIntent {
        val mutable = if (!input) PendingIntent.FLAG_IMMUTABLE
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(
            context, 0,
            Intent(context, UnreadActionReceiver::class.java)
                .setAction(action)
                .setData(Uri.fromParts("majordomo-chat", chat?.key ?: "", null))
                .putExtra(EXTRA_CHAT, chat?.key ?: "")
                .putExtra(EXTRA_LAST, chat?.last ?: 0L),
            PendingIntent.FLAG_UPDATE_CURRENT or mutable
        )
    }

    // the same circle as in the list of chats: a letter or an emoji on the colour of the chat
    private fun avatar(chat: Chat): Bitmap {
        val size = 128
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = try { Color.parseColor(chat.color) } catch (_: IllegalArgumentException) { ContextCompat.getColor(context, R.color.accent) }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.color = Color.WHITE
        paint.textSize = size * 0.5f
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText(chat.icon.ifBlank { chat.title.take(1).uppercase() }, size / 2f, size / 2f - (paint.descent() + paint.ascent()) / 2, paint)
        return bitmap
    }
}

class UnreadActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        UnreadNotifications.init(context)
        // the process could be killed: a tap lets the service start again
        if (Watch.wanted && !Watch.running) BackgroundSessionService.update(context)
        UnreadNotifications.action(
            intent.action ?: return,
            intent.getStringExtra(UnreadNotifications.EXTRA_CHAT) ?: "",
            intent.getLongExtra(UnreadNotifications.EXTRA_LAST, 0),
            RemoteInput.getResultsFromIntent(intent)?.getCharSequence(UnreadNotifications.KEY_TEXT)?.toString()?.trim() ?: ""
        )
        if (Watch.requests > 0) {
            val result: PendingResult? = goAsync()
            Watch.whenDone { result?.finish() }
        }
    }
}
