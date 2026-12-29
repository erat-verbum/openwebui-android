package com.openwebui.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.MotionEvent
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebViewDatabase
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.openwebui.android.app.AppController
import com.openwebui.android.app.DeepLink
import com.openwebui.android.app.Screen
import com.openwebui.android.app.WebActions
import com.openwebui.android.app.parseDeepLink
import com.openwebui.android.core.InternalHandoff
import com.openwebui.android.core.IntentExtras
import com.openwebui.android.notify.ReplyNotifier
import com.openwebui.android.share.SharedContentReader
import com.openwebui.android.ui.OpenWebUiTheme
import com.openwebui.android.ui.SettingsScreen
import com.openwebui.android.ui.SetupScreen
import com.openwebui.android.ui.SignInScreen
import com.openwebui.android.web.ChatWebView
import com.openwebui.android.web.ChatWebViewController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

private const val STATE_WEB_URL = "com.openwebui.android.state.WEB_URL"
private const val STATE_HANDLED_INTENT = "com.openwebui.android.state.HANDLED_INTENT"
private const val UI_PREFS = "openwebui_ui"
private const val KEY_NOTIFICATION_PERMISSION_ASKED = "notification_permission_asked"
private const val KEY_SESSION_CLEANUP_PENDING = "session_cleanup_pending"
private const val REFRESH_RATE_BOOST_MILLIS = 2_000L

/** Preferred refresh rate for the touch window; high-refresh displays get their max mode. */
internal fun preferredRefreshRate(maxSupportedRefreshRate: Float, boost: Boolean): Float =
    if (boost && maxSupportedRefreshRate > 60f) maxSupportedRefreshRate else 0f

class MainActivity : ComponentActivity() {
    private lateinit var appController: AppController
    private var webController by mutableStateOf<ChatWebViewController?>(null)
    private var webServerUrl: String? = null
    private var webServerWebOnly: Boolean? = null
    private var notificationPermissionRequestInFlight = false
    private var pendingPermissionRequest = false
    private var awaitingNotificationSettings = false
    private var handledIntentFingerprint: String? = null
    private val webActionQueue by lazy {
        DeferredWebActions { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }
    }

