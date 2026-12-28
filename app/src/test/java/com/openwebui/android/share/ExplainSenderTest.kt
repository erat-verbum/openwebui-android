package com.openwebui.android.share

import com.openwebui.android.auth.TokenProvider
import com.openwebui.android.net.ApiException
import com.openwebui.android.net.BackgroundTasksRequest
import com.openwebui.android.net.ChatCompletionRequest
import com.openwebui.android.net.ChatRunStarted
import com.openwebui.android.net.ChatSnapshot
import com.openwebui.android.net.FileProcessStatus
import com.openwebui.android.net.FreshChatModelProvider
import com.openwebui.android.net.FreshChatSelection
import com.openwebui.android.net.OpenWebUiApi
import com.openwebui.android.net.ServerCheckResult
import com.openwebui.android.net.UploadedFile
import com.openwebui.android.net.UploadedFileData
import com.openwebui.android.net.UploadedFileMeta
import com.openwebui.android.notify.PendingChat
import com.openwebui.android.notify.PendingChatTracker
import com.openwebui.android.notify.ReplyOutcome
import com.openwebui.android.notify.ReplyWatchStarter
import java.io.IOException
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ExplainSenderTest {
    @Test
    fun `explain text builds request and tracks reply`() = runTest {
        val f = Fixture(ids = listOf("user-id", "assistant-id", "session-id"))
        val result = f.sender.send(
            SharedContent.Text("Open WebUI is a chat UI", isLink = false),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Success("chat-1"), result)
        val (token, request) = f.api.startCalls.single()
        assertEquals("token-1", token)
        assertEquals("llama3", request.model)
        assertNull(request.features)
        assertNull(request.parentId)
        assertEquals("user-id", request.userMessage.id)
        assertEquals("user", request.userMessage.role)
        assertTrue(request.userMessage.content.contains("Open WebUI is a chat UI"))
        assertTrue(request.userMessage.content.contains("Explain this"))
        assertNull(request.userMessage.files)
        assertEquals(1_700_000_000L, request.userMessage.timestamp)
        assertEquals("assistant-id", request.id)
        assertEquals("session-id", request.sessionId)
        assertNull(request.files)
        assertEquals(BackgroundTasksRequest(), request.backgroundTasks)
        assertTrue(f.api.uploadCalls.isEmpty())
        assertEquals(listOf("chat-1" to ""), f.tracker.tracked)
        assertEquals(1, f.watch.starts)
    }

    @Test
    fun `request serializes explicit parent_id null and user message`() {
        val request = buildChatCompletionRequest(
            model = "m",
            content = "hello",
            fileItems = emptyList(),
            userMessageId = "u",
            assistantMessageId = "a",
            sessionId = "s",
            timestamp = 1_700_000_000L,
        )
        val json = Json { encodeDefaults = true }.encodeToString(request)
        assertTrue(json, json.contains("\"stream\":true"))
        assertTrue(json, json.contains("\"parent_id\":null"))
        assertTrue(json, json.contains("\"model\":\"m\""))
        assertTrue(json, json.contains("\"session_id\":\"s\""))
        assertTrue(json, json.contains("\"user_message\""))
        assertTrue(json, json.contains("\"content\":\"hello\""))
        assertTrue(json, json.contains("\"timestamp\":1700000000"))
        assertTrue(json, json.contains("\"title_generation\":true"))
        assertTrue(json, json.contains("\"follow_up_generation\":true"))
    }

    @Test
    fun `user message timestamp is current epoch seconds`() = runTest {
        val f = Fixture(ids = listOf("user-id", "assistant-id", "session-id"), nowSeconds = { 1_765_000_000L })
        val result = f.sender.send(SharedContent.Text("hello", isLink = false), ExplainMode.Explain)

        assertEquals(SendResult.Success("chat-1"), result)
        val request = f.api.startCalls.single().second
        assertEquals(1_765_000_000L, request.userMessage.timestamp)
    }

    @Test
    fun `pdf attachment uploads and builds web-ui file item`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        val attachment = SharedContent.Attachment(
            uriString = "content://downloads/1",
            mimeType = "application/pdf",
            displayName = "report.pdf",
        )
        val result = f.sender.send(attachment, ExplainMode.Explain)

        assertEquals(SendResult.Success("chat-1"), result)
        val upload = f.api.uploadCalls.single()
        assertEquals("token-1", upload.token)
        assertEquals("report.pdf", upload.fileName)
        assertEquals("application/pdf", upload.mimeType)
        assertArrayEquals("pdf-bytes".toByteArray(), upload.bytes)
        assertTrue(upload.process)
        assertEquals(listOf(attachment), f.loader.loaded)
        assertTrue(f.api.pollCalls.isEmpty())

        val request = f.api.startCalls.single().second
        val userFile = request.userMessage.files!!.single()
        assertEquals("file", userFile.string("type"))
        assertEquals("file-1", userFile.string("id"))
        assertEquals("file-1", userFile.string("url"))
        assertEquals("report.pdf", userFile.string("name"))
        assertEquals("collection-1", userFile.string("collection_name"))
        assertEquals("uploaded", userFile.string("status"))
        assertEquals("9", userFile.string("size"))
        assertEquals("", userFile.string("error"))
        assertEquals("item-id", userFile.string("itemId"))
        assertEquals("application/pdf", userFile.string("content_type"))

        val uploaded = userFile["file"] as JsonObject
        assertEquals("file-1", uploaded.string("id"))
        assertEquals("report.pdf", uploaded.string("filename"))
        val meta = uploaded["meta"] as JsonObject
        assertEquals("application/pdf", meta.string("content_type"))
        assertEquals("collection-1", meta.string("collection_name"))
        assertEquals("9", meta.string("size"))

        assertEquals(1, request.files!!.size)
        assertEquals("item-id", request.files!!.single().string("itemId"))
        assertTrue(request.userMessage.content.contains("Explain this"))
    }

    @Test
    fun `image attachment is in user message files but not top-level files`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        f.loader.result = AttachmentLoadResult.Ok("photo.png", "image/png", "png".toByteArray())
        f.api.onUpload = { _, name, mime, bytes, _ ->
            UploadedFile(
                id = "img-1",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "img-col", size = bytes.size.toLong()),
            )
        }
        val result = f.sender.send(
            SharedContent.Attachment("content://media/1", "image/png", "photo.png"),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Success("chat-1"), result)
        assertFalse(f.api.uploadCalls.single().process)
        val request = f.api.startCalls.single().second
        val userFile = request.userMessage.files!!.single()
        assertEquals("image/png", userFile.string("content_type"))
        assertEquals("img-1", userFile.string("id"))
        assertNull(request.files)
        assertTrue(request.userMessage.content.contains("Explain this"))
    }

    @Test
    fun `svg attachment is processed and included in top-level files`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        f.loader.result = AttachmentLoadResult.Ok("diagram.svg", "image/svg+xml", "<svg/>".toByteArray())
        f.api.onUpload = { _, name, mime, bytes, _ ->
            UploadedFile(
                id = "svg-1",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "svg-col", size = bytes.size.toLong()),
            )
        }
        val result = f.sender.send(
            SharedContent.Attachment("content://docs/diagram.svg", "image/svg+xml", "diagram.svg"),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Success("chat-1"), result)
        assertTrue(f.api.uploadCalls.single().process)
        val request = f.api.startCalls.single().second
        val userFile = request.userMessage.files!!.single()
        assertEquals("image/svg+xml", userFile.string("content_type"))
        assertEquals("item-id", userFile.string("itemId"))
        assertEquals(1, request.files!!.size)
        assertEquals("item-id", request.files!!.single().string("itemId"))
    }

    @Test
    fun `process flag mirrors web ui media and document rule`() {
        assertTrue(shouldProcessAttachment("application/pdf"))
        assertTrue(shouldProcessAttachment("text/csv"))
        assertTrue(shouldProcessAttachment("text/markdown"))
        assertTrue(shouldProcessAttachment("application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
        assertTrue(shouldProcessAttachment("image/svg+xml"))
        assertFalse(shouldProcessAttachment("image/png"))
        assertFalse(shouldProcessAttachment("image/jpeg; charset=binary"))
        assertFalse(shouldProcessAttachment("audio/mpeg"))
        assertFalse(shouldProcessAttachment("video/mp4"))
        assertTrue(isRasterImageContentType("image/png"))
        assertTrue(isRasterImageContentType("Image/JPEG; charset=binary"))
        assertFalse(isRasterImageContentType("image/svg+xml"))
        assertFalse(isRasterImageContentType("IMAGE/SVG+XML"))
        assertFalse(isRasterImageContentType("application/pdf"))
        assertFalse(isRasterImageContentType(null))
    }

    @Test
    fun `attachment without server meta uses fallbacks and keeps shared text`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        f.loader.result = AttachmentLoadResult.Ok("data.csv", "text/csv", "a,b".toByteArray())
        f.api.onUpload = { _, _, _, _, _ -> UploadedFile(id = "file-9", filename = "", meta = null) }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "text/csv", "data.csv"),
            ExplainMode.Explain,
            sharedText = "Summarize the columns",
        )

        assertEquals(SendResult.Success("chat-1"), result)
        val request = f.api.startCalls.single().second
        assertTrue(request.userMessage.content.contains("Explain this"))
        assertTrue(request.userMessage.content.contains("Summarize the columns"))
        val item = request.userMessage.files!!.single()
        assertEquals("file-9", item.string("url"))
        assertEquals("data.csv", item.string("name"))
        assertEquals("", item.string("collection_name"))
        assertEquals("text/csv", item.string("content_type"))
        assertEquals("3", item.string("size"))
        val uploaded = item["file"] as JsonObject
        assertEquals("data.csv", uploaded.string("filename"))
        val meta = uploaded["meta"] as JsonObject
        assertNull(meta.string("content_type"))
        assertNull(meta.string("collection_name"))
        assertEquals("3", meta.string("size"))
        assertEquals(1, request.files!!.size)
    }

    @Test
    fun `full upload response is preserved as file object`() = runTest {
        val raw = buildJsonObject {
            put("id", "file-1")
            put("filename", "report.pdf")
            put("hash", "sha256-abc123")
            put("collection_name", "col-1")
            put(
                "meta",
                buildJsonObject {
                    put("name", "report.pdf")
                    put("content_type", "application/pdf")
                    put("collection_name", "col-1")
                    put("size", 9)
                },
            )
            put("data", buildJsonObject { put("status", "completed") })
        }
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        f.api.onUpload = { _, name, mime, bytes, _ ->
            UploadedFile(
                id = "file-1",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "col-1", size = bytes.size.toLong()),
                data = UploadedFileData(status = "completed"),
                raw = raw,
            )
        }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Success("chat-1"), result)
        val item = f.api.startCalls.single().second.userMessage.files!!.single()
        val file = item["file"] as JsonObject
        assertEquals("sha256-abc123", file.string("hash"))
        assertEquals("report.pdf", (file["meta"] as JsonObject).string("name"))
        assertEquals(raw, file)
    }

    @Test
    fun `question with attachment sends the question as content`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Question("  What is the total?  "),
        )

        assertEquals(SendResult.Success("chat-1"), result)
        val request = f.api.startCalls.single().second
        assertEquals("What is the total?", request.userMessage.content)
        assertEquals(1, request.userMessage.files!!.size)
        assertEquals(1, request.files!!.size)
    }

    @Test
    fun `question with attachment includes trimmed shared caption`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Question("What is the total?"),
            sharedText = "  Focus on page 2  ",
        )

        assertEquals(SendResult.Success("chat-1"), result)
        val content = f.api.startCalls.single().second.userMessage.content
        assertTrue(content.contains("What is the total?"))
        assertTrue(content.contains("Focus on page 2"))
        assertFalse(content.contains("  Focus on page 2  "))
        assertEquals(PromptTemplates.askWithAttachment("What is the total?", "  Focus on page 2  "), content)
    }

    @Test
    fun `blank question is rejected before resolving model or loading file`() = runTest {
        val f = Fixture(ids = listOf("unused"))
        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Question("   "),
        )

        assertEquals(SendResult.Failure("Type a question first."), result)
        assertEquals(0, f.resolveCount)
        assertTrue(f.loader.loaded.isEmpty())
        assertTrue(f.api.uploadCalls.isEmpty())
        assertTrue(f.api.startCalls.isEmpty())
        assertTrue(f.tracker.tracked.isEmpty())
        assertEquals(0, f.watch.starts)
    }

    @Test
    fun `no model is a failure and nothing is uploaded or started`() = runTest {
        val f = Fixture(model = null, ids = listOf("unused"))
        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Failure("No model is available on the server."), result)
        assertEquals(1, f.resolveCount)
        assertTrue(f.loader.loaded.isEmpty())
        assertTrue(f.api.uploadCalls.isEmpty())
        assertTrue(f.api.startCalls.isEmpty())
        assertTrue(f.tracker.tracked.isEmpty())
        assertEquals(0, f.watch.starts)
    }

    @Test
    fun `model is resolved fresh on every send`() = runTest {
        val f = Fixture(model = "model-a", ids = listOf("u1", "a1", "s1", "u2", "a2", "s2"))
        f.sender.send(SharedContent.Text("first", isLink = false), ExplainMode.Explain)
        f.model = "model-b"
        f.sender.send(SharedContent.Text("second", isLink = false), ExplainMode.Explain)

        assertEquals(2, f.resolveCount)
        assertEquals(listOf("model-a", "model-b"), f.api.startCalls.map { it.second.model })
    }

    @Test
    fun `fresh-chat web search default enables the feature for link shares`() = runTest {
        val f = Fixture(
            webSearchByDefault = true,
            ids = listOf("u1", "a1", "s1"),
        )
        val result = f.sender.send(
            SharedContent.Text("https://example.com/article", isLink = true),
            ExplainMode.Summarize,
        )

        assertEquals(SendResult.Success("chat-1"), result)
        val request = f.api.startCalls.single().second
        assertEquals(true, request.features?.webSearch)
        val json = Json { encodeDefaults = true }.encodeToString(request)
        assertTrue(json, json.contains("\"features\":{\"web_search\":true}"))
    }

    @Test
    fun `web search feature is omitted when fresh chat would leave it off`() = runTest {
        val f = Fixture(ids = listOf("u1", "a1", "s1"))
        f.sender.send(
            SharedContent.Text("https://example.com/article", isLink = true),
            ExplainMode.Summarize,
        )

        val request = f.api.startCalls.single().second
        assertNull(request.features)
    }

    @Test
    fun `zero byte attachment is rejected before upload`() = runTest {
        val f = Fixture(ids = listOf("unused"))
        f.loader.result = AttachmentLoadResult.Ok("empty.pdf", "application/pdf", ByteArray(0))

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "empty.pdf"),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Failure("This file is empty."), result)
        assertTrue(f.api.uploadCalls.isEmpty())
        assertTrue(f.api.startCalls.isEmpty())
        assertTrue(f.tracker.tracked.isEmpty())
        assertEquals(0, f.watch.starts)
    }

    @Test
    fun `attachment loader runs on io dispatcher`() = runTest {
        val dispatcher = Executors
            .newSingleThreadExecutor { runnable -> Thread(runnable, "share-loader-test") }
            .asCoroutineDispatcher()
        try {
            val f = Fixture(
                ids = listOf("item-id", "user-id", "assistant-id", "session-id"),
                ioDispatcher = dispatcher,
            )
            val result = f.sender.send(
                SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
                ExplainMode.Explain,
            )
            assertEquals(SendResult.Success("chat-1"), result)
            assertEquals("share-loader-test", f.loader.loadThreadName)
        } finally {
            dispatcher.close()
        }
    }

    @Test
    fun `unexpected loader exception returns failure`() = runTest {
        val f = Fixture(ids = listOf("unused"))
        f.loader.throwOnLoad = IllegalStateException("boom")

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertTrue(result is SendResult.Failure)
        assertTrue((result as SendResult.Failure).message.isNotBlank())
        assertTrue(f.api.uploadCalls.isEmpty())
        assertTrue(f.api.startCalls.isEmpty())
        assertTrue(f.tracker.tracked.isEmpty())
    }

    @Test
    fun `cancellation during attachment load is rethrown`() = runTest {
        val f = Fixture(ids = listOf("unused"))
        f.loader.throwOnLoad = CancellationException("cancelled")

        try {
            f.sender.send(
                SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
                ExplainMode.Explain,
            )
            fail("Expected CancellationException")
        } catch (e: CancellationException) {
            assertEquals("cancelled", e.message)
        }
        assertTrue(f.api.uploadCalls.isEmpty())
    }

    @Test
    fun `upload unauthorized refreshes token and retries once`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        f.api.onUpload = { token, name, mime, bytes, _ ->
            if (token == "token-1") throw ApiException(401, "Invalid token")
            UploadedFile(
                id = "file-2",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "col", size = bytes.size.toLong()),
            )
        }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Success("chat-1"), result)
        assertEquals(listOf("token-1", "token-2"), f.api.uploadCalls.map { it.token })
        assertEquals(listOf("token-1"), f.tokenProvider.unauthorized)
        assertEquals("token-2", f.api.startCalls.single().first)
        assertEquals(listOf("chat-1" to ""), f.tracker.tracked)
        assertEquals(1, f.watch.starts)
    }

    @Test
    fun `upload unauthorized with empty detail refreshes and retries once`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        f.api.onUpload = { token, name, mime, bytes, _ ->
            if (token == "token-1") throw ApiException(401, "")
            UploadedFile(
                id = "file-2",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "col", size = bytes.size.toLong()),
            )
        }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Success("chat-1"), result)
        assertEquals(listOf("token-1", "token-2"), f.api.uploadCalls.map { it.token })
        assertEquals(listOf("token-1"), f.tokenProvider.unauthorized)
    }

    @Test
    fun `upload unauthorized retries only once then fails without pending chat`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        f.api.onUpload = { _, _, _, _, _ -> throw ApiException(401, "Invalid token") }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertTrue(result is SendResult.Failure)
        assertEquals(listOf("token-1", "token-2"), f.api.uploadCalls.map { it.token })
        assertEquals(listOf("token-1"), f.tokenProvider.unauthorized)
        assertTrue(f.api.startCalls.isEmpty())
        assertTrue(f.tracker.tracked.isEmpty())
        assertEquals(0, f.watch.starts)
    }

    @Test
    fun `io exception with 401 text does not trigger token refresh`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        f.api.onUpload = { _, _, _, _, _ -> throw IOException("HTTP 401 Unauthorized") }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertTrue(result is SendResult.Failure)
        assertEquals(1, f.api.uploadCalls.size)
        assertTrue(f.tokenProvider.unauthorized.isEmpty())
        assertTrue(f.api.startCalls.isEmpty())
        assertTrue(f.tracker.tracked.isEmpty())
    }

    @Test
    fun `non-401 api exception message is shown to the user`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        f.api.onUpload = { _, _, _, _, _ ->
            throw ApiException(400, "File type not allowed", detail = "File type not allowed")
        }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Failure("File type not allowed"), result)
    }

    @Test
    fun `pending upload polls until processing completes`() = runTest {
        val delays = mutableListOf<Long>()
        val f = Fixture(
            ids = listOf("item-id", "user-id", "assistant-id", "session-id"),
            pollDelay = { delays += it },
        )
        f.api.onUpload = { _, name, mime, bytes, _ ->
            UploadedFile(
                id = "file-1",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "collection-1", size = bytes.size.toLong()),
                data = UploadedFileData(status = "pending"),
            )
        }
        val statuses = ArrayDeque(
            listOf(
                FileProcessStatus(status = "processing"),
                FileProcessStatus(status = "completed"),
            ),
        )
        f.api.onStatus = { _, _ -> statuses.removeFirst() }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Success("chat-1"), result)
        assertEquals(listOf(500L, 1000L), delays)
        assertEquals(listOf("token-1", "token-1"), f.api.pollCalls.map { it.first })
        assertEquals(listOf("file-1", "file-1"), f.api.pollCalls.map { it.second })
        assertEquals(1, f.api.startCalls.size)
        assertEquals(listOf("chat-1" to ""), f.tracker.tracked)
    }

    @Test
    fun `already failed upload processing returns failure without starting chat`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        f.api.onUpload = { _, name, mime, bytes, _ ->
            UploadedFile(
                id = "file-1",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "collection-1", size = bytes.size.toLong()),
                data = UploadedFileData(status = "failed", error = "OCR failed"),
            )
        }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Failure("Couldn't process the file: OCR failed"), result)
        assertTrue(f.api.pollCalls.isEmpty())
        assertTrue(f.api.startCalls.isEmpty())
        assertTrue(f.tracker.tracked.isEmpty())
        assertEquals(0, f.watch.starts)
    }

    @Test
    fun `processing failure from status poll returns failure without starting chat`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        f.api.onUpload = { _, name, mime, bytes, _ ->
            UploadedFile(
                id = "file-1",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "collection-1", size = bytes.size.toLong()),
                data = UploadedFileData(status = "pending"),
            )
        }
        f.api.onStatus = { _, _ -> FileProcessStatus(status = "failed", error = "Unreadable PDF") }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Failure("Couldn't process the file: Unreadable PDF"), result)
        assertTrue(f.api.startCalls.isEmpty())
        assertTrue(f.tracker.tracked.isEmpty())
        assertEquals(0, f.watch.starts)
    }

    @Test
    fun `processing timeout returns failure without starting chat`() = runTest {
        val f = Fixture(
            ids = listOf("item-id", "user-id", "assistant-id", "session-id"),
            pollTimeoutMillis = 1500L,
        )
        f.api.onUpload = { _, name, mime, bytes, _ ->
            UploadedFile(
                id = "file-1",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "collection-1", size = bytes.size.toLong()),
                data = UploadedFileData(status = "pending"),
            )
        }
        f.api.onStatus = { _, _ -> FileProcessStatus(status = "processing") }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertTrue(result is SendResult.Failure)
        assertTrue((result as SendResult.Failure).message.contains("too long"))
        assertEquals(2, f.api.pollCalls.size)
        assertTrue(f.api.startCalls.isEmpty())
        assertTrue(f.tracker.tracked.isEmpty())
        assertEquals(0, f.watch.starts)
    }

    @Test
    fun `transient status poll errors are retried until completed`() = runTest {
        val delays = mutableListOf<Long>()
        val f = Fixture(
            ids = listOf("item-id", "user-id", "assistant-id", "session-id"),
            pollDelay = { delays += it },
        )
        f.api.onUpload = { _, name, mime, bytes, _ ->
            UploadedFile(
                id = "file-1",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "collection-1", size = bytes.size.toLong()),
                data = UploadedFileData(status = "pending"),
            )
        }
        val responses = ArrayDeque<() -> FileProcessStatus>(
            listOf(
                { throw ApiException(500, "Server error") },
                { throw IOException("timeout") },
                { FileProcessStatus(status = "completed") },
            ),
        )
        f.api.onStatus = { _, _ -> responses.removeFirst().invoke() }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Success("chat-1"), result)
        assertEquals(listOf(500L, 1000L, 2000L), delays)
        assertEquals(3, f.api.pollCalls.size)
        assertTrue(f.tokenProvider.unauthorized.isEmpty())
        assertEquals(1, f.api.startCalls.size)
    }

    @Test
    fun `repeated transient status poll errors time out with existing message`() = runTest {
        val delays = mutableListOf<Long>()
        val f = Fixture(
            ids = listOf("item-id", "user-id", "assistant-id", "session-id"),
            pollDelay = { delays += it },
            pollTimeoutMillis = 1500L,
        )
        f.api.onUpload = { _, name, mime, bytes, _ ->
            UploadedFile(
                id = "file-1",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "collection-1", size = bytes.size.toLong()),
                data = UploadedFileData(status = "pending"),
            )
        }
        f.api.onStatus = { _, _ -> throw ApiException(503, "Busy") }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertEquals(
            SendResult.Failure("The server took too long to process the file. Try again."),
            result,
        )
        assertEquals(listOf(500L, 1000L), delays)
        assertEquals(2, f.api.pollCalls.size)
        assertTrue(f.api.startCalls.isEmpty())
    }

    @Test
    fun `unrecoverable unauthorized status poll fails immediately`() = runTest {
        val delays = mutableListOf<Long>()
        val f = Fixture(
            ids = listOf("item-id", "user-id", "assistant-id", "session-id"),
            pollDelay = { delays += it },
        )
        f.api.onUpload = { _, name, mime, bytes, _ ->
            UploadedFile(
                id = "file-1",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "collection-1", size = bytes.size.toLong()),
                data = UploadedFileData(status = "pending"),
            )
        }
        f.api.onStatus = { _, _ -> throw ApiException(401, "Invalid token") }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertTrue(result is SendResult.Failure)
        assertEquals(listOf(500L), delays)
        assertEquals(listOf("token-1", "token-2"), f.api.pollCalls.map { it.first })
        assertEquals(listOf("token-1"), f.tokenProvider.unauthorized)
        assertTrue(f.api.startCalls.isEmpty())
    }

    @Test
    fun `cancellation during status polling is rethrown`() = runTest {
        val f = Fixture(
            ids = listOf("item-id", "user-id", "assistant-id", "session-id"),
            pollDelay = { throw CancellationException("cancelled") },
        )
        f.api.onUpload = { _, name, mime, bytes, _ ->
            UploadedFile(
                id = "file-1",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "collection-1", size = bytes.size.toLong()),
                data = UploadedFileData(status = "pending"),
            )
        }

        try {
            f.sender.send(
                SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
                ExplainMode.Explain,
            )
            fail("Expected CancellationException")
        } catch (e: CancellationException) {
            assertEquals("cancelled", e.message)
        }
        assertTrue(f.api.pollCalls.isEmpty())
        assertTrue(f.api.startCalls.isEmpty())
    }

    @Test
    fun `slow status call counts toward wall-clock processing deadline`() = runTest {
        var clock = 0L
        val f = Fixture(
            ids = listOf("item-id", "user-id", "assistant-id", "session-id"),
            pollTimeoutMillis = 5_000L,
            pollNowMillis = { clock },
        )
        f.api.onUpload = { _, name, mime, bytes, _ ->
            UploadedFile(
                id = "file-1",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "collection-1", size = bytes.size.toLong()),
                data = UploadedFileData(status = "pending"),
            )
        }
        f.api.onStatus = { _, _ ->
            clock += 10_000L
            FileProcessStatus(status = "processing")
        }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertEquals(
            SendResult.Failure("The server took too long to process the file. Try again."),
            result,
        )
        assertEquals(1, f.api.pollCalls.size)
        assertTrue(f.api.startCalls.isEmpty())
    }

    @Test
    fun `default poll timeout allows slow file processing`() {
        assertEquals(5L * 60L * 1000L, POLL_TIMEOUT_MILLIS)
    }

    @Test
    fun `status poll unauthorized refreshes token and retries once`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        f.api.onUpload = { _, name, mime, bytes, _ ->
            UploadedFile(
                id = "file-1",
                filename = name,
                meta = UploadedFileMeta(content_type = mime, collection_name = "collection-1", size = bytes.size.toLong()),
                data = UploadedFileData(status = "pending"),
            )
        }
        f.api.onStatus = { token, _ ->
            if (token == "token-1") throw ApiException(401, "Invalid token")
            FileProcessStatus(status = "completed")
        }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Success("chat-1"), result)
        assertEquals(listOf("token-1", "token-2"), f.api.pollCalls.map { it.first })
        assertEquals(listOf("token-1"), f.tokenProvider.unauthorized)
        assertEquals("token-2", f.api.startCalls.single().first)
        assertEquals(listOf("chat-1" to ""), f.tracker.tracked)
    }

    @Test
    fun `attachment read error fails before uploading`() = runTest {
        val f = Fixture(ids = listOf("unused"))
        f.loader.result = AttachmentLoadResult.Error("Couldn't read the shared file.")

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertEquals(SendResult.Failure("Couldn't read the shared file."), result)
        assertTrue(f.api.uploadCalls.isEmpty())
        assertTrue(f.api.startCalls.isEmpty())
        assertTrue(f.tracker.tracked.isEmpty())
    }

    @Test
    fun `start failure after upload leaves no pending chat or watcher`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        f.api.onStart = { _, _ -> throw IOException("network down") }

        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Explain,
        )

        assertTrue(result is SendResult.Failure)
        assertEquals(1, f.api.uploadCalls.size)
        assertEquals(1, f.api.startCalls.size)
        assertTrue(f.tracker.tracked.isEmpty())
        assertEquals(0, f.watch.starts)
    }

    @Test
    fun `start unauthorized refreshes token and retries once`() = runTest {
        val f = Fixture(ids = listOf("user-id", "assistant-id", "session-id"))
        var attempts = 0
        f.api.onStart = { _, _ ->
            attempts++
            if (attempts == 1) throw ApiException(401, "Invalid token")
            ChatRunStarted(status = true, runIds = listOf("run-2"), chatId = "chat-2")
        }

        val result = f.sender.send(SharedContent.Text("hello", isLink = false), ExplainMode.Explain)

        assertEquals(SendResult.Success("chat-2"), result)
        assertEquals(listOf("token-1", "token-2"), f.api.startCalls.map { it.first })
        assertEquals(listOf("token-1"), f.tokenProvider.unauthorized)
        assertEquals(listOf("chat-2" to ""), f.tracker.tracked)
        assertEquals(1, f.watch.starts)
    }

    @Test
    fun `start unauthorized with empty detail refreshes and retries once`() = runTest {
        val f = Fixture(ids = listOf("user-id", "assistant-id", "session-id"))
        var attempts = 0
        f.api.onStart = { _, _ ->
            attempts++
            if (attempts == 1) throw ApiException(401, "")
            ChatRunStarted(status = true, runIds = listOf("run-2"), chatId = "chat-2")
        }

        val result = f.sender.send(SharedContent.Text("hello", isLink = false), ExplainMode.Explain)

        assertEquals(SendResult.Success("chat-2"), result)
        assertEquals(listOf("token-1", "token-2"), f.api.startCalls.map { it.first })
        assertEquals(listOf("token-1"), f.tokenProvider.unauthorized)
    }

    @Test
    fun `missing session token fails without calling api`() = runTest {
        val f = Fixture(ids = listOf("user-id", "assistant-id", "session-id"))
        f.tokenProvider.token = null

        val result = f.sender.send(SharedContent.Text("hello", isLink = false), ExplainMode.Explain)

        assertEquals(SendResult.Failure("Your session has expired. Sign in again."), result)
        assertTrue(f.api.startCalls.isEmpty())
        assertTrue(f.tracker.tracked.isEmpty())
    }

    @Test
    fun `blank chat id from server is a failure and not tracked`() = runTest {
        val f = Fixture(ids = listOf("user-id", "assistant-id", "session-id"))
        f.api.onStart = { _, _ -> ChatRunStarted(status = true, runIds = emptyList(), chatId = "") }

        val result = f.sender.send(SharedContent.Text("hello", isLink = false), ExplainMode.Explain)

        assertTrue(result is SendResult.Failure)
        assertTrue(f.tracker.tracked.isEmpty())
        assertEquals(0, f.watch.starts)
    }

    @Test
    fun `notifications off skips tracking and watcher start`() = runTest {
        val f = Fixture(
            ids = listOf("user-id", "assistant-id", "session-id"),
            canWatchReplies = { false },
        )

        val result = f.sender.send(SharedContent.Text("hello", isLink = false), ExplainMode.Explain)

        assertEquals(SendResult.Success("chat-1"), result)
        assertEquals(1, f.api.startCalls.size)
        assertTrue(f.tracker.tracked.isEmpty())
        assertEquals(0, f.watch.starts)
    }

    @Test
    fun `watcher start failure still succeeds and keeps pending chat tracked`() = runTest {
        val f = Fixture(ids = listOf("user-id", "assistant-id", "session-id"))
        f.watch.error = IllegalStateException("ForegroundServiceStartNotAllowedException")

        val result = f.sender.send(SharedContent.Text("hello", isLink = false), ExplainMode.Explain)

        assertEquals(SendResult.Success("chat-1"), result)
        assertEquals(listOf("chat-1" to ""), f.tracker.tracked)
        assertEquals(1, f.watch.starts)
    }

    @Test
    fun `ask with text content sends the question as message`() = runTest {
        val f = Fixture(ids = listOf("user-id", "assistant-id", "session-id"))
        val result = f.sender.send(
            SharedContent.Text("shared context", isLink = false),
            ExplainMode.Question("Why does this matter?"),
        )

        assertEquals(SendResult.Success("chat-1"), result)
        val request = f.api.startCalls.single().second
        assertEquals("Why does this matter?", request.userMessage.content)
        assertNull(request.userMessage.files)
        assertTrue(f.api.uploadCalls.isEmpty())
    }

    @Test
    fun `summarize text uses summarize prompt and tracks reply`() = runTest {
        val f = Fixture(ids = listOf("user-id", "assistant-id", "session-id"))
        val result = f.sender.send(
            SharedContent.Text("A long shared article.", isLink = false),
            ExplainMode.Summarize,
        )

        assertEquals(SendResult.Success("chat-1"), result)
        val request = f.api.startCalls.single().second
        assertEquals("> A long shared article.\n\n${PromptTemplates.DEFAULT_SUMMARIZE_PROMPT}", request.userMessage.content)
        assertNull(request.userMessage.files)
        assertEquals(listOf("chat-1" to ""), f.tracker.tracked)
        assertEquals(1, f.watch.starts)
    }

    @Test
    fun `summarize attachment uploads file and uses summarize prompt with caption`() = runTest {
        val f = Fixture(ids = listOf("item-id", "user-id", "assistant-id", "session-id"))
        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Summarize,
            sharedText = "  Keep it short  ",
        )

        assertEquals(SendResult.Success("chat-1"), result)
        val request = f.api.startCalls.single().second
        assertEquals("> Keep it short\n\n${PromptTemplates.DEFAULT_SUMMARIZE_PROMPT}", request.userMessage.content)
        assertEquals(1, request.userMessage.files!!.size)
        assertEquals(1, request.files!!.size)
    }

    @Test
    fun `translate text uses configured language and tracks reply`() = runTest {
        val f = Fixture(
            ids = listOf("user-id", "assistant-id", "session-id"),
            promptProvider = { SharePrompts(translateLanguage = "  German  ") },
        )
        val result = f.sender.send(
            SharedContent.Text("Good morning", isLink = false),
            ExplainMode.Translate,
        )

        assertEquals(SendResult.Success("chat-1"), result)
        val request = f.api.startCalls.single().second
        assertEquals(
            "> Good morning\n\n${PromptTemplates.translateInstruction("German")}",
            request.userMessage.content,
        )
        assertNull(request.userMessage.files)
        assertEquals(listOf("chat-1" to ""), f.tracker.tracked)
        assertEquals(1, f.watch.starts)
    }

    @Test
    fun `translate attachment uploads file and uses language prompt with caption`() = runTest {
        val f = Fixture(
            ids = listOf("item-id", "user-id", "assistant-id", "session-id"),
            promptProvider = { SharePrompts(translateLanguage = "French") },
        )
        val result = f.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Translate,
            sharedText = "  A caption  ",
        )

        assertEquals(SendResult.Success("chat-1"), result)
        val request = f.api.startCalls.single().second
        assertEquals(
            "> A caption\n\n${PromptTemplates.translateInstruction("French")}",
            request.userMessage.content,
        )
        assertEquals(1, request.userMessage.files!!.size)
        assertEquals(1, request.files!!.size)
    }

    @Test
    fun `custom explain and summarize prompts are used for text and attachments`() = runTest {
        val prompts = SharePrompts(
            explain = "  Explain for a child:  ",
            summarize = "  Give 3 bullet points:  ",
        )
        val f1 = Fixture(
            ids = listOf("user-id", "assistant-id", "session-id"),
            promptProvider = { prompts },
        )
        val explain = f1.sender.send(
            SharedContent.Text("Some content", isLink = false),
            ExplainMode.Explain,
        )
        assertEquals(SendResult.Success("chat-1"), explain)
        assertEquals(
            "> Some content\n\nExplain for a child:",
            f1.api.startCalls.single().second.userMessage.content,
        )

        val f2 = Fixture(
            ids = listOf("item-id", "user-id", "assistant-id", "session-id"),
            promptProvider = { prompts },
        )
        val summarize = f2.sender.send(
            SharedContent.Attachment("content://docs/1", "application/pdf", "report.pdf"),
            ExplainMode.Summarize,
        )
        assertEquals(SendResult.Success("chat-1"), summarize)
        assertEquals(
            "Give 3 bullet points:",
            f2.api.startCalls.single().second.userMessage.content,
        )

        val f3 = Fixture(
            ids = listOf("user-id", "assistant-id", "session-id"),
            promptProvider = { SharePrompts(explain = "   ", summarize = "") },
        )
        val fallback = f3.sender.send(
            SharedContent.Text("Fallback content", isLink = false),
            ExplainMode.Summarize,
        )
        assertEquals(SendResult.Success("chat-1"), fallback)
        assertEquals(
            "> Fallback content\n\n${PromptTemplates.DEFAULT_SUMMARIZE_PROMPT}",
            f3.api.startCalls.single().second.userMessage.content,
        )
    }

    @Test
    fun `prompt provider failure falls back to default prompts`() = runTest {
        val f = Fixture(
            ids = listOf("user-id", "assistant-id", "session-id"),
            promptProvider = { throw IllegalStateException("settings unavailable") },
        )
        val result = f.sender.send(
            SharedContent.Text("Some content", isLink = false),
            ExplainMode.Explain,
        )
        assertEquals(SendResult.Success("chat-1"), result)
        assertEquals(
            "> Some content\n\n${PromptTemplates.DEFAULT_EXPLAIN_PROMPT}",
            f.api.startCalls.single().second.userMessage.content,
        )
    }
}

