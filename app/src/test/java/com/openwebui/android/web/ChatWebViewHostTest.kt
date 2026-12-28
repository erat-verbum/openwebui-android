package com.openwebui.android.web

import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.openwebui.android.auth.TokenProvider
import com.openwebui.android.core.SystemClock
import com.openwebui.android.notify.InMemoryPendingChatTracker
import com.openwebui.android.notify.ReplyWatchStarter
import org.junit.Assert.assertNotNull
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

    class HostActivity : ComponentActivity()
}
