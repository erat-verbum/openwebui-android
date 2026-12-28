package com.openwebui.android.web

import android.view.inputmethod.InputMethodManager
import android.webkit.ConsoleMessage
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.openwebui.android.auth.TokenProvider
import com.openwebui.android.core.SystemClock
import com.openwebui.android.notify.InMemoryPendingChatTracker
import com.openwebui.android.notify.ReplyWatchStarter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatWebViewHostTest {
    private object NoTokens : TokenProvider {
        override suspend fun accessToken(forceRefresh: Boolean): String? = null
        override suspend fun onUnauthorized(failedToken: String?) = Unit
    }

    @Test
    fun hostsWebViewInsideFrameLayoutInsteadOfDirectComposeAndroidView() {
        val activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        val controller = ChatWebViewController(
            activity = activity,
            serverUrl = "https://chat.example.com",
            tokenProvider = NoTokens,
            pendingChatTracker = InMemoryPendingChatTracker(SystemClock),
            replyWatchStarter = ReplyWatchStarter { },
            onOpenExternal = {},
        )
        activity.setContent { ChatWebView(controller = controller) }
        shadowOf(Looper.getMainLooper()).idle()

        val parent = controller.webView.parent
        assertNotNull("WebView should be attached to the Compose host", parent)
        assertTrue(
            "WebView must be hosted inside a plain FrameLayout container, not directly by Compose AndroidView",
            parent?.javaClass == FrameLayout::class.java,
        )
        controller.destroy()
    }

    @Test
    fun prefillInjectsComposerScript() {
        val activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        val controller = controllerFor(activity)
        activity.setContentView(controller.webView)
        shadowOf(Looper.getMainLooper()).idle()

        val shadowWebView = shadowOf(controller.webView)
        shadowWebView.webViewClient.onPageFinished(controller.webView, "https://chat.example.com/")
        controller.openNewChatAndPrefill("> hello\n\n")
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            WebScripts.prefillComposerScript("> hello\n\n"),
            shadowWebView.lastEvaluatedJavascript,
        )
        controller.destroy()
    }

    @Test
    fun focusMarkerConsoleMessageShowsSoftKeyboard() {
        val activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        val controller = controllerFor(activity)
        activity.setContentView(controller.webView)
        shadowOf(Looper.getMainLooper()).idle()

        val shadowImm = shadowOf(
            activity.getSystemService(InputMethodManager::class.java),
        )
        assertFalse(shadowImm.isSoftInputVisible)

        val handled = shadowOf(controller.webView).webChromeClient.onConsoleMessage(
            ConsoleMessage(
                WebScripts.PREFILL_FOCUSED_MARKER,
                "prefill.js",
                1,
                ConsoleMessage.MessageLevel.LOG,
            ),
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Focus marker should be consumed by the WebChromeClient", handled)
        assertTrue("Soft keyboard should open after the prefill focus marker", shadowImm.isSoftInputVisible)
        controller.destroy()
    }

    @Test
    fun loadChatOnSamePageDismissesWebNotificationsWithoutReload() {
        val activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        val controller = controllerFor(activity)
        activity.setContentView(controller.webView)
        shadowOf(Looper.getMainLooper()).idle()
        val shadowWebView = shadowOf(controller.webView)
        shadowWebView.webViewClient.onPageFinished(
            controller.webView,
            "https://chat.example.com/c/chat-1",
        )

        controller.loadChat("chat-1")
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            WebScripts.dismissNotificationToastsScript(),
            shadowWebView.lastEvaluatedJavascript,
        )
        assertNull("Same chat must not trigger a WebView reload", shadowWebView.lastLoadedUrl)
        controller.destroy()
    }

    @Test
    fun loadChatOnLoadedPageUsesClientSideNavigation() {
        val activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        val controller = controllerFor(activity)
        activity.setContentView(controller.webView)
        shadowOf(Looper.getMainLooper()).idle()
        val shadowWebView = shadowOf(controller.webView)
        shadowWebView.webViewClient.onPageFinished(controller.webView, "https://chat.example.com/")

        controller.loadChat("chat-1")
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            WebScripts.navigateToUrlScript("https://chat.example.com/c/chat-1"),
            shadowWebView.lastEvaluatedJavascript,
        )
        assertNull("Loaded SPA should navigate without loadUrl", shadowWebView.lastLoadedUrl)
        controller.destroy()
    }

    @Test
    fun togglingBoldTextEvaluatesStyleScriptOnThePage() {
        val activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        val controller = controllerFor(activity)
        activity.setContentView(controller.webView)
        shadowOf(Looper.getMainLooper()).idle()
        val shadowWebView = shadowOf(controller.webView)

        controller.setBoldTextEnabled(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            WebScripts.boldTextStyleScript("/", enabled = true),
            shadowWebView.lastEvaluatedJavascript,
        )

        controller.setBoldTextEnabled(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            WebScripts.boldTextStyleScript("/", enabled = false),
            shadowWebView.lastEvaluatedJavascript,
        )

        // Returning to the chat screen after Settings must re-apply the current setting.
        shadowWebView.webViewClient.onPageFinished(controller.webView, "https://chat.example.com/")
        controller.setBoldTextEnabled(true)
        shadowOf(Looper.getMainLooper()).idle()
        controller.onPause()
        controller.onResume()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            WebScripts.boldTextStyleScript("/", enabled = true),
            shadowWebView.lastEvaluatedJavascript,
        )
        controller.destroy()
    }

    @Test
    fun loadChatBeforePageLoadUsesLoadUrl() {
        val activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        val controller = controllerFor(activity)
        activity.setContentView(controller.webView)
        shadowOf(Looper.getMainLooper()).idle()

        controller.loadChat("chat-1")

        assertEquals(
            "https://chat.example.com/c/chat-1",
            shadowOf(controller.webView).lastLoadedUrl,
        )
        controller.destroy()
    }

    private fun controllerFor(activity: ComponentActivity): ChatWebViewController =
        ChatWebViewController(
            activity = activity,
            serverUrl = "https://chat.example.com",
            tokenProvider = NoTokens,
            pendingChatTracker = InMemoryPendingChatTracker(SystemClock),
            replyWatchStarter = ReplyWatchStarter { },
            onOpenExternal = {},
        )

    class HostActivity : ComponentActivity()
}
