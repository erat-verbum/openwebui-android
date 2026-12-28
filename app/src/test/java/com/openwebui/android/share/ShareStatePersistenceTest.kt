package com.openwebui.android.share

import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ShareStatePersistenceTest {
    private val attachmentPayload = SharePayload(
        content = SharedContent.Attachment("content://docs/report.pdf", "application/pdf", "hint.pdf"),
        text = "caption",
    )
    private val preview = AttachmentPreview("report.pdf", "application/pdf", 2048L)

    @Test
    fun `asking state with question and preview round trips`() {
        val state = ShareSessionState(
            uiState = ShareUiState.Ready(
                payload = attachmentPayload,
                stage = ShareStage.Asking(error = "Type a question first."),
                preview = preview,
            ),
            question = "What is the total?",
            lastAttempt = ExplainMode.Question("What is the total?"),
        )
        val bundle = Bundle()

        saveShareSessionState(bundle, state)

        assertEquals(state, restoreShareSessionState(bundle))
    }

    @Test
    fun `error state with explain attempt round trips`() {
        val state = ShareSessionState(
            uiState = ShareUiState.Ready(
                payload = SharePayload(SharedContent.Text("https://example.com", isLink = true)),
                stage = ShareStage.Error("Couldn't start the chat."),
            ),
            lastAttempt = ExplainMode.Explain,
        )
        val bundle = Bundle()

        saveShareSessionState(bundle, state)

        assertEquals(state, restoreShareSessionState(bundle))
    }

    @Test
    fun `error state with summarize attempt round trips`() {
        val state = ShareSessionState(
            uiState = ShareUiState.Ready(
                payload = SharePayload(SharedContent.Text("Long article", isLink = false)),
                stage = ShareStage.Error("Couldn't start the chat."),
            ),
            lastAttempt = ExplainMode.Summarize,
        )
        val bundle = Bundle()

        saveShareSessionState(bundle, state)

        assertEquals(state, restoreShareSessionState(bundle))
    }

    @Test
    fun `error state with translate attempt round trips`() {
        val state = ShareSessionState(
            uiState = ShareUiState.Ready(
                payload = SharePayload(SharedContent.Text("Bonjour", isLink = false)),
                stage = ShareStage.Error("Couldn't start the chat."),
            ),
            lastAttempt = ExplainMode.Translate,
        )
        val bundle = Bundle()

        saveShareSessionState(bundle, state)

        assertEquals(state, restoreShareSessionState(bundle))
    }

    @Test
    fun `unavailable state round trips`() {
        val state = ShareSessionState(
            uiState = ShareUiState.Unavailable("This file is empty.", showOpenApp = false),
        )
        val bundle = Bundle()

        saveShareSessionState(bundle, state)

        assertEquals(state, restoreShareSessionState(bundle))
    }

    @Test
    fun `interrupted send restores as error and keeps retry attempt`() {
        val state = ShareSessionState(
            uiState = ShareUiState.Ready(
                payload = attachmentPayload,
                stage = ShareStage.Sending,
                preview = preview,
            ),
            lastAttempt = ExplainMode.Question("Why?"),
        )
        val bundle = Bundle()

        saveShareSessionState(bundle, state)
        val restored = restoreShareSessionState(bundle)

        assertEquals(
            ShareSessionState(
                uiState = ShareUiState.Ready(
                    payload = attachmentPayload,
                    stage = ShareStage.Error(INTERRUPTED_SEND_MESSAGE),
                    preview = preview,
                ),
                lastAttempt = ExplainMode.Question("Why?"),
            ),
            restored,
        )
    }

    @Test
    fun `loading state is not saved`() {
        val bundle = Bundle()

        saveShareSessionState(bundle, ShareSessionState())

        assertNull(restoreShareSessionState(bundle))
    }
}
