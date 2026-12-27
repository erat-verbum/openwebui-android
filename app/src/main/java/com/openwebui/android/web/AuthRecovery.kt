package com.openwebui.android.web

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val AUTH_RECOVERY_INITIAL_DELAY_MS = 2_000L
private const val AUTH_RECOVERY_MAX_DELAY_MS = 30_000L

/** True when [url] is the Open WebUI `/auth` page under the configured base path. */
internal fun isAuthPageUrl(url: String?, baseUrl: HttpUrl): Boolean {
    val parsed = url?.trim()?.toHttpUrlOrNull() ?: return false
    if (!isUrlUnderBasePath(parsed, baseUrl)) return false
    val basePath = baseUrl.encodedPath.trimEnd('/')
    val authPath = "$basePath/auth"
    return parsed.encodedPath.trimEnd('/') == authPath
}

/** Backoff schedule for auth-page session recovery: 2s, 4s, 8s, 16s, then 30s cap. */
internal fun nextAuthRecoveryDelayMillis(attempt: Int): Long {
    var delay = AUTH_RECOVERY_INITIAL_DELAY_MS
    repeat(attempt.coerceAtLeast(0)) {
        if (delay >= AUTH_RECOVERY_MAX_DELAY_MS) return AUTH_RECOVERY_MAX_DELAY_MS
        delay *= 2
    }
    return delay.coerceAtMost(AUTH_RECOVERY_MAX_DELAY_MS)
}

/** True when recovery should run or continue for the current page/session state. */
internal fun shouldRecoverAuthSession(
    url: String?,
    baseUrl: HttpUrl,
    hasSession: Boolean,
    destroyed: Boolean,
): Boolean = !destroyed && hasSession && isAuthPageUrl(url, baseUrl)
