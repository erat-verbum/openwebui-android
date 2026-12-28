package com.openwebui.android.app

import com.openwebui.android.auth.AuthRepository
import com.openwebui.android.auth.BrowserSignIn
import com.openwebui.android.auth.SignInOutcome
import com.openwebui.android.data.AppSettings
import com.openwebui.android.data.SettingsStore
import com.openwebui.android.net.OpenWebUiApi
import com.openwebui.android.net.ServerCheckResult
import com.openwebui.android.net.ServerUrl
import com.openwebui.android.notify.PendingChat
import com.openwebui.android.notify.PendingChatTracker
import com.openwebui.android.share.PromptTemplates
import com.openwebui.android.ui.SettingsUiState
import com.openwebui.android.ui.SetupUiState
import com.openwebui.android.ui.SignInUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val NON_LOCAL_HTTP_ERROR =
    "Plain HTTP is only allowed for a server on your local network. Use HTTPS or a local address."

private const val SHARE_PROMPT_DEBOUNCE_MILLIS = 300L

private const val NATIVE_FEATURES_DISABLED_MESSAGE =
    "Chat still works, but reply notifications and sharing are disabled because this server " +
        "does not support the features they need."

private fun unsupportedVersionMessage(version: String): String =
    "This server runs Open WebUI $version. Chat still works, but reply notifications and " +
        "sharing are disabled on this version."

enum class Screen { LOADING, SETUP, SIGN_IN, CHAT, SETTINGS }

data class AppUiState(
    val screen: Screen = Screen.LOADING,
    val setup: SetupUiState = SetupUiState(),
    val signIn: SignInUiState = SignInUiState(),
    val settings: SettingsUiState = SettingsUiState(),
    val serverUrl: String = "",
    /** True when an unsupported server is used through Open WebUI's own browser login. */
    val webOnly: Boolean = false,
)

/** Platform operations the controller needs from the activity/WebView layer. */
interface WebActions {
    fun ensureController(serverUrl: String)
    fun loadHome()
    fun loadChat(chatId: String)
    fun openNewChatAndPrefill(text: String)
    fun openWebUrl(url: String) {}
    fun updateBoldText(enabled: Boolean) {}
    suspend fun clearWebData()
    fun destroyWebView()
}

/**
 * Owns screen navigation and the setup/sign-in/settings flows (R1, R2, R3, R17). Kept free of
 * Android framework types so it can be unit tested with fakes.
 */
