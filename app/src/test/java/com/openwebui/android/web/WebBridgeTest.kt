package com.openwebui.android.web

import com.openwebui.android.auth.AccessTokenLease
import com.openwebui.android.auth.TokenProvider
import com.openwebui.android.core.cleanChatTitle
import com.openwebui.android.data.AppSettings
import com.openwebui.android.data.SettingsStore
import com.openwebui.android.notify.PendingChat
import com.openwebui.android.notify.PendingChatTracker
import com.openwebui.android.notify.ReplyOutcome
import com.openwebui.android.notify.ReplyWatchStarter
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class WebBridgeTest {
    private class FakeTokenProvider(
        var token: String? = "token",
        var failure: Throwable? = null,
        var hasSessionValue: Boolean = false,
        var leaseExpiresAtMillis: Long? = null,
    ) : TokenProvider {
        val forceFlags = mutableListOf<Boolean>()
        override suspend fun accessToken(forceRefresh: Boolean): String? {
            forceFlags += forceRefresh
            failure?.let { throw it }
            return token
        }

        override suspend fun accessTokenLease(forceRefresh: Boolean): AccessTokenLease? {
            val value = accessToken(forceRefresh) ?: return null
            return AccessTokenLease(value, leaseExpiresAtMillis)
        }

        override suspend fun onUnauthorized(failedToken: String?) {}

        override suspend fun hasSession(): Boolean = hasSessionValue
    }

    private class FakePendingTracker(
        private val failOnTrack: Boolean = false,
    ) : PendingChatTracker {
        val tracked = mutableListOf<Pair<String, String>>()
        override val pending: StateFlow<List<PendingChat>> =
            MutableStateFlow(emptyList())
        override val outcomes: SharedFlow<ReplyOutcome> = MutableSharedFlow()

        override fun track(chatId: String, title: String) {
            if (failOnTrack) throw IllegalStateException("boom")
            tracked += chatId to title
        }

        override fun updateTitle(chatId: String, title: String) {}
        override fun complete(chatId: String, replyText: String): Boolean = false
        override fun fail(chatId: String, error: String): Boolean = false
        override fun cancel(chatId: String): Boolean = false
        override fun sweep(nowMillis: Long) {}
        override fun clear() {}
    }

    private class FakeStarter(private val failOnStart: Boolean = false) : ReplyWatchStarter {
        var starts = 0
        override fun start() {
            if (failOnStart) throw IllegalStateException("background start denied")
            starts++
        }
    }

    private class FakeSettingsStore(
        var currentSettings: AppSettings = AppSettings(),
        var failRead: Boolean = false,
    ) : SettingsStore {
        override suspend fun current(): AppSettings {
            if (failRead) throw IllegalStateException("settings unavailable")
            return currentSettings
        }

        override suspend fun setServerUrl(url: String?) {}
        override suspend fun setNotificationsEnabled(enabled: Boolean) {}
        override suspend fun setNativeFeaturesAvailable(available: Boolean) {}
        override suspend fun clearExceptServer() {}
    }

    private fun jwt(payload: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val body = encoder.encodeToString(payload.toByteArray())
        return "$header.$body.signature"
    }

    private fun bridge(
        provider: FakeTokenProvider = FakeTokenProvider(),
        tracker: FakePendingTracker = FakePendingTracker(),
        starter: FakeStarter = FakeStarter(),
        nowMillis: Long = 1_700_000_000_000L,
        settingsStore: SettingsStore? = null,
        onWebSignedOut: () -> Unit = {},
        onChatOpened: (String) -> Unit = {},
        onSaveDownload: (String, String, ByteArray) -> Unit = { _, _, _ -> },
        appForeground: () -> Boolean = { false },
    ): WebBridge = WebBridge(
        tokenProvider = provider,
        pendingChatTracker = tracker,
        replyWatchStarter = starter,
        nowMillis = { nowMillis },
        settingsStore = settingsStore,
        onWebSignedOut = onWebSignedOut,
        onChatOpened = onChatOpened,
        onSaveDownload = onSaveDownload,
        appForeground = appForeground,
    )

    private fun refreshMessage(id: Any?, force: Boolean = false): String =
        when (id) {
            null -> """{"method":"refreshToken","args":[$force]}"""
            is String -> """{"id":"$id","method":"refreshToken","args":[$force]}"""
            else -> """{"id":$id,"method":"refreshToken","args":[$force]}"""
        }

    @Test
    fun refreshTokenReturnsSuccessEnvelopeWithTokenAndJwtExpiry() {
        val token = jwt("""{"exp":1700000600}""")
        val provider = FakeTokenProvider(token = token)
        val webBridge = bridge(provider = provider)

        val reply = webBridge.handleMessage(refreshMessage(1))
        val json = JSONObject(reply)
        assertEquals(1, json.getInt("id"))
        assertTrue(json.getBoolean("ok"))
        val result = json.getJSONObject("result")
        assertEquals(token, result.getString("token"))
        assertEquals(1700000600L, result.getLong("expiresAt"))
        assertEquals(listOf(false), provider.forceFlags)
    }

    @Test
    fun refreshTokenPassesForceFlagPreservesIdAndFallsBackWithoutExp() {
        val provider = FakeTokenProvider(token = "opaque")
        val webBridge = bridge(provider = provider)

        val json = JSONObject(webBridge.handleMessage(refreshMessage("req-1", force = true)))
        assertEquals("req-1", json.getString("id"))
        assertTrue(json.getBoolean("ok"))
        val result = json.getJSONObject("result")
        assertEquals("opaque", result.getString("token"))
        assertEquals(1_700_000_900L, result.getLong("expiresAt"))
        assertEquals(listOf(true), provider.forceFlags)
    }

    @Test
    fun refreshTokenDefaultsForceToFalseWhenArgsMissing() {
        val provider = FakeTokenProvider(token = "opaque")
        val webBridge = bridge(provider = provider)

        val json = JSONObject(webBridge.handleMessage("""{"id":2,"method":"refreshToken"}"""))
        assertTrue(json.getBoolean("ok"))
        assertEquals(listOf(false), provider.forceFlags)
    }

    @Test
    fun refreshTokenReturnsNullResultWhenSignedOut() {
        val emptyProvider = FakeTokenProvider(token = null)
        val emptyJson = JSONObject(
            bridge(provider = emptyProvider).handleMessage(refreshMessage(3)),
        )
        assertTrue(emptyJson.getBoolean("ok"))
        assertTrue(emptyJson.isNull("result"))

        val blankProvider = FakeTokenProvider(token = "   ")
        val blankJson = JSONObject(
            bridge(provider = blankProvider).handleMessage(refreshMessage(4)),
        )
        assertTrue(blankJson.getBoolean("ok"))
        assertTrue(blankJson.isNull("result"))
    }

    @Test
    fun refreshTokenReturnsUnavailableWhenRefreshFailsAndSessionExists() {
        val nullWithSession = FakeTokenProvider(token = null, hasSessionValue = true)
        val nullJson = JSONObject(
            bridge(provider = nullWithSession).handleMessage(refreshMessage(5)),
        )
        assertEquals(5, nullJson.getInt("id"))
        assertFalse(nullJson.getBoolean("ok"))
        assertEquals("unavailable", nullJson.getString("error"))
        assertFalse(nullJson.has("result"))

        val failing = FakeTokenProvider(
            failure = IllegalStateException("offline"),
            hasSessionValue = true,
        )
        val failingJson = JSONObject(
            bridge(provider = failing).handleMessage(refreshMessage(6)),
        )
        assertFalse(failingJson.getBoolean("ok"))
        assertEquals("unavailable", failingJson.getString("error"))

        val failingSignedOut = FakeTokenProvider(
            failure = IllegalStateException("offline"),
            hasSessionValue = false,
        )
        val signedOutJson = JSONObject(
            bridge(provider = failingSignedOut).handleMessage(refreshMessage(7)),
        )
        assertTrue(signedOutJson.getBoolean("ok"))
        assertTrue(signedOutJson.isNull("result"))
    }

    @Test
    fun refreshTokenWithoutReplyIdReturnsNoReply() {
        val provider = FakeTokenProvider()
        val webBridge = bridge(provider = provider)

        assertNull(webBridge.handleMessage(refreshMessage(null)))
        assertNull(webBridge.handleMessage(refreshMessage(0)))
    }

    @Test
    fun refreshTokenEscapesTokenInJson() {
        val token = "a\"b\\c\nd"
        val provider = FakeTokenProvider(token = token)
        val json = JSONObject(bridge(provider = provider).handleMessage(refreshMessage(8)))
        assertEquals(token, json.getJSONObject("result").getString("token"))
    }

    @Test
    fun unknownMethodRepliesWithErrorOnlyWhenIdPresent() {
        val webBridge = bridge()

        val reply = JSONObject(webBridge.handleMessage("""{"id":9,"method":"bogus","args":[]}"""))
        assertEquals(9, reply.getInt("id"))
        assertFalse(reply.getBoolean("ok"))
        assertEquals("unknown_method", reply.getString("error"))
        assertNull(webBridge.handleMessage("""{"method":"bogus","args":[]}"""))
    }

    @Test
    fun malformedMessagesAreIgnored() {
        val webBridge = bridge()
        val messages = listOf(
            null,
            "",
            "   ",
            "{",
            "null",
            "[]",
            "{}",
            """{"id":1}""",
            """{"id":1,"method":123}""",
        )
        for (message in messages) {
            assertNull(webBridge.handleMessage(message))
        }
    }

    @Test
    fun onReplyStartedFireAndForgetTracksWithCleanedTitle() {
        val tracker = FakePendingTracker()
        val starter = FakeStarter()
        val webBridge = bridge(tracker = tracker, starter = starter)

        assertNull(
            webBridge.handleMessage(
                """{"method":"onReplyStarted","args":["  chat-1  ","  Trip plan / Open WebUI  "]}""",
            ),
        )

        assertEquals(listOf("chat-1" to "Trip plan"), tracker.tracked)
        assertEquals(1, starter.starts)
    }

    @Test
    fun onReplyStartedStripsAllBrandSuffixVariants() {
        val cases = listOf(
            "Trip / Open WebUI" to "Trip",
            "Trip | Open WebUI" to "Trip",
            "Trip - Open WebUI" to "Trip",
            "Trip – Open WebUI" to "Trip",
            "Trip — Open WebUI" to "Trip",
            "Trip" to "Trip",
            "Open WebUI" to "",
        )
        for ((raw, expected) in cases) {
            assertEquals(expected, cleanChatTitle(raw))
        }
    }

    @Test
    fun onReplyStartedAcceptsObjectArgsAndMissingTitle() {
        val tracker = FakePendingTracker()
        val webBridge = bridge(tracker = tracker)

        webBridge.handleMessage(
            """{"method":"onReplyStarted","args":[{"chat_id":"chat-2","title":"My chat | Open WebUI"}]}""",
        )
        webBridge.handleMessage("""{"method":"onReplyStarted","args":["chat-3"]}""")
        webBridge.handleMessage("""{"method":"onReplyStarted","args":["chat-4",null]}""")

        assertEquals(
            listOf("chat-2" to "My chat", "chat-3" to "", "chat-4" to ""),
            tracker.tracked,
        )
    }

    @Test
    fun onReplyStartedIgnoresBlankAndNonStringIds() {
        val tracker = FakePendingTracker()
        val starter = FakeStarter()
        val webBridge = bridge(tracker = tracker, starter = starter)

        val messages = listOf(
            """{"method":"onReplyStarted","args":[]}""",
            """{"method":"onReplyStarted","args":[""]}""",
            """{"method":"onReplyStarted","args":["   ","title"]}""",
            """{"method":"onReplyStarted","args":[null,"title"]}""",
            """{"method":"onReplyStarted","args":[123,"title"]}""",
            """{"method":"onReplyStarted"}""",
        )
        for (message in messages) {
            webBridge.handleMessage(message)
        }

        assertTrue(tracker.tracked.isEmpty())
        assertEquals(0, starter.starts)
    }

    @Test
    fun onReplyStartedWithIdZeroOrMissingStillTracksWithoutReply() {
        val tracker = FakePendingTracker()
        val webBridge = bridge(tracker = tracker)

        assertNull(
            webBridge.handleMessage(
                """{"id":0,"method":"onReplyStarted","args":["chat-1","One"]}""",
            ),
        )
        assertNull(
            webBridge.handleMessage(
                """{"id":3,"method":"onReplyStarted","args":["chat-2","Two"]}""",
            ),
        )

        assertEquals(listOf("chat-1" to "One", "chat-2" to "Two"), tracker.tracked)
    }

    @Test
    fun webSignedOutInvokesCallbackSafely() {
        var signedOut = 0
        val webBridge = bridge(onWebSignedOut = { signedOut++ })

        assertNull(webBridge.handleMessage("""{"method":"webSignedOut","args":[]}"""))
        assertNull(webBridge.handleMessage("""{"id":4,"method":"webSignedOut"}"""))
        assertEquals(2, signedOut)
    }

    @Test
    fun webSignedOutSwallowsCallbackFailure() {
        val webBridge = bridge(onWebSignedOut = { throw IllegalStateException("boom") })

        assertNull(webBridge.handleMessage("""{"method":"webSignedOut"}"""))
    }

    @Test
    fun trackingIsGatedBySettingsStore() {
        val tracker = FakePendingTracker()
        val starter = FakeStarter()
        val disabledNotifications = FakeSettingsStore(
            AppSettings(notificationsEnabled = false, nativeFeaturesAvailable = true),
        )
        val bridge1 = bridge(tracker = tracker, starter = starter, settingsStore = disabledNotifications)
        bridge1.handleMessage(
            """{"method":"onReplyStarted","args":["chat-1","One"]}""",
        )
        assertTrue(tracker.tracked.isEmpty())
        assertEquals(0, starter.starts)

        val unavailableFeatures = FakeSettingsStore(
            AppSettings(notificationsEnabled = true, nativeFeaturesAvailable = false),
        )
        val bridge2 = bridge(tracker = tracker, starter = starter, settingsStore = unavailableFeatures)
        bridge2.handleMessage(
            """{"method":"onReplyStarted","args":["chat-2","Two"]}""",
        )
        assertTrue(tracker.tracked.isEmpty())
        assertEquals(0, starter.starts)

        val enabled = FakeSettingsStore(
            AppSettings(notificationsEnabled = true, nativeFeaturesAvailable = true),
        )
        val bridge3 = bridge(tracker = tracker, starter = starter, settingsStore = enabled)
        bridge3.handleMessage(
            """{"method":"onReplyStarted","args":["chat-3","Three"]}""",
        )
        assertEquals(listOf("chat-3" to "Three"), tracker.tracked)
        assertEquals(1, starter.starts)

        val failing = FakeSettingsStore(failRead = true)
        val bridge4 = bridge(tracker = tracker, starter = starter, settingsStore = failing)
        bridge4.handleMessage(
            """{"method":"onReplyStarted","args":["chat-4","Four"]}""",
        )
        assertEquals(listOf("chat-3" to "Three"), tracker.tracked)
        assertEquals(1, starter.starts)
    }

    @Test
    fun missingSettingsStoreAllowsTracking() {
        val tracker = FakePendingTracker()
        val starter = FakeStarter()
        val webBridge = bridge(tracker = tracker, starter = starter, settingsStore = null)

        webBridge.handleMessage(
            """{"method":"onReplyStarted","args":["chat-1","Title"]}""",
        )

        assertEquals(listOf("chat-1" to "Title"), tracker.tracked)
        assertEquals(1, starter.starts)
    }

    @Test
    fun isForegroundReportsNativeForegroundState() {
        var foreground = false
        val webBridge = bridge(appForeground = { foreground })

        val background = JSONObject(
            webBridge.handleMessage("""{"id":"focus-1","method":"isForeground","args":[]}"""),
        )
        assertEquals("focus-1", background.getString("id"))
        assertTrue(background.getBoolean("ok"))
        assertFalse(background.getBoolean("result"))

        foreground = true
        val active = JSONObject(
            webBridge.handleMessage("""{"id":21,"method":"isForeground","args":[]}"""),
        )
        assertEquals(21, active.getInt("id"))
        assertTrue(active.getBoolean("ok"))
        assertTrue(active.getBoolean("result"))
    }

    @Test
    fun isForegroundWithoutReplyIdReturnsNoReply() {
        val webBridge = bridge(appForeground = { true })
        assertNull(webBridge.handleMessage("""{"method":"isForeground","args":[]}"""))
        assertNull(webBridge.handleMessage("""{"id":0,"method":"isForeground","args":[]}"""))
    }

    @Test
    fun saveDownloadDecodesBase64AndSanitizesFilename() {
        val saved = mutableListOf<Triple<String, String, ByteArray>>()
        val data = "hello download".toByteArray()
        val encoded = Base64.getEncoder().encodeToString(data)
        val webBridge = bridge(
            onSaveDownload = { filename, mime, bytes ->
                saved += Triple(filename, mime, bytes)
            },
        )

        val message =
            """{"method":"saveDownload","args":["../exports/report.json","Application/JSON; charset=utf-8","$encoded"]}"""
        assertNull(webBridge.handleMessage(message))
        assertEquals(1, saved.size)
        assertEquals("report.json", saved[0].first)
        assertEquals("application/json", saved[0].second)
        assertTrue(data.contentEquals(saved[0].third))

        assertNull(
            webBridge.handleMessage(
                """{"id":12,"method":"saveDownload","args":["plain.txt",null,"$encoded"]}""",
            ),
        )
        assertEquals(2, saved.size)
        assertEquals("plain.txt", saved[1].first)
        assertEquals("application/octet-stream", saved[1].second)
    }

    @Test
    fun saveDownloadIgnoresMalformedArgsAndNeverThrows() {
        val saved = mutableListOf<Triple<String, String, ByteArray>>()
        val webBridge = bridge(
            onSaveDownload = { filename, mime, bytes ->
                saved += Triple(filename, mime, bytes)
                throw IllegalStateException("disk full")
            },
        )
        val encoded = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))

        val messages = listOf(
            """{"method":"saveDownload"}""",
            """{"method":"saveDownload","args":[]}""",
            """{"method":"saveDownload","args":["a.txt"]}""",
            """{"method":"saveDownload","args":["a.txt","text/plain"]}""",
            """{"method":"saveDownload","args":["a.txt","text/plain",123]}""",
            """{"method":"saveDownload","args":["a.txt","text/plain",""]}""",
            """{"method":"saveDownload","args":["a.txt","text/plain","!!!not-base64"]}""",
        )
        for (message in messages) {
            assertNull(webBridge.handleMessage(message))
        }
        assertTrue(saved.isEmpty())

        assertNull(
            webBridge.handleMessage(
                """{"method":"saveDownload","args":["ok.txt","text/plain","$encoded"]}""",
            ),
        )
        assertEquals(1, saved.size)
    }

    @Test
    fun bridgeNeverThrowsWhenTrackerOrStarterFail() {
        val failingTracker = FakePendingTracker(failOnTrack = true)
        val starter = FakeStarter()
        val bridge1 = bridge(tracker = failingTracker, starter = starter)
        bridge1.handleMessage("""{"method":"onReplyStarted","args":["chat-5","title"]}""")
        assertEquals(0, starter.starts)

        val tracker = FakePendingTracker()
        val failingStarter = FakeStarter(failOnStart = true)
        val bridge2 = bridge(tracker = tracker, starter = failingStarter)
        bridge2.handleMessage("""{"method":"onReplyStarted","args":["chat-6","title"]}""")
        assertEquals(listOf("chat-6" to "title"), tracker.tracked)
    }
    @Test
    fun onChatOpenedReportsTrimmedChatIdAndIgnoresInvalid() {
        val opened = mutableListOf<String>()
        val webBridge = bridge(onChatOpened = { opened += it })
        assertNull(webBridge.handleMessage("""{"method":"onChatOpened","args":[" chat-1 "]}"""))
        assertNull(webBridge.handleMessage("""{"method":"onChatOpened","args":["   "]}"""))
        assertEquals(listOf("chat-1"), opened)
    }

    @Test
    fun refreshTokenReportsStoredRemainingExpiryInsteadOfFullJwtLifetime() {
        val nowMillis = 1_700_000_000_000L
        val token = jwt("""{"iat":1699999100,"exp":1700000000}""")
        val provider = FakeTokenProvider(
            token = token,
            leaseExpiresAtMillis = nowMillis + 300_000L,
        )
        val webBridge = bridge(provider = provider, nowMillis = nowMillis)
        val json = JSONObject(webBridge.handleMessage(refreshMessage(1)))
        assertEquals(1_700_000_300L, json.getJSONObject("result").getLong("expiresAt"))
    }

}
