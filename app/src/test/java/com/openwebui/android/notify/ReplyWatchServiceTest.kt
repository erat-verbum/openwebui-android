package com.openwebui.android.notify

import android.Manifest
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.openwebui.android.OpenWebUiApp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OpenWebUiApp::class)
class ReplyWatchServiceTest {
    private lateinit var app: OpenWebUiApp
    private lateinit var manager: NotificationManager

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.graph.pendingChatTracker.clear()
        manager = app.getSystemService(NotificationManager::class.java)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
        ReplyNotifier.cancelAllReplies(app)
        manager.cancelAll()
    }

    @After
    fun tearDown() {
        app.graph.pendingChatTracker.clear()
        ReplyNotifier.cancelAllReplies(app)
        manager.cancelAll()
    }

    @Test
    fun emptyPendingSetPostsWaitingNoticeThenStopsSafely() {
        val controller = Robolectric.buildService(ReplyWatchService::class.java).create()
        val service = controller.get()

        val result = service.onStartCommand(
            Intent(app, ReplyWatchService::class.java),
            0,
            1,
        )

        assertEquals(Service.START_NOT_STICKY, result)
        val shadow = shadowOf(service)
        assertEquals(ReplyNotifier.WAITING_NOTIFICATION_ID, shadow.lastForegroundNotificationId)
        assertTrue(shadow.isForegroundStopped)
        assertTrue(shadow.isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun missingNotificationPermissionStopsWithoutDiscardingPending() {
        app.graph.pendingChatTracker.track("chat-1", "Trip planning")
        val generationBefore = app.graph.pendingChatTracker.generation
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val controller = Robolectric.buildService(ReplyWatchService::class.java).create()
        val service = controller.get()

        val result = service.onStartCommand(
            Intent(app, ReplyWatchService::class.java),
            0,
            1,
        )

        assertEquals(Service.START_NOT_STICKY, result)
        // The pending chat stays tracked so MainActivity can start the watcher after the
        // user grants permission; denying permission clears it via AppController instead.
        assertEquals(1, app.graph.pendingChatTracker.pending.value.size)
        assertEquals(generationBefore, app.graph.pendingChatTracker.generation)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(shadowOf(service).isForegroundStopped)
        controller.destroy()
    }
    @Test
    fun newStartWhileStoppingRestartsWatcherInsteadOfDroppingIt() {
        app.graph.pendingChatTracker.track("chat-1", "Trip")
        val controller = Robolectric.buildService(ReplyWatchService::class.java).create()
        val service = controller.get()
        // First start with no pending chats requests a stop.
        val emptyTracker = app.graph.pendingChatTracker
        emptyTracker.clear()
        service.onStartCommand(Intent(app, ReplyWatchService::class.java), 0, 1)
        assertTrue(shadowOf(service).isForegroundStopped)

        // A new pending chat and start command before destruction must revive the watcher.
        app.graph.pendingChatTracker.track("chat-2", "Trip")
        service.onStartCommand(Intent(app, ReplyWatchService::class.java), 0, 2)
        assertTrue(shadowOf(service).lastForegroundNotificationId == ReplyNotifier.WAITING_NOTIFICATION_ID)
        assertTrue(!shadowOf(service).isForegroundStopped)
        controller.destroy()
    }

}