private class Fixture(
    var model: String? = "llama3",
    var webSearchByDefault: Boolean = false,
    ids: List<String> = emptyList(),
    canWatchReplies: suspend () -> Boolean = { true },
    ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    pollDelay: suspend (Long) -> Unit = {},
    pollTimeoutMillis: Long = 60_000L,
    pollNowMillis: (() -> Long)? = null,
    nowSeconds: () -> Long = { 1_700_000_000L },
    promptProvider: suspend () -> SharePrompts = { SharePrompts() },
) {
    val tokenProvider = FakeTokenProvider()
    val api = FakeApi()
    var resolveCount = 0
    val modelProvider = FreshChatModelProvider {
        resolveCount++
        model?.let { FreshChatSelection(it, webSearchByDefault) }
    }
    val tracker = FakePendingTracker()
    val watch = FakeWatchStarter()
    val loader = FakeAttachmentLoader()
    private val idQueue = ArrayDeque(ids)
    private var syntheticPollNow = 0L
    private val pollNow: () -> Long = pollNowMillis ?: { syntheticPollNow }
    private val effectivePollDelay: suspend (Long) -> Unit = { millis ->
        syntheticPollNow += millis
        pollDelay(millis)
    }
    val sender = ExplainSender(
        tokenProvider = tokenProvider,
        api = api,
        modelProvider = modelProvider,
        pendingTracker = tracker,
        replyWatchStarter = watch,
        attachmentLoader = loader,
        newId = {
            check(idQueue.isNotEmpty()) { "Test ran out of ids" }
            idQueue.removeFirst()
        },
        ioDispatcher = ioDispatcher,
        pollDelay = effectivePollDelay,
        pollTimeoutMillis = pollTimeoutMillis,
        pollNowMillis = pollNow,
        canWatchReplies = canWatchReplies,
        nowSeconds = nowSeconds,
        promptProvider = promptProvider,
    )
}

