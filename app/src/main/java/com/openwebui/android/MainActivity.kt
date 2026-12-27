package com.openwebui.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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
import com.openwebui.android.ui.OpenWebUiTheme
import com.openwebui.android.ui.SettingsScreen
import com.openwebui.android.ui.SetupScreen
import com.openwebui.android.ui.SignInScreen
import com.openwebui.android.web.ChatWebView
import com.openwebui.android.web.ChatWebViewController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

private const val STATE_WEB_URL = "com.openwebui.android.state.WEB_URL"
private const val UI_PREFS = "openwebui_ui"
private const val KEY_NOTIFICATION_PERMISSION_ASKED = "notification_permission_asked"

class MainActivity : ComponentActivity() {
    private lateinit var appController: AppController
    private var webController by mutableStateOf<ChatWebViewController?>(null)
    private var webServerUrl: String? = null
    private var notificationPermissionRequestInFlight = false
    private var pendingPermissionRequest = false
    private var awaitingNotificationSettings = false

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
            val existing = webController
            if (existing != null && webServerUrl == serverUrl) return
            existing?.destroy()
            val graph = (application as OpenWebUiApp).graph
            val webOnly = ::appController.isInitialized && appController.state.value.webOnly
            webServerUrl = serverUrl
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
                enableNativeBridge = !webOnly,
            )
        }

        override fun loadHome() {
            webController?.loadHome()
        }

        override fun loadChat(chatId: String) {
            webController?.loadChat(chatId)
        }

        override fun openNewChatAndPrefill(text: String) {
            webController?.openNewChatAndPrefill(text)
        }

        override fun openWebUrl(url: String) {
            webController?.loadUrl(url)
        }

        override fun clearWebData() {
            clearWebViewData()
        }

        override fun destroyWebView() {
            webController?.destroy()
            webController = null
            webServerUrl = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        )
        pruneOldCacheFiles()
        setContent {
            OpenWebUiTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    val state by appController.state.collectAsState()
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
                        )

                        Screen.CHAT -> ChatScreen(appController)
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
                restartPendingReplyWatchIfNeeded()
            }

            override fun onResume(owner: LifecycleOwner) {
                webController?.onResume()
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
                webController?.onPause()
            }
        })

        val launch = if (savedInstanceState != null) {
            LaunchRequest(chatId = null, prefill = null, openSettings = false)
        } else {
            parseIntent(intent)
        }
        val restoreWebUrl = savedInstanceState?.getString(STATE_WEB_URL)
        appController.start(launch.chatId, launch.prefill, launch.openSettings, restoreWebUrl)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webController?.currentUrlForSave()?.takeIf { it.isNotBlank() }?.let {
            outState.putString(STATE_WEB_URL, it)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val launch = parseIntent(intent)
        if (launch.chatId != null || launch.prefill != null || launch.openSettings) {
            appController.handleIntent(launch.chatId, launch.prefill, launch.openSettings)
        }
    }

    override fun onDestroy() {
        webController?.destroy()
        webController = null
        super.onDestroy()
    }

    private data class LaunchRequest(
        val chatId: String?,
        val prefill: String?,
        val openSettings: Boolean,
    )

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
            val cutoff = System.currentTimeMillis() - 60L * 60L * 1000L
            for (name in listOf("share", "captures")) {
                File(cacheDir, name).listFiles()?.forEach { file ->
                    if (file.lastModified() < cutoff) {
                        runCatching { file.deleteRecursively() }
                    }
                }
            }
        }
    }

    private fun clearWebViewData() {
        val cookies = CookieManager.getInstance()
        cookies.removeAllCookies { CookieManager.getInstance().flush() }
        cookies.flush()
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
        File(cacheDir, "share").deleteRecursively()
        File(cacheDir, "captures").deleteRecursively()
    }

    private fun appVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
    } catch (_: Exception) {
        "1.0.0"
    }

    @Composable
    private fun ChatScreen(controller: AppController) {
        val web = webController
        Box(modifier = Modifier.fillMaxSize()) {
            if (web != null) {
                ChatWebView(controller = web, modifier = Modifier.fillMaxSize())
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                    tonalElevation = 3.dp,
                    shadowElevation = 2.dp,
                ) {
                    IconButton(
                        onClick = controller::onOpenSettings,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = "App settings",
                        )
                    }
                }
            } else {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            }
        }
    }
}
