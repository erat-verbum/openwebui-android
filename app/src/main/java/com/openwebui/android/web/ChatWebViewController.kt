package com.openwebui.android.web

import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.openwebui.android.auth.TokenProvider
import com.openwebui.android.data.SettingsStore
import com.openwebui.android.notify.PendingChatTracker
import com.openwebui.android.notify.ReplyWatchStarter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Owns the chat [WebView] and wires the native bridge, navigation policy, downloads, and
 * page-side hooks (D1, D4, D7, D8). Create and use on the main thread; call [destroy] from the
 * host Activity's `onDestroy`.
 *
 * Same-server http/https navigations stay in the WebView. `openwebui-android://chat/<id>` loads
 * that chat natively, `openwebui-android://settings` calls [onSettingsRequested], and other
 * http/https/mailto/tel links are handed to [onOpenExternal].
 */
class ChatWebViewController(
    private val activity: Activity,
    serverUrl: String,
    private val tokenProvider: TokenProvider,
    private val pendingChatTracker: PendingChatTracker,
    private val replyWatchStarter: ReplyWatchStarter,
    private val onOpenExternal: (String) -> Unit,
    private val onSettingsRequested: () -> Unit = {},
    private val settingsStore: SettingsStore? = null,
    private val onWebSignedOut: () -> Unit = {},
    private val onChatOpened: (String) -> Unit = {},
    private val enableNativeBridge: Boolean = true,
    boldTextEnabled: Boolean = false,
) {
    private val baseUrl: HttpUrl = normalizedBaseUrl(serverUrl)
    private val origin: String = serverOrigin(baseUrl)
    private val homeUrl: String = baseUrl.toString()
    private val subresourceInterceptor = WebSubresourceInterceptor(baseUrl, tokenProvider)
    private val downloadSaver = DownloadSaver(activity)
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var authRecoveryJob: Job? = null

    val webView: WebView = WebView(activity)

    /** Set by the Compose wrapper; receives the picker params and the page's result callback. */
    internal var onFileChooserRequested:
        ((WebChromeClient.FileChooserParams, ValueCallback<Array<Uri>>) -> Unit)? = null

    /** Set by the Compose wrapper; receives same-origin page permission requests. */
    internal var onPermissionRequested: ((PermissionRequest) -> Unit)? = null

    /** Holds a [PermissionRequest] while the Compose wrapper asks Android for runtime permission. */
    internal var pendingPermissionRequest: PermissionRequest? = null

    private var scriptHandler: ScriptHandler? = null
    private var bridgeInstalled = false
    private var bridgeExecutor: ExecutorService? = null
    private var pendingPrefillText: String? = null
    private var currentUrl: String? = null
    private var pageLoaded = false
    private var pageLoading = false
    private var nativeBridgeActive = false
    private var destroyed = false
    private var documentStartBridgeScripts = false
    private var boldTextEnabled = boldTextEnabled

    init {
        WebView.setWebContentsDebuggingEnabled(false)
        configureWebView()
        webView.webViewClient = createWebViewClient()
        webView.webChromeClient = createWebChromeClient()
        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            handleDownload(url, userAgent, contentDisposition, mimetype)
        }
        val bridgeScripts = enableNativeBridge && supportsNativeWebBridge(
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER),
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT),
        )
        documentStartBridgeScripts = bridgeScripts
        if (bridgeScripts) {
            installNativeBridge()
        }
        nativeBridgeActive = bridgeScripts && bridgeInstalled
        installDocumentStartScripts(includeNativeBridgeScripts = bridgeScripts)
    }

    internal val usesNativeBridge: Boolean get() = nativeBridgeActive

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
            allowContentAccess = false
            safeBrowsingEnabled = true
        }
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(webView, false)
    }

    /**
     * Installs the native bridge through `WebMessageListener`, scoped to the configured server
     * origin and base path, only when both `WEB_MESSAGE_LISTENER` and `DOCUMENT_START_SCRIPT` are
     * supported. Only messages from the main frame on a page under the base path are handled.
     * There is deliberately no `addJavascriptInterface` fallback: on WebViews without these
     * features the page keeps its own login instead of exposing tokens to a global JavaScript
     * interface or installing the bridge too late.
     */
    private fun installNativeBridge() {
        val bridge = WebBridge(
            tokenProvider = tokenProvider,
            pendingChatTracker = pendingChatTracker,
            replyWatchStarter = replyWatchStarter,
            settingsStore = settingsStore,
            onWebSignedOut = {
                try {
                    activity.runOnUiThread {
                        if (!destroyed) {
                            try {
                                this@ChatWebViewController.onWebSignedOut()
                            } catch (_: Throwable) {
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            },
            onChatOpened = { chatId ->
                try {
                    activity.runOnUiThread {
                        if (!destroyed) {
                            try {
                                this@ChatWebViewController.onChatOpened(chatId)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            },
            onSaveDownload = { filename, mimeType, data ->
                val savedUri = downloadSaver.save(filename, mimeType, data)
                try {
                    activity.runOnUiThread {
                        if (destroyed) return@runOnUiThread
                        if (savedUri == null) {
                            showDownloadToast("Couldn't save download")
                        } else {
                            try {
                                activity.startActivity(openDownloadedFileIntent(savedUri, mimeType))
                            } catch (_: Throwable) {
                                showDownloadToast("Saved to Downloads")
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            },
        )
        val executor = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "owui-web-bridge").apply { isDaemon = true }
        }
        bridgeExecutor = executor
        try {
            WebViewCompat.addWebMessageListener(
                webView,
                NATIVE_BRIDGE_NAME,
                setOf(origin),
                object : WebViewCompat.WebMessageListener {
                    override fun onPostMessage(
                        view: WebView,
                        message: WebMessageCompat,
                        sourceOrigin: Uri,
                        isMainFrame: Boolean,
                        replyProxy: JavaScriptReplyProxy,
                    ) {
                        if (destroyed) return
                        if (!isAllowedBridgeSource(
                                isMainFrame,
                                sourceOrigin.toString(),
                                baseUrl,
                                view.url,
                            )
                        ) {
                            return
                        }
                        if (message.type != WebMessageCompat.TYPE_STRING) return
                        val raw = message.data ?: return
                        try {
                            executor.execute {
                                val response = try {
                                    bridge.handleMessage(raw)
                                } catch (_: Throwable) {
                                    null
                                }
                                if (response == null || destroyed) return@execute
                                try {
                                    webView.post {
                                        if (destroyed) return@post
                                        try {
                                            replyProxy.postMessage(response)
                                        } catch (_: Throwable) {
                                        }
                                    }
                                } catch (_: Throwable) {
                                }
                            }
                        } catch (_: Throwable) {
                        }
                    }
                },
            )
            bridgeInstalled = true
        } catch (_: Throwable) {
            bridgeExecutor = null
            try {
                executor.shutdownNow()
            } catch (_: Throwable) {
            }
        }
    }

    private fun installDocumentStartScripts(includeNativeBridgeScripts: Boolean) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            return
        }
        try {
            scriptHandler?.remove()
        } catch (_: Throwable) {
        }
        scriptHandler = null
        try {
            scriptHandler = WebViewCompat.addDocumentStartJavaScript(
                webView,
                WebScripts.documentStartScript(
                    basePath = baseUrl.encodedPath,
                    includeNativeBridgeScripts = includeNativeBridgeScripts,
                    boldText = boldTextEnabled,
                ),
                setOf(origin),
            )
        } catch (_: Throwable) {
            scriptHandler = null
        }
    }

    /** Applies the bold-text display option to the current page and future navigations (R21). */
    fun setBoldTextEnabled(enabled: Boolean) {
        if (destroyed || boldTextEnabled == enabled) return
        boldTextEnabled = enabled
        installDocumentStartScripts(documentStartBridgeScripts)
        applyBoldTextStyle()
    }

    private fun applyBoldTextStyle() {
        try {
            webView.evaluateJavascript(
                WebScripts.boldTextStyleScript(baseUrl.encodedPath, boldTextEnabled),
                null,
            )
        } catch (_: Throwable) {
        }
    }

    /** Loads the Open WebUI home (new chat) page. */
    fun loadHome() {
        pendingPrefillText = null
        if (destroyed) return
        if ((pageLoaded || pageLoading) && isSameWebPage(currentWebUrl(), homeUrl)) return
        webView.loadUrl(homeUrl)
    }

    /**
     * Loads a saved same-server URL under the base path (used to restore the page after process
     * recreation); falls back to home for invalid or out-of-scope URLs.
     */
    fun loadUrl(url: String?): Boolean {
        if (destroyed) return false
        val target = url?.trim().orEmpty()
        if (target.isNotEmpty() && isUrlUnderBasePath(target, baseUrl)) {
            pendingPrefillText = null
            webView.loadUrl(target)
            return true
        }
        loadHome()
        return false
    }

    /** Last loaded URL for Activity state saving. */
    fun currentUrlForSave(): String? = currentWebUrl()

    /**
     * Opens an existing chat under the configured server's base path. Reuses the loaded SPA
     * (no reload for the current chat and client-side routing for another route) so notification
     * taps open quickly; falls back to a normal load when the page is not ready.
     */
    fun loadChat(chatId: String) {
        val id = chatId.trim()
        if (id.isEmpty()) return
        pendingPrefillText = null
        if (destroyed) return
        val target = chatUrl(baseUrl, id)
        val loadedUrl = currentWebUrl()
        if ((pageLoaded || pageLoading) && isSameWebPage(loadedUrl, target)) {
            if (pageLoaded) {
                try {
                    webView.evaluateJavascript(WebScripts.dismissNotificationToastsScript(), null)
                } catch (_: Throwable) {
                }
            }
            return
        }
        if (pageLoaded && isUrlUnderBasePath(loadedUrl, baseUrl)) {
            try {
                webView.evaluateJavascript(WebScripts.navigateToUrlScript(target), null)
                return
            } catch (_: Throwable) {
            }
        }
        webView.loadUrl(target)
    }

    /**
     * Opens a new chat and stages [text] in the Open WebUI composer (D7). If a loaded chat page is
     * already at home, injects immediately; otherwise loads home and injects on page finish.
     */
    fun openNewChatAndPrefill(text: String) {
        if (destroyed) return
        val loadedUrl = currentWebUrl()
        val onHome = isHomePath(loadedUrl)
        if (pageLoaded && onHome) {
            pendingPrefillText = null
            evaluatePrefill(text)
            return
        }
        pendingPrefillText = text
        if (!onHome) webView.loadUrl(homeUrl)
    }

    /** Navigates WebView history back; returns false when there is nowhere in the WebView to go. */
    fun handleBack(): Boolean {
        if (destroyed) return false
        return try {
            if (webView.canGoBack()) {
                webView.goBack()
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    /** Pauses the WebView; call from the host Activity's `onPause`. */
    fun onPause() {
        if (destroyed) return
        cancelAuthRecovery()
        try {
            webView.onPause()
        } catch (_: Throwable) {
        }
    }

    /** Resumes the WebView; call from the host Activity's `onResume`. */
    fun onResume() {
        if (destroyed) return
        try {
            webView.onResume()
        } catch (_: Throwable) {
        }
        if (pageLoaded) applyBoldTextStyle()
        updateAuthRecovery(currentWebUrl())
    }

    /** Call from the Activity's `onDestroy` to release the WebView and native bridge. */
    fun destroy() {
        if (destroyed) return
        destroyed = true
        pendingPrefillText = null
        cancelAuthRecovery()
        try {
            recoveryScope.cancel()
        } catch (_: Throwable) {
        }
        try {
            downloadScope.cancel()
        } catch (_: Throwable) {
        }
        try {
            subresourceInterceptor.close()
        } catch (_: Throwable) {
        }
        onFileChooserRequested = null
        onPermissionRequested = null
        pendingPermissionRequest?.let { request ->
            try {
                request.deny()
            } catch (_: Throwable) {
            }
        }
        pendingPermissionRequest = null
        if (bridgeInstalled) {
            try {
                WebViewCompat.removeWebMessageListener(webView, NATIVE_BRIDGE_NAME)
            } catch (_: Throwable) {
            }
        }
        bridgeInstalled = false
        try {
            bridgeExecutor?.shutdownNow()
        } catch (_: Throwable) {
        }
        bridgeExecutor = null
        try {
            scriptHandler?.remove()
        } catch (_: Throwable) {
        }
        scriptHandler = null
        try {
            webView.stopLoading()
        } catch (_: Throwable) {
        }
        try {
            webView.webViewClient = WebViewClient()
        } catch (_: Throwable) {
        }
        try {
            webView.webChromeClient = null
        } catch (_: Throwable) {
        }
        try {
            webView.setDownloadListener(null)
        } catch (_: Throwable) {
        }
        try {
            (webView.parent as? ViewGroup)?.removeView(webView)
        } catch (_: Throwable) {
        }
        try {
            webView.destroy()
        } catch (_: Throwable) {
        }
    }

    private fun createWebViewClient() = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val uri = request?.url ?: return false
            if (request.isForMainFrame) return interceptNavigation(uri)
            return false
        }

        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?,
        ): WebResourceResponse? {
            if (destroyed || view == null || request == null) return null
            val url = try {
                request.url?.toString()?.toHttpUrlOrNull()
            } catch (_: Throwable) {
                null
            } ?: return null
            val method = try {
                request.method
            } catch (_: Throwable) {
                null
            } ?: return null
            val headers = try {
                request.requestHeaders ?: emptyMap()
            } catch (_: Throwable) {
                emptyMap()
            }
            return try {
                subresourceInterceptor.intercept(url, method, request.isForMainFrame, headers)
            } catch (_: Throwable) {
                null
            }
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            pageLoaded = false
            pageLoading = true
            currentUrl = url
            updateAuthRecovery(url)
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            pageLoaded = true
            pageLoading = false
            if (!url.isNullOrBlank()) currentUrl = url
            evaluateRouteCheck()
            updateAuthRecovery(url)
            val prefill = pendingPrefillText
            if (prefill != null) {
                pendingPrefillText = null
                evaluatePrefill(prefill)
            }
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            if (!url.isNullOrBlank()) currentUrl = url
            evaluateRouteCheck()
            updateAuthRecovery(url)
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?,
        ) {
            if (request?.isForMainFrame != true) return
            pageLoaded = false
            pageLoading = false
            pendingPrefillText = null
        }
    }

    private fun createWebChromeClient() = object : WebChromeClient() {
        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
            if (consoleMessage?.message() == WebScripts.PREFILL_FOCUSED_MARKER) {
                webView.post { showSoftKeyboard() }
                return true
            }
            return super.onConsoleMessage(consoleMessage)
        }

        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?,
        ): Boolean {
            if (filePathCallback == null) return false
            val handler = onFileChooserRequested
            if (handler == null || fileChooserParams == null) {
                try {
                    filePathCallback.onReceiveValue(null)
                } catch (_: Throwable) {
                }
                return true
            }
            return try {
                handler(fileChooserParams, filePathCallback)
                true
            } catch (_: Throwable) {
                try {
                    filePathCallback.onReceiveValue(null)
                } catch (_: Throwable) {
                }
                true
            }
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            if (request == null) return
            if (!isTrustedPermissionOrigin(request.origin)) {
                try {
                    request.deny()
                } catch (_: Throwable) {
                }
                return
            }
            val handler = onPermissionRequested
            if (handler == null) {
                try {
                    request.deny()
                } catch (_: Throwable) {
                }
                return
            }
            try {
                handler(request)
            } catch (_: Throwable) {
                try {
                    request.deny()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun interceptNavigation(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme == "about") return false
        if (scheme == "openwebui-android") {
            handleAppLink(uri)
            return true
        }
        if (isSameServer(uri)) return false
        openExternalIfAllowed(uri.toString())
        return true
    }

    private fun handleAppLink(uri: Uri) {
        when (uri.host?.lowercase()) {
            "chat" -> {
                val id = uri.pathSegments?.firstOrNull { it.isNotBlank() }
                if (!id.isNullOrBlank()) loadChat(id)
            }
            "settings" -> {
                try {
                    onSettingsRequested()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun isSameServer(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        return try {
            isUrlUnderBasePath(uri.toString(), baseUrl)
        } catch (_: Throwable) {
            false
        }
    }

    private fun isTrustedPermissionOrigin(originUri: Uri?): Boolean {
        if (originUri == null) return false
        return try {
            isAllowedWebMessageOrigin(originUri.toString(), baseUrl)
        } catch (_: Throwable) {
            false
        }
    }

    private fun isHomePath(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val parsed = url.toHttpUrlOrNull() ?: return false
            if (parsed.scheme != baseUrl.scheme) return false
            if (!parsed.host.equals(baseUrl.host, ignoreCase = true)) return false
            if (parsed.port != baseUrl.port) return false
            val path = parsed.encodedPath
            val normalized = if (path.endsWith("/")) path else "$path/"
            normalized == baseUrl.encodedPath
        } catch (_: Throwable) {
            false
        }
    }

    private fun evaluatePrefill(text: String) {
        if (destroyed) return
        try {
            webView.requestFocus()
            webView.evaluateJavascript(WebScripts.prefillComposerScript(text), null)
        } catch (_: Throwable) {
        }
    }

    private fun showSoftKeyboard() {
        if (destroyed) return
        try {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(webView, InputMethodManager.SHOW_IMPLICIT)
        } catch (_: Throwable) {
        }
    }

    private fun showDownloadToast(message: String) {
        try {
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }

    private fun evaluateRouteCheck() {
        if (destroyed) return
        try {
            webView.evaluateJavascript(WebScripts.notifyRouteScript(), null)
        } catch (_: Throwable) {
        }
    }

    /** Hands [url] to the host only for schemes another app can safely handle. */
    private fun openExternalIfAllowed(url: String) {
        val scheme = try {
            Uri.parse(url).scheme?.lowercase()
        } catch (_: Throwable) {
            null
        }
        if (scheme != "http" && scheme != "https" && scheme != "mailto" && scheme != "tel") return
        try {
            onOpenExternal(url)
        } catch (_: Throwable) {
        }
    }

    private fun handleDownload(
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?,
    ) {
        if (url.isNullOrBlank()) return
        val scheme = try {
            Uri.parse(url).scheme?.lowercase()
        } catch (_: Throwable) {
            null
        }
        if (scheme == "blob" || scheme == "data") return
        if (scheme != "http" && scheme != "https") {
            openExternalIfAllowed(url)
            return
        }
        val manager = activity.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        if (manager == null) {
            openExternalIfAllowed(url)
            return
        }
        try {
            val filename = sanitizeDownloadFilename(
                URLUtil.guessFileName(url, contentDisposition, mimetype),
                fallback = "download",
            )
            val request = DownloadManager.Request(Uri.parse(url))
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setTitle(filename)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
            if (!mimetype.isNullOrBlank()) request.setMimeType(mimetype)
            if (!userAgent.isNullOrBlank()) request.addRequestHeader("User-Agent", userAgent)
            val cookies = CookieManager.getInstance().getCookie(url)
            if (!cookies.isNullOrBlank()) request.addRequestHeader("Cookie", cookies)
            if (!isUrlUnderBasePath(url, baseUrl)) {
                enqueueDownload(manager, request, url)
                return
            }
            downloadScope.launch {
                val token = try {
                    tokenProvider.accessToken(forceRefresh = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (destroyed) return@launch
                withContext(Dispatchers.Main) {
                    if (destroyed) return@withContext
                    if (!token.isNullOrBlank()) {
                        request.addRequestHeader("Authorization", "Bearer $token")
                    }
                    enqueueDownload(manager, request, url)
                }
            }
        } catch (_: Throwable) {
            openExternalIfAllowed(url)
        }
    }

    private fun enqueueDownload(
        manager: DownloadManager,
        request: DownloadManager.Request,
        url: String,
    ) {
        try {
            manager.enqueue(request)
        } catch (_: Throwable) {
            openExternalIfAllowed(url)
        }
    }

    private fun currentWebUrl(): String? = try {
        webView.url ?: currentUrl
    } catch (_: Throwable) {
        currentUrl
    }

    private fun updateAuthRecovery(url: String?) {
        if (destroyed || !nativeBridgeActive) {
            cancelAuthRecovery()
            return
        }
        val pageUrl = url ?: currentUrl
        if (!shouldRecoverAuthSession(pageUrl, baseUrl, hasSession = true, destroyed = false)) {
            cancelAuthRecovery()
            return
        }
        if (authRecoveryJob?.isActive == true) return
        authRecoveryJob = recoveryScope.launch { recoverAuthSession() }
    }

    private fun cancelAuthRecovery() {
        authRecoveryJob?.cancel()
        authRecoveryJob = null
    }

    private suspend fun recoverAuthSession() {
        var attempt = 0
        while (currentCoroutineContext().isActive) {
            val pageUrl = withContext(Dispatchers.Main) { currentWebUrl() }
            val hasSession = try {
                tokenProvider.hasSession()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
            if (!shouldRecoverAuthSession(pageUrl, baseUrl, hasSession, destroyed)) return
            val token = try {
                tokenProvider.accessToken(forceRefresh = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (!token.isNullOrBlank()) {
                val reloaded = withContext(Dispatchers.Main) {
                    if (destroyed || !isAuthPageUrl(currentWebUrl(), baseUrl)) {
                        false
                    } else {
                        loadHome()
                        true
                    }
                }
                if (reloaded) return
                continue
            }
            delay(nextAuthRecoveryDelayMillis(attempt))
            attempt++
        }
    }
}