private class FakeTokenProvider(
    var token: String? = "token-1",
    private val refreshedToken: String = "token-2",
) : TokenProvider {
    val unauthorized = mutableListOf<String?>()

    override suspend fun accessToken(forceRefresh: Boolean): String? {
        if (forceRefresh) token = refreshedToken
        return token
    }

    override suspend fun onUnauthorized(failedToken: String?) {
        unauthorized += failedToken
        if (failedToken == token) token = refreshedToken
    }
}

private class UploadCall(
    val token: String,
    val fileName: String,
    val mimeType: String,
    val bytes: ByteArray,
    val process: Boolean,
)

private class FakeApi : OpenWebUiApi {
    val uploadCalls = mutableListOf<UploadCall>()
    val startCalls = mutableListOf<Pair<String, ChatCompletionRequest>>()
    val pollCalls = mutableListOf<Pair<String, String>>()

    var onUpload: (String, String, String, ByteArray, Boolean) -> UploadedFile =
        { _, name, mime, bytes, _ ->
            UploadedFile(
                id = "file-1",
                filename = name,
                meta = UploadedFileMeta(
                    content_type = mime,
                    collection_name = "collection-1",
                    size = bytes.size.toLong(),
                ),
            )
        }

    var onStart: (String, ChatCompletionRequest) -> ChatRunStarted = { _, _ ->
        ChatRunStarted(status = true, runIds = listOf("run-1"), chatId = "chat-1")
    }

