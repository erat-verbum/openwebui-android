package com.openwebui.android.share

import androidx.lifecycle.Lifecycle
import com.openwebui.android.data.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareActivityLogicTest {
    private val payload = SharePayload(SharedContent.Text("hello", isLink = false))

    @Test
    fun `missing server shows setup unavailable`() {
        val state = resolveShareUiState(
            settings = AppSettings(serverUrl = null),
            signedIn = false,
            tokenAvailable = false,
            payload = payload,
        )
        assertEquals(
            ShareUiState.Unavailable("Set up Open WebUI and sign in first.", showOpenApp = true),
            state,
        )
    }

    @Test
    fun `missing session shows setup unavailable`() {
        val state = resolveShareUiState(
            settings = AppSettings(serverUrl = "https://chat.example.com"),
            signedIn = false,
            tokenAvailable = false,
            payload = payload,
        )
        assertTrue(state is ShareUiState.Unavailable)
        assertTrue((state as ShareUiState.Unavailable).showOpenApp)
    }

    @Test
    fun `unsupported server version disables sharing`() {
        val state = resolveShareUiState(
            settings = AppSettings(
                serverUrl = "https://chat.example.com",
                nativeFeaturesAvailable = false,
            ),
            signedIn = true,
            tokenAvailable = true,
            payload = payload,
        )
        assertEquals(
            ShareUiState.Unavailable(
                "This server version doesn't support sharing from the app. Chat still works.",
                showOpenApp = true,
            ),
            state,
        )
    }

    @Test
    fun `configured signed in compatible server is ready`() {
        val state = resolveShareUiState(
            settings = AppSettings(serverUrl = "https://chat.example.com"),
            signedIn = true,
            tokenAvailable = true,
            payload = payload,
        )
        assertEquals(ShareUiState.Ready(payload), state)
    }

    @Test
    fun `token availability alone counts as signed in`() {
        val state = resolveShareUiState(
            settings = AppSettings(serverUrl = "https://chat.example.com"),
            signedIn = false,
            tokenAvailable = true,
            payload = payload,
        )
        assertEquals(ShareUiState.Ready(payload), state)
    }

    @Test
    fun `blank question stays in asking stage with inline error`() {
        val stage = blankQuestionStage()
        assertEquals(ShareStage.Asking(error = "Type a question first."), stage)
        assertTrue(stage is ShareStage.Asking)
    }

    @Test
    fun `back actions match stage`() {
        assertEquals(ShareBackAction.Cancel, backActionFor(ShareStage.Choose))
        assertEquals(
            ShareBackAction.GoTo(ShareStage.Choose),
            backActionFor(ShareStage.Asking()),
        )
        assertEquals(
            ShareBackAction.GoTo(ShareStage.Choose),
            backActionFor(ShareStage.Asking("Type a question first.")),
        )
        assertEquals(ShareBackAction.Cancel, backActionFor(ShareStage.Sending))
        assertEquals(
            ShareBackAction.GoTo(ShareStage.Choose),
            backActionFor(ShareStage.Error("Couldn't start")),
        )
    }

    @Test
    fun `only started lifecycle states may launch main activity`() {
        assertTrue(shouldLaunchMain(Lifecycle.State.RESUMED))
        assertTrue(shouldLaunchMain(Lifecycle.State.STARTED))
        assertFalse(shouldLaunchMain(Lifecycle.State.CREATED))
        assertFalse(shouldLaunchMain(Lifecycle.State.DESTROYED))
        assertFalse(shouldLaunchMain(Lifecycle.State.INITIALIZED))
    }
}
