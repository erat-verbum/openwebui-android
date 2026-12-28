package com.openwebui.android.share

import android.os.Bundle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One-shot navigation requested by the share flow, consumed by [ShareActivity]. */
internal sealed interface ShareNavigation {
    data class OpenChat(val chatId: String) : ShareNavigation
    data class OpenAskText(val text: String) : ShareNavigation
    data object Close : ShareNavigation
}

internal data class ShareSessionState(
    val uiState: ShareUiState = ShareUiState.Loading,
    val question: String = "",
    val lastAttempt: ExplainMode? = null,
    val navigation: ShareNavigation? = null,
)

/**
 * Retains the share sheet's state and in-flight work across configuration changes (D5).
 * Jobs live in [viewModelScope] so rotation does not cancel them; clearing the ViewModel
 * (finishing the activity or process death) does.
 */
internal class ShareViewModel(
    private val sender: ExplainSender,
    private val attachmentLoader: AttachmentLoader,
    private val target: ShareTarget,
    private val resolveStartupState: suspend (SharePayload) -> ShareUiState,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val providedScope: CoroutineScope? = null,
) : ViewModel() {
    private val scope: CoroutineScope get() = providedScope ?: viewModelScope
    private val _state = MutableStateFlow(ShareSessionState())
    val state: StateFlow<ShareSessionState> = _state

    private var initialized = false
    private var loadJob: Job? = null
    private var sendJob: Job? = null

    val hasSession: Boolean get() = initialized

    fun onParseResult(parse: ShareParseResult) {
        initialized = true
        loadJob?.cancel()
        sendJob?.cancel()
        loadJob = null
        sendJob = null
        when (parse) {
            is ShareParseResult.Invalid -> {
                _state.value = ShareSessionState(
                    uiState = ShareUiState.Unavailable(parse.message, showOpenApp = false),
                )
            }
            is ShareParseResult.Valid -> startLoad(parse.payload)
        }
    }

    fun restore(saved: ShareSessionState) {
        if (initialized) return
        initialized = true
        var restored = saved.copy(navigation = null)
        val ready = restored.uiState as? ShareUiState.Ready
        val text = (ready?.payload?.content as? SharedContent.Text)?.text
        if (target == ShareTarget.Ask && ready != null && text != null) {
            restored = restored.copy(
                uiState = ready.copy(stage = ShareStage.Asking()),
                navigation = ShareNavigation.OpenAskText(PromptTemplates.askPrefill(text)),
            )
        }
        _state.value = restored
    }

    private fun launchTarget() {
        when (target) {
            ShareTarget.Explain -> launchSend(ExplainMode.Explain)
            ShareTarget.Summarize -> launchSend(ExplainMode.Summarize)
            ShareTarget.Translate -> launchSend(ExplainMode.Translate)
            ShareTarget.Ask -> launchAsk()
        }
    }

    private fun launchAsk() {
        val current = _state.value
        val ready = current.uiState as? ShareUiState.Ready ?: return
        when (val content = ready.payload.content) {
            is SharedContent.Text -> {
                _state.value = current.copy(
                    uiState = ready.copy(stage = ShareStage.Asking()),
                    lastAttempt = null,
                    navigation = ShareNavigation.OpenAskText(PromptTemplates.askPrefill(content.text)),
                )
            }
            is SharedContent.Attachment -> {
                _state.value = current.copy(
                    uiState = ready.copy(stage = ShareStage.Asking()),
                    lastAttempt = null,
                    navigation = null,
                )
            }
        }
    }

    fun onQuestionChange(question: String) {
        _state.update { it.copy(question = question) }
    }

    fun onSendQuestion(question: String) {
        val current = _state.value
        val ready = current.uiState as? ShareUiState.Ready ?: return
        if (ready.stage == ShareStage.Sending) return
        val cleaned = PromptTemplates.cleanQuestion(question)
        if (cleaned == null) {
            _state.value = current.copy(
                question = question,
                uiState = ready.copy(stage = blankQuestionStage()),
                lastAttempt = null,
            )
            return
        }
        _state.value = current.copy(question = question)
        launchSend(ExplainMode.Question(cleaned))
    }

    fun onRetry() {
        val current = _state.value
        val ready = current.uiState as? ShareUiState.Ready ?: return
        if (ready.stage == ShareStage.Sending) return
        val mode = current.lastAttempt ?: return
        launchSend(mode)
    }

    fun onBack() {
        cancel()
    }

    fun cancel() {
        loadJob?.cancel()
        sendJob?.cancel()
        loadJob = null
        sendJob = null
        _state.update { it.copy(navigation = ShareNavigation.Close) }
    }

    fun onNavigationHandled() {
        _state.update {
            if (it.navigation != null) it.copy(navigation = null) else it
        }
    }

    private fun startLoad(payload: SharePayload) {
        _state.value = ShareSessionState(uiState = ShareUiState.Loading)
        loadJob = scope.launch {
            val startup = try {
                resolveStartupState(payload)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                ShareUiState.Unavailable(unexpectedFailureMessage(e), showOpenApp = false)
            }
            if (startup !is ShareUiState.Ready) {
                _state.update { it.copy(uiState = startup) }
                return@launch
            }
            var preview: AttachmentPreview? = null
            val content = payload.content
            if (content is SharedContent.Attachment) {
                val described = try {
                    withContext(ioDispatcher) { attachmentLoader.describe(content) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    AttachmentPreview(
                        fileName = fallbackAttachmentFileName(content.uriString, content.displayName),
                        mimeType = content.mimeType,
                        sizeBytes = null,
                    )
                }
                validateAttachmentSize(described.sizeBytes)?.let { error ->
                    _state.update {
                        it.copy(
                            uiState = ShareUiState.Unavailable(error, showOpenApp = false),
                        )
                    }
                    return@launch
                }
                preview = described
            }
            _state.update {
                it.copy(
                    uiState = ShareUiState.Ready(
                        payload = payload,
                        stage = ShareStage.Asking(),
                        preview = preview,
                    ),
                )
            }
            launchTarget()
        }
    }

    private fun launchSend(mode: ExplainMode) {
        val current = _state.value
        val ready = current.uiState as? ShareUiState.Ready ?: return
        if (ready.stage == ShareStage.Sending) return
        sendJob?.cancel()
        _state.value = current.copy(
            uiState = ready.copy(stage = ShareStage.Sending),
            lastAttempt = mode,
            navigation = null,
        )
        sendJob = scope.launch {
            val result = try {
                sender.send(ready.payload.content, mode, ready.payload.text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                SendResult.Failure(unexpectedFailureMessage(e))
            }
            when (result) {
                is SendResult.Success -> {
                    _state.update { it.copy(navigation = ShareNavigation.OpenChat(result.chatId)) }
                }
                is SendResult.Failure -> {
                    _state.update { state ->
                        val ui = state.uiState
                        if (ui is ShareUiState.Ready) {
                            state.copy(uiState = ui.copy(stage = ShareStage.Error(result.message)))
                        } else {
                            state
                        }
                    }
                }
            }
        }
    }

    override fun onCleared() {
        loadJob?.cancel()
        sendJob?.cancel()
        super.onCleared()
    }
}

internal const val INTERRUPTED_SEND_MESSAGE = "The app closed before this finished. Try again."

private const val KEY_HAS_SESSION = "share.has_session"
private const val KEY_UI = "share.ui"
private const val KEY_MESSAGE = "share.message"
private const val KEY_SHOW_OPEN_APP = "share.show_open_app"
private const val KEY_CONTENT = "share.content"
private const val KEY_CONTENT_TEXT = "share.content_text"
private const val KEY_IS_LINK = "share.is_link"
private const val KEY_URI = "share.uri"
private const val KEY_MIME = "share.mime"
private const val KEY_DISPLAY_NAME = "share.display_name"
private const val KEY_PAYLOAD_TEXT = "share.payload_text"
private const val KEY_PREVIEW_NAME = "share.preview_name"
private const val KEY_PREVIEW_MIME = "share.preview_mime"
private const val KEY_PREVIEW_SIZE = "share.preview_size"
private const val KEY_STAGE = "share.stage"
private const val KEY_STAGE_ERROR = "share.stage_error"
private const val KEY_QUESTION = "share.question"
private const val KEY_LAST_ATTEMPT = "share.last_attempt"
private const val KEY_LAST_QUESTION = "share.last_question"

internal fun saveShareSessionState(outState: Bundle, state: ShareSessionState) {
    val ui = state.uiState
    if (ui is ShareUiState.Loading) return
    outState.putBoolean(KEY_HAS_SESSION, true)
    when (ui) {
        ShareUiState.Loading -> Unit
        is ShareUiState.Unavailable -> {
            outState.putString(KEY_UI, "unavailable")
            outState.putString(KEY_MESSAGE, ui.message)
            outState.putBoolean(KEY_SHOW_OPEN_APP, ui.showOpenApp)
        }
        is ShareUiState.Ready -> {
            outState.putString(KEY_UI, "ready")
            val payload = ui.payload
            when (val content = payload.content) {
                is SharedContent.Text -> {
                    outState.putString(KEY_CONTENT, "text")
                    outState.putString(KEY_CONTENT_TEXT, content.text)
                    outState.putBoolean(KEY_IS_LINK, content.isLink)
                }
                is SharedContent.Attachment -> {
                    outState.putString(KEY_CONTENT, "attachment")
                    outState.putString(KEY_URI, content.uriString)
                    outState.putString(KEY_MIME, content.mimeType)
                    outState.putString(KEY_DISPLAY_NAME, content.displayName)
                }
            }
            outState.putString(KEY_PAYLOAD_TEXT, payload.text)
            ui.preview?.let { preview ->
                outState.putString(KEY_PREVIEW_NAME, preview.fileName)
                outState.putString(KEY_PREVIEW_MIME, preview.mimeType)
                preview.sizeBytes?.let { outState.putLong(KEY_PREVIEW_SIZE, it) }
            }
            when (val stage = ui.stage) {
                is ShareStage.Asking -> {
                    outState.putString(KEY_STAGE, "asking")
                    outState.putString(KEY_STAGE_ERROR, stage.error)
                }
                ShareStage.Sending -> outState.putString(KEY_STAGE, "sending")
                is ShareStage.Error -> {
                    outState.putString(KEY_STAGE, "error")
                    outState.putString(KEY_STAGE_ERROR, stage.message)
                }
            }
        }
    }
    outState.putString(KEY_QUESTION, state.question)
    when (val attempt = state.lastAttempt) {
        ExplainMode.Explain -> outState.putString(KEY_LAST_ATTEMPT, "explain")
        ExplainMode.Summarize -> outState.putString(KEY_LAST_ATTEMPT, "summarize")
        ExplainMode.Translate -> outState.putString(KEY_LAST_ATTEMPT, "translate")
        is ExplainMode.Question -> {
            outState.putString(KEY_LAST_ATTEMPT, "question")
            outState.putString(KEY_LAST_QUESTION, attempt.question)
        }
        null -> Unit
    }
}

internal fun restoreShareSessionState(saved: Bundle): ShareSessionState? {
    if (!saved.getBoolean(KEY_HAS_SESSION, false)) return null
    val ui = when (saved.getString(KEY_UI)) {
        "unavailable" -> ShareUiState.Unavailable(
            message = saved.getString(KEY_MESSAGE).orEmpty(),
            showOpenApp = saved.getBoolean(KEY_SHOW_OPEN_APP, false),
        )
        "ready" -> {
            val payload = restoreSharePayload(saved) ?: return null
            val preview = saved.getString(KEY_PREVIEW_NAME)?.let { name ->
                AttachmentPreview(
                    fileName = name,
                    mimeType = saved.getString(KEY_PREVIEW_MIME).orEmpty(),
                    sizeBytes = if (saved.containsKey(KEY_PREVIEW_SIZE)) {
                        saved.getLong(KEY_PREVIEW_SIZE)
                    } else {
                        null
                    },
                )
            }
            val stage = when (saved.getString(KEY_STAGE)) {
                "asking" -> ShareStage.Asking(saved.getString(KEY_STAGE_ERROR))
                "sending" -> ShareStage.Error(INTERRUPTED_SEND_MESSAGE)
                "error" -> ShareStage.Error(saved.getString(KEY_STAGE_ERROR).orEmpty())
                else -> ShareStage.Asking()
            }
            ShareUiState.Ready(payload = payload, stage = stage, preview = preview)
        }
        else -> return null
    }
    val question = saved.getString(KEY_QUESTION).orEmpty()
    val lastAttempt = when (saved.getString(KEY_LAST_ATTEMPT)) {
        "explain" -> ExplainMode.Explain
        "summarize" -> ExplainMode.Summarize
        "translate" -> ExplainMode.Translate
        "question" -> ExplainMode.Question(saved.getString(KEY_LAST_QUESTION).orEmpty())
        else -> null
    }
    return ShareSessionState(
        uiState = ui,
        question = question,
        lastAttempt = lastAttempt,
    )
}

private fun restoreSharePayload(saved: Bundle): SharePayload? {
    val caption = saved.getString(KEY_PAYLOAD_TEXT)
    val content = when (saved.getString(KEY_CONTENT)) {
        "text" -> SharedContent.Text(
            text = saved.getString(KEY_CONTENT_TEXT).orEmpty(),
            isLink = saved.getBoolean(KEY_IS_LINK, false),
        )
        "attachment" -> SharedContent.Attachment(
            uriString = saved.getString(KEY_URI).orEmpty(),
            mimeType = saved.getString(KEY_MIME).orEmpty(),
            displayName = saved.getString(KEY_DISPLAY_NAME),
        )
        else -> return null
    }
    return SharePayload(content = content, text = caption)
}