    var onStatus: (String, String) -> FileProcessStatus = { _, _ ->
        FileProcessStatus(status = "completed")
    }

    override suspend fun checkServer(baseUrl: String): ServerCheckResult = error("unused")

    override suspend fun uploadFile(
        accessToken: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        process: Boolean,
    ): UploadedFile {
        uploadCalls += UploadCall(accessToken, fileName, mimeType, bytes, process)
        return onUpload(accessToken, fileName, mimeType, bytes, process)
    }

    override suspend fun getFileProcessStatus(accessToken: String, fileId: String): FileProcessStatus {
        pollCalls += accessToken to fileId
        return onStatus(accessToken, fileId)
    }

    override suspend fun startChatCompletion(
        accessToken: String,
        request: ChatCompletionRequest,
    ): ChatRunStarted {
        startCalls += accessToken to request
        return onStart(accessToken, request)
    }

    override suspend fun getChat(accessToken: String, chatId: String): ChatSnapshot = error("unused")
}

private class FakeAttachmentLoader : AttachmentLoader {
    var result: AttachmentLoadResult = AttachmentLoadResult.Ok(
        fileName = "report.pdf",
        mimeType = "application/pdf",
        bytes = "pdf-bytes".toByteArray(),
    )
    var throwOnLoad: Throwable? = null
    var loadThreadName: String? = null
    val loaded = mutableListOf<SharedContent.Attachment>()

