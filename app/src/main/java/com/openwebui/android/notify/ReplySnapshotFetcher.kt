package com.openwebui.android.notify

import com.openwebui.android.auth.TokenProvider
import com.openwebui.android.net.ChatNotFoundException
import com.openwebui.android.net.ChatSnapshot
import com.openwebui.android.net.OpenWebUiApi
import com.openwebui.android.net.isUnauthorizedError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Result of fetching a chat snapshot with automatic one-shot 401 refresh (D3, D8). */
internal sealed interface SnapshotFetchResult {
    data class Found(val snapshot: ChatSnapshot) : SnapshotFetchResult
    data object NotFound : SnapshotFetchResult
    data object Failed : SnapshotFetchResult
}

/**
 * Fetches chat snapshots without Android dependencies. A 401 refreshes the token once and retries
 * once; a missing chat is reported separately so callers can drop it without refreshing tokens.
 */
internal class ReplySnapshotFetcher(
    private val api: OpenWebUiApi,
    private val tokenProvider: TokenProvider,
) {
    suspend fun fetch(chatId: String): SnapshotFetchResult {
        val token = accessToken() ?: return SnapshotFetchResult.Failed
        return try {
            SnapshotFetchResult.Found(api.getChat(token, chatId))
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            SnapshotFetchResult.Failed
        } catch (e: ChatNotFoundException) {
            SnapshotFetchResult.NotFound
        } catch (e: Exception) {
            if (!isUnauthorizedError(e)) return SnapshotFetchResult.Failed
            val freshToken = refreshAfterUnauthorized(token) ?: return SnapshotFetchResult.Failed
            fetchOnce(freshToken, chatId)
        }
    }

    private suspend fun fetchOnce(token: String, chatId: String): SnapshotFetchResult {
        return try {
            SnapshotFetchResult.Found(api.getChat(token, chatId))
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            SnapshotFetchResult.Failed
        } catch (e: ChatNotFoundException) {
            SnapshotFetchResult.NotFound
        } catch (_: Exception) {
            SnapshotFetchResult.Failed
        }
    }

    private suspend fun accessToken(): String? {
        val token = try {
            tokenProvider.accessToken()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            return null
        } catch (_: Exception) {
            return null
        }
        return token?.takeIf { it.isNotBlank() }
    }

    private suspend fun refreshAfterUnauthorized(failedToken: String): String? {
        try {
            tokenProvider.onUnauthorized(failedToken)
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            return null
        } catch (_: Exception) {
            return null
        }
        return accessToken()
    }
}
