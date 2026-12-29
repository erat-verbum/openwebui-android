package com.openwebui.android.web

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebScriptsTest {
    @Test
    fun tetherShimUsesAsyncWebMessageBridge() {
        val script = WebScripts.tetherShim()
        assertTrue(script.contains("window.tether"))
        assertTrue(script.contains("version: 1"))
        assertTrue(script.contains("isFocused"))
        assertTrue(script.contains("focus"))
        assertTrue(script.contains("onEvent"))
        assertTrue(script.contains("onToken"))
        assertTrue(script.contains("signedIn"))
        assertTrue(script.contains("signedOut"))
        assertTrue(script.contains("refresh"))
        assertTrue(script.contains("window.__owuiNative"))
        assertTrue(script.contains("typeof native.postMessage !== 'function'"))
        assertTrue(script.contains("native.addEventListener('message', handleReply)"))
        assertTrue(script.contains("native.onmessage = handleReply"))
        assertTrue(
            script.contains(
                "native.postMessage(JSON.stringify({ id: id, method: method, args: args || [] }))",
            ),
        )
        assertTrue(script.contains("request('refreshToken', [!!force])"))
        assertTrue(script.contains("request('isForeground', [])"))
        assertTrue(script.contains("result === true"))
        assertTrue(script.contains("reply.ok === true"))
        assertTrue(script.contains("entry.reject(new Error(message))"))
        assertTrue(script.contains("fireAndForget('webSignedOut', [])"))
        assertTrue(script.contains("__owuiDispatchToken"))
        assertTrue(script.contains("Promise"))
        assertTrue(script.contains("window.__owuiTetherShimInstalled"))
        assertFalse(script.contains("refreshToken(!!force)"))
    }

    @Test
    fun replyTrackingHookTracksOnlySuccessfulResponsesAndStripsBrandSuffix() {
        val script = WebScripts.replyTrackingHook()
        assertTrue(script.contains("/api/chat/completions"))
        assertTrue(script.contains("window.fetch"))
        assertTrue(script.contains("originalFetch.apply(this, arguments)"))
        assertTrue(script.contains("if (!res || !res.ok) return;"))
        assertTrue(script.contains("res.clone()"))
        assertTrue(script.contains("clone.json()"))
        assertTrue(script.contains("parent_id"))
        assertTrue(script.contains("history.pushState"))
        assertTrue(script.contains("history.replaceState"))
        assertTrue(script.contains("popstate"))
        assertTrue(script.contains("setInterval"))
        assertTrue(script.contains("clearInterval"))
        assertTrue(script.contains("clearTimeout"))
        assertTrue(script.contains("60000"))
        assertTrue(script.contains("onReplyStarted"))
        assertTrue(script.contains("onChatOpened"))
        assertTrue(script.contains("reportChatRoute"))
        assertTrue(script.contains("window.__owuiNotifyRoute"))
        assertTrue(script.contains("document.title"))
        assertFalse(script.contains("cleanTitle"))
        assertFalse(script.contains("BRAND_SLASH"))
        assertTrue(script.contains("window.__owuiReplyHookInstalled"))
        assertTrue(script.contains("window.__owuiNative"))
        assertTrue(script.contains("throw err;"))
        assertFalse(script.contains("onChatSend"))
    }

    @Test
    fun documentStartScriptContainsAllHooks() {
        val script = WebScripts.documentStartScript()
        assertTrue(script.startsWith("(function ()"))
        assertTrue(script.contains("__owuiTetherShimInstalled"))
        assertTrue(script.contains("__owuiReplyHookInstalled"))
        assertTrue(script.contains("__owuiDownloadHookInstalled"))
        assertTrue(script.contains("__owuiNotificationToastSuppressionInstalled"))
        assertTrue(script.contains("__owuiAndroidSettingsMenuInstalled"))
        assertTrue(script.contains("__owuiRenderPerformanceStyleInstalled"))
        assertTrue(script.indexOf("__owuiTetherShimInstalled") < script.indexOf("__owuiReplyHookInstalled"))
        assertTrue(script.indexOf("__owuiReplyHookInstalled") < script.indexOf("__owuiDownloadHookInstalled"))
        assertTrue(script.indexOf("__owuiDownloadHookInstalled") < script.indexOf("__owuiNotificationToastSuppressionInstalled"))
        assertTrue(script.indexOf("__owuiNotificationToastSuppressionInstalled") < script.indexOf("__owuiAndroidSettingsMenuInstalled"))
        assertTrue(script.indexOf("__owuiAndroidSettingsMenuInstalled") < script.indexOf("__owuiRenderPerformanceStyleInstalled"))
    }

    @Test
    fun documentStartScriptWebOnlyKeepsNonNativeHooks() {
        val script = WebScripts.documentStartScript(includeNativeBridgeScripts = false)
        assertTrue(script.contains("__owuiAndroidSettingsMenuInstalled"))
        assertTrue(script.contains("__owuiRenderPerformanceStyleInstalled"))
        assertFalse(script.contains("__owuiTetherShimInstalled"))
        assertFalse(script.contains("__owuiReplyHookInstalled"))
        assertFalse(script.contains("__owuiDownloadHookInstalled"))
        assertFalse(script.contains("__owuiNotificationToastSuppressionInstalled"))
    }

    @Test
    fun renderPerformanceStyleHookDisablesComposerBlurAndPromotesDropdown() {
        val script = WebScripts.renderPerformanceStyleHook("/owui/")
        assertTrue(script.contains("""var __OWUI_BASE_PATH = "/owui/";"""))
        assertTrue(script.contains("if (!__owuiIsUnderBasePath()) return;"))
        assertTrue(script.contains("__owuiRenderPerformanceStyleInstalled"))
        assertTrue(script.contains("owui-android-render-performance"))
        assertTrue(script.contains("#message-input-container"))
        assertTrue(script.contains("[data-composer-id]"))
        assertTrue(script.contains("backdrop-filter:none !important"))
        assertTrue(script.contains("[data-dropdown]"))
        assertTrue(script.contains("will-change:transform,opacity"))
        assertTrue(script.contains("data-owui-android-closing"))
        assertTrue(script.contains("transition:transform 180ms"))
        assertTrue(script.contains("addEventListener('click', markDropdownsClosing, true)"))
        assertTrue(script.contains("addEventListener('keydown'"))
        assertTrue(script.contains("'Escape'"))
        assertTrue(script.contains("Element.prototype.animate"))
        assertTrue(script.contains("originalAnimate"))
        assertTrue(script.contains("hasAttribute(CLOSING_ATTR)"))
        assertFalse(script.contains("MutationObserver"))
        assertFalse(script.contains("__owuiNative"))
    }

    @Test
    fun appSettingsMenuHookInsertsItemAboveSettingsAndUsesInternalDeepLink() {
        val script = WebScripts.appSettingsMenuHook("/owui/")
        assertTrue(script.contains("""var __OWUI_BASE_PATH = "/owui/";"""))
        assertTrue(script.contains("if (!__owuiIsUnderBasePath()) return;"))
        assertTrue(script.contains("__owuiAndroidSettingsMenuInstalled"))
        assertTrue(script.contains("Android App Settings"))
        assertTrue(script.contains("openwebui-android://settings"))
        assertTrue(script.contains(".app-dropdown-menu button[role=\"menuitem\"]"))
        assertTrue(script.contains("toLowerCase() === 'settings'"))
        assertFalse(script.contains("MutationObserver"))
        assertTrue(script.contains("isProfileMenuTrigger(event)"))
        assertTrue(script.contains("/profile/image"))
        assertTrue(script.contains("RETRY_DELAYS"))
        assertTrue(script.contains("insertBefore"))
        assertTrue(script.contains("previousElementSibling"))
        assertTrue(script.contains("KeyboardEvent"))
        assertTrue(script.contains("'Escape'"))
        assertFalse(script.contains("__owuiNative"))
    }

    @Test
    fun tetherShimRefusesToInstallOutsideBasePath() {
        val script = WebScripts.tetherShim("/openwebui")
        assertTrue(script.contains("""var __OWUI_BASE_PATH = "/openwebui/";"""))
        assertTrue(script.contains("__owuiIsUnderBasePath"))
        assertTrue(script.contains("window.location.pathname"))
        assertTrue(script.contains("if (!__owuiIsUnderBasePath()) return;"))
        assertTrue(
            script.indexOf("if (!__owuiIsUnderBasePath()) return;") <
                script.indexOf("window.__owuiTetherShimInstalled = true"),
        )
    }

    @Test
    fun documentStartScriptPassesBasePathToAllHooks() {
        val script = WebScripts.documentStartScript("/owui/")
        assertEquals(6, Regex("""var __OWUI_BASE_PATH = "/owui/";""").findAll(script).count())

        val rootScript = WebScripts.documentStartScript()
        assertEquals(6, Regex("""var __OWUI_BASE_PATH = "/";""").findAll(rootScript).count())

        assertEquals("/", WebScripts.normalizeScriptBasePath(""))
        assertEquals("/", WebScripts.normalizeScriptBasePath(null))
        assertEquals("/", WebScripts.normalizeScriptBasePath("/"))
        assertEquals("/owui/", WebScripts.normalizeScriptBasePath("owui"))
        assertEquals("/owui/", WebScripts.normalizeScriptBasePath("/owui"))
        assertEquals("/owui/", WebScripts.normalizeScriptBasePath("/owui/"))
    }

    @Test
    fun replyTrackingHookIsBasePathGated() {
        val script = WebScripts.replyTrackingHook("/openwebui/")
        assertTrue(script.contains("""var __OWUI_BASE_PATH = "/openwebui/";"""))
        assertTrue(script.contains("if (!__owuiIsUnderBasePath()) return;"))
        assertTrue(
            script.indexOf("if (!__owuiIsUnderBasePath()) return;") <
                script.indexOf("window.__owuiReplyHookInstalled = true"),
        )
    }

    @Test
    fun downloadHookInterceptsBlobAndDataAnchorDownloads() {
        val script = WebScripts.downloadHook("/owui/")
        assertTrue(script.contains("""var __OWUI_BASE_PATH = "/owui/";"""))
        assertTrue(script.contains("if (!__owuiIsUnderBasePath()) return;"))
        assertTrue(script.contains("__owuiDownloadHookInstalled"))
        assertTrue(script.contains("'saveDownload'"))
        assertTrue(script.contains("[sanitizeFilename(filename), mime, toBase64(buffer)]"))
        assertTrue(script.contains("URL.createObjectURL"))
        assertTrue(script.contains("URL.revokeObjectURL"))
        assertTrue(script.contains("objectBlobs"))
        assertTrue(script.contains("blob:"))
        assertTrue(script.contains("data:"))
        assertTrue(script.contains("HTMLAnchorElement"))
        assertTrue(script.contains("hasAttribute('download')"))
        assertTrue(script.contains("document.addEventListener('click'"))
        assertTrue(script.contains("preventDefault()"))
        assertTrue(script.contains("dispatchEvent"))
        assertTrue(script.contains("sanitizeFilename"))
        assertTrue(script.contains("btoa("))
        assertTrue(script.contains("52428800"))
        assertFalse(script.contains("javascript:"))
    }

    @Test
    fun boldTextStyleScriptAddsAndRemovesScopedStyle() {
        val enable = WebScripts.boldTextStyleScript("/owui/", enabled = true)
        assertTrue(enable.contains("""var __OWUI_BASE_PATH = "/owui/";"""))
        assertTrue(enable.contains("if (!__owuiIsUnderBasePath()) return;"))
        assertTrue(enable.contains("owui-android-bold-text"))
        assertTrue(enable.contains("font-weight: 700 !important"))
        assertTrue(enable.contains("html, body, body *"))
        assertTrue(enable.contains("document.createElement('style')"))
        assertTrue(enable.contains("appendChild(style)"))
        assertTrue(enable.contains("DOMContentLoaded"))

        val disable = WebScripts.boldTextStyleScript("/", enabled = false)
        assertTrue(disable.contains("if (!false)"))
        assertTrue(disable.contains("removeStyle()"))
        assertTrue(disable.contains("removeChild(existing)"))
    }

    @Test
    fun documentStartScriptIncludesBoldStyleOnlyWhenEnabledAndWorksInWebOnlyMode() {
        assertFalse(WebScripts.documentStartScript().contains("owui-android-bold-text"))

        val boldNative = WebScripts.documentStartScript(boldText = true)
        assertTrue(boldNative.contains("owui-android-bold-text"))
        assertTrue(boldNative.contains("__owuiDownloadHookInstalled"))

        val boldWebOnly = WebScripts.documentStartScript(
            includeNativeBridgeScripts = false,
            boldText = true,
        )
        assertTrue(boldWebOnly.contains("owui-android-bold-text"))
        assertFalse(boldWebOnly.contains("__owuiTetherShimInstalled"))
        assertTrue(boldWebOnly.contains("__owuiAndroidSettingsMenuInstalled"))
    }

    @Test
    fun prefillScriptPostsSameOriginInputPromptAndFocusesComposer() {
        val script = WebScripts.prefillComposerScript("explain this")
        assertTrue(script.contains("type: 'input:prompt'"))
        assertTrue(script.contains("window.postMessage"))
        assertTrue(script.contains("window.location.origin"))
        assertTrue(script.contains("chat-input"))
        assertTrue(script.contains("getElementById"))
        assertTrue(script.contains("""textarea, [contenteditable="true"]"""))
        assertTrue(script.contains("input.focus()"))
        assertTrue(script.contains("setSelectionRange"))
        assertTrue(script.contains("createRange"))
        assertTrue(script.contains("15000"))
        assertTrue(script.contains("\"explain this\""))
        assertTrue(script.contains("MutationObserver"))
        assertTrue(script.contains("hasSharedText"))
        assertTrue(script.contains("textContent"))
        assertTrue(script.contains("focusWhenReady"))
        assertTrue(script.contains(WebScripts.PREFILL_FOCUSED_MARKER))
    }

    @Test
    fun jsStringLiteralEscapesQuotesNewlinesAndScriptTags() {
        val text = "He said \"hi\"\n</script><script>alert('x')</script> & \\ \u2028\u2029"
        val literal = WebScripts.jsStringLiteral(text)
        assertFalse(literal.contains("</script>"))
        assertFalse(literal.contains("<script>"))
        assertFalse(literal.contains("\n"))
        assertTrue(literal.contains("\\u003c"))
        assertTrue(literal.contains("\\u2028"))
        assertTrue(literal.contains("\\u2029"))
        val decoded = JSONObject("{\"v\":" + literal + "}").getString("v")
        assertEquals(text, decoded)

        val script = WebScripts.prefillComposerScript(text)
        assertFalse(script.contains("</script>"))
        assertTrue(script.contains(literal))
        val prefix = script.substringAfter("var text = ").substringBefore(";")
        assertEquals(text, JSONObject("{\"v\":" + prefix + "}").getString("v"))
    }

    @Test
    fun jsStringLiteralPreservesUnicodeAndQuotes() {
        val text = "héllo 🚀 'single' `backtick` \${dollar} $"
        val literal = WebScripts.jsStringLiteral(text)
        assertEquals(text, JSONObject("{\"v\":" + literal + "}").getString("v"))
        assertTrue(literal.startsWith("\""))
        assertTrue(literal.endsWith("\""))
    }

    @Test
    fun notifyRouteScriptCallsPageHookSafely() {
        val script = WebScripts.notifyRouteScript()
        assertTrue(script.contains("window.__owuiNotifyRoute"))
        assertTrue(script.contains("try"))
    }
    @Test
    fun navigateScriptClicksTemporaryAnchorAndEscapesUrl() {
        val url = "https://chat.example.com/c/chat-1?x=\"</script>\""
        val script = WebScripts.navigateToUrlScript(url)
        assertTrue(script.contains("document.createElement('a')"))
        assertTrue(script.contains("anchor.href = url"))
        assertTrue(script.contains("parent.appendChild(anchor)"))
        assertTrue(script.contains("anchor.click()"))
        assertTrue(script.contains("window.location.href = url"))
        assertTrue(script.contains(WebScripts.jsStringLiteral(url)))
        assertTrue(script.contains("[data-toast-custom]"))
        assertFalse(script.contains("</script>"))
    }

    @Test
    fun notificationToastSuppressionHookDismissesInjectedCardsWithoutTimeLimit() {
        val script = WebScripts.notificationToastSuppressionHook("/owui/")
        assertTrue(script.contains("""var __OWUI_BASE_PATH = "/owui/";"""))
        assertTrue(script.contains("if (!__owuiIsUnderBasePath()) return;"))
        assertTrue(script.contains("__owuiNotificationToastSuppressionInstalled"))
        assertTrue(script.contains("[data-toast-custom]"))
        assertTrue(script.contains("[data-sonner-toaster]"))
        assertTrue(script.contains("display:none !important"))
        assertTrue(script.contains(":has("))
        assertTrue(script.contains("button[aria-label]"))
        assertTrue(script.contains("MutationObserver"))
        assertTrue(script.contains("toasterObserver.observe(toaster, { childList: true })"))
        assertTrue(script.contains("addedNodes"))
        assertTrue(script.contains("button.click()"))
        assertTrue(script.contains("removeChild"))
        assertFalse(script.contains("subtree"))
        assertFalse(script.contains("10000"))
        assertFalse(script.contains("__owuiNative"))
    }

    @Test
    fun dismissNotificationToastsScriptClosesOpenWebUiNotificationCards() {
        val script = WebScripts.dismissNotificationToastsScript()
        assertTrue(script.contains("[data-toast-custom]"))
        assertTrue(script.contains("[data-sonner-toast]"))
        assertTrue(script.contains("button[aria-label]"))
        assertTrue(script.contains("MutationObserver"))
        assertTrue(script.contains("querySelectorAll"))
        assertTrue(script.contains("button.click()"))
        assertTrue(script.contains("removeChild"))
        assertTrue(script.contains("10000"))
    }

}
