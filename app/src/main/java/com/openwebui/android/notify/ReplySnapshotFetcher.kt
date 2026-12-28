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
        return when (val first = attempt(token, chatId)) {
            is Attempt.Found -> SnapshotFetchResult.Found(first.snapshot)
            Attempt.NotFound -> SnapshotFetchResult.NotFound
            Attempt.Failed -> SnapshotFetchResult.Failed
            Attempt.Unauthorized -> {
                val freshToken = refreshAfterUnauthorized(token) ?: return SnapshotFetchResult.Failed
                when (val retried = attempt(freshToken, chatId)) {
                    is Attempt.Found -> SnapshotFetchResult.Found(retried.snapshot)
                    Attempt.NotFound -> SnapshotFetchResult.NotFound
                    Attempt.Failed, Attempt.Unauthorized -> SnapshotFetchResult.Failed
                }
            }
        }
    }

    private sealed interface Attempt {
        data class Found(val snapshot: ChatSnapshot) : Attempt
        data object NotFound : Attempt
        data object Failed : Attempt
        data object Unauthorized : Attempt
    }

    private suspend fun attempt(token: String, chatId: String): Attempt = try {
        Attempt.Found(api.getChat(token, chatId))
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        Attempt.Failed
    } catch (_: ChatNotFoundException) {
        Attempt.NotFound
    } catch (e: Exception) {
        if (isUnauthorizedError(e)) Attempt.Unauthorized else Attempt.Failed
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
