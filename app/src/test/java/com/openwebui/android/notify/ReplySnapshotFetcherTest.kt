package com.openwebui.android.notify

import com.openwebui.android.auth.TokenProvider
import com.openwebui.android.net.ApiException
import com.openwebui.android.net.ChatCompletionRequest
import com.openwebui.android.net.ChatNotFoundException
import com.openwebui.android.net.ChatRunStarted
import com.openwebui.android.net.ChatSnapshot
import com.openwebui.android.net.FileProcessStatus
import com.openwebui.android.net.OpenWebUiApi
import com.openwebui.android.net.ServerCheckResult
import com.openwebui.android.net.UploadedFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ReplySnapshotFetcherTest {
    private class FakeTokenProvider(
        private val tokens: ArrayDeque<String> = ArrayDeque(listOf("old-token")),
    ) : TokenProvider {
        val unauthorizedCalls = mutableListOf<String?>()
        var accessTokenCalls = 0

        override suspend fun accessToken(forceRefresh: Boolean): String? {
            accessTokenCalls++
            return tokens.firstOrNull()
        }

        override suspend fun onUnauthorized(failedToken: String?) {
            unauthorizedCalls += failedToken
            if (tokens.isNotEmpty()) tokens.removeFirst()
            tokens.addLast("new-token")
        }
    }

    private class FakeApi(
        private val responses: ArrayDeque<() -> ChatSnapshot>,
    ) : OpenWebUiApi {
        val getChatTokens = mutableListOf<String>()

        override suspend fun getChat(accessToken: String, chatId: String): ChatSnapshot {
            getChatTokens += accessToken
            val response = responses.removeFirstOrNull()
                ?: throw IOException("unexpected extra getChat call")
            return response()
        }

        override suspend fun checkServer(baseUrl: String): ServerCheckResult = error("unused")
        override suspend fun uploadFile(
            accessToken: String,
            fileName: String,
            mimeType: String,
            bytes: ByteArray,
            process: Boolean,
        ): UploadedFile = error("unused")

        override suspend fun startChatCompletion(
            accessToken: String,
            request: ChatCompletionRequest,
        ): ChatRunStarted = error("unused")

        override suspend fun getFileProcessStatus(
            accessToken: String,
            fileId: String,
        ): FileProcessStatus = error("unused")
    }

    @Test
    fun refreshesAndRetriesOnceAfter401() = runBlocking {
        val snapshot = ChatSnapshot(chatId = "chat-1", title = "Retried")
        val api = FakeApi(
            ArrayDeque(
                listOf(
                    { throw ApiException(401, "Invalid token") },
                    { snapshot },
                ),
            ),
        )
        val tokens = FakeTokenProvider()
        val fetcher = ReplySnapshotFetcher(api, tokens)

        val result = fetcher.fetch("chat-1")

        assertEquals(SnapshotFetchResult.Found(snapshot), result)
        assertEquals(listOf("old-token", "new-token"), api.getChatTokens)
        assertEquals(listOf<String?>("old-token"), tokens.unauthorizedCalls)
        assertEquals(2, tokens.accessTokenCalls)
    }

    @Test
    fun refreshesAndRetriesOnceAfterDefaultAuthenticationFailed401() = runBlocking {
        val snapshot = ChatSnapshot(chatId = "chat-1", title = "Retried")
        val api = FakeApi(
            ArrayDeque(
                listOf(
                    { throw ApiException(401, "Authentication failed. Sign in again.") },
                    { snapshot },
                ),
            ),
        )
        val tokens = FakeTokenProvider()
        val fetcher = ReplySnapshotFetcher(api, tokens)

        val result = fetcher.fetch("chat-1")

        assertEquals(SnapshotFetchResult.Found(snapshot), result)
        assertEquals(listOf("old-token", "new-token"), api.getChatTokens)
        assertEquals(listOf<String?>("old-token"), tokens.unauthorizedCalls)
    }

    @Test
    fun doesNotRetryMoreThanOnceAfterRepeated401() = runBlocking {
        val api = FakeApi(
            ArrayDeque(
                listOf(
                    { throw ApiException(401, "Invalid token") },
                    { throw ApiException(401, "Still invalid") },
                ),
            ),
        )
        val tokens = FakeTokenProvider()
        val fetcher = ReplySnapshotFetcher(api, tokens)

        val result = fetcher.fetch("chat-1")

        assertEquals(SnapshotFetchResult.Failed, result)
        assertEquals(2, api.getChatTokens.size)
        assertEquals(listOf<String?>("old-token"), tokens.unauthorizedCalls)
    }

    @Test
    fun chatNotFoundIsNotUnauthorizedAndDoesNotRefresh() = runBlocking {
        val api = FakeApi(
            ArrayDeque(listOf({ throw ChatNotFoundException("Chat not found") })),
        )
        val tokens = FakeTokenProvider()
        val fetcher = ReplySnapshotFetcher(api, tokens)

        val result = fetcher.fetch("chat-1")

        assertEquals(SnapshotFetchResult.NotFound, result)
        assertEquals(listOf("old-token"), api.getChatTokens)
        assertTrue(tokens.unauthorizedCalls.isEmpty())
        assertEquals(1, tokens.accessTokenCalls)
    }

    @Test
    fun chatNotFoundCauseIsNotTreatedAsUnauthorized() = runBlocking {
        val api = FakeApi(
            ArrayDeque(
                listOf({
                    throw ApiException(401, "Scripted chat")
                }),
            ),
        )
        // A 401 wrapped around ChatNotFoundException must not trigger refresh.
        val notFoundApi = object : OpenWebUiApi by api {
            override suspend fun getChat(accessToken: String, chatId: String): ChatSnapshot {
                throw IOException("wrapper", ChatNotFoundException("gone"))
            }
        }
        val tokens = FakeTokenProvider()
        val fetcher = ReplySnapshotFetcher(notFoundApi, tokens)

        val result = fetcher.fetch("chat-1")

        assertEquals(SnapshotFetchResult.Failed, result)
        assertTrue(tokens.unauthorizedCalls.isEmpty())
    }

    @Test
    fun otherHttpErrorsDoNotRefresh() = runBlocking {
        val api = FakeApi(
            ArrayDeque(
                listOf(
                    { throw ApiException(500, "Server error") },
                    { throw ApiException(404, "Not found") },
                    { throw ApiException(403, "Forbidden") },
                ),
            ),
        )
        val tokens = FakeTokenProvider()
        val fetcher = ReplySnapshotFetcher(api, tokens)

        assertEquals(SnapshotFetchResult.Failed, fetcher.fetch("chat-1"))
        assertEquals(SnapshotFetchResult.Failed, fetcher.fetch("chat-2"))
        assertEquals(SnapshotFetchResult.Failed, fetcher.fetch("chat-3"))
        assertTrue(tokens.unauthorizedCalls.isEmpty())
        assertEquals(3, tokens.accessTokenCalls)
        assertFalse(api.getChatTokens.contains("new-token"))
    }

    @Test
    fun missingTokenFailsWithoutCallingApi() = runBlocking {
        val api = FakeApi(ArrayDeque())
        val tokens = object : TokenProvider {
            override suspend fun accessToken(forceRefresh: Boolean): String? = null
            override suspend fun onUnauthorized(failedToken: String?) = Unit
        }
        val fetcher = ReplySnapshotFetcher(api, tokens)

        assertEquals(SnapshotFetchResult.Failed, fetcher.fetch("chat-1"))
        assertTrue(api.getChatTokens.isEmpty())
    }
}
