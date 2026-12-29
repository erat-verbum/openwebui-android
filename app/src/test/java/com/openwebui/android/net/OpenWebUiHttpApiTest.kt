package com.openwebui.android.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OpenWebUiHttpApiTest {
    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String
    private lateinit var api: OpenWebUiHttpApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseUrl = server.url("/").toString().trimEnd('/')
        api = OpenWebUiHttpApi(baseUrlProvider = { baseUrl })
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun checkServerCompatible() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"version":"0.14.3"}"""))
        val result = api.checkServer("$baseUrl/")
        assertEquals(ServerCheckResult.Compatible(baseUrl, "0.14.3"), result)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/version", request.path)
    }

    @Test
    fun checkServerUnsupportedVersion() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"version":"0.13.0"}"""))
        val result = api.checkServer(baseUrl)
        assertEquals(ServerCheckResult.UnsupportedVersion(baseUrl, "0.13.0"), result)
    }

    @Test
    fun checkServerUnreachableOnNetworkErrorOrInvalidUrl() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val disconnected = api.checkServer(baseUrl)
        assertTrue(disconnected is ServerCheckResult.Unreachable)
        assertTrue((disconnected as ServerCheckResult.Unreachable).message.isNotBlank())

        val invalid = api.checkServer("   ")
        assertTrue(invalid is ServerCheckResult.Unreachable)
    }

    @Test
    fun uploadFileSendsMultipartWithBearer() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"id":"file-1","filename":"doc.txt","meta":{"content_type":"text/plain","collection_name":"files","size":5}}""",
            ),
        )
        val uploaded = api.uploadFile("token-123", "doc.txt", "text/plain", "hello".toByteArray())
        assertEquals("file-1", uploaded.id)
        assertEquals("doc.txt", uploaded.filename)
        assertEquals("text/plain", uploaded.meta?.content_type)
        assertEquals("files", uploaded.meta?.collection_name)
        assertEquals(5L, uploaded.meta?.size)

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/files/?process=true", request.path)
        assertEquals("Bearer token-123", request.getHeader("Authorization"))
        assertTrue(request.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
        val body = request.body.readUtf8()
        assertTrue(body.contains("name=\"file\""))
        assertTrue(body.contains("filename=\"doc.txt\""))
        assertTrue(body.contains("hello"))
    }

    @Test
    fun startChatCompletionSerializesRequiredFields() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"status":true,"run_ids":["run-1"],"chat_id":"chat-1"}"""))
        val request = ChatCompletionRequest(
            model = "model-1",
            userMessage = UserMessageRequest(id = "user-msg", content = "Hello"),
            id = "assistant-msg",
            sessionId = "session-1",
        )
        val started = api.startChatCompletion("token-abc", request)
        assertEquals(true, started.status)
        assertEquals(listOf("run-1"), started.runIds)
        assertEquals("chat-1", started.chatId)

        val httpRequest = server.takeRequest()
        assertEquals("POST", httpRequest.method)
        assertEquals("/api/chat/completions", httpRequest.path)
        assertEquals("Bearer token-abc", httpRequest.getHeader("Authorization"))
        val jsonBody = Json.parseToJsonElement(httpRequest.body.readUtf8()).jsonObject
        assertEquals("true", (jsonBody["stream"] as JsonPrimitive).content)
        assertTrue(jsonBody.containsKey("parent_id"))
        assertEquals(JsonNull, jsonBody["parent_id"])
        assertEquals("session-1", (jsonBody["session_id"] as JsonPrimitive).content)
        assertEquals("model-1", (jsonBody["model"] as JsonPrimitive).content)
        assertTrue(jsonBody["user_message"] is JsonObject)
        assertNotNull(jsonBody["background_tasks"])
        assertTrue(jsonBody.containsKey("files"))
        val userMessage = jsonBody["user_message"] as JsonObject
        assertEquals("user-msg", (userMessage["id"] as JsonPrimitive).content)
        assertEquals("Hello", (userMessage["content"] as JsonPrimitive).content)
    }

    @Test
    fun startChatCompletionThrowsOnErrorOrMissingChatId() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"error":{"message":"model unavailable"}}"""))
        val errorResult = runCatching {
            api.startChatCompletion("token", sampleChatRequest())
        }
        assertTrue(errorResult.isFailure)
        assertTrue(errorResult.exceptionOrNull()!!.message!!.contains("model unavailable"))

        server.enqueue(MockResponse().setBody("""{"status":true,"run_ids":[]}"""))
        val missingResult = runCatching {
            api.startChatCompletion("token", sampleChatRequest())
        }
        assertTrue(missingResult.isFailure)
        assertTrue(missingResult.exceptionOrNull()!!.message!!.isNotBlank())
    }

    @Test
    fun getChatParsesRunningCurrentAssistant() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id": "chat-1",
                  "title": "My chat",
                  "run_ids": ["run-1"],
                  "chat": {
                    "history": {
                      "currentId": "m2",
                      "messages": {
                        "m1": {"role": "user", "content": "Question"},
                        "m2": {"role": "assistant", "content": "Answer in progress"}
                      }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        val snapshot = api.getChat("token", "chat-1")
        assertEquals("chat-1", snapshot.chatId)
        assertEquals("My chat", snapshot.title)
        assertTrue(snapshot.isRunning)
        assertEquals("Answer in progress", snapshot.lastAssistantText)
        assertNull(snapshot.lastAssistantError)
        assertEquals("/api/v1/chats/chat-1", server.takeRequest().path)
    }

    @Test
    fun getChatFallsBackToLastAssistantAndParsesError() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id": "chat-2",
                  "title": "Failed chat",
                  "run_ids": [],
                  "chat": {
                    "history": {
                      "currentId": "m3",
                      "messages": {
                        "m1": {"role": "assistant", "content": "Earlier"},
                        "m2": {"role": "assistant", "content": "", "error": {"content": "Upstream failed"}},
                        "m3": {"role": "user", "content": "Retry"}
                      }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        val snapshot = api.getChat("token", "chat-2")
        assertEquals("Failed chat", snapshot.title)
        assertTrue(!snapshot.isRunning)
        assertEquals("Upstream failed", snapshot.lastAssistantError)
        assertNull(snapshot.lastAssistantText)
    }

    @Test
    fun getChatSelectsAssistantOnActiveBranchWhenCurrentIdIsNotAssistant() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id": "chat-branch",
                  "title": "Branched",
                  "run_ids": [],
                  "chat": {
                    "history": {
                      "currentId": "u2",
                      "messages": {
                        "u0": {"id": "u0", "role": "user", "content": "Root", "parentId": null, "childrenIds": ["a1", "a2"], "timestamp": 100},
                        "a1": {"id": "a1", "role": "assistant", "content": "Branch A reply", "parentId": "u0", "childrenIds": ["u2"], "timestamp": 200, "done": true},
                        "u2": {"id": "u2", "role": "user", "content": "Follow up A", "parentId": "a1", "childrenIds": [], "timestamp": 300},
                        "a2": {"id": "a2", "role": "assistant", "content": "Branch B reply", "parentId": "u0", "childrenIds": [], "timestamp": 400, "done": true}
                      }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        val snapshot = api.getChat("token", "chat-branch")
        assertEquals("Branch A reply", snapshot.lastAssistantText)
        assertEquals("a1", snapshot.lastAssistantMessageId)
        assertFalse(snapshot.isRunning)
    }

    @Test
    fun getChatSelectsLatestLeafBranchByTimestampWhenCurrentIdMissing() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id": "chat-branch-missing-current",
                  "title": "Branched",
                  "run_ids": [],
                  "chat": {
                    "history": {
                      "messages": {
                        "u0": {"id": "u0", "role": "user", "content": "Root", "parentId": null, "childrenIds": ["a1", "a2"], "timestamp": 100},
                        "a1": {"id": "a1", "role": "assistant", "content": "Newer branch", "parentId": "u0", "childrenIds": [], "timestamp": 300, "done": true},
                        "a2": {"id": "a2", "role": "assistant", "content": "Older branch", "parentId": "u0", "childrenIds": [], "timestamp": 200, "done": true}
                      }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        val snapshot = api.getChat("token", "chat-branch-missing-current")
        assertEquals("Newer branch", snapshot.lastAssistantText)
        assertEquals("a1", snapshot.lastAssistantMessageId)
    }

    @Test
    fun unauthorizedResponsesThrowApiExceptionWithServerDetail() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"Invalid token"}"""))
        val invalid = runCatching { api.getConfig("token") }.exceptionOrNull()
        assertTrue(invalid is ApiException)
        invalid as ApiException
        assertEquals(401, invalid.statusCode)
        assertEquals("Invalid token", invalid.detail)
        assertEquals("Invalid token", invalid.message)
        assertTrue(isUnauthorizedError(invalid))

        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"detail":"Authentication failed. Sign in again."}"""),
        )
        val authFailed = runCatching { api.getConfig("token") }.exceptionOrNull()
        assertTrue(authFailed is ApiException)
        authFailed as ApiException
        assertEquals(401, authFailed.statusCode)
        assertEquals("Authentication failed. Sign in again.", authFailed.detail)
        assertTrue(isUnauthorizedError(authFailed))

        server.enqueue(MockResponse().setResponseCode(401).setBody(""))
        val noDetail = runCatching { api.getConfig("token") }.exceptionOrNull()
        assertTrue(noDetail is ApiException)
        noDetail as ApiException
        assertEquals(401, noDetail.statusCode)
        assertNull(noDetail.detail)
        assertEquals("Authentication failed. Sign in again.", noDetail.message)
        assertTrue(isUnauthorizedError(noDetail))
    }

    @Test
    fun getChatMapsNotFound401ToChatNotFoundButKeepsOther401AsUnauthorized() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"detail":"We could not find what you're looking for :/"}"""),
        )
        val notFound = runCatching { api.getChat("token", "missing") }.exceptionOrNull()
        assertTrue(notFound is ChatNotFoundException)
        assertFalse(isUnauthorizedError(notFound!!))

        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"detail":"we could not find what you're looking for :/"}"""),
        )
        assertTrue(runCatching { api.getChat("token", "missing") }.exceptionOrNull() is ChatNotFoundException)

        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"Invalid token"}"""))
        val unauthorized = runCatching { api.getChat("token", "chat-1") }.exceptionOrNull()
        assertTrue(unauthorized is ApiException)
        unauthorized as ApiException
        assertEquals(401, unauthorized.statusCode)
        assertEquals("Invalid token", unauthorized.detail)
        assertTrue(isUnauthorizedError(unauthorized))
    }

    @Test
    fun getChatMalformedOrMissingHistoryThrowsApiException() = runBlocking {
        listOf(
            "not json",
            """{"id":"chat-1","title":"No history"}""",
            """{"id":"chat-1","chat":{}}""",
            """{"id":"chat-1","chat":{"history":"broken"}}""",
            """{"id":"chat-1","chat":{"history":{"currentId":"m1"}}}""",
        ).forEach { body ->
            server.enqueue(MockResponse().setBody(body))
            val error = runCatching { api.getChat("token", "chat-1") }.exceptionOrNull()
            assertTrue("expected ApiException for $body", error is ApiException)
            error as ApiException
            assertNull(error.statusCode)
            assertEquals("The server returned an unexpected chat response.", error.message)
        }
    }

    @Test
    fun getChatUsesAssistantDoneToIgnoreBackgroundRuns() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id": "chat-done-false",
                  "title": "Running",
                  "run_ids": [],
                  "chat": {
                    "history": {
                      "currentId": "a1",
                      "messages": {
                        "u1": {"role": "user", "content": "Hi"},
                        "a1": {
                          "id": "message-a1",
                          "role": "assistant",
                          "content": "Still typing",
                          "done": false,
                          "meta": {"run_id": "run-a"}
                        }
                      }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        val running = api.getChat("token", "chat-done-false")
        assertTrue(running.isRunning)
        assertEquals("message-a1", running.lastAssistantMessageId)
        assertEquals(false, running.lastAssistantDone)
        assertEquals("Still typing", running.lastAssistantText)
        assertTrue(running.runIds.isEmpty())

        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id": "chat-done-true",
                  "title": "Finished",
                  "run_ids": ["title-run"],
                  "chat": {
                    "history": {
                      "currentId": "a1",
                      "messages": {
                        "a1": {"id": "a1", "role": "assistant", "content": "Done", "done": true}
                      }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        val finished = api.getChat("token", "chat-done-true")
        assertFalse(finished.isRunning)
        assertEquals(true, finished.lastAssistantDone)
        assertEquals(listOf("title-run"), finished.runIds)
    }

    @Test
    fun getChatUsesRunIdsWhenDoneMissingAndIgnoresNonBooleanDone() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id": "chat-running",
                  "run_ids": ["run-1"],
                  "chat": {
                    "history": {
                      "currentId": "a1",
                      "messages": {
                        "a1": {"id": "a1", "role": "assistant", "content": "Pending"}
                      }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        val running = api.getChat("token", "chat-running")
        assertTrue(running.isRunning)
        assertNull(running.lastAssistantDone)

        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id": "chat-string-done",
                  "run_ids": [],
                  "chat": {
                    "history": {
                      "currentId": "a1",
                      "messages": {
                        "a1": {"id": "a1", "role": "assistant", "content": "Text", "done": "false"}
                      }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        val stringDone = api.getChat("token", "chat-string-done")
        assertNull(stringDone.lastAssistantDone)
        assertFalse(stringDone.isRunning)
    }

    @Test
    fun getChatParsesStringAndObjectErrorAndMetaRunIdFallback() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id": "chat-error",
                  "chat": {
                    "history": {
                      "currentId": "u1",
                      "messages": {
                        "a1": {
                          "id": "a1",
                          "role": "assistant",
                          "content": "",
                          "error": {"message": "Model overloaded"},
                          "meta": {"run_id": "assistant-run"}
                        },
                        "u1": {"role": "user", "content": "Next"}
                      }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        val objectError = api.getChat("token", "chat-error")
        assertEquals("Model overloaded", objectError.lastAssistantError)
        assertEquals(listOf("assistant-run"), objectError.runIds)
        assertTrue(objectError.isRunning)

        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id": "chat-error-string",
                  "run_ids": [],
                  "chat": {
                    "history": {
                      "currentId": "a1",
                      "messages": {
                        "a1": {"id": "a1", "role": "assistant", "content": "", "error": "Plain failure", "done": true}
                      }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )
        val stringError = api.getChat("token", "chat-error-string")
        assertEquals("Plain failure", stringError.lastAssistantError)
        assertFalse(stringError.isRunning)
    }

    @Test
    fun getChatUsesFinalOutputMessageOverIntermediateMessageInLegacyContent() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id": "chat-tool",
                  "title": "Tool reply",
                  "chat": {
                    "history": {
                      "currentId": "a1",
                      "messages": {
                        "a1": {
                          "id": "a1",
                          "role": "assistant",
                          "done": true,
                          "content": "Let me look that up.\nThe final answer is 42.",
                          "output": [
                            {"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": "Let me look that up."}]},
                            {"type": "function_call", "id": "call-1", "name": "search", "arguments": "{}"},
                            {"type": "function_call_output", "call_id": "call-1", "output": [{"type": "input_text", "text": "raw result"}]},
                            {"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": "The final answer is 42."}]}
                          ]
                        }
                      }
                    }
                  }
                }
                """.trimIndent(),
            ),
        )

        val snapshot = api.getChat("token", "chat-tool")
        assertFalse(snapshot.isRunning)
        assertEquals("The final answer is 42.", snapshot.lastAssistantText)
    }

    @Test
    fun getConfigTreatsAnonymousResponseShapeAsUnauthorized() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "status": true,
                  "name": "Open WebUI",
                  "version": "0.14.3",
                  "oauth": {"providers": {}},
                  "features": {"auth": true}
                }
                """.trimIndent(),
            ),
        )
        val error = runCatching { api.getConfig("token") }.exceptionOrNull()
        assertTrue(error is ApiException)
        error as ApiException
        assertEquals(401, error.statusCode)
        assertTrue(isUnauthorizedError(error))
    }

    @Test
    fun getChatEncodesChatIdAsSinglePathSegment() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"title":"T","chat":{"history":{"messages":{}}}}""",
            ),
        )
        val chatId = "a/b?c#d e"
        val snapshot = api.getChat("token", chatId)
        assertEquals(chatId, snapshot.chatId)
        assertEquals(
            "/api/v1/chats/a%2Fb%3Fc%23d%20e",
            server.takeRequest().path,
        )
    }

    @Test
    fun endpointsPreserveNormalizedBasePathWithoutDoubleSlashes() = runBlocking {
        val customApi = OpenWebUiHttpApi(baseUrlProvider = { "$baseUrl/openwebui/?ignored=1#frag" })
        server.enqueue(MockResponse().setBody("""{"version":"0.14.3"}"""))
        val result = customApi.checkServer("$baseUrl/openwebui/")
        assertEquals(ServerCheckResult.Compatible("$baseUrl/openwebui", "0.14.3"), result)
        assertEquals("/openwebui/api/version", server.takeRequest().path)

        server.enqueue(MockResponse().setBody("""{"id":"file-1","filename":"a.txt"}"""))
        customApi.uploadFile("token", "a.txt", "text/plain", "hi".toByteArray())
        assertEquals("/openwebui/api/v1/files/?process=true", server.takeRequest().path)

        server.enqueue(MockResponse().setBody("""{"id":"chat-1","title":"T","chat":{"history":{"messages":{}}}}"""))
        customApi.getChat("token", "chat-1")
        assertEquals("/openwebui/api/v1/chats/chat-1", server.takeRequest().path)
    }

    @Test
    fun uploadFileProcessFlagParsesDataAndRawResponse() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id": "file-1",
                  "filename": "doc.pdf",
                  "hash": "abc123",
                  "meta": {"content_type": "application/pdf", "collection_name": "files", "size": 5},
                  "data": {"status": "pending", "error": "queued"},
                  "extra": true
                }
                """.trimIndent(),
            ),
        )
        val uploaded = api.uploadFile(
            "token-123",
            "doc.pdf",
            "application/pdf",
            "hello".toByteArray(),
            process = false,
        )
        assertEquals("file-1", uploaded.id)
        assertEquals("doc.pdf", uploaded.filename)
        assertEquals("pending", uploaded.data?.status)
        assertEquals("queued", uploaded.data?.error)
        assertEquals("abc123", (uploaded.raw?.get("hash") as JsonPrimitive).content)
        assertTrue(uploaded.raw?.containsKey("extra") == true)
        assertEquals("/api/v1/files/?process=false", server.takeRequest().path)

        server.enqueue(MockResponse().setBody("""{"id":"file-2","filename":"img.png","data":{"status":"completed"}}"""))
        val image = api.uploadFile("token-123", "img.png", "image/png", "img".toByteArray(), process = false)
        assertEquals("completed", image.data?.status)
        assertNull(image.data?.error)
        assertEquals("/api/v1/files/?process=false", server.takeRequest().path)

        server.enqueue(MockResponse().setBody("""{"id":"file-3","filename":"doc.txt"}"""))
        api.uploadFile("token-123", "doc.txt", "text/plain", "hello".toByteArray())
        assertEquals("/api/v1/files/?process=true", server.takeRequest().path)
    }

    @Test
    fun getFileProcessStatusParsesResponseAndMapsNotFound() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"status":"processing","error":null}"""))
        val status = api.getFileProcessStatus("token-123", "file/1?x")
        assertEquals("processing", status.status)
        assertNull(status.error)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/v1/files/file%2F1%3Fx/process/status", request.path)
        assertEquals("Bearer token-123", request.getHeader("Authorization"))

        server.enqueue(MockResponse().setBody("""{"status":"failed","error":"Unsupported file"}"""))
        val failed = api.getFileProcessStatus("token-123", "file-2")
        assertEquals("failed", failed.status)
        assertEquals("Unsupported file", failed.error)

        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"File not found"}"""))
        val notFound = runCatching { api.getFileProcessStatus("token-123", "missing") }.exceptionOrNull()
        assertTrue(notFound is ApiException)
        notFound as ApiException
        assertEquals(404, notFound.statusCode)
        assertEquals("File not found", notFound.detail)
    }

    @Test
    fun malformedConfigAndModelsResponsesThrowApiException() = runBlocking {
        server.enqueue(MockResponse().setBody("not json"))
        val configError = runCatching { api.getConfig("token") }.exceptionOrNull()
        assertTrue(configError is ApiException)
        assertEquals("The server returned unexpected configuration.", configError!!.message)

        listOf("not json", """{"data":"nope"}""", """{"data":123}""", """{"data":[{"info":{}}]}""").forEach { body ->
            server.enqueue(MockResponse().setBody(body))
            val modelError = runCatching { api.getModels("token") }.exceptionOrNull()
            assertTrue("expected ApiException for $body", modelError is ApiException)
            assertEquals("The server returned an unexpected model list.", modelError!!.message)
        }
    }

    @Test
    fun cancellingCoroutineCancelsInFlightCallPromptly() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val canceled = CompletableDeferred<Unit>()
        val client = OkHttpClient.Builder()
            .eventListener(object : EventListener() {
                override fun canceled(call: Call) {
                    canceled.complete(Unit)
                }
            })
            .build()
        val cancellableApi = OpenWebUiHttpApi(baseUrlProvider = { baseUrl }, client = client)
        val startedNanos = System.nanoTime()
        val error = runCatching {
            withTimeout(200) { cancellableApi.getChat("token", "chat-1") }
        }.exceptionOrNull()
        val elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000L
        assertTrue(error is TimeoutCancellationException)
        assertTrue("cancellation took ${elapsedMillis}ms", elapsedMillis < 2_000L)
        withTimeout(1_000) { canceled.await() }
    }

    private fun sampleChatRequest() = ChatCompletionRequest(
        model = "model-1",
        userMessage = UserMessageRequest(id = "user-msg", content = "Hello"),
        id = "assistant-msg",
        sessionId = "session-1",
    )
}
