package com.openwebui.android.app

import com.openwebui.android.core.IntentExtras
import com.openwebui.android.data.AppSettings
import java.net.URI
import java.net.URLDecoder

enum class AppDestination { SETUP, SIGN_IN, CHAT }

sealed interface DeepLink {
    data class Chat(val chatId: String) : DeepLink
    data object Settings : DeepLink
}

/** First screen shown on launch, from stored settings and session state (R1, R2, D1, D2). */
fun initialDestination(settings: AppSettings, signedIn: Boolean): AppDestination = when {
    settings.serverUrl.isNullOrBlank() -> AppDestination.SETUP
    !settings.nativeFeaturesAvailable && !signedIn -> AppDestination.CHAT
    !signedIn -> AppDestination.SIGN_IN
    else -> AppDestination.CHAT
}

/** Parses `openwebui-android://chat/<id>` and `openwebui-android://settings` (D1). */
fun parseDeepLink(uri: String?): DeepLink? {
    if (uri.isNullOrBlank()) return null
    val parsed = runCatching { URI(uri) }.getOrNull() ?: return null
    if (!parsed.scheme.equals(IntentExtras.SCHEME, ignoreCase = true)) return null
    return when (parsed.host?.lowercase()) {
        IntentExtras.HOST_CHAT -> {
            val rawPath = parsed.rawPath?.trim('/')?.takeIf { it.isNotEmpty() } ?: return null
            val chatId = runCatching { URLDecoder.decode(rawPath, "UTF-8") }.getOrDefault(rawPath)
            if (chatId.isBlank()) null else DeepLink.Chat(chatId)
        }
        "settings" -> {
            val extraPath = parsed.path?.trim('/') ?: ""
            if (extraPath.isNotEmpty()) null else DeepLink.Settings
        }
        else -> null
    }
}
