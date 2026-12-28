package com.openwebui.android.notify

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.openwebui.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReplyNotifierTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val context: Context = app
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
        ReplyNotifier.cancelAllReplies(context)
        manager.cancelAll()
    }

    @Test
    fun ensureChannelsKeepsImportanceAndWaitingQuiet() {
        ReplyNotifier.ensureChannels(context)

        val replies = manager.getNotificationChannel(ReplyNotifier.CHANNEL_REPLIES)
        val waiting = manager.getNotificationChannel(ReplyNotifier.CHANNEL_WAITING)
        assertNotNull(replies)
        assertNotNull(waiting)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, replies.importance)
        assertEquals(NotificationManager.IMPORTANCE_LOW, waiting.importance)
        assertFalse(waiting.shouldShowLights())
        assertNull(waiting.sound)
        assertFalse(waiting.shouldVibrate())
        assertFalse(waiting.canShowBadge())
    }

    @Test
    fun waitingNotificationUsesReplyIconAndPrivateVisibility() {
        val notification = ReplyNotifier.buildWaitingNotification(context)

        assertEquals(ReplyNotifier.CHANNEL_WAITING, notification.channelId)
        assertEquals(R.drawable.ic_stat_openwebui, notification.smallIcon.resId)
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, notification.visibility)
        assertNull("Waiting notice must not play a sound", notification.sound)
        assertNull("Waiting notice must not vibrate", notification.vibrate)
        assertEquals("Waiting notice must not use default alerts", 0, notification.defaults)
        assertTrue(notification.flags and android.app.Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(
            android.app.Notification.FLAG_ONLY_ALERT_ONCE,
            notification.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE,
        )
    }

    @Test
    fun replyReadyNotificationHasTitlePreviewIconAndPrivateVisibility() {
        val chat = PendingChat("chat-1", "Trip planning", 1_000L)

        ReplyNotifier.postReplyReady(
            context,
            chat,
            ReplyOutcome.Ready("chat-1", "Here is **the** answer"),
        )

        val notification = shadowOf(manager).getNotification("chat-1".hashCode())
        assertNotNull(notification)
        assertEquals(ReplyNotifier.CHANNEL_REPLIES, notification.channelId)
        assertEquals(R.drawable.ic_stat_openwebui, notification.smallIcon.resId)
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, notification.visibility)
        assertEquals("Trip planning", notification.extras.getString("android.title"))
        assertEquals("Here is the answer", notification.extras.getString("android.text"))
        assertTrue(notification.flags and android.app.Notification.FLAG_AUTO_CANCEL != 0)
    }

    @Test
    fun replyFailedNotificationShowsReadableFailureAndPrivateVisibility() {
        val chat = PendingChat("chat-1", "", 1_000L)

        ReplyNotifier.postReplyFailed(
            context,
            chat,
            ReplyOutcome.Failed("chat-1", "Server overloaded"),
        )

        val notification = shadowOf(manager).getNotification("chat-1".hashCode())
        assertNotNull(notification)
        assertEquals(ReplyNotifier.CHANNEL_REPLIES, notification.channelId)
        assertEquals(R.drawable.ic_stat_openwebui, notification.smallIcon.resId)
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, notification.visibility)
        assertEquals("New chat", notification.extras.getString("android.title"))
        assertEquals("Reply failed: Server overloaded", notification.extras.getString("android.text"))
    }

    @Test
    fun canPostNotificationsChecksPermissionAndSystemSwitch() {
        assertTrue(ReplyNotifier.canPostNotifications(context))

        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(ReplyNotifier.canPostNotifications(context))

        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(ReplyNotifier.canPostNotifications(context))
    }

    @Test
    fun cancelReplyRemovesPostedReplyAndForgetsStoredId() {
        val chat = PendingChat("chat-1", "Title", 1_000L)
        ReplyNotifier.postReplyReady(context, chat, ReplyOutcome.Ready("chat-1", "Answer"))
        assertNotNull(shadowOf(manager).getNotification("chat-1".hashCode()))

        ReplyNotifier.cancelReply(context, "chat-1")

        assertEquals(null, shadowOf(manager).getNotification("chat-1".hashCode()))
    }
}
