package com.openwebui.android.app

import com.openwebui.android.auth.AuthRepository
import com.openwebui.android.auth.BrowserSignIn
import com.openwebui.android.auth.SignInOutcome
import com.openwebui.android.auth.TokenProvider
import com.openwebui.android.data.AppSettings
import com.openwebui.android.data.SettingsStore
import com.openwebui.android.net.ChatCompletionRequest
import com.openwebui.android.net.ChatRunStarted
import com.openwebui.android.net.ChatSnapshot
import com.openwebui.android.net.OpenWebUiApi
import com.openwebui.android.net.ServerCheckResult
import com.openwebui.android.net.UploadedFile
import com.openwebui.android.notify.PendingChatTracker
import com.openwebui.android.notify.ReplyOutcome
import com.openwebui.android.share.PromptTemplates
import com.openwebui.android.notify.ReplyWatchStarter
import com.openwebui.android.ui.SettingsUiState
import com.openwebui.android.ui.SetupUiState
import com.openwebui.android.ui.SignInUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppControllerTest {
    private class FakeSettingsStore(initial: AppSettings = AppSettings()) : SettingsStore {
        val state = MutableStateFlow(initial)
        var clearExceptServerCalls = 0

        override suspend fun current(): AppSettings = state.value
        override suspend fun setServerUrl(url: String?) {
            state.value = state.value.copy(serverUrl = url)
        }

        override suspend fun setNotificationsEnabled(enabled: Boolean) {
            state.value = state.value.copy(notificationsEnabled = enabled)
        }

        override suspend fun setNativeFeaturesAvailable(available: Boolean) {
            state.value = state.value.copy(nativeFeaturesAvailable = available)
        }

        override suspend fun setBoldTextEnabled(enabled: Boolean) {
            state.value = state.value.copy(boldText = enabled)
        }

        override suspend fun clearExceptServer() {
            clearExceptServerCalls++
            state.value = state.value.copy(
                notificationsEnabled = true,
                explainPrompt = null,
                summarizePrompt = null,
                translateLanguage = null,
                boldText = false,
            )
        }

        override suspend fun setSharePrompts(
            explainPrompt: String?,
            summarizePrompt: String?,
            translateLanguage: String?,
        ) {
            state.value = state.value.copy(
                explainPrompt = explainPrompt,
                summarizePrompt = summarizePrompt,
                translateLanguage = translateLanguage,
            )
        }
    }

    private class FakeAuthRepository(signedIn: Boolean = false) : AuthRepository {
        override val isSignedIn = MutableStateFlow(signedIn)
        val signInOutcomes = ArrayDeque<SignInOutcome>()
        val verifyOutcomes = ArrayDeque<SignInOutcome>()
        var browserResult: Result<BrowserSignIn>? = null
        var signOutCalls = 0
        var signOutGate: CompletableDeferred<Unit>? = null

        override suspend fun signIn(email: String, password: String): SignInOutcome {
            val outcome = signInOutcomes.removeFirstOrNull() ?: SignInOutcome.SignedIn
            if (outcome == SignInOutcome.SignedIn) isSignedIn.value = true
            return outcome
        }

        override suspend fun verifyMfa(challengeToken: String, code: String, recovery: Boolean): SignInOutcome {
            val outcome = verifyOutcomes.removeFirstOrNull() ?: SignInOutcome.SignedIn
            if (outcome == SignInOutcome.SignedIn) isSignedIn.value = true
            return outcome
        }

        override suspend fun startBrowserSignIn(): Result<BrowserSignIn> =
            browserResult ?: Result.success(FakeBrowserSignIn())

        override suspend fun signOut() {
            signOutCalls++
            signOutGate?.await()
            isSignedIn.value = false
        }

        override suspend fun clearLocalTokens() {
            isSignedIn.value = false
        }
    }

    private class FakeBrowserSignIn(
        override val authorizationUrl: String = "https://chat.example.com/auth/sessions/1",
        var outcome: SignInOutcome = SignInOutcome.SignedIn,
    ) : BrowserSignIn {
        private val callback = CompletableDeferred<SignInOutcome>()
        var cancelCalls = 0
        override suspend fun awaitCallback(): SignInOutcome = callback.await()
        override fun cancel() {
            cancelCalls++
            callback.cancel()
        }

        fun complete() {
            callback.complete(outcome)
        }
    }

    private class FakeApi(var checkResult: ServerCheckResult = ServerCheckResult.Compatible("https://chat.example.com", "0.14.3")) : OpenWebUiApi {
        val checkedUrls = mutableListOf<String>()
        val deferredChecks = ArrayDeque<CompletableDeferred<ServerCheckResult>>()

        override suspend fun checkServer(baseUrl: String): ServerCheckResult {
            checkedUrls += baseUrl
            val deferred = deferredChecks.removeFirstOrNull()
            return deferred?.await() ?: checkResult
        }

        override suspend fun uploadFile(accessToken: String, fileName: String, mimeType: String, bytes: ByteArray, process: Boolean): UploadedFile =
            UploadedFile(id = "file-1", filename = fileName)

        override suspend fun startChatCompletion(accessToken: String, request: ChatCompletionRequest): ChatRunStarted =
            ChatRunStarted(status = true, chatIdsForTest(), "chat-1")

        override suspend fun getChat(accessToken: String, chatId: String): ChatSnapshot =
            ChatSnapshot(chatId = chatId)

        private fun chatIdsForTest(): List<String> = listOf("run-1")
    }

    private class FakeTracker : PendingChatTracker {
        override val pending = MutableStateFlow<List<com.openwebui.android.notify.PendingChat>>(emptyList())
        override val outcomes: SharedFlow<ReplyOutcome> = MutableSharedFlow()
        var cleared = 0
        override fun track(chatId: String, title: String) {
            pending.value = pending.value + com.openwebui.android.notify.PendingChat(chatId, title, 0)
        }

        override fun updateTitle(chatId: String, title: String) = Unit
        override fun complete(chatId: String, replyText: String): Boolean = false
        override fun fail(chatId: String, error: String): Boolean = false
        override fun cancel(chatId: String): Boolean = false
        override fun sweep(nowMillis: Long) = Unit
        override fun clear() {
            cleared++
            pending.value = emptyList()
        }
    }

    private class RecordingWebActions : WebActions {
        val calls = mutableListOf<String>()
        override fun ensureController(serverUrl: String) {
            calls += "ensure:$serverUrl"
        }

        override fun loadHome() {
            calls += "home"
        }

        override fun loadChat(chatId: String) {
            calls += "chat:$chatId"
        }

        override fun openNewChatAndPrefill(text: String) {
            calls += "prefill:$text"
        }

        override fun openWebUrl(url: String) {
            calls += "web:$url"
        }

        override fun updateBoldText(enabled: Boolean) {
            calls += "bold:$enabled"
        }

        override suspend fun clearWebData() {
            calls += "clearWebData"
        }

        override fun destroyWebView() {
            calls += "destroyWeb"
        }
    }

    private val harnesses = mutableListOf<Harness>()

    @After
    fun tearDown() {
        harnesses.forEach { it.close() }
        harnesses.clear()
    }

    private inner class Harness(scope: TestScope, settings: AppSettings = AppSettings()) {
        private val bgJob = Job()
        private val bgScope = CoroutineScope(bgJob + StandardTestDispatcher(scope.testScheduler))
        val settingsStore = FakeSettingsStore(settings)
        val authRepository = FakeAuthRepository(signedIn = false)
        val api = FakeApi()
        val tracker = FakeTracker()
        val web = RecordingWebActions()
        val openedUrls = mutableListOf<String>()
        val clearedReplyNotifications = mutableListOf<String>()
        var clearAllNotifications = 0
        var permissionRequests = 0
        var notificationsAllowed = true
        var allowUiLaunch = true
        var cleanupPending = false

        val controller = AppController(
            settingsStore = settingsStore,
            authRepository = authRepository,
            api = api,
            pendingChatTracker = tracker,
            webActions = web,
            openUrl = { openedUrls += it },
            requestNotificationPermission = { permissionRequests++ },
            notificationsAllowed = { notificationsAllowed },
            clearReplyNotification = { clearedReplyNotifications += it },
            clearAllNotifications = { clearAllNotifications++ },
            appVersion = "1.0.0",
            scope = bgScope,
            canLaunchUi = { allowUiLaunch },
            onSessionCleanupPendingChange = { cleanupPending = it },
        )

        init {
            harnesses += this
        }

        fun close() {
            bgJob.cancel()
        }
    }

    @Test
    fun startWithNoServerShowsFirstRunSetup() = runTest {
        val h = Harness(this)
        h.controller.start()
        advanceUntilIdle()

        val state = h.controller.state.value
        assertEquals(Screen.SETUP, state.screen)
        assertTrue(state.setup.isFirstRun)
        assertEquals("", state.setup.url)
    }

    @Test
    fun startWithServerButSignedOutShowsSignIn() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.controller.start()
        advanceUntilIdle()

        val state = h.controller.state.value
        assertEquals(Screen.SIGN_IN, state.screen)
        assertEquals("https://chat.example.com", state.signIn.serverLabel)
    }

    @Test
    fun startSignedInLoadsHomeAndOpensPendingChatFromLaunch() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start(openChatId = "chat-42")
        advanceUntilIdle()

        val state = h.controller.state.value
        assertEquals(Screen.CHAT, state.screen)
        assertEquals(
            listOf("ensure:https://chat.example.com", "chat:chat-42"),
            h.web.calls,
        )
        assertEquals(listOf("chat-42"), h.clearedReplyNotifications)
    }

    @Test
    fun startSignedInOpensPrefillOrSettings() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start(prefillText = "Explain this")
        advanceUntilIdle()
        assertEquals(listOf("ensure:https://chat.example.com", "prefill:Explain this"), h.web.calls)
        assertEquals(Screen.CHAT, h.controller.state.value.screen)

        val h2 = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h2.authRepository.isSignedIn.value = true
        h2.controller.start(openSettings = true)
        advanceUntilIdle()
        assertEquals(Screen.SETTINGS, h2.controller.state.value.screen)
        assertEquals(listOf("ensure:https://chat.example.com", "home"), h2.web.calls)
    }

    @Test
    fun setupCheckHandlesCompatibleHttpsAndUnreachable() = runTest {
        val h = Harness(this)
        h.controller.start()
        advanceUntilIdle()

        h.controller.onSetupUrlChange("https://chat.example.com/")
        h.api.checkResult = ServerCheckResult.Compatible("https://chat.example.com", "0.14.3")
        h.controller.onSetupCheck()
        advanceUntilIdle()

        var setup = h.controller.state.value.setup
        assertEquals("0.14.3", setup.version)
        assertTrue(setup.canContinue)
        assertTrue(setup.versionSupported)
        assertNull(setup.httpWarning)
        assertFalse(setup.checking)

        h.controller.onSetupUrlChange("https://wrong.example.com")
        h.api.checkResult = ServerCheckResult.Unreachable("Could not reach the server.")
        h.controller.onSetupCheck()
        advanceUntilIdle()

        setup = h.controller.state.value.setup
        assertEquals("Could not reach the server.", setup.error)
        assertFalse(setup.canContinue)
        assertNull(setup.version)
    }

    @Test
    fun setupCheckRequiresExplicitConfirmationForHttp() = runTest {
        val h = Harness(this)
        h.controller.start()
        advanceUntilIdle()

        h.controller.onSetupUrlChange("http://192.168.1.5:3000")
        h.api.checkResult = ServerCheckResult.Compatible("http://192.168.1.5:3000", "0.14.2")
        h.controller.onSetupCheck()
        advanceUntilIdle()

        var setup = h.controller.state.value.setup
        assertTrue(setup.httpWarning != null)
        assertFalse(setup.canContinue)
        assertNull(setup.version)

        h.controller.onSetupContinue()
        advanceUntilIdle()
        assertEquals(Screen.SETUP, h.controller.state.value.screen)

        h.controller.onConfirmHttpWarning()
        setup = h.controller.state.value.setup
        assertNull(setup.httpWarning)
        assertTrue(setup.canContinue)
        assertEquals("0.14.2", setup.version)
    }

    @Test
    fun setupUnsupportedVersionStillContinuesWithWarningFlag() = runTest {
        val h = Harness(this)
        h.controller.start()
        advanceUntilIdle()
        h.controller.onSetupUrlChange("https://chat.example.com")
        h.api.checkResult = ServerCheckResult.UnsupportedVersion("https://chat.example.com", "0.15.0")
        h.controller.onSetupCheck()
        advanceUntilIdle()

        val setup = h.controller.state.value.setup
        assertEquals("0.15.0", setup.version)
        assertFalse(setup.versionSupported)
        assertTrue(setup.canContinue)
    }

    @Test
    fun setupContinueSavesServerAndShowsSignIn() = runTest {
        val h = Harness(this)
        h.controller.start()
        advanceUntilIdle()
        h.controller.onSetupUrlChange("https://chat.example.com")
        h.api.checkResult = ServerCheckResult.Compatible("https://chat.example.com", "0.14.3")
        h.controller.onSetupCheck()
        advanceUntilIdle()
        h.controller.onSetupContinue()
        advanceUntilIdle()

        assertEquals("https://chat.example.com", h.settingsStore.state.value.serverUrl)
        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)
        assertEquals("https://chat.example.com", h.controller.state.value.signIn.serverLabel)
        assertEquals(0, h.authRepository.signOutCalls)
    }

    @Test
    fun changingServerSignsOutAndClearsLocalData() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://old.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        assertEquals(Screen.CHAT, h.controller.state.value.screen)
        h.controller.onOpenSettings()
        advanceUntilIdle()

        h.controller.onChangeServer()
        assertEquals(Screen.SETUP, h.controller.state.value.screen)
        assertFalse(h.controller.state.value.setup.isFirstRun)
        assertEquals("https://old.example.com", h.controller.state.value.setup.url)

        h.controller.onSetupUrlChange("https://new.example.com")
        h.api.checkResult = ServerCheckResult.Compatible("https://new.example.com", "0.14.3")
        h.controller.onSetupCheck()
        advanceUntilIdle()
        h.web.calls.clear()
        h.controller.onSetupContinue()
        advanceUntilIdle()

        assertEquals(1, h.authRepository.signOutCalls)
        assertTrue(h.web.calls.contains("clearWebData"))
        assertTrue(h.web.calls.contains("destroyWeb"))
        assertEquals(1, h.tracker.cleared)
        assertEquals(1, h.clearAllNotifications)
        assertEquals("https://new.example.com", h.settingsStore.state.value.serverUrl)
        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)
        assertEquals("https://new.example.com", h.controller.state.value.signIn.serverLabel)
    }

    @Test
    fun signInSuccessEntersChat() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.controller.start()
        advanceUntilIdle()

        h.controller.onEmailChange("user@example.com")
        h.controller.onPasswordChange("secret")
        h.controller.onSignInSubmit()
        advanceUntilIdle()

        val state = h.controller.state.value
        assertEquals(Screen.CHAT, state.screen)
        assertEquals(
            listOf("ensure:https://chat.example.com", "home"),
            h.web.calls,
        )
        assertFalse(state.signIn.busy)
    }

    @Test
    fun signInMfaFlowVerifiesAndEntersChat() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.controller.start()
        advanceUntilIdle()
        h.authRepository.signInOutcomes += SignInOutcome.MfaRequired("challenge-token", 300)

        h.controller.onEmailChange("user@example.com")
        h.controller.onPasswordChange("secret")
        h.controller.onSignInSubmit()
        advanceUntilIdle()

        var signIn = h.controller.state.value.signIn
        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)
        assertTrue(signIn.mfaRequired)
        assertFalse(signIn.busy)
        assertNull(signIn.error)

        // Too short is ignored; six characters submits.
        h.controller.onMfaCodeChange("123")
        h.controller.onSignInMfaSubmit()
        advanceUntilIdle()
        assertTrue(h.controller.state.value.signIn.mfaRequired)

        h.controller.onMfaCodeChange("123456")
        h.authRepository.verifyOutcomes += SignInOutcome.SignedIn
        h.controller.onSignInMfaSubmit()
        advanceUntilIdle()

        assertEquals(Screen.CHAT, h.controller.state.value.screen)
    }

    @Test
    fun signInFailureAndPendingApprovalShowMessages() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.controller.start()
        advanceUntilIdle()
        h.authRepository.signInOutcomes += SignInOutcome.Failed("Invalid credentials")
        h.controller.onEmailChange("a@b.c")
        h.controller.onPasswordChange("x")
        h.controller.onSignInSubmit()
        advanceUntilIdle()

        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)
        assertEquals("Invalid credentials", h.controller.state.value.signIn.error)

        h.authRepository.signInOutcomes += SignInOutcome.PendingApproval(null)
        h.controller.onSignInSubmit()
        advanceUntilIdle()
        assertEquals("Your account is waiting for approval.", h.controller.state.value.signIn.error)
    }

    @Test
    fun browserSignInOpensUrlAndCompletesAfterCallback() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.controller.start()
        advanceUntilIdle()
        val browser = FakeBrowserSignIn()
        h.authRepository.browserResult = Result.success(browser)

        h.controller.onBrowserSignIn()
        advanceUntilIdle()
        assertEquals(listOf(browser.authorizationUrl), h.openedUrls)
        assertTrue(h.controller.state.value.signIn.busy)

        h.authRepository.isSignedIn.value = true
        browser.complete()
        advanceUntilIdle()
        assertEquals(Screen.CHAT, h.controller.state.value.screen)
    }

    @Test
    fun signInSuccessAppliesPendingShareDestination() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.controller.start(prefillText = "shared text")
        advanceUntilIdle()
        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)

        h.controller.onEmailChange("a@b.c")
        h.controller.onPasswordChange("x")
        h.controller.onSignInSubmit()
        advanceUntilIdle()

        assertEquals(Screen.CHAT, h.controller.state.value.screen)
        assertEquals(
            listOf("ensure:https://chat.example.com", "prefill:shared text"),
            h.web.calls,
        )
    }

    @Test
    fun settingsShowsStateAndUnsupportedServerWarning() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://old.example.com", notificationsEnabled = false))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.api.checkResult = ServerCheckResult.UnsupportedVersion("https://old.example.com", "0.13.0")
        h.controller.onOpenSettings()
        advanceUntilIdle()

        val state = h.controller.state.value
        assertEquals(Screen.SETTINGS, state.screen)
        val settings: SettingsUiState = state.settings
        assertEquals("https://old.example.com", settings.serverUrl)
        assertFalse(settings.notificationsEnabled)
        assertEquals("1.0.0", settings.appVersion)
        assertFalse(settings.nativeFeaturesAvailable)
        assertTrue(settings.nativeFeaturesMessage!!.contains("0.13.0"))
        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, settings.explainPrompt)
        assertEquals(PromptTemplates.DEFAULT_SUMMARIZE_PROMPT, settings.summarizePrompt)
        assertEquals(PromptTemplates.DEFAULT_TRANSLATE_LANGUAGE, settings.translateLanguage)
    }

    @Test
    fun settingsShowsAndPersistsSharePromptCustomization() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()

        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, h.controller.state.value.settings.explainPrompt)
        assertEquals(PromptTemplates.DEFAULT_SUMMARIZE_PROMPT, h.controller.state.value.settings.summarizePrompt)
        assertEquals(PromptTemplates.DEFAULT_TRANSLATE_LANGUAGE, h.controller.state.value.settings.translateLanguage)

        h.controller.onExplainPromptChange("  Explain like I'm five:  ")
        advanceUntilIdle()
        assertEquals("  Explain like I'm five:  ", h.controller.state.value.settings.explainPrompt)
        assertEquals("Explain like I'm five:", h.settingsStore.state.value.explainPrompt)
        assertNull(h.settingsStore.state.value.summarizePrompt)

        h.controller.onSummarizePromptChange("Summarize in three bullets:")
        advanceUntilIdle()
        assertEquals("Summarize in three bullets:", h.controller.state.value.settings.summarizePrompt)
        assertEquals("Explain like I'm five:", h.settingsStore.state.value.explainPrompt)
        assertEquals("Summarize in three bullets:", h.settingsStore.state.value.summarizePrompt)
        assertNull(h.settingsStore.state.value.translateLanguage)

        h.controller.onTranslateLanguageChange("  Spanish  ")
        advanceUntilIdle()
        assertEquals("  Spanish  ", h.controller.state.value.settings.translateLanguage)
        assertEquals("Spanish", h.settingsStore.state.value.translateLanguage)

        // Clearing a field stores null so the default is shown again when reopening Settings.
        h.controller.onExplainPromptChange("   ")
        h.controller.onSummarizePromptChange(PromptTemplates.DEFAULT_SUMMARIZE_PROMPT)
        h.controller.onTranslateLanguageChange(PromptTemplates.DEFAULT_TRANSLATE_LANGUAGE)
        advanceUntilIdle()
        assertNull(h.settingsStore.state.value.explainPrompt)
        assertNull(h.settingsStore.state.value.summarizePrompt)
        assertNull(h.settingsStore.state.value.translateLanguage)

        h.controller.onSettingsBack()
        h.controller.onOpenSettings()
        advanceUntilIdle()
        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, h.controller.state.value.settings.explainPrompt)
        assertEquals(PromptTemplates.DEFAULT_SUMMARIZE_PROMPT, h.controller.state.value.settings.summarizePrompt)
        assertEquals(PromptTemplates.DEFAULT_TRANSLATE_LANGUAGE, h.controller.state.value.settings.translateLanguage)
    }

    @Test
    fun settingsCustomPromptsWithInitialValuesShowStoredPrompts() = runTest {
        val h = Harness(
            this,
            AppSettings(
                serverUrl = "https://chat.example.com",
                explainPrompt = "Explain simply:",
                summarizePrompt = "TL;DR:",
                translateLanguage = "German",
            ),
        )
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()

        assertEquals("Explain simply:", h.controller.state.value.settings.explainPrompt)
        assertEquals("TL;DR:", h.controller.state.value.settings.summarizePrompt)
        assertEquals("German", h.controller.state.value.settings.translateLanguage)
    }

    @Test
    fun boldTextSettingTogglesAppliesPersistsAndClearsOnSignOut() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()

        assertFalse(h.controller.state.value.settings.boldText)
        assertFalse(h.controller.boldTextEnabled)

        h.controller.onBoldTextChange(true)
        advanceUntilIdle()
        assertTrue(h.controller.state.value.settings.boldText)
        assertTrue(h.controller.boldTextEnabled)
        assertTrue(h.settingsStore.state.value.boldText)
        assertTrue(h.web.calls.contains("bold:true"))

        h.controller.onSettingsBack()
        h.controller.onOpenSettings()
        advanceUntilIdle()
        assertTrue(h.controller.state.value.settings.boldText)

        h.controller.onSignOut()
        advanceUntilIdle()
        assertFalse(h.controller.boldTextEnabled)
        assertFalse(h.settingsStore.state.value.boldText)
    }

    @Test
    fun boldTextSettingAppliesThroughWebOnlyAndPersists() = runTest {
        val h = Harness(
            this,
            AppSettings(serverUrl = "https://legacy.example.com", nativeFeaturesAvailable = false),
        )
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        assertTrue(h.controller.state.value.webOnly)
        h.controller.onOpenSettings()
        advanceUntilIdle()

        h.controller.onBoldTextChange(true)
        advanceUntilIdle()
        assertTrue(h.controller.state.value.settings.boldText)
        assertTrue(h.controller.boldTextEnabled)
        assertTrue(h.web.calls.contains("bold:true"))
        assertTrue(h.settingsStore.state.value.boldText)
    }

    @Test
    fun settingsToggleNotificationsAndPermission() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.notificationsAllowed = false
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()

        assertFalse(h.controller.state.value.settings.notificationPermissionGranted)

        h.controller.onNotificationsChange(false)
        advanceUntilIdle()
        assertFalse(h.settingsStore.state.value.notificationsEnabled)
        assertEquals(0, h.permissionRequests)

        h.controller.onNotificationsChange(true)
        advanceUntilIdle()
        assertTrue(h.settingsStore.state.value.notificationsEnabled)
        assertEquals(1, h.permissionRequests)

        h.notificationsAllowed = true
        h.controller.onNotificationPermissionResult(true)
        assertTrue(h.controller.state.value.settings.notificationPermissionGranted)
    }

    @Test
    fun signOutClearsSessionLocalDataAndNotificationsThenShowsSignIn() = runTest {
        val h = Harness(
            this,
            AppSettings(
                serverUrl = "https://chat.example.com",
                notificationsEnabled = true,
                explainPrompt = "Explain simply:",
                summarizePrompt = "TL;DR:",
                translateLanguage = "French",
            ),
        )
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()
        h.web.calls.clear()

        h.controller.onSignOut()
        advanceUntilIdle()

        assertEquals(1, h.authRepository.signOutCalls)
        assertTrue(h.web.calls.contains("clearWebData"))
        assertTrue(h.web.calls.contains("destroyWeb"))
        assertEquals(1, h.tracker.cleared)
        assertEquals(1, h.clearAllNotifications)
        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)
        assertEquals("https://chat.example.com", h.settingsStore.state.value.serverUrl)
        assertNull(h.settingsStore.state.value.explainPrompt)
        assertNull(h.settingsStore.state.value.summarizePrompt)
        assertNull(h.settingsStore.state.value.translateLanguage)
    }

    @Test
    fun lostSessionDuringChatReturnsToSignIn() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.web.calls.clear()

        h.authRepository.isSignedIn.value = false
        advanceUntilIdle()

        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)
        assertTrue(h.web.calls.contains("clearWebData"))
        assertTrue(h.web.calls.contains("destroyWeb"))
        assertEquals(1, h.tracker.cleared)
        assertEquals(1, h.clearAllNotifications)
    }

    @Test
    fun firstPendingChatRequestsNotificationPermissionOnlyOnce() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.notificationsAllowed = false
        h.controller.start()
        advanceUntilIdle()
        assertEquals(0, h.permissionRequests)

        h.tracker.pending.value = listOf(com.openwebui.android.notify.PendingChat("c1", "", 0))
        advanceUntilIdle()
        assertEquals(1, h.permissionRequests)

        h.tracker.pending.value = listOf(com.openwebui.android.notify.PendingChat("c2", "", 0))
        advanceUntilIdle()
        assertEquals(1, h.permissionRequests)
    }

    @Test
    fun backFromSettingsReturnsToChatAndBackFromChangeServerReturnsToSettings() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()

        assertTrue(h.controller.onBackPressedFromScreens())
        assertEquals(Screen.CHAT, h.controller.state.value.screen)

        h.controller.onOpenSettings()
        advanceUntilIdle()
        h.controller.onChangeServer()
        assertEquals(Screen.SETUP, h.controller.state.value.screen)
        assertTrue(h.controller.onBackPressedFromScreens())
        assertEquals(Screen.SETTINGS, h.controller.state.value.screen)
    }

    @Test
    fun newIntentWhileInChatOpensChatOrPrefills() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.web.calls.clear()

        h.controller.handleIntent(openChatId = "chat-9")
        advanceUntilIdle()
        assertEquals(listOf("ensure:https://chat.example.com", "chat:chat-9"), h.web.calls)

        h.web.calls.clear()
        h.controller.handleIntent(prefillText = "hello")
        advanceUntilIdle()
        assertEquals(listOf("ensure:https://chat.example.com", "prefill:hello"), h.web.calls)
    }

    @Test
    fun staleSetupCheckIsIgnoredAfterEditingUrl() = runTest {
        val h = Harness(this)
        h.controller.start()
        advanceUntilIdle()

        h.controller.onSetupUrlChange("https://a.example.com")
        val pending = CompletableDeferred<ServerCheckResult>()
        h.api.deferredChecks += pending
        h.controller.onSetupCheck()
        runCurrent()
        assertTrue(h.controller.state.value.setup.checking)

        h.controller.onSetupUrlChange("https://b.example.com")
        pending.complete(ServerCheckResult.Compatible("https://a.example.com", "0.14.3"))
        advanceUntilIdle()

        val setup = h.controller.state.value.setup
        assertEquals("https://b.example.com", setup.url)
        assertNull(setup.version)
        assertNull(setup.error)
        assertFalse(setup.checking)
        assertFalse(setup.canContinue)
        assertTrue(setup.versionSupported)
    }

    @Test
    fun doubleContinueRunsSignOutAndNavigationOnce() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://old.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()
        h.controller.onChangeServer()
        h.controller.onSetupUrlChange("https://new.example.com")
        h.api.checkResult = ServerCheckResult.Compatible("https://new.example.com", "0.14.3")
        h.controller.onSetupCheck()
        advanceUntilIdle()

        val gate = CompletableDeferred<Unit>()
        h.authRepository.signOutGate = gate
        h.web.calls.clear()
        h.controller.onSetupContinue()
        h.controller.onSetupContinue()
        runCurrent()

        assertTrue(h.controller.state.value.setup.saving)
        assertEquals(1, h.authRepository.signOutCalls)

        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, h.authRepository.signOutCalls)
        assertEquals(1, h.tracker.cleared)
        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)
        assertEquals("https://new.example.com", h.settingsStore.state.value.serverUrl)
        assertFalse(h.controller.state.value.setup.saving)
    }

    @Test
    fun backDuringSetupContinueStaysOnSetupUntilSaveCompletes() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://old.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()
        h.controller.onChangeServer()
        h.controller.onSetupUrlChange("https://new.example.com")
        h.api.checkResult = ServerCheckResult.Compatible("https://new.example.com", "0.14.3")
        h.controller.onSetupCheck()
        advanceUntilIdle()

        val gate = CompletableDeferred<Unit>()
        h.authRepository.signOutGate = gate
        h.controller.onSetupContinue()
        runCurrent()
        assertTrue(h.controller.state.value.setup.saving)

        assertTrue(h.controller.onBackPressedFromScreens())
        h.controller.onSetupBack()
        assertEquals(Screen.SETUP, h.controller.state.value.screen)

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)
        assertEquals("https://new.example.com", h.settingsStore.state.value.serverUrl)
    }

    @Test
    fun setupContinueStoresUnsupportedCapability() = runTest {
        val h = Harness(this)
        h.controller.start()
        advanceUntilIdle()
        h.controller.onSetupUrlChange("https://chat.example.com")
        h.api.checkResult = ServerCheckResult.UnsupportedVersion("https://chat.example.com", "0.15.0")
        h.controller.onSetupCheck()
        advanceUntilIdle()
        h.controller.onSetupContinue()
        advanceUntilIdle()

        assertEquals("https://chat.example.com", h.settingsStore.state.value.serverUrl)
        assertFalse(h.settingsStore.state.value.nativeFeaturesAvailable)
        assertEquals(Screen.CHAT, h.controller.state.value.screen)
        assertTrue(h.controller.state.value.webOnly)
        assertEquals(
            listOf("ensure:https://chat.example.com", "home"),
            h.web.calls,
        )
    }

    @Test
    fun startWebOnlyServerOpensWebChatWithoutNativeSignIn() = runTest {
        val h = Harness(
            this,
            AppSettings(serverUrl = "https://legacy.example.com", nativeFeaturesAvailable = false),
        )
        h.controller.start()
        advanceUntilIdle()

        assertEquals(Screen.CHAT, h.controller.state.value.screen)
        assertTrue(h.controller.state.value.webOnly)
        assertEquals(
            listOf("ensure:https://legacy.example.com", "home"),
            h.web.calls,
        )
        assertEquals(0, h.authRepository.signOutCalls)
    }

    @Test
    fun webOnlySignOutClearsWebDataAndReloadsBrowserLogin() = runTest {
        val h = Harness(
            this,
            AppSettings(serverUrl = "https://legacy.example.com", nativeFeaturesAvailable = false),
        )
        h.controller.start()
        advanceUntilIdle()
        h.web.calls.clear()
        h.controller.onOpenSettings()
        h.controller.onSignOut()
        advanceUntilIdle()

        assertEquals(0, h.authRepository.signOutCalls)
        assertTrue(h.web.calls.contains("clearWebData"))
        assertTrue(h.web.calls.contains("destroyWeb"))
        assertEquals(
            listOf("ensure:https://legacy.example.com", "home"),
            h.web.calls.dropWhile { it != "destroyWeb" }.drop(1),
        )
        assertEquals(Screen.CHAT, h.controller.state.value.screen)
        assertTrue(h.controller.state.value.webOnly)
    }

    @Test
    fun publicPlainHttpIsRejectedBeforeAnyNetworkProbe() = runTest {
        val h = Harness(this)
        h.controller.start()
        advanceUntilIdle()
        h.api.checkedUrls.clear()

        h.controller.onSetupUrlChange("http://example.com")
        h.controller.onSetupCheck()
        advanceUntilIdle()

        assertTrue("Public HTTP must not reach api.checkServer", h.api.checkedUrls.isEmpty())
        val setup = h.controller.state.value.setup
        assertFalse(setup.checking)
        assertFalse(setup.canContinue)
        assertTrue(setup.error.orEmpty().startsWith("Plain HTTP is only allowed"))
    }

    @Test
    fun browserSignInIsCancelledWhenAppCannotLaunchUi() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.allowUiLaunch = false
        h.controller.start()
        advanceUntilIdle()
        val browser = FakeBrowserSignIn()
        h.authRepository.browserResult = Result.success(browser)

        h.controller.onBrowserSignIn()
        advanceUntilIdle()

        assertTrue(h.openedUrls.isEmpty())
        assertEquals(1, browser.cancelCalls)
        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)
        val signIn = h.controller.state.value.signIn
        assertFalse(signIn.busy)
        assertFalse(signIn.browserSignInActive)
        assertTrue(signIn.error != null)
    }

    @Test
    fun notificationPermissionDenialDisablesNotificationsAndClearsPending() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()
        h.tracker.track("chat-1", "Title")
        h.notificationsAllowed = false

        h.controller.onNotificationPermissionResult(false)
        advanceUntilIdle()

        assertEquals(1, h.tracker.cleared)
        assertTrue(h.clearAllNotifications >= 1)
        assertFalse(h.controller.state.value.settings.notificationsEnabled)
        assertFalse(h.settingsStore.state.value.notificationsEnabled)
        assertFalse(h.controller.state.value.settings.notificationPermissionGranted)
    }

    @Test
    fun compatibilityLossWhilePendingClearsPendingAndNotifications() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.tracker.track("chat-1", "Title")
        h.api.checkResult = ServerCheckResult.UnsupportedVersion("https://chat.example.com", "0.15.0")
        h.controller.onOpenSettings()
        advanceUntilIdle()

        assertFalse(h.settingsStore.state.value.nativeFeaturesAvailable)
        assertTrue(h.tracker.cleared >= 1)
        assertTrue(h.tracker.pending.value.isEmpty())
        assertTrue(h.clearAllNotifications >= 1)
    }

    @Test
    fun signOutCancellationStillClearsLocalState() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        val gate = CompletableDeferred<Unit>()
        h.authRepository.signOutGate = gate
        h.controller.onSignOut()
        runCurrent()
        // Cancel the controller scope (as when the Activity is destroyed) while sign-out waits.
        h.close()
        advanceUntilIdle()

        assertTrue(h.web.calls.contains("clearWebData"))
        assertTrue(h.web.calls.contains("destroyWeb"))
        assertEquals(1, h.tracker.cleared)
        assertTrue(h.clearAllNotifications >= 1)
        assertTrue(h.settingsStore.clearExceptServerCalls >= 1)
    }

    @Test
    fun publicHttpServerIsRejectedWithoutWarning() = runTest {
        val h = Harness(this)
        h.controller.start()
        advanceUntilIdle()
        h.controller.onSetupUrlChange("http://chat.example.com")
        h.api.checkResult = ServerCheckResult.Compatible("http://chat.example.com", "0.14.3")
        h.controller.onSetupCheck()
        advanceUntilIdle()

        val setup = h.controller.state.value.setup
        assertEquals(
            "Plain HTTP is only allowed for a server on your local network. Use HTTPS or a local address.",
            setup.error,
        )
        assertFalse(setup.canContinue)
        assertNull(setup.httpWarning)
        assertNull(setup.version)

        h.controller.onSetupContinue()
        advanceUntilIdle()
        assertNull(h.settingsStore.state.value.serverUrl)
        assertEquals(Screen.SETUP, h.controller.state.value.screen)
    }

    @Test
    fun localNetworkHttpServersWarnAndCanBeConfirmed() = runTest {
        val h = Harness(this)
        h.controller.start()
        advanceUntilIdle()

        for (url in listOf(
            "http://10.0.0.5:3000",
            "http://192.168.1.5:3000",
            "http://localhost:3000",
        )) {
            h.controller.onSetupUrlChange(url)
            h.api.checkResult = ServerCheckResult.Compatible(url, "0.14.2")
            h.controller.onSetupCheck()
            advanceUntilIdle()

            var setup = h.controller.state.value.setup
            assertTrue("Expected warning for $url", setup.httpWarning != null)
            assertFalse(setup.canContinue)

            h.controller.onConfirmHttpWarning()
            setup = h.controller.state.value.setup
            assertNull(setup.httpWarning)
            assertTrue(setup.canContinue)
            assertEquals("0.14.2", setup.version)
        }
    }

    @Test
    fun settingsShowsPersistedUnsupportedCapabilityBeforeAsyncCheck() = runTest {
        val h = Harness(
            this,
            AppSettings(serverUrl = "https://old.example.com", nativeFeaturesAvailable = false),
        )
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()

        val pending = CompletableDeferred<ServerCheckResult>()
        h.api.deferredChecks += pending
        h.controller.onOpenSettings()
        runCurrent()

        var settings = h.controller.state.value.settings
        assertFalse(settings.nativeFeaturesAvailable)
        assertTrue(settings.nativeFeaturesMessage!!.isNotBlank())

        pending.complete(ServerCheckResult.Compatible("https://old.example.com", "0.14.3"))
        advanceUntilIdle()

        settings = h.controller.state.value.settings
        assertTrue(settings.nativeFeaturesAvailable)
        assertNull(settings.nativeFeaturesMessage)
        assertTrue(h.settingsStore.state.value.nativeFeaturesAvailable)
    }

    @Test
    fun settingsUnsupportedCheckPersistsCapabilityAcrossReopen() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://old.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()

        h.api.checkResult = ServerCheckResult.UnsupportedVersion("https://old.example.com", "0.13.0")
        h.controller.onOpenSettings()
        advanceUntilIdle()
        assertFalse(h.controller.state.value.settings.nativeFeaturesAvailable)
        assertTrue(h.controller.state.value.settings.nativeFeaturesMessage!!.contains("0.13.0"))
        assertFalse(h.settingsStore.state.value.nativeFeaturesAvailable)

        h.controller.onSettingsBack()
        h.api.checkResult = ServerCheckResult.Unreachable("down")
        h.controller.onOpenSettings()
        advanceUntilIdle()

        val settings = h.controller.state.value.settings
        assertFalse(settings.nativeFeaturesAvailable)
        assertTrue(settings.nativeFeaturesMessage!!.isNotBlank())
    }

    @Test
    fun pendingChatWithNotificationsDisabledDoesNotRequestPermission() = runTest {
        val h = Harness(
            this,
            AppSettings(serverUrl = "https://chat.example.com", notificationsEnabled = false),
        )
        h.authRepository.isSignedIn.value = true
        h.notificationsAllowed = false
        h.controller.start()
        advanceUntilIdle()

        h.tracker.pending.value = listOf(com.openwebui.android.notify.PendingChat("c1", "", 0))
        advanceUntilIdle()
        assertEquals(0, h.permissionRequests)
    }

    @Test
    fun pendingChatWithUnsupportedServerDoesNotRequestPermission() = runTest {
        val h = Harness(
            this,
            AppSettings(
                serverUrl = "https://chat.example.com",
                notificationsEnabled = true,
                nativeFeaturesAvailable = false,
            ),
        )
        h.authRepository.isSignedIn.value = true
        h.notificationsAllowed = false
        h.controller.start()
        advanceUntilIdle()

        h.tracker.pending.value = listOf(com.openwebui.android.notify.PendingChat("c1", "", 0))
        advanceUntilIdle()
        assertEquals(0, h.permissionRequests)
    }

    @Test
    fun turningNotificationsOffClearsPendingAndNotifications() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.notificationsAllowed = false
        h.controller.start()
        advanceUntilIdle()

        h.tracker.pending.value = listOf(com.openwebui.android.notify.PendingChat("c1", "", 0))
        advanceUntilIdle()
        assertEquals(1, h.permissionRequests)

        h.permissionRequests = 0
        h.tracker.cleared = 0
        h.clearAllNotifications = 0
        h.controller.onNotificationsChange(false)
        advanceUntilIdle()

        assertFalse(h.settingsStore.state.value.notificationsEnabled)
        assertEquals(0, h.permissionRequests)
        assertEquals(1, h.tracker.cleared)
        assertEquals(1, h.clearAllNotifications)
        assertTrue(h.tracker.pending.value.isEmpty())
    }

    @Test
    fun enablingNotificationsRequestsPermissionOnlyWhenCapabilityAvailable() = runTest {
        val h = Harness(
            this,
            AppSettings(
                serverUrl = "https://chat.example.com",
                notificationsEnabled = false,
                nativeFeaturesAvailable = false,
            ),
        )
        h.authRepository.isSignedIn.value = true
        h.notificationsAllowed = false
        h.controller.start()
        advanceUntilIdle()

        h.controller.onRequestNotificationPermission()
        h.controller.onNotificationsChange(true)
        advanceUntilIdle()

        assertEquals(0, h.permissionRequests)
        assertTrue(h.settingsStore.state.value.notificationsEnabled)

        h.controller.onRequestNotificationPermission()
        assertEquals(0, h.permissionRequests)
    }

    @Test
    fun refreshNotificationPermissionStateUpdatesSettings() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.notificationsAllowed = false
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()
        assertFalse(h.controller.state.value.settings.notificationPermissionGranted)

        h.notificationsAllowed = true
        h.controller.refreshNotificationPermissionState()
        assertTrue(h.controller.state.value.settings.notificationPermissionGranted)

        h.notificationsAllowed = false
        h.controller.refreshNotificationPermissionState()
        assertFalse(h.controller.state.value.settings.notificationPermissionGranted)
    }

    @Test
    fun signInBackWithBusyBrowserCancelsAndResets() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.controller.start()
        advanceUntilIdle()
        val browser = FakeBrowserSignIn()
        h.authRepository.browserResult = Result.success(browser)

        h.controller.onBrowserSignIn()
        advanceUntilIdle()
        assertTrue(h.controller.state.value.signIn.busy)
        assertTrue(h.controller.state.value.signIn.browserSignInActive)

        h.controller.onSignInBack()
        advanceUntilIdle()

        assertEquals(1, browser.cancelCalls)
        val state = h.controller.state.value
        assertEquals(Screen.SIGN_IN, state.screen)
        assertFalse(state.signIn.busy)
        assertFalse(state.signIn.browserSignInActive)
        assertNull(state.signIn.error)
    }

    @Test
    fun signInBackWithoutBusyGoesToChangeServerSetup() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.controller.start()
        advanceUntilIdle()
        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)

        h.controller.onSignInBack()

        val state = h.controller.state.value
        assertEquals(Screen.SETUP, state.screen)
        assertFalse(state.setup.isFirstRun)
        assertEquals("https://chat.example.com", state.setup.url)

        assertTrue(h.controller.onBackPressedFromScreens())
        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)
    }

    @Test
    fun signInBackDuringMfaGoesToChangeServerSetup() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.controller.start()
        advanceUntilIdle()
        h.authRepository.signInOutcomes += SignInOutcome.MfaRequired("challenge", 300)
        h.controller.onEmailChange("a@b.c")
        h.controller.onPasswordChange("secret")
        h.controller.onSignInSubmit()
        advanceUntilIdle()
        assertTrue(h.controller.state.value.signIn.mfaRequired)
        assertFalse(h.controller.state.value.signIn.busy)

        h.controller.onSignInBack()

        val state = h.controller.state.value
        assertEquals(Screen.SETUP, state.screen)
        assertFalse(state.setup.isFirstRun)
    }

    @Test
    fun browserSignInFailureIsShown() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.controller.start()
        advanceUntilIdle()
        val browser = FakeBrowserSignIn(outcome = SignInOutcome.Failed("Browser flow denied"))
        h.authRepository.browserResult = Result.success(browser)

        h.controller.onBrowserSignIn()
        advanceUntilIdle()
        browser.complete()
        advanceUntilIdle()

        val state = h.controller.state.value
        assertEquals(Screen.SIGN_IN, state.screen)
        assertFalse(state.signIn.busy)
        assertFalse(state.signIn.browserSignInActive)
        assertEquals("Browser flow denied", state.signIn.error)
    }

    @Test
    fun webSignedOutRunsSignOutCleanupOnce() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.web.calls.clear()
        h.tracker.cleared = 0
        h.clearAllNotifications = 0

        val gate = CompletableDeferred<Unit>()
        h.authRepository.signOutGate = gate
        h.controller.onWebSignedOut()
        runCurrent()
        h.controller.onWebSignedOut()
        runCurrent()
        assertEquals(1, h.authRepository.signOutCalls)

        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, h.authRepository.signOutCalls)
        assertEquals(1, h.tracker.cleared)
        assertEquals(1, h.clearAllNotifications)
        assertTrue(h.web.calls.contains("clearWebData"))
        assertTrue(h.web.calls.contains("destroyWeb"))
        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)
    }

    @Test
    fun backDuringSignOutStaysInSettings() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()

        val gate = CompletableDeferred<Unit>()
        h.authRepository.signOutGate = gate
        h.controller.onSignOut()
        runCurrent()
        assertTrue(h.controller.state.value.settings.busy)

        assertTrue(h.controller.onBackPressedFromScreens())
        h.controller.onSettingsBack()
        assertEquals(Screen.SETTINGS, h.controller.state.value.screen)

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)
    }

    @Test
    fun signOutPreservesNativeCapability() = runTest {
        val h = Harness(
            this,
            AppSettings(serverUrl = "https://chat.example.com", nativeFeaturesAvailable = false),
        )
        h.authRepository.isSignedIn.value = true
        h.api.checkResult = ServerCheckResult.Unreachable("offline")
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()
        assertFalse(h.controller.state.value.settings.nativeFeaturesAvailable)

        h.controller.onSignOut()
        advanceUntilIdle()
        assertFalse(h.settingsStore.state.value.nativeFeaturesAvailable)

        h.controller.onEmailChange("a@b.c")
        h.controller.onPasswordChange("secret")
        h.controller.onSignInSubmit()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()
        assertFalse(h.controller.state.value.settings.nativeFeaturesAvailable)
        assertTrue(h.controller.state.value.settings.nativeFeaturesMessage!!.isNotBlank())
    }

    @Test
    fun sameUrlChangeServerKeepsSessionAndReturnsToChat() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()
        h.web.calls.clear()
        h.tracker.cleared = 0
        h.clearAllNotifications = 0

        h.controller.onChangeServer()
        h.api.checkResult = ServerCheckResult.Compatible("https://chat.example.com", "0.14.3")
        h.controller.onSetupCheck()
        advanceUntilIdle()
        h.controller.onSetupContinue()
        advanceUntilIdle()

        assertEquals(0, h.authRepository.signOutCalls)
        assertEquals(0, h.tracker.cleared)
        assertEquals(0, h.clearAllNotifications)
        assertFalse(h.web.calls.contains("clearWebData"))
        assertEquals(Screen.CHAT, h.controller.state.value.screen)
        assertEquals("https://chat.example.com", h.settingsStore.state.value.serverUrl)
    }

    @Test
    fun startRestoresSavedWebUrlWhenSignedIn() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start(restoreWebUrl = "https://chat.example.com/c/chat-9")
        advanceUntilIdle()

        assertEquals(Screen.CHAT, h.controller.state.value.screen)
        assertEquals(
            listOf("ensure:https://chat.example.com", "web:https://chat.example.com/c/chat-9"),
            h.web.calls,
        )
    }

    @Test
    fun sessionLossOnUnsupportedServerFallsBackToWebOnlyChat() = runTest {
        val h = Harness(
            this,
            AppSettings(serverUrl = "https://legacy.example.com", nativeFeaturesAvailable = false),
        )
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        assertEquals(Screen.CHAT, h.controller.state.value.screen)
        assertTrue(h.controller.state.value.webOnly)
        assertEquals("home", h.web.calls.last())

        h.authRepository.isSignedIn.value = false
        advanceUntilIdle()

        assertEquals(Screen.CHAT, h.controller.state.value.screen)
        assertTrue(h.controller.state.value.webOnly)
        assertEquals("home", h.web.calls.last())
    }
    @Test
    fun staleCompatibilityCheckCannotOverrideNewerCompatibleResult() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        val first = CompletableDeferred<ServerCheckResult>()
        val second = CompletableDeferred<ServerCheckResult>()
        h.api.deferredChecks += first
        h.api.deferredChecks += second

        h.controller.onOpenSettings()
        runCurrent()
        h.controller.onSettingsBack()
        h.controller.onOpenSettings()
        runCurrent()

        second.complete(ServerCheckResult.Compatible("https://chat.example.com", "0.14.3"))
        advanceUntilIdle()
        first.complete(ServerCheckResult.UnsupportedVersion("https://chat.example.com", "0.15.0"))
        advanceUntilIdle()

        assertTrue(h.controller.state.value.settings.nativeFeaturesAvailable)
        assertTrue(h.settingsStore.state.value.nativeFeaturesAvailable)
        assertEquals(0, h.tracker.cleared)
        assertEquals(0, h.clearAllNotifications)
    }

    @Test
    fun sameServerUnsupportedContinueClearsPendingAndEntersWebOnly() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()
        h.tracker.track("chat-1", "Pending")
        h.controller.onChangeServer()
        h.api.checkResult = ServerCheckResult.UnsupportedVersion("https://chat.example.com", "0.15.0")
        h.controller.onSetupCheck()
        advanceUntilIdle()
        h.controller.onSetupContinue()
        advanceUntilIdle()

        assertEquals(Screen.CHAT, h.controller.state.value.screen)
        assertTrue(h.controller.state.value.webOnly)
        assertFalse(h.settingsStore.state.value.nativeFeaturesAvailable)
        assertEquals(1, h.tracker.cleared)
        assertEquals(1, h.clearAllNotifications)
        assertEquals("home", h.web.calls.last())
    }

    @Test
    fun promptChangesAreDebouncedBeforePersistence() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()

        h.controller.onExplainPromptChange("a")
        h.controller.onExplainPromptChange("ab")
        h.controller.onTranslateLanguageChange("Dutch")
        advanceTimeBy(299)
        runCurrent()
        assertNull(h.settingsStore.state.value.explainPrompt)
        assertNull(h.settingsStore.state.value.translateLanguage)

        advanceUntilIdle()
        assertEquals("ab", h.settingsStore.state.value.explainPrompt)
        assertEquals("Dutch", h.settingsStore.state.value.translateLanguage)
    }

    @Test
    fun revokingNotificationPermissionInSettingsClearsPendingAndDisablesNotifications() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.notificationsAllowed = true
        h.controller.start()
        advanceUntilIdle()
        h.controller.onOpenSettings()
        advanceUntilIdle()
        assertTrue(h.controller.state.value.settings.notificationPermissionGranted)
        h.tracker.track("chat-1", "Pending")

        h.notificationsAllowed = false
        h.controller.refreshNotificationPermissionState()
        advanceUntilIdle()

        assertFalse(h.controller.state.value.settings.notificationsEnabled)
        assertFalse(h.controller.state.value.settings.notificationPermissionGranted)
        assertFalse(h.settingsStore.state.value.notificationsEnabled)
        assertEquals(1, h.tracker.cleared)
        assertEquals(1, h.clearAllNotifications)
    }

    @Test
    fun interruptedSignOutCleanupRunsBeforeShowingNextScreen() = runTest {
        val h = Harness(this, AppSettings(serverUrl = "https://chat.example.com"))
        h.authRepository.isSignedIn.value = true
        h.controller.start(pendingSessionCleanup = true)
        advanceUntilIdle()

        assertEquals(Screen.SIGN_IN, h.controller.state.value.screen)
        assertNull(h.settingsStore.state.value.explainPrompt)
        assertTrue(h.web.calls.contains("clearWebData"))
        assertTrue(h.web.calls.contains("destroyWeb"))
        assertFalse(h.cleanupPending)
    }

}