    private val refreshRateHandler = Handler(Looper.getMainLooper())
    private val resetRefreshRateRunnable = Runnable { setRefreshRateBoost(false) }
    private var maxSupportedRefreshRate = 0f
    private var refreshRateBoostActive = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notificationPermissionRequestInFlight = false
        if (::appController.isInitialized) {
            appController.onNotificationPermissionResult(granted)
            if (granted && notificationsAllowed()) restartPendingReplyWatchIfNeeded()
        }
    }

    private val webActions = object : WebActions {
        override fun ensureController(serverUrl: String) {
            webActionQueue.run { ensureControllerNow(serverUrl) }
        }

        override fun loadHome() {
            webActionQueue.run { webController?.loadHome() }
        }

        override fun loadChat(chatId: String) {
            webActionQueue.run { webController?.loadChat(chatId) }
        }

        override fun openNewChatAndPrefill(text: String) {
            webActionQueue.run { webController?.openNewChatAndPrefill(text) }
        }

        override fun openWebUrl(url: String) {
            webActionQueue.run { webController?.loadUrl(url) }
        }

        override fun updateBoldText(enabled: Boolean) {
            webController?.setBoldTextEnabled(enabled)
        }

        override suspend fun clearWebData() {
            webActionQueue.clear()
            clearWebViewData()
        }

        override fun destroyWebView() {
            webActionQueue.clear()
            webController?.destroy()
            webController = null
            webServerUrl = null
            webServerWebOnly = null
        }
    }

    private fun ensureControllerNow(serverUrl: String) {
        val existing = webController
        val webOnly = ::appController.isInitialized && appController.state.value.webOnly
        if (existing != null && webServerUrl == serverUrl && webServerWebOnly == webOnly) return
        existing?.destroy()
        val graph = (application as OpenWebUiApp).graph
        webServerUrl = serverUrl
        webServerWebOnly = webOnly
        webController = ChatWebViewController(
            activity = this@MainActivity,
            serverUrl = serverUrl,
            tokenProvider = graph.tokenProvider,
            pendingChatTracker = graph.pendingChatTracker,
            replyWatchStarter = graph.replyWatchStarter,
            onOpenExternal = ::openUrl,
            onSettingsRequested = { appController.onOpenSettings() },
            settingsStore = graph.settingsStore,
            onWebSignedOut = {
                if (::appController.isInitialized) appController.onWebSignedOut()
            },
            onChatOpened = { chatId ->
                if (::appController.isInitialized) appController.onChatOpened(chatId)
            },
            enableNativeBridge = !webOnly,
            boldTextEnabled = if (::appController.isInitialized) appController.boldTextEnabled else false,
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initRefreshRateBoost()
        val graph = (application as OpenWebUiApp).graph
        appController = AppController(
            settingsStore = graph.settingsStore,
            authRepository = graph.authRepository,
            api = graph.api,
            pendingChatTracker = graph.pendingChatTracker,
            webActions = webActions,
            openUrl = ::openUrl,
            requestNotificationPermission = ::requestNotificationPermission,
            notificationsAllowed = ::notificationsAllowed,
            clearReplyNotification = { chatId -> ReplyNotifier.cancelReply(this, chatId) },
            clearAllNotifications = { ReplyNotifier.cancelAllReplies(this) },
            appVersion = appVersionName(),
            scope = lifecycleScope,
            canLaunchUi = { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
            onSessionCleanupPendingChange = { pending ->
                getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_SESSION_CLEANUP_PENDING, pending)
                    .commit()
            },
        )
        pruneOldCacheFiles()
        setContent {
            OpenWebUiTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    val state by appController.state.collectAsState()
                    LaunchedEffect(state.screen, webController) {
                        if (state.screen == Screen.CHAT) {
                            webController?.onResume()
                        } else {
                            webController?.onPause()
                        }
                    }
                    when (state.screen) {
                        Screen.LOADING -> Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator()
                        }

                        Screen.SETUP -> SetupScreen(
                            state = state.setup,
                            onUrlChange = appController::onSetupUrlChange,
                            onCheck = appController::onSetupCheck,
                            onConfirmHttp = appController::onConfirmHttpWarning,
                            onCancelHttpWarning = appController::onCancelHttpWarning,
                            onContinue = appController::onSetupContinue,
                            onBack = if (state.setup.isFirstRun) null else appController::onSetupBack,
                        )

                        Screen.SIGN_IN -> SignInScreen(
                            state = state.signIn,
                            onEmailChange = appController::onEmailChange,
                            onPasswordChange = appController::onPasswordChange,
                            onSubmit = appController::onSignInSubmit,
                            onMfaCodeChange = appController::onMfaCodeChange,
                            onSubmitMfa = appController::onSignInMfaSubmit,
                            onToggleRecovery = appController::onSignInToggleRecovery,
                            onBrowserSignIn = appController::onBrowserSignIn,
                            onCancelMfa = appController::onSignInCancelMfa,
                            onBack = appController::onSignInBack,
                        )

                        Screen.SETTINGS -> SettingsScreen(
                            state = state.settings,
                            onBack = appController::onSettingsBack,
                            onChangeServer = appController::onChangeServer,
                            onNotificationsChange = appController::onNotificationsChange,
                            onSignOut = appController::onSignOut,
                            onRequestNotificationPermission = appController::onRequestNotificationPermission,
                            onExplainPromptChange = appController::onExplainPromptChange,
                            onSummarizePromptChange = appController::onSummarizePromptChange,
                            onTranslateLanguageChange = appController::onTranslateLanguageChange,
                            onBoldTextChange = appController::onBoldTextChange,
                        )

                        Screen.CHAT -> ChatScreen()
                    }
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when (appController.state.value.screen) {
                    Screen.CHAT -> {
                        if (webController?.handleBack() == true) return
                        moveTaskToBack(true)
                    }

                    else -> if (!appController.onBackPressedFromScreens()) {
                        moveTaskToBack(true)
                    }
                }
            }
        })

        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                webActionQueue.flush()
                restartPendingReplyWatchIfNeeded()
            }

            override fun onResume(owner: LifecycleOwner) {
                if (::appController.isInitialized &&
                    appController.state.value.screen == Screen.CHAT
                ) {
                    webController?.onResume()
                }
                // The lifecycle reaches RESUMED just after onResume returns, so post the check.
                window.decorView.post {
                    if (::appController.isInitialized) {
                        if (awaitingNotificationSettings) {
                            awaitingNotificationSettings = false
                            if (!notificationsAllowed()) {
                                appController.onNotificationPermissionResult(false)
                            }
                        }
                        appController.refreshNotificationPermissionState()
                    }
                    launchPendingPermissionIfNeeded()
                }
            }

            override fun onPause(owner: LifecycleOwner) {
                refreshRateHandler.removeCallbacks(resetRefreshRateRunnable)
                setRefreshRateBoost(false)
                webController?.onPause()
            }
        })

        val currentFingerprint = launchIntentFingerprint(intent)
        val savedFingerprint = savedInstanceState?.getString(STATE_HANDLED_INTENT)
        val isNewLaunch = shouldParseLaunchIntent(
            hasSavedState = savedInstanceState != null,
            savedFingerprint = savedFingerprint,
            currentFingerprint = currentFingerprint,
        )
        handledIntentFingerprint = currentFingerprint
        val launch = if (isNewLaunch) {
            parseIntent(intent)
        } else {
            LaunchRequest(chatId = null, prefill = null, openSettings = false)
        }
        val restoreWebUrl = if (launch.hasDestination()) {
            null
        } else {
            savedInstanceState?.getString(STATE_WEB_URL)
        }
        val pendingSessionCleanup = getSharedPreferences(UI_PREFS, MODE_PRIVATE)
            .getBoolean(KEY_SESSION_CLEANUP_PENDING, false)
        appController.start(
            launch.chatId,
            launch.prefill,
            launch.openSettings,
            restoreWebUrl,
            pendingSessionCleanup,
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        handledIntentFingerprint?.let { outState.putString(STATE_HANDLED_INTENT, it) }
        webController?.currentUrlForSave()?.takeIf { it.isNotBlank() }?.let {
            outState.putString(STATE_WEB_URL, it)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev != null) handleRefreshRateTouch(ev)
        return super.dispatchTouchEvent(ev)
    }

    private fun initRefreshRateBoost() {
        maxSupportedRefreshRate = try {
            @Suppress("DEPRECATION")
            val modes = windowManager.defaultDisplay.supportedModes
            modes?.maxOfOrNull { it.refreshRate } ?: 0f
        } catch (_: Throwable) {
            0f
        }
    }

    private fun handleRefreshRateTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                refreshRateHandler.removeCallbacks(resetRefreshRateRunnable)
                setRefreshRateBoost(true)
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                refreshRateHandler.removeCallbacks(resetRefreshRateRunnable)
                refreshRateHandler.postDelayed(resetRefreshRateRunnable, REFRESH_RATE_BOOST_MILLIS)
            }
        }
    }

    private fun setRefreshRateBoost(enabled: Boolean) {
        if (enabled == refreshRateBoostActive) return
        val preferred = preferredRefreshRate(maxSupportedRefreshRate, enabled)
        if (enabled && preferred <= 0f) return
        try {
            val attrs = window.attributes
            if (attrs.preferredRefreshRate != preferred) {
                attrs.preferredRefreshRate = preferred
                window.attributes = attrs
            }
            refreshRateBoostActive = enabled
        } catch (_: Throwable) {
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handledIntentFingerprint = launchIntentFingerprint(intent)
        val launch = parseIntent(intent)
        if (launch.hasDestination()) {
            appController.handleIntent(launch.chatId, launch.prefill, launch.openSettings)
        }
    }

    override fun onDestroy() {
        refreshRateHandler.removeCallbacks(resetRefreshRateRunnable)
        setRefreshRateBoost(false)
        webController?.destroy()
        webController = null
        super.onDestroy()
    }

    private data class LaunchRequest(
        val chatId: String?,
        val prefill: String?,
        val openSettings: Boolean,
    ) {
        fun hasDestination(): Boolean = chatId != null || prefill != null || openSettings
    }

    private fun launchIntentFingerprint(intent: Intent?): String? {
        if (intent == null) return null
        return listOf(
            intent.action.orEmpty(),
            intent.dataString.orEmpty(),
            intent.getStringExtra(IntentExtras.EXTRA_HANDOFF_TOKEN).orEmpty(),
        ).joinToString("|") + "|" + intent.categories?.sorted()?.joinToString(",").orEmpty()
    }

    private fun parseIntent(intent: Intent?): LaunchRequest {
        // Internal prefill/navigation extras are only trusted through a one-time process-local
        // handoff token issued by ShareActivity; exported launch extras alone are ignored.
        val handoff = InternalHandoff.consume(intent?.getStringExtra(IntentExtras.EXTRA_HANDOFF_TOKEN))
        if (handoff != null) {
            return LaunchRequest(handoff.chatId, handoff.prefillText, handoff.openSettings)
        }
        val deep = parseDeepLink(intent?.dataString)
        return LaunchRequest(
            chatId = (deep as? DeepLink.Chat)?.chatId,
            prefill = null,
            openSettings = deep is DeepLink.Settings,
        )
    }

    private fun openUrl(url: String) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase()
        if (scheme == "http" || scheme == "https") {
            try {
                CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(this, uri)
                return
            } catch (_: Exception) {
            }
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: Exception) {
        }
    }

    private fun notificationsAllowed(): Boolean = ReplyNotifier.canPostNotifications(this)

    private fun requestNotificationPermission() {
        if (notificationsAllowed()) return
        if (notificationPermissionRequestInFlight) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            // Started from a stopped/hidden activity (for example a share send while the share
            // sheet is on top). Wait until the chat is actually resumed before showing the prompt.
            pendingPermissionRequest = true
            window.decorView.post { launchPendingPermissionIfNeeded() }
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val prefs = getSharedPreferences(UI_PREFS, MODE_PRIVATE)
            val asked = prefs.getBoolean(KEY_NOTIFICATION_PERMISSION_ASKED, false)
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            val rationale = ActivityCompat.shouldShowRequestPermissionRationale(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            )
            if (!granted && (!asked || rationale)) {
                prefs.edit().putBoolean(KEY_NOTIFICATION_PERMISSION_ASKED, true).apply()
                launchNotificationPermission()
                return
            }
        }
        // Permission was permanently denied, or the permission is granted but app
        // notifications are disabled in Android settings: open the system settings page.
        openNotificationSettings()
    }

    private fun openNotificationSettings() {
        awaitingNotificationSettings = true
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
            )
        } catch (_: Exception) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName"),
                    ),
                )
            } catch (_: Exception) {
                awaitingNotificationSettings = false
            }
        }
    }

    private fun launchPendingPermissionIfNeeded() {
        if (!pendingPermissionRequest) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (notificationsAllowed()) {
            pendingPermissionRequest = false
            return
        }
        if (::appController.isInitialized) {
            val settings = appController.state.value.settings
            if (!settings.notificationsEnabled || !settings.nativeFeaturesAvailable) {
                pendingPermissionRequest = false
                return
            }
        }
        if (notificationPermissionRequestInFlight) return
        pendingPermissionRequest = false
        requestNotificationPermission()
    }

    private fun launchNotificationPermission() {
        notificationPermissionRequestInFlight = true
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun restartPendingReplyWatchIfNeeded() {
        val graph = (application as OpenWebUiApp).graph
        if (graph.pendingChatTracker.pending.value.isEmpty()) return
        if (!notificationsAllowed()) return
        lifecycleScope.launch {
            val settings = runCatching { graph.settingsStore.current() }.getOrNull() ?: return@launch
            if (graph.pendingChatTracker.pending.value.isNotEmpty() &&
                settings.notificationsEnabled &&
                settings.nativeFeaturesAvailable &&
                notificationsAllowed()
            ) {
                runCatching { graph.replyWatchStarter.start() }
            }
        }
    }

    private fun pruneOldCacheFiles() {
        lifecycleScope.launch(Dispatchers.IO) {
            val cutoff = System.currentTimeMillis() - SharedContentReader.MAX_CACHE_AGE_MILLIS
            for (name in listOf("share", "captures")) {
                File(cacheDir, name).listFiles()?.forEach { file ->
                    if (file.lastModified() < cutoff) {
                        runCatching { file.deleteRecursively() }
                    }
                }
            }
        }
    }

    private suspend fun clearWebViewData() {
        val cookies = CookieManager.getInstance()
        withTimeoutOrNull(5_000L) {
            suspendCancellableCoroutine<Unit> { continuation ->
                try {
                    cookies.removeAllCookies {
                        CookieManager.getInstance().flush()
                        if (continuation.isActive) continuation.resume(Unit)
                    }
                } catch (_: Throwable) {
                    if (continuation.isActive) continuation.resume(Unit)
                }
            }
        }
        try {
            cookies.flush()
        } catch (_: Throwable) {
        }
        WebStorage.getInstance().deleteAllData()
        WebViewDatabase.getInstance(this).apply {
            clearFormData()
            clearHttpAuthUsernamePassword()
        }
        webController?.webView?.let {
            it.clearCache(true)
            it.clearHistory()
            it.clearFormData()
        }
        getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
            .remove(KEY_NOTIFICATION_PERMISSION_ASKED)
            .apply()
        withContext(Dispatchers.IO) {
            File(cacheDir, "share").deleteRecursively()
            File(cacheDir, "captures").deleteRecursively()
        }
    }

    private fun appVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
    } catch (_: Exception) {
        "unknown"
    }

    @Composable
    private fun ChatScreen() {
        val web = webController
        Box(modifier = Modifier.fillMaxSize()) {
            if (web != null) {
                ChatWebView(controller = web, modifier = Modifier.fillMaxSize())
            } else {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            }
        }
    }
}

/** Runs WebView actions immediately when the Activity is started, otherwise queues them in order. */
internal class DeferredWebActions(private val isActive: () -> Boolean) {
    private val pending = ArrayDeque<() -> Unit>()

    fun run(action: () -> Unit) {
        if (isActive()) {
            action()
        } else {
            pending.addLast(action)
        }
    }

    fun flush() {
        while (pending.isNotEmpty() && isActive()) {
            pending.removeFirst().invoke()
        }
    }

    fun clear() {
        pending.clear()
    }
}

/** True when the current launch intent is new rather than the old intent restored from state. */
internal fun shouldParseLaunchIntent(
    hasSavedState: Boolean,
    savedFingerprint: String?,
    currentFingerprint: String?,
): Boolean = !hasSavedState || (currentFingerprint != null && currentFingerprint != savedFingerprint)