    override fun load(attachment: SharedContent.Attachment): AttachmentLoadResult {
        loadThreadName = Thread.currentThread().name
        loaded += attachment
        throwOnLoad?.let { throw it }
        return result
    }
}

private class FakePendingTracker : PendingChatTracker {
    val tracked = mutableListOf<Pair<String, String>>()
    private val _pending = MutableStateFlow<List<PendingChat>>(emptyList())
    private val _outcomes = MutableSharedFlow<ReplyOutcome>()

    override val pending: StateFlow<List<PendingChat>> = _pending
    override val outcomes: SharedFlow<ReplyOutcome> = _outcomes

    override fun track(chatId: String, title: String) {
        tracked += chatId to title
        _pending.value = _pending.value + PendingChat(chatId, title, 0L)
    }

    override fun updateTitle(chatId: String, title: String) = Unit
    override fun complete(chatId: String, replyText: String): Boolean = false
    override fun fail(chatId: String, error: String): Boolean = false
    override fun cancel(chatId: String): Boolean = false
    override fun sweep(nowMillis: Long) = Unit
    override fun clear() {
        tracked.clear()
    }
}

private class FakeWatchStarter : ReplyWatchStarter {
    var starts = 0
    var error: Throwable? = null
    override fun start() {
        starts++
        error?.let { throw it }
    }
}

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull
