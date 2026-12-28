package com.openwebui.android.share

import com.openwebui.android.auth.TokenProvider
import com.openwebui.android.net.ApiException
import com.openwebui.android.net.BackgroundTasksRequest
import com.openwebui.android.net.ChatCompletionRequest
import com.openwebui.android.net.ChatFeaturesRequest
import com.openwebui.android.net.ChatRunStarted
import com.openwebui.android.net.FreshChatModelProvider
import com.openwebui.android.net.OpenWebUiApi
import com.openwebui.android.net.UploadedFile
import com.openwebui.android.net.UserMessageRequest
import com.openwebui.android.net.isUnauthorizedError
import com.openwebui.android.notify.PendingChatTracker
import com.openwebui.android.notify.ReplyWatchStarter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** What the user chose from a share target or Ask question (R7, R18). */
sealed interface ExplainMode {
    data object Explain : ExplainMode
    data object Summarize : ExplainMode
    data object Translate : ExplainMode
    data class Question(val question: String) : ExplainMode
}

sealed interface SendResult {
    data class Success(val chatId: String) : SendResult
    data class Failure(val message: String) : SendResult
}

/**
 * Starts a new Open WebUI chat from shared content through the native API (D6).
 * Nothing about the resolved model or chat is persisted here (R10).
 */
class ExplainSender(
    private val tokenProvider: TokenProvider,
    private val api: OpenWebUiApi,
    private val modelProvider: FreshChatModelProvider,
    private val pendingTracker: PendingChatTracker,
    private val replyWatchStarter: ReplyWatchStarter,
    private val attachmentLoader: AttachmentLoader,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pollDelay: suspend (Long) -> Unit = { delay(it) },
    private val pollTimeoutMillis: Long = POLL_TIMEOUT_MILLIS,
    private val canWatchReplies: suspend () -> Boolean = { true },
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
    private val pollNowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val promptProvider: suspend () -> SharePrompts = { SharePrompts() },
) {
    suspend fun send(
        content: SharedContent,
        mode: ExplainMode,
        sharedText: String? = null,
    ): SendResult = try {
        sendInternal(content, mode, sharedText)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        SendResult.Failure(unexpectedFailureMessage(e))
    }

    private suspend fun sendInternal(
        content: SharedContent,
        mode: ExplainMode,
        sharedText: String?,
    ): SendResult {
        val question = when (mode) {
            ExplainMode.Explain, ExplainMode.Summarize, ExplainMode.Translate -> null
            is ExplainMode.Question -> PromptTemplates.cleanQuestion(mode.question)
                ?: return SendResult.Failure(PromptTemplates.BLANK_QUESTION)
        }
        val prompts = if (mode is ExplainMode.Question) SharePrompts() else loadSharePrompts()

        val selection = modelProvider.resolve()
            ?: return SendResult.Failure("No model is available on the server.")

        val fileItems = when (content) {
            is SharedContent.Text -> emptyList()
            is SharedContent.Attachment -> {
                val loaded = when (
                    val result = withContext(ioDispatcher) { attachmentLoader.load(content) }
                ) {
                    is AttachmentLoadResult.Error -> return SendResult.Failure(result.message)
                    is AttachmentLoadResult.Ok -> result
                }
                if (loaded.bytes.isEmpty()) {
                    return SendResult.Failure(SharePayloadParser.EMPTY_FILE)
                }
                val process = shouldProcessAttachment(loaded.mimeType)
                val uploaded = when (val result = upload(loaded, process)) {
                    is ApiResult.Ok -> result.value
                    is ApiResult.Failure -> return SendResult.Failure(result.message)
                }
                if (process) {
                    when (val result = ensureFileProcessed(uploaded)) {
                        is ApiResult.Ok -> Unit
                        is ApiResult.Failure -> return SendResult.Failure(result.message)
                    }
                }
                listOf(
                    buildFileItem(
                        uploaded = uploaded,
                        originalFileName = loaded.fileName,
                        fallbackMimeType = loaded.mimeType,
                        fallbackSize = loaded.bytes.size.toLong(),
                        itemId = newId(),
                    ),
                )
            }
        }

        val messageContent = when (content) {
            is SharedContent.Text -> when (mode) {
                ExplainMode.Explain -> PromptTemplates.explain(content.text, prompts.explain)
                ExplainMode.Summarize -> PromptTemplates.summarize(content.text, prompts.summarize)
                ExplainMode.Translate -> PromptTemplates.translate(content.text, prompts.translateLanguage)
                is ExplainMode.Question -> question!!
            }
            is SharedContent.Attachment -> when (mode) {
                ExplainMode.Explain ->
                    PromptTemplates.explain(sharedText, prompts.explain)
                ExplainMode.Summarize ->
                    PromptTemplates.summarize(sharedText, prompts.summarize)
                ExplainMode.Translate ->
                    PromptTemplates.translate(sharedText, prompts.translateLanguage)
                is ExplainMode.Question -> PromptTemplates.askWithAttachment(question!!, sharedText)
            }
        }

        val request = buildChatCompletionRequest(
            model = selection.model,
            content = messageContent,
            fileItems = fileItems,
            userMessageId = newId(),
            assistantMessageId = newId(),
            sessionId = newId(),
            timestamp = nowSeconds(),
            webSearchEnabled = selection.webSearchByDefault,
        )

        val started = when (val result = startCompletion(request)) {
            is ApiResult.Ok -> result.value
            is ApiResult.Failure -> return SendResult.Failure(result.message)
        }
        val chatId = started.chatId
        if (chatId.isBlank()) {
            return SendResult.Failure("The server didn't return a chat. Try again.")
        }

        if (repliesCanBeWatched()) {
            pendingTracker.track(chatId, "")
            startReplyWatch()
        }
        return SendResult.Success(chatId)
    }

    private suspend fun loadSharePrompts(): SharePrompts =
        try {
            promptProvider()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            SharePrompts()
        }

    private suspend fun repliesCanBeWatched(): Boolean =
        try {
            canWatchReplies()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }

    private fun startReplyWatch() {
        try {
            replyWatchStarter.start()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Foreground-service start restrictions must not fail the already-created chat;
            // the pending chat stays tracked so the app can start the watcher on foreground.
        }
    }

    private suspend fun upload(data: AttachmentLoadResult.Ok, process: Boolean): ApiResult<UploadedFile> =
        callWithAuthRetry("Couldn't upload the file. Check your connection and try again.") { token ->
            api.uploadFile(token, data.fileName, data.mimeType, data.bytes, process)
        }

    private suspend fun ensureFileProcessed(uploaded: UploadedFile): ApiResult<Unit> {
        val status = uploaded.data?.status?.trim()?.lowercase().orEmpty()
        if (status.isEmpty() || status == "completed") return ApiResult.Ok(Unit)
        if (status == "failed") return ApiResult.Failure(processFailure(uploaded.data?.error))

        val deadline = pollNowMillis() + pollTimeoutMillis
        var delayMillis = POLL_INITIAL_DELAY_MILLIS
        while (true) {
            val now = pollNowMillis()
            if (now >= deadline) break
            val sleep = delayMillis.coerceAtMost(deadline - now)
            pollDelay(sleep)
            delayMillis = (delayMillis * 2).coerceAtMost(POLL_MAX_DELAY_MILLIS)
            val result = callWithAuthRetry(
                "Couldn't check whether the file is ready. Check your connection and try again.",
            ) { token ->
                api.getFileProcessStatus(token, uploaded.id)
            }
            val fileStatus = when (result) {
                is ApiResult.Ok -> result.value
                is ApiResult.Failure -> {
                    if (result.retryable) continue
                    return result
                }
            }
            when (fileStatus.status.trim().lowercase()) {
                "completed" -> return ApiResult.Ok(Unit)
                "failed" -> return ApiResult.Failure(processFailure(fileStatus.error))
            }
        }
        return ApiResult.Failure(
            "The server took too long to process the file. Try again.",
        )
    }

    private suspend fun startCompletion(request: ChatCompletionRequest): ApiResult<ChatRunStarted> =
        callWithAuthRetry("Couldn't start the chat. Check your connection and try again.") { token ->
            api.startChatCompletion(token, request)
        }

    private sealed interface ApiResult<out T> {
        data class Ok<T>(val value: T) : ApiResult<T>
        data class Failure(val message: String, val retryable: Boolean = false) : ApiResult<Nothing>
    }

    /** Calls [call] with an access token; on a 401 refreshes once and retries. */
    private suspend fun <T> callWithAuthRetry(
        failureMessage: String,
        call: suspend (String) -> T,
    ): ApiResult<T> {
        val token = tokenProvider.accessToken()
            ?: return ApiResult.Failure("Your session has expired. Sign in again.")
        try {
            return ApiResult.Ok(call(token))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isUnauthorizedError(e)) {
                return ApiResult.Failure(serverFailureMessage(failureMessage, e), retryable = true)
            }
        }

        tokenProvider.onUnauthorized(token)
        val fresh = tokenProvider.accessToken()
            ?: return ApiResult.Failure("Your session has expired. Sign in again.")
        return try {
            ApiResult.Ok(call(fresh))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = if (isUnauthorizedError(e)) {
                failureMessage
            } else {
                serverFailureMessage(failureMessage, e)
            }
            ApiResult.Failure(message, retryable = !isUnauthorizedError(e))
        }
    }
}

