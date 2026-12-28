package com.openwebui.android.share

import com.openwebui.android.auth.TokenProvider
import com.openwebui.android.net.ChatCompletionRequest
import com.openwebui.android.net.ChatRunStarted
import com.openwebui.android.net.ChatSnapshot
import com.openwebui.android.net.FileProcessStatus
import com.openwebui.android.net.FreshChatModelProvider
import com.openwebui.android.net.FreshChatSelection
import com.openwebui.android.net.OpenWebUiApi
import com.openwebui.android.net.ServerCheckResult
import com.openwebui.android.net.UploadedFile
import com.openwebui.android.net.UploadedFileMeta
import com.openwebui.android.notify.PendingChat
import com.openwebui.android.notify.PendingChatTracker
import com.openwebui.android.notify.ReplyOutcome
import com.openwebui.android.notify.ReplyWatchStarter
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ShareViewModelTest {
    private val textPayload = SharePayload(SharedContent.Text("hello", isLink = false))
    private val attachmentPayload = SharePayload(
        content = SharedContent.Attachment("content://docs/report.pdf", "application/pdf", "hint.pdf"),
        text = "caption",
    )

    private class FakeLoader : AttachmentLoader {
        var preview = AttachmentPreview("report.pdf", "application/pdf", 2048L)
        var loadResult = AttachmentLoadResult.Ok("report.pdf", "application/pdf", "pdf".toByteArray())
        val loaded = mutableListOf<SharedContent.Attachment>()

        override fun describe(attachment: SharedContent.Attachment): AttachmentPreview = preview

        override fun load(attachment: SharedContent.Attachment): AttachmentLoadResult {
            loaded += attachment
            return loadResult
        }
    }

    private class FakeApi : OpenWebUiApi {
        var onStart: suspend (String, ChatCompletionRequest) -> ChatRunStarted = { _, _ ->
            ChatRunStarted(status = true, chatId = "chat-1")
        }
        var startCalls = 0
        var uploadCalls = 0
        var lastRequest: ChatCompletionRequest? = null

        override suspend fun checkServer(baseUrl: String): ServerCheckResult = error("unused")

        override suspend fun uploadFile(
            accessToken: String,
            fileName: String,
            mimeType: String,
            bytes: ByteArray,
            process: Boolean,
        ): UploadedFile {
            uploadCalls++
            return UploadedFile(
                id = "file-1",
                filename = fileName,
                meta = UploadedFileMeta(content_type = mimeType, collection_name = "col", size = bytes.size.toLong()),
            )
        }

        override suspend fun getFileProcessStatus(accessToken: String, fileId: String): FileProcessStatus =
            FileProcessStatus(status = "completed")

        override suspend fun startChatCompletion(
            accessToken: String,
            request: ChatCompletionRequest,
        ): ChatRunStarted {
            startCalls++
            lastRequest = request
            return onStart(accessToken, request)
        }

        override suspend fun getChat(accessToken: String, chatId: String): ChatSnapshot = error("unused")
    }

    private class FakeTokenProvider : TokenProvider {
        override suspend fun accessToken(forceRefresh: Boolean): String? = "token"
        override suspend fun onUnauthorized(failedToken: String?) = Unit
    }

    private class FakeTracker : PendingChatTracker {
        private val _pending = MutableStateFlow<List<PendingChat>>(emptyList())
        private val _outcomes = MutableSharedFlow<ReplyOutcome>()
        override val pending: StateFlow<List<PendingChat>> = _pending
        override val outcomes: SharedFlow<ReplyOutcome> = _outcomes
        override fun track(chatId: String, title: String) = Unit
        override fun updateTitle(chatId: String, title: String) = Unit
        override fun complete(chatId: String, replyText: String): Boolean = false
        override fun fail(chatId: String, error: String): Boolean = false
        override fun cancel(chatId: String): Boolean = false
        override fun sweep(nowMillis: Long) = Unit
        override fun clear() = Unit
    }

    private suspend fun newSender(
        api: FakeApi,
        loader: FakeLoader,
        promptProvider: suspend () -> SharePrompts = { SharePrompts() },
    ) = ExplainSender(
        tokenProvider = FakeTokenProvider(),
        api = api,
        modelProvider = FreshChatModelProvider { FreshChatSelection("model") },
        pendingTracker = FakeTracker(),
        replyWatchStarter = object : ReplyWatchStarter {
            override fun start() = Unit
        },
        attachmentLoader = loader,
        ioDispatcher = Dispatchers.Unconfined,
        pollDelay = {},
        canWatchReplies = { false },
        promptProvider = promptProvider,
    )

    @Test
    fun `attachment load resolves preview off startup and becomes ready`() = runTest {
        val loader = FakeLoader()
        val api = FakeApi()
        val vm = ShareViewModel(
            sender = newSender(api, loader),
            attachmentLoader = loader,
            target = ShareTarget.Ask,
            resolveStartupState = { ShareUiState.Ready(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            providedScope = this,
        )

        vm.onParseResult(ShareParseResult.Valid(attachmentPayload))
        advanceUntilIdle()

        val ready = vm.state.value.uiState as ShareUiState.Ready
        assertEquals(attachmentPayload, ready.payload)
        assertEquals(AttachmentPreview("report.pdf", "application/pdf", 2048L), ready.preview)
        assertEquals(ShareStage.Asking(), ready.stage)
        assertTrue(vm.hasSession)
    }

    @Test
    fun `explain target sends the explain prompt automatically and navigates to chat`() = runTest {
        val loader = FakeLoader()
        val api = FakeApi()
        val vm = ShareViewModel(
            sender = newSender(api, loader),
            attachmentLoader = loader,
            target = ShareTarget.Explain,
            resolveStartupState = { ShareUiState.Ready(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            providedScope = this,
        )

        vm.onParseResult(ShareParseResult.Valid(textPayload))
        advanceUntilIdle()

        val state = vm.state.value
        assertEquals(ShareNavigation.OpenChat("chat-1"), state.navigation)
        assertEquals(ExplainMode.Explain, state.lastAttempt)
        assertEquals(ShareStage.Sending, (state.uiState as ShareUiState.Ready).stage)
        assertEquals(1, api.startCalls)
        assertEquals(
            "> hello\n\n${com.openwebui.android.share.PromptTemplates.DEFAULT_EXPLAIN_PROMPT}",
            api.lastRequest!!.userMessage.content,
        )
    }

    @Test
    fun `summarize target uses the summarize prompt automatically`() = runTest {
        val loader = FakeLoader()
        val api = FakeApi()
        val vm = ShareViewModel(
            sender = newSender(api, loader),
            attachmentLoader = loader,
            target = ShareTarget.Summarize,
            resolveStartupState = { ShareUiState.Ready(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            providedScope = this,
        )

        vm.onParseResult(ShareParseResult.Valid(textPayload))
        advanceUntilIdle()

        assertEquals(ShareNavigation.OpenChat("chat-1"), vm.state.value.navigation)
        assertEquals(ExplainMode.Summarize, vm.state.value.lastAttempt)
        assertEquals(
            "> hello\n\n${com.openwebui.android.share.PromptTemplates.DEFAULT_SUMMARIZE_PROMPT}",
            api.lastRequest!!.userMessage.content,
        )
    }

    @Test
    fun `translate target sends translate prompt with configured language automatically`() = runTest {
        val loader = FakeLoader()
        val api = FakeApi()
        val vm = ShareViewModel(
            sender = newSender(
                api,
                loader,
                promptProvider = { SharePrompts(translateLanguage = " German ") },
            ),
            attachmentLoader = loader,
            target = ShareTarget.Translate,
            resolveStartupState = { ShareUiState.Ready(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            providedScope = this,
        )

        vm.onParseResult(ShareParseResult.Valid(textPayload))
        advanceUntilIdle()

        val state = vm.state.value
        assertEquals(ShareNavigation.OpenChat("chat-1"), state.navigation)
        assertEquals(ExplainMode.Translate, state.lastAttempt)
        assertEquals(
            "> hello\n\n${PromptTemplates.translateInstruction("German")}",
            api.lastRequest!!.userMessage.content,
        )
    }

    @Test
    fun `ask target with attachment waits for a question without sending`() = runTest {
        val loader = FakeLoader()
        val api = FakeApi()
        val vm = ShareViewModel(
            sender = newSender(api, loader),
            attachmentLoader = loader,
            target = ShareTarget.Ask,
            resolveStartupState = { ShareUiState.Ready(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            providedScope = this,
        )

        vm.onParseResult(ShareParseResult.Valid(attachmentPayload))
        advanceUntilIdle()

        val state = vm.state.value
        assertEquals(ShareStage.Asking(), (state.uiState as ShareUiState.Ready).stage)
        assertNull(state.navigation)
        assertEquals(0, api.uploadCalls)
        assertEquals(0, api.startCalls)
    }

    @Test
    fun `zero byte attachment is rejected early during load`() = runTest {
        val loader = FakeLoader().apply {
            preview = AttachmentPreview("empty.pdf", "application/pdf", 0L)
        }
        val api = FakeApi()
        val vm = ShareViewModel(
            sender = newSender(api, loader),
            attachmentLoader = loader,
            target = ShareTarget.Ask,
            resolveStartupState = { ShareUiState.Ready(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            providedScope = this,
        )

        vm.onParseResult(ShareParseResult.Valid(attachmentPayload))
        advanceUntilIdle()

        assertEquals(
            ShareUiState.Unavailable(SharePayloadParser.EMPTY_FILE, showOpenApp = false),
            vm.state.value.uiState,
        )
        assertTrue(loader.loaded.isEmpty())
        assertEquals(0, api.uploadCalls)
    }

    @Test
    fun `oversized attachment is rejected early during load`() = runTest {
        val loader = FakeLoader().apply {
            preview = AttachmentPreview(
                "big.pdf",
                "application/pdf",
                SharePayloadParser.MAX_ATTACHMENT_BYTES + 1,
            )
        }
        val api = FakeApi()
        val vm = ShareViewModel(
            sender = newSender(api, loader),
            attachmentLoader = loader,
            target = ShareTarget.Ask,
            resolveStartupState = { ShareUiState.Ready(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            providedScope = this,
        )

        vm.onParseResult(ShareParseResult.Valid(attachmentPayload))
        advanceUntilIdle()

        assertEquals(
            ShareUiState.Unavailable(SharePayloadParser.FILE_TOO_LARGE, showOpenApp = false),
            vm.state.value.uiState,
        )
        assertTrue(loader.loaded.isEmpty())
        assertEquals(0, api.uploadCalls)
    }

    @Test
    fun `ask question and stage survive rotation-like retention and blank validation`() = runTest {
        val loader = FakeLoader()
        val api = FakeApi()
        val vm = ShareViewModel(
            sender = newSender(api, loader),
            attachmentLoader = loader,
            target = ShareTarget.Ask,
            resolveStartupState = { ShareUiState.Ready(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            providedScope = this,
        )
        vm.onParseResult(ShareParseResult.Valid(attachmentPayload))
        advanceUntilIdle()
        assertEquals(ShareStage.Asking(), (vm.state.value.uiState as ShareUiState.Ready).stage)

        vm.onQuestionChange("  What is the total?  ")
        vm.onSendQuestion("   ")
        assertEquals(
            ShareStage.Asking(error = "Type a question first."),
            (vm.state.value.uiState as ShareUiState.Ready).stage,
        )
        assertEquals("   ", vm.state.value.question)

        vm.onQuestionChange("  What is the total?  ")
        assertEquals("  What is the total?  ", vm.state.value.question)
        assertEquals(ShareStage.Asking(error = "Type a question first."), (vm.state.value.uiState as ShareUiState.Ready).stage)
    }

    @Test
    fun `in-flight send is retained until navigation and can be cancelled`() = runTest {
        val startEntered = CompletableDeferred<Unit>()
        val startCancelled = CompletableDeferred<Unit>()
        val api = FakeApi().apply {
            onStart = { _, _ ->
                startEntered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    startCancelled.complete(Unit)
                }
            }
        }
        val loader = FakeLoader()
        val vm = ShareViewModel(
            sender = newSender(api, loader),
            attachmentLoader = loader,
            target = ShareTarget.Explain,
            resolveStartupState = { ShareUiState.Ready(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            providedScope = this,
        )
        vm.onParseResult(ShareParseResult.Valid(textPayload))
        advanceUntilIdle()
        assertTrue(startEntered.isCompleted)
        assertEquals(ShareStage.Sending, (vm.state.value.uiState as ShareUiState.Ready).stage)
        assertNull(vm.state.value.navigation)

        vm.cancel()
        advanceUntilIdle()
        assertTrue(startCancelled.isCompleted)
        assertEquals(ShareNavigation.Close, vm.state.value.navigation)
    }

    @Test
    fun `send success navigates to chat and failure retries last attempt`() = runTest {
        val loader = FakeLoader()
        val api = FakeApi().apply {
            onStart = { _, _ -> throw IOException("offline") }
        }
        val vm = ShareViewModel(
            sender = newSender(api, loader),
            attachmentLoader = loader,
            target = ShareTarget.Explain,
            resolveStartupState = { ShareUiState.Ready(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            providedScope = this,
        )
        vm.onParseResult(ShareParseResult.Valid(textPayload))
        advanceUntilIdle()
        val failed = vm.state.value.uiState as ShareUiState.Ready
        assertTrue(failed.stage is ShareStage.Error)
        assertEquals(ExplainMode.Explain, vm.state.value.lastAttempt)
        assertNull(vm.state.value.navigation)

        api.onStart = { _, _ -> ChatRunStarted(status = true, chatId = "chat-42") }
        vm.onRetry()
        advanceUntilIdle()
        val state = vm.state.value
        assertEquals(ShareNavigation.OpenChat("chat-42"), state.navigation)
        assertEquals(ExplainMode.Explain, state.lastAttempt)
        vm.onNavigationHandled()
        assertNull(vm.state.value.navigation)
    }

    @Test
    fun `summarize starts native send and navigates to chat`() = runTest {
        val loader = FakeLoader()
        val api = FakeApi()
        val vm = ShareViewModel(
            sender = newSender(api, loader),
            attachmentLoader = loader,
            target = ShareTarget.Summarize,
            resolveStartupState = { ShareUiState.Ready(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            providedScope = this,
        )
        vm.onParseResult(ShareParseResult.Valid(textPayload))
        advanceUntilIdle()

        val state = vm.state.value
        assertEquals(ShareNavigation.OpenChat("chat-1"), state.navigation)
        assertEquals(ExplainMode.Summarize, state.lastAttempt)
        assertEquals(ShareStage.Sending, (state.uiState as ShareUiState.Ready).stage)
        assertEquals(1, api.startCalls)
    }

    @Test
    fun `ask text navigates with prefill text`() = runTest {
        val loader = FakeLoader()
        val api = FakeApi()
        val vm = ShareViewModel(
            sender = newSender(api, loader),
            attachmentLoader = loader,
            target = ShareTarget.Ask,
            resolveStartupState = { ShareUiState.Ready(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            providedScope = this,
        )
        vm.onParseResult(ShareParseResult.Valid(textPayload))
        advanceUntilIdle()

        assertEquals(ShareNavigation.OpenAskText("> hello\n\n"), vm.state.value.navigation)
    }

    @Test
    fun `restore ask text resumes handoff instead of showing question box`() = runTest {
        val loader = FakeLoader()
        val api = FakeApi()
        val vm = ShareViewModel(
            sender = newSender(api, loader),
            attachmentLoader = loader,
            target = ShareTarget.Ask,
            resolveStartupState = { error("should not run") },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            providedScope = this,
        )
        vm.restore(
            ShareSessionState(
                uiState = ShareUiState.Ready(payload = textPayload, stage = ShareStage.Asking()),
            ),
        )
        assertEquals(ShareNavigation.OpenAskText("> hello\n\n"), vm.state.value.navigation)
    }

    @Test
    fun `restore keeps saved stage and ignores a second restore`() = runTest {
        val loader = FakeLoader()
        val api = FakeApi()
        val vm = ShareViewModel(
            sender = newSender(api, loader),
            attachmentLoader = loader,
            target = ShareTarget.Explain,
            resolveStartupState = { error("should not run") },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            providedScope = this,
        )
        val saved = ShareSessionState(
            uiState = ShareUiState.Ready(
                payload = attachmentPayload,
                stage = ShareStage.Asking(error = null),
                preview = AttachmentPreview("report.pdf", "application/pdf", 2048L),
            ),
            question = "Why?",
            lastAttempt = ExplainMode.Question("Why?"),
            navigation = ShareNavigation.OpenChat("stale"),
        )
        vm.restore(saved)
        assertEquals(saved.copy(navigation = null), vm.state.value)
        assertTrue(vm.hasSession)
        vm.restore(ShareSessionState())
        assertTrue(vm.state.value.uiState is ShareUiState.Ready)
        assertNotNull(vm.state.value.uiState)
        assertFalse(vm.state.value.uiState is ShareUiState.Loading)
    }
}
