package com.openwebui.android.notify

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.openwebui.android.MainActivity
import com.openwebui.android.R
import com.openwebui.android.core.IntentExtras

/** Builds and posts reply notifications and the foreground-service waiting notification (D8). */
object ReplyNotifier {
    const val CHANNEL_REPLIES = "replies"
    const val CHANNEL_WAITING = "waiting"
    const val WAITING_NOTIFICATION_ID = 1001

    private const val PREFS_NAME = "reply_notifications"
    private const val PREFS_KEY_IDS = "posted_ids"
    private val SMALL_ICON = R.drawable.ic_stat_openwebui
    private val lock = Any()

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        val replies = NotificationChannel(
            CHANNEL_REPLIES,
            "Replies",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Notifications when a reply finishes"
        }
        val waiting = NotificationChannel(
            CHANNEL_WAITING,
            "Waiting for reply",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Ongoing notice while Open WebUI waits for a reply"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(replies)
        manager.createNotificationChannel(waiting)
    }

    fun buildWaitingNotification(context: Context): Notification {
        ensureChannels(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            WAITING_NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_WAITING)
            .setSmallIcon(SMALL_ICON)
            .setContentTitle("Waiting for reply")
            .setContentText("Open WebUI is waiting for a reply to finish.")
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
    }

    fun postReplyReady(context: Context, chat: PendingChat, outcome: ReplyOutcome.Ready) {
        postReply(context, chat.chatId, chat.title, ReplyTextFormatter.summariseReply(outcome.replyText))
    }

    fun postReplyFailed(context: Context, chat: PendingChat, outcome: ReplyOutcome.Failed) {
        postReply(context, chat.chatId, chat.title, ReplyTextFormatter.summariseError(outcome.error))
    }

    private fun postReply(context: Context, chatId: String, title: String, body: String) {
        if (!canPostNotifications(context)) return
        ensureChannels(context)

        val notificationId = chatId.hashCode()
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(IntentExtras.chatUri(chatId))).apply {
            setClass(context, MainActivity::class.java)
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_REPLIES)
            .setSmallIcon(SMALL_ICON)
            .setContentTitle(ReplyTextFormatter.notificationTitle(title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .build()

        rememberNotification(context, notificationId)
        notifyReply(context, notificationId, notification)
    }

    fun cancelReply(context: Context, chatId: String) {
        val notificationId = chatId.hashCode()
        forgetNotification(context, notificationId)
        NotificationManagerCompat.from(context).cancel(notificationId)
    }

    fun cancelAllReplies(context: Context) {
        val ids = synchronized(lock) {
            val prefs = prefs(context)
            val stored = prefs.getStringSet(PREFS_KEY_IDS, emptySet()).orEmpty().toSet()
            prefs.edit().remove(PREFS_KEY_IDS).apply()
            stored
        }
        val manager = NotificationManagerCompat.from(context)
        ids.forEach { id -> id.toIntOrNull()?.let(manager::cancel) }
    }

    fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    @SuppressLint("MissingPermission")
    private fun notifyReply(context: Context, notificationId: Int, notification: Notification) {
        runCatching { NotificationManagerCompat.from(context).notify(notificationId, notification) }
    }

    private fun rememberNotification(context: Context, notificationId: Int) {
        synchronized(lock) {
            val prefs = prefs(context)
            val ids = prefs.getStringSet(PREFS_KEY_IDS, emptySet()).orEmpty().toMutableSet()
            ids.add(notificationId.toString())
            prefs.edit().putStringSet(PREFS_KEY_IDS, ids).apply()
        }
    }

    private fun forgetNotification(context: Context, notificationId: Int) {
        synchronized(lock) {
            val prefs = prefs(context)
            val ids = prefs.getStringSet(PREFS_KEY_IDS, emptySet()).orEmpty().toMutableSet()
            if (ids.remove(notificationId.toString())) {
                prefs.edit().putStringSet(PREFS_KEY_IDS, ids).apply()
            }
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