private const val POLL_INITIAL_DELAY_MILLIS = 500L
private const val POLL_MAX_DELAY_MILLIS = 2_000L
internal const val POLL_TIMEOUT_MILLIS = 5L * 60L * 1000L
private const val MAX_ERROR_MESSAGE_LENGTH = 200

private val NATIVE_VIDEO_MIME_TYPES = setOf(
    "video/mp4",
    "video/mpeg",
    "video/quicktime",
    "video/webm",
)

/**
 * Mirrors the web UI's upload `process` flag: raster images and media the model takes as is
 * skip RAG extraction; documents are processed (D6).
 */
internal fun shouldProcessAttachment(mimeType: String): Boolean {
    val mime = SharePayloadParser.normalizeMimeType(mimeType)
    if (isRasterImageContentType(mime)) return false
    if (mime.startsWith("audio/") || mime in NATIVE_VIDEO_MIME_TYPES) return false
    return true
}

internal fun isRasterImageContentType(contentType: String?): Boolean {
    val mime = SharePayloadParser.normalizeMimeType(contentType)
    return mime.startsWith("image/") && mime != "image/svg+xml"
}

private fun processFailure(serverError: String?): String {
    val detail = serverError?.trim()?.takeIf { it.isNotEmpty() }
        ?: return "Couldn't process the file. Try again."
    return "Couldn't process the file: ${detail.take(MAX_ERROR_MESSAGE_LENGTH)}"
}

private fun failureMessage(fallback: String, error: Throwable): String {
    if (error is ApiException && error.statusCode != 401) {
        val message = error.detail?.trim()?.takeIf { it.isNotEmpty() }
            ?: error.message?.trim()?.takeIf { it.isNotEmpty() }
        if (message != null) return message.take(MAX_ERROR_MESSAGE_LENGTH)
    }
    return fallback
}

private fun serverFailureMessage(fallback: String, error: Throwable): String =
    failureMessage(fallback, error)

internal fun unexpectedFailureMessage(error: Throwable): String =
    failureMessage("Something went wrong. Try again.", error)

/** Pure request assembly, kept separate so the wire shape can be tested directly (D6). */
internal fun buildChatCompletionRequest(
    model: String,
    content: String,
    fileItems: List<JsonObject>,
    userMessageId: String,
    assistantMessageId: String,
    sessionId: String,
    timestamp: Long,
    webSearchEnabled: Boolean = false,
): ChatCompletionRequest {
    val topLevelFiles = fileItems.filter { !isImageFileItem(it) }
    return ChatCompletionRequest(
        model = model,
        parentId = null,
        features = if (webSearchEnabled) ChatFeaturesRequest(webSearch = true) else null,
        userMessage = UserMessageRequest(
            id = userMessageId,
            role = "user",
            content = content,
            files = fileItems.takeIf { it.isNotEmpty() },
            timestamp = timestamp,
        ),
        id = assistantMessageId,
        sessionId = sessionId,
        files = topLevelFiles.takeIf { it.isNotEmpty() },
        backgroundTasks = BackgroundTasksRequest(),
    )
}

/**
 * Mirrors the file item the Open WebUI web UI builds after POST /api/v1/files/ and sends with
 * a user message.
 */
internal fun buildFileItem(
    uploaded: UploadedFile,
    originalFileName: String,
    fallbackMimeType: String,
    fallbackSize: Long,
    itemId: String,
): JsonObject {
    val meta = uploaded.meta
    val contentType = meta?.content_type?.takeIf { it.isNotBlank() } ?: fallbackMimeType
    val size = meta?.size ?: fallbackSize
    val fileObject = uploaded.raw ?: buildJsonObject {
        put("id", uploaded.id)
        put("filename", uploaded.filename.ifBlank { originalFileName })
        put(
            "meta",
            buildJsonObject {
                meta?.content_type?.let { put("content_type", it) }
                meta?.collection_name?.let { put("collection_name", it) }
                put("size", size)
            },
        )
    }
    return buildJsonObject {
        put("type", "file")
        put("file", fileObject)
        put("id", uploaded.id)
        put("url", uploaded.id)
        put("name", originalFileName)
        put("collection_name", meta?.collection_name.orEmpty())
        put("status", "uploaded")
        put("size", size)
        put("error", "")
        put("itemId", itemId)
        put("content_type", contentType)
    }
}

private fun isImageFileItem(item: JsonObject): Boolean {
    val contentType = (item["content_type"] as? JsonPrimitive)?.contentOrNull
    return isRasterImageContentType(contentType)
}