class AppController(
    private val settingsStore: SettingsStore,
    private val authRepository: AuthRepository,
    private val api: OpenWebUiApi,
    private val pendingChatTracker: PendingChatTracker,
    private val webActions: WebActions,
    private val openUrl: (String) -> Unit,
    private val requestNotificationPermission: () -> Unit,
    private val notificationsAllowed: () -> Boolean,
    private val clearReplyNotification: (String) -> Unit,
    private val clearAllNotifications: () -> Unit,
    private val appVersion: String,
    private val scope: CoroutineScope,
    private val canLaunchUi: () -> Boolean = { true },
    private val onSessionCleanupPendingChange: (Boolean) -> Unit = {},
) {
    private val _state = MutableStateFlow(AppUiState())
    val state: StateFlow<AppUiState> = _state.asStateFlow()

    val boldTextEnabled: Boolean get() = currentSettings.boldText

    private var started = false
    private var signingOut = false
    private var mfaChallengeToken: String? = null
    private var pendingChatId: String? = null
    private var pendingPrefill: String? = null
    private var pendingOpenSettings = false
    private var pendingWebUrl: String? = null
    private var checkedServer: CheckedServer? = null
    private var notificationPermissionRequested = false
    private var currentSettings = AppSettings()
    private var setupCheckGeneration = 0L
    private var setupGeneration = 0L
    private var compatibilityCheckGeneration = 0L
    private var promptPersistJob: Job? = null
    private var activeBrowserSignIn: BrowserSignIn? = null
    private var browserSignInGeneration = 0L

    private data class CheckedServer(val url: String, val version: String, val supported: Boolean)

    fun start(
        openChatId: String? = null,
        prefillText: String? = null,
        openSettings: Boolean = false,
        restoreWebUrl: String? = null,
        pendingSessionCleanup: Boolean = false,
    ) {
        if (started) return
        started = true
        pendingChatId = openChatId
        pendingPrefill = prefillText
        pendingOpenSettings = openSettings
        pendingWebUrl = restoreWebUrl

        scope.launch {
            authRepository.isSignedIn.collect { signedIn ->
                if (started && !signedIn && !signingOut && !_state.value.webOnly &&
                    (_state.value.screen == Screen.CHAT || _state.value.screen == Screen.SETTINGS)
                ) {
                    sessionLost()
                }
            }
        }
        scope.launch {
            if (pendingSessionCleanup) {
                try {
                    withContext(NonCancellable) {
                        clearLocalSessionState()
                    }
                } finally {
                    onSessionCleanupPendingChange(false)
                }
            }
            var loaded = settingsStore.current()
            currentSettings = loaded
            val signedIn = authRepository.awaitLoaded()
            when (initialDestination(loaded, signedIn)) {
                AppDestination.SETUP -> showSetup(isFirstRun = true, url = "")
                AppDestination.SIGN_IN -> showSignIn(loaded.serverUrl.orEmpty())
                AppDestination.CHAT -> if (!loaded.nativeFeaturesAvailable) {
                    enterWebOnly(loaded.serverUrl.orEmpty())
                } else {
                    applyDestinationAfterAuth()
                }
            }
            // Start observing after settings are loaded so permission decisions see stored flags.
            pendingChatTracker.pending.collect { pending ->
                requestPendingNotificationPermission(pending)
            }
        }
    }

    private fun requestPendingNotificationPermission(pending: List<PendingChat>) {
        if (pending.isEmpty()) return
        if (!currentSettings.notificationsEnabled || !currentSettings.nativeFeaturesAvailable) return
        if (notificationsAllowed() || notificationPermissionRequested) return
        notificationPermissionRequested = true
        requestNotificationPermission()
    }

    fun handleIntent(openChatId: String? = null, prefillText: String? = null, openSettings: Boolean = false) {
        val screen = _state.value.screen
        when (screen) {
            Screen.CHAT, Screen.SETTINGS -> {
                if (screen == Screen.SETTINGS && (openChatId != null || prefillText != null)) {
                    _state.update { it.copy(screen = Screen.CHAT) }
                }
                when {
                    openChatId != null -> openChatInternal(openChatId)
                    prefillText != null -> {
                        webActions.ensureController(_state.value.serverUrl)
                        webActions.openNewChatAndPrefill(prefillText)
                    }
                    openSettings -> onOpenSettings()
                }
            }
            else -> {
                if (openChatId != null) pendingChatId = openChatId
                if (prefillText != null) pendingPrefill = prefillText
                if (openSettings) pendingOpenSettings = true
            }
        }
    }

    // ---- Setup ----

    fun onSetupUrlChange(url: String) {
        if (_state.value.setup.saving) return
        checkedServer = null
        setupCheckGeneration++
        setupGeneration++
        _state.update {
            it.copy(
                setup = it.setup.copy(
                    url = url,
                    error = null,
                    version = null,
                    httpWarning = null,
                    canContinue = false,
                    checking = false,
                    versionSupported = true,
                ),
            )
        }
    }

    fun onSetupCheck() {
        val setup = _state.value.setup
        if (setup.checking || setup.url.isBlank() || setup.saving) return
        val generation = ++setupCheckGeneration
        checkedServer = null
        _state.update {
            it.copy(
                setup = it.setup.copy(
                    checking = true,
                    error = null,
                    version = null,
                    httpWarning = null,
                    canContinue = false,
                ),
            )
        }
        val rawUrl = setup.url.trim()
        // N1/D2: reject public plain-HTTP addresses before making any cleartext request.
        val normalized = ServerUrl.normalize(rawUrl)
        if (normalized != null &&
            normalized.startsWith("http://", ignoreCase = true) &&
            !ServerUrl.isLocalNetworkHttp(normalized)
        ) {
            checkedServer = null
            _state.update {
                it.copy(
                    setup = it.setup.copy(
                        checking = false,
                        error = NON_LOCAL_HTTP_ERROR,
                        version = null,
                        versionSupported = true,
                        httpWarning = null,
                        canContinue = false,
                    ),
                )
            }
            return
        }
        scope.launch {
            val result = try {
                api.checkServer(rawUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ServerCheckResult.Unreachable(e.message ?: "Couldn't reach the server.")
            }
            if (generation != setupCheckGeneration ||
                _state.value.screen != Screen.SETUP ||
                _state.value.setup.saving ||
                _state.value.setup.url.trim() != rawUrl
            ) {
                return@launch
            }
            when (result) {
                is ServerCheckResult.Unreachable -> _state.update {
                    it.copy(
                        setup = it.setup.copy(
                            checking = false,
                            error = result.message,
                            canContinue = false,
                        ),
                    )
                }
                is ServerCheckResult.Compatible ->
                    onServerChecked(result.baseUrl, result.version, supported = true)
                is ServerCheckResult.UnsupportedVersion ->
                    onServerChecked(result.baseUrl, result.version, supported = false)
            }
        }
    }

    private fun onServerChecked(baseUrl: String, version: String, supported: Boolean) {
        val url = ServerUrl.normalize(baseUrl) ?: baseUrl
        if (url.startsWith("http://", ignoreCase = true)) {
            if (!ServerUrl.isLocalNetworkHttp(url)) {
                checkedServer = null
                _state.update {
                    it.copy(
                        setup = it.setup.copy(
                            checking = false,
                            url = url,
                            version = null,
                            versionSupported = true,
                            httpWarning = null,
                            canContinue = false,
                            error = NON_LOCAL_HTTP_ERROR,
                        ),
                    )
                }
                return
            }
            checkedServer = CheckedServer(url, version, supported)
            _state.update {
                it.copy(
                    setup = it.setup.copy(
                        checking = false,
                        url = url,
                        version = null,
                        httpWarning = "This server uses an unencrypted HTTP connection.",
                        canContinue = false,
                        error = null,
                    ),
                )
            }
        } else {
            applyCheckedServer(url, version, supported)
        }
    }

    private fun applyCheckedServer(url: String, version: String, supported: Boolean) {
        checkedServer = null
        _state.update {
            it.copy(
                setup = it.setup.copy(
                    checking = false,
                    url = url,
                    version = version,
                    versionSupported = supported,
                    canContinue = true,
                    httpWarning = null,
                    error = null,
                ),
            )
        }
    }

    fun onConfirmHttpWarning() {
        val checked = checkedServer ?: return
        applyCheckedServer(checked.url, checked.version, checked.supported)
    }

    fun onCancelHttpWarning() {
        checkedServer = null
        _state.update {
            it.copy(setup = it.setup.copy(httpWarning = null, canContinue = false))
        }
    }

    fun onSetupContinue() {
        val setup = _state.value.setup
        if (!setup.canContinue || setup.checking || setup.saving) return
        val url = ServerUrl.normalize(setup.url) ?: return
        val supported = setup.versionSupported
        val isFirstRun = setup.isFirstRun
        val requestGeneration = setupGeneration
        _state.update { it.copy(setup = it.setup.copy(saving = true, error = null)) }
        scope.launch {
            try {
                val oldUrl = currentSettings.serverUrl
                val changingServer = !isFirstRun && !oldUrl.isNullOrBlank() && oldUrl != url
                if (changingServer) {
                    // R3: changing the server signs out and clears local data except the new address.
                    revokeAndClearLocalState()
                }
                if (_state.value.screen != Screen.SETUP ||
                    setupGeneration != requestGeneration ||
                    !_state.value.setup.saving ||
                    ServerUrl.normalize(_state.value.setup.url) != url
                ) {
                    return@launch
                }
                settingsStore.setServerUrl(url)
                settingsStore.setNativeFeaturesAvailable(supported)
                currentSettings = currentSettings.copy(
                    serverUrl = url,
                    notificationsEnabled = if (changingServer) true else currentSettings.notificationsEnabled,
                    nativeFeaturesAvailable = supported,
                )
                _state.update { it.copy(setup = it.setup.copy(saving = false, checking = false)) }
                if (!isFirstRun && oldUrl == url && authRepository.isSignedIn.value) {
                    if (supported) {
                        applyDestinationAfterAuth()
                    } else {
                        clearPendingForUnsupportedServer()
                        enterWebOnly(url)
                    }
                } else if (!supported) {
                    // D2: unsupported version still chats through Open WebUI's own web UI.
                    enterWebOnly(url)
                } else {
                    showSignIn(url)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (_state.value.screen == Screen.SETUP && setupGeneration == requestGeneration) {
                    _state.update {
                        it.copy(
                            setup = it.setup.copy(
                                saving = false,
                                error = "Couldn't save the server. Please try again.",
                            ),
                        )
                    }
                }
            } finally {
                if (_state.value.screen == Screen.SETUP &&
                    setupGeneration == requestGeneration &&
                    _state.value.setup.saving
                ) {
                    _state.update { it.copy(setup = it.setup.copy(saving = false)) }
                }
            }
        }
    }

    fun onSetupBack() {
        val setup = _state.value.setup
        if (_state.value.screen != Screen.SETUP || setup.isFirstRun || setup.saving) return
        setupCheckGeneration++
        setupGeneration++
        checkedServer = null
        if (authRepository.isSignedIn.value || _state.value.webOnly) {
            showSettings()
        } else {
            showSignIn(currentSettings.serverUrl.orEmpty())
        }
    }

    // ---- Sign in ----

    private fun showSetup(isFirstRun: Boolean, url: String) {
        checkedServer = null
        pendingWebUrl = null
        setupCheckGeneration++
        setupGeneration++
        _state.update {
            it.copy(
                screen = Screen.SETUP,
                setup = SetupUiState(url = url, isFirstRun = isFirstRun),
            )
        }
    }

    private fun showSignIn(serverUrl: String) {
        mfaChallengeToken = null
        pendingWebUrl = null
        _state.update {
            it.copy(
                screen = Screen.SIGN_IN,
                serverUrl = serverUrl,
                webOnly = false,
                signIn = SignInUiState(serverLabel = serverUrl.ifBlank { null }),
            )
        }
    }

    private data class PendingDestination(
        val chatId: String?,
        val prefill: String?,
        val openSettings: Boolean,
        val restoreUrl: String?,
    )

    private fun takePendingDestination(): PendingDestination {
        val destination = PendingDestination(
            chatId = pendingChatId,
            prefill = pendingPrefill,
            openSettings = pendingOpenSettings,
            restoreUrl = pendingWebUrl,
        )
        pendingChatId = null
        pendingPrefill = null
        pendingOpenSettings = false
        pendingWebUrl = null
        return destination
    }

    private fun applyPendingDestination(serverUrl: String, destination: PendingDestination) {
        if (serverUrl.isBlank()) return
        when {
            destination.chatId != null -> openChatInternal(destination.chatId)
            destination.prefill != null -> {
                webActions.ensureController(serverUrl)
                webActions.openNewChatAndPrefill(destination.prefill)
            }
            destination.openSettings -> {
                webActions.ensureController(serverUrl)
                webActions.loadHome()
                showSettings()
            }
            destination.restoreUrl != null -> {
                webActions.ensureController(serverUrl)
                webActions.openWebUrl(destination.restoreUrl)
            }
            else -> {
                webActions.ensureController(serverUrl)
                webActions.loadHome()
            }
        }
    }

    /** Enters web-only chat through Open WebUI's browser login for an unsupported server (D2). */
    private fun enterWebOnly(serverUrl: String) {
        val url = serverUrl.ifBlank { currentSettings.serverUrl.orEmpty() }
        val destination = takePendingDestination()
        _state.update { it.copy(screen = Screen.CHAT, serverUrl = url, webOnly = true) }
        applyPendingDestination(url, destination)
    }

    private suspend fun revokeAndClearLocalState(skipRemote: Boolean = false) {
        onSessionCleanupPendingChange(true)
        try {
            if (!skipRemote) {
                try {
                    authRepository.signOut()
                } catch (e: CancellationException) {
                    withContext(NonCancellable) { clearLocalSessionState() }
                    throw e
                } catch (_: Exception) {
                }
            }
            withContext(NonCancellable) { clearLocalSessionState() }
        } finally {
            onSessionCleanupPendingChange(false)
        }
    }

    private fun clearPendingForUnsupportedServer() {
        pendingChatTracker.clear()
        clearAllNotifications()
        notificationPermissionRequested = false
    }

    private suspend fun clearLocalSessionState() {
        promptPersistJob?.cancel()
        promptPersistJob = null
        authRepository.clearLocalTokens()
        pendingChatTracker.clear()
        webActions.clearWebData()
        webActions.destroyWebView()
        clearAllNotifications()
        settingsStore.clearExceptServer()
        currentSettings = currentSettings.copy(
            notificationsEnabled = true,
            explainPrompt = null,
            summarizePrompt = null,
            translateLanguage = null,
            boldText = false,
        )
        notificationPermissionRequested = false
        pendingWebUrl = null
    }

    private suspend fun sessionLost() {
        pendingChatTracker.clear()
        webActions.clearWebData()
        webActions.destroyWebView()
        clearAllNotifications()
        if (!currentSettings.nativeFeaturesAvailable) {
            pendingWebUrl = null
            enterWebOnly(currentSettings.serverUrl.orEmpty())
        } else {
            showSignIn(currentSettings.serverUrl.orEmpty())
        }
    }

    fun onEmailChange(email: String) {
        _state.update { it.copy(signIn = it.signIn.copy(email = email, error = null)) }
    }

    fun onPasswordChange(password: String) {
        _state.update { it.copy(signIn = it.signIn.copy(password = password, error = null)) }
    }

    fun onSignInSubmit() {
        val form = _state.value.signIn
        if (form.busy || form.email.isBlank() || form.password.isEmpty()) return
        _state.update { it.copy(signIn = it.signIn.copy(busy = true, error = null)) }
        scope.launch {
            val outcome = try {
                authRepository.signIn(form.email.trim(), form.password)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SignInOutcome.Failed(e.message ?: "Sign in failed.")
            }
            handleSignInOutcome(outcome)
        }
    }

    fun onMfaCodeChange(code: String) {
        _state.update { it.copy(signIn = it.signIn.copy(mfaCode = code, error = null)) }
    }

    fun onSignInMfaSubmit() {
        val form = _state.value.signIn
        val token = mfaChallengeToken ?: return
        val code = form.mfaCode.trim()
        if (form.busy || code.isEmpty() || (!form.mfaRecovery && code.length < 6)) return
        _state.update { it.copy(signIn = it.signIn.copy(busy = true, error = null)) }
        scope.launch {
            val outcome = try {
                authRepository.verifyMfa(token, code, form.mfaRecovery)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SignInOutcome.Failed(e.message ?: "Verification failed.")
            }
            handleSignInOutcome(outcome)
        }
    }

    fun onSignInToggleRecovery() {
        _state.update {
            it.copy(
                signIn = it.signIn.copy(
                    mfaRecovery = !it.signIn.mfaRecovery,
                    mfaCode = "",
                    error = null,
                ),
            )
        }
    }

    fun onSignInCancelMfa() {
        mfaChallengeToken = null
        _state.update {
            it.copy(
                signIn = it.signIn.copy(
                    mfaRequired = false,
                    mfaCode = "",
                    mfaMessage = null,
                    mfaRecovery = false,
                    error = null,
                    busy = false,
                ),
            )
        }
    }

    fun onBrowserSignIn() {
        if (_state.value.signIn.busy) return
        val generation = ++browserSignInGeneration
        _state.update {
            it.copy(
                signIn = it.signIn.copy(
                    busy = true,
                    error = null,
                    browserSignInActive = false,
                ),
            )
        }
        scope.launch {
            val started = try {
                authRepository.startBrowserSignIn()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            val browser = started.getOrElse { error ->
                if (generation == browserSignInGeneration) {
                    activeBrowserSignIn = null
                    _state.update {
                        it.copy(
                            signIn = it.signIn.copy(
                                busy = false,
                                browserSignInActive = false,
                                error = error.message ?: "Couldn't start browser sign-in.",
                            ),
                        )
                    }
                }
                return@launch
            }
            if (generation != browserSignInGeneration || _state.value.screen != Screen.SIGN_IN) {
                runCatching { browser.cancel() }
                return@launch
            }
            activeBrowserSignIn = browser
            _state.update { it.copy(signIn = it.signIn.copy(browserSignInActive = true)) }
            if (!canLaunchUi()) {
                // Android blocks activity/Custom Tab launches from a backgrounded app; abort the
                // loopback flow instead of waiting for a callback that cannot arrive (D3).
                browserSignInGeneration++
                activeBrowserSignIn = null
                runCatching { browser.cancel() }
                _state.update {
                    it.copy(
                        signIn = it.signIn.copy(
                            busy = false,
                            browserSignInActive = false,
                            error = "Keep the app open while opening browser sign-in.",
                        ),
                    )
                }
                return@launch
            }
            openUrl(browser.authorizationUrl)
            val outcome = try {
                browser.awaitCallback()
            } catch (e: CancellationException) {
                if (generation == browserSignInGeneration) {
                    activeBrowserSignIn = null
                    _state.update {
                        it.copy(signIn = it.signIn.copy(busy = false, browserSignInActive = false))
                    }
                }
                throw e
            } catch (e: Exception) {
                SignInOutcome.Failed(e.message ?: "Browser sign-in was cancelled.")
            }
            if (generation == browserSignInGeneration) {
                activeBrowserSignIn = null
                _state.update { it.copy(signIn = it.signIn.copy(browserSignInActive = false)) }
                handleSignInOutcome(outcome)
            }
        }
    }

    /**
     * Back from sign-in: cancels an in-flight browser sign-in, or returns to change-server setup.
     * Ignored while a non-browser sign-in attempt is running.
     */
    fun onSignInBack() {
        if (_state.value.screen != Screen.SIGN_IN) return
        val signIn = _state.value.signIn
        if (signIn.busy) {
            val browser = activeBrowserSignIn
            if (browser != null) {
                browserSignInGeneration++
                activeBrowserSignIn = null
                runCatching { browser.cancel() }
                _state.update {
                    it.copy(
                        signIn = it.signIn.copy(
                            busy = false,
                            error = null,
                            browserSignInActive = false,
                        ),
                    )
                }
            }
            return
        }
        mfaChallengeToken = null
        activeBrowserSignIn = null
        browserSignInGeneration++
        showSetup(isFirstRun = false, url = currentSettings.serverUrl.orEmpty())
    }

    private fun handleSignInOutcome(outcome: SignInOutcome) {
        when (outcome) {
            SignInOutcome.SignedIn -> {
                mfaChallengeToken = null
                _state.update {
                    it.copy(
                        signIn = SignInUiState(serverLabel = currentSettings.serverUrl.orEmpty().ifBlank { null }),
                    )
                }
                applyDestinationAfterAuth()
            }
            is SignInOutcome.MfaRequired -> {
                mfaChallengeToken = outcome.challengeToken
                _state.update {
                    it.copy(
                        signIn = it.signIn.copy(
                            busy = false,
                            error = null,
                            mfaRequired = true,
                            mfaCode = "",
                            mfaMessage = outcome.message,
                            mfaRecovery = outcome.recovery,
                            browserSignInActive = false,
                        ),
                    )
                }
            }
            is SignInOutcome.PendingApproval -> _state.update {
                it.copy(
                    signIn = it.signIn.copy(
                        busy = false,
                        browserSignInActive = false,
                        error = outcome.message ?: "Your account is waiting for approval.",
                    ),
                )
            }
            is SignInOutcome.Failed -> _state.update {
                it.copy(
                    signIn = it.signIn.copy(
                        busy = false,
                        browserSignInActive = false,
                        error = outcome.message,
                    ),
                )
            }
        }
    }

    private fun applyDestinationAfterAuth() {
        val serverUrl = currentSettings.serverUrl.orEmpty()
        val destination = takePendingDestination()
        _state.update { it.copy(screen = Screen.CHAT, serverUrl = serverUrl, webOnly = false) }
        applyPendingDestination(serverUrl, destination)
    }

    // ---- Chat ----

    private fun openChatInternal(chatId: String) {
        webActions.ensureController(_state.value.serverUrl)
        webActions.loadChat(chatId)
        clearReplyNotification(chatId)
    }

    fun onChatOpened(chatId: String) {
        if (chatId.isNotBlank()) clearReplyNotification(chatId)
    }

    fun onOpenSettings() {
        if (_state.value.screen != Screen.CHAT) return
        showSettings()
    }

    private fun showSettings() {
        val serverUrl = currentSettings.serverUrl.orEmpty()
        val nativeAvailable = currentSettings.nativeFeaturesAvailable
        _state.update {
            it.copy(
                screen = Screen.SETTINGS,
                serverUrl = serverUrl,
                settings = SettingsUiState(
                    serverUrl = serverUrl,
                    notificationsEnabled = currentSettings.notificationsEnabled,
                    appVersion = appVersion,
                    nativeFeaturesAvailable = nativeAvailable,
                    nativeFeaturesMessage = if (nativeAvailable) null else NATIVE_FEATURES_DISABLED_MESSAGE,
                    notificationPermissionGranted = notificationsAllowed(),
                    explainPrompt = PromptTemplates.resolveExplainPrompt(currentSettings.explainPrompt),
                    summarizePrompt = PromptTemplates.resolveSummarizePrompt(currentSettings.summarizePrompt),
                    translateLanguage = PromptTemplates.resolveTranslateLanguage(currentSettings.translateLanguage),
                    boldText = currentSettings.boldText,
                ),
            )
        }
        checkServerCompatibility(serverUrl)
    }

    private fun checkServerCompatibility(serverUrl: String) {
        if (serverUrl.isBlank()) return
        val generation = ++compatibilityCheckGeneration
        scope.launch {
            val result = try {
                api.checkServer(serverUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            if (generation != compatibilityCheckGeneration || currentSettings.serverUrl.orEmpty() != serverUrl) {
                return@launch
            }
            when (result) {
                is ServerCheckResult.UnsupportedVersion -> {
                    currentSettings = currentSettings.copy(nativeFeaturesAvailable = false)
                    settingsStore.setNativeFeaturesAvailable(false)
                    clearPendingForUnsupportedServer()
                    webActions.destroyWebView()
                    _state.update {
                        it.copy(
                            webOnly = true,
                            settings = it.settings.copy(
                                nativeFeaturesAvailable = false,
                                nativeFeaturesMessage = unsupportedVersionMessage(result.version),
                                notificationPermissionGranted = notificationsAllowed(),
                            ),
                        )
                    }
                }
                is ServerCheckResult.Compatible -> {
                    currentSettings = currentSettings.copy(nativeFeaturesAvailable = true)
                    settingsStore.setNativeFeaturesAvailable(true)
                    _state.update {
                        it.copy(
                            settings = it.settings.copy(
                                nativeFeaturesAvailable = true,
                                nativeFeaturesMessage = null,
                                notificationPermissionGranted = notificationsAllowed(),
                            ),
                        )
                    }
                }
                is ServerCheckResult.Unreachable -> Unit
            }
        }
    }

    // ---- Settings ----

    fun onSettingsBack() {
        val state = _state.value
        if (state.screen != Screen.SETTINGS) return
        if (state.settings.busy || signingOut) return
        flushSharePrompts()
        if (state.webOnly) {
            enterWebOnly(state.settings.serverUrl)
        } else {
            _state.update { it.copy(screen = Screen.CHAT) }
        }
    }

    fun onChangeServer() {
        if (_state.value.screen != Screen.SETTINGS) return
        showSetup(isFirstRun = false, url = currentSettings.serverUrl.orEmpty())
    }

    fun onNotificationsChange(enabled: Boolean) {
        _state.update {
            it.copy(
                settings = it.settings.copy(
                    notificationsEnabled = enabled,
                    notificationPermissionGranted = notificationsAllowed(),
                ),
            )
        }
        currentSettings = currentSettings.copy(notificationsEnabled = enabled)
        if (!enabled) {
            pendingChatTracker.clear()
            clearAllNotifications()
        }
        scope.launch { settingsStore.setNotificationsEnabled(enabled) }
        if (enabled && currentSettings.nativeFeaturesAvailable && !notificationsAllowed()) {
            requestNotificationPermission()
        }
    }

    fun onRequestNotificationPermission() {
        if (!currentSettings.notificationsEnabled || !currentSettings.nativeFeaturesAvailable) return
        requestNotificationPermission()
    }

    fun onBoldTextChange(enabled: Boolean) {
        _state.update { it.copy(settings = it.settings.copy(boldText = enabled)) }
        currentSettings = currentSettings.copy(boldText = enabled)
        webActions.updateBoldText(enabled)
        scope.launch { settingsStore.setBoldTextEnabled(enabled) }
    }

    fun onExplainPromptChange(value: String) {
        _state.update { it.copy(settings = it.settings.copy(explainPrompt = value)) }
        val stored = value.trim()
            .takeIf { it.isNotEmpty() && it != PromptTemplates.DEFAULT_EXPLAIN_PROMPT }
        currentSettings = currentSettings.copy(explainPrompt = stored)
        persistSharePrompts()
    }

    fun onSummarizePromptChange(value: String) {
        _state.update { it.copy(settings = it.settings.copy(summarizePrompt = value)) }
        val stored = value.trim()
            .takeIf { it.isNotEmpty() && it != PromptTemplates.DEFAULT_SUMMARIZE_PROMPT }
        currentSettings = currentSettings.copy(summarizePrompt = stored)
        persistSharePrompts()
    }

    fun onTranslateLanguageChange(value: String) {
        _state.update { it.copy(settings = it.settings.copy(translateLanguage = value)) }
        val stored = value.trim().takeIf {
            it.isNotEmpty() && it != PromptTemplates.DEFAULT_TRANSLATE_LANGUAGE
        }
        currentSettings = currentSettings.copy(translateLanguage = stored)
        persistSharePrompts()
    }

    private fun persistSharePrompts() {
        val explain = currentSettings.explainPrompt
        val summarize = currentSettings.summarizePrompt
        val translate = currentSettings.translateLanguage
        promptPersistJob?.cancel()
        promptPersistJob = scope.launch {
            delay(SHARE_PROMPT_DEBOUNCE_MILLIS)
            settingsStore.setSharePrompts(explain, summarize, translate)
        }
    }

    private fun flushSharePrompts() {
        val explain = currentSettings.explainPrompt
        val summarize = currentSettings.summarizePrompt
        val translate = currentSettings.translateLanguage
        promptPersistJob?.cancel()
        promptPersistJob = null
        scope.launch { settingsStore.setSharePrompts(explain, summarize, translate) }
    }

    fun onNotificationPermissionResult(granted: Boolean) {
        val allowed = notificationsAllowed()
        if (!granted && !allowed) {
            currentSettings = currentSettings.copy(notificationsEnabled = false)
            pendingChatTracker.clear()
            clearAllNotifications()
            scope.launch { settingsStore.setNotificationsEnabled(false) }
            _state.update {
                it.copy(
                    settings = it.settings.copy(
                        notificationsEnabled = false,
                        notificationPermissionGranted = false,
                    ),
                )
            }
            return
        }
        _state.update {
            it.copy(
                settings = it.settings.copy(
                    notificationPermissionGranted = allowed,
                ),
            )
        }
    }

    /** Re-reads the system permission when returning to the app from Android settings. */
    fun refreshNotificationPermissionState() {
        val allowed = notificationsAllowed()
        val wasGranted = _state.value.settings.notificationPermissionGranted
        if (wasGranted && !allowed && currentSettings.notificationsEnabled) {
            onNotificationPermissionResult(false)
            return
        }
        _state.update { state ->
            if (state.settings.notificationPermissionGranted == allowed) {
                state
            } else {
                state.copy(settings = state.settings.copy(notificationPermissionGranted = allowed))
            }
        }
    }

    fun onSignOut() {
        if (signingOut) return
        signingOut = true
        _state.update { it.copy(settings = it.settings.copy(busy = true)) }
        scope.launch {
            val webOnly = _state.value.webOnly
            try {
                revokeAndClearLocalState(skipRemote = webOnly)
                if (webOnly) {
                    // Web-only mode has no native session; clearing web data returns to the
                    // server's own login page in the WebView.
                    val url = currentSettings.serverUrl.orEmpty()
                    _state.update {
                        it.copy(
                            screen = Screen.CHAT,
                            webOnly = true,
                            settings = it.settings.copy(
                                busy = false,
                                notificationsEnabled = true,
                                notificationPermissionGranted = notificationsAllowed(),
                            ),
                        )
                    }
                    if (url.isNotBlank()) {
                        webActions.ensureController(url)
                        webActions.loadHome()
                    }
                } else {
                    showSignIn(currentSettings.serverUrl.orEmpty())
                }
            } finally {
                signingOut = false
            }
        }
    }

    /** Called when the Web UI reports that the user signed out on the server. */
    fun onWebSignedOut() {
        if (_state.value.screen == Screen.SIGN_IN) return
        onSignOut()
    }

    /** Handles system back on the non-WebView screens; returns true when consumed. */
    fun onBackPressedFromScreens(): Boolean {
        val state = _state.value
        return when {
            state.screen == Screen.SETTINGS -> {
                onSettingsBack()
                true
            }
            state.screen == Screen.SETUP && (state.setup.saving || !state.setup.isFirstRun) -> {
                onSetupBack()
                true
            }
            state.screen == Screen.SIGN_IN -> {
                onSignInBack()
                true
            }
            else -> false
        }
    }
}
