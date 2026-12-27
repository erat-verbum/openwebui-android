package com.openwebui.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiLogicTest {
    @Test
    fun setupTitleDependsOnMode() {
        assertEquals("Connect your Open WebUI server", setupTitle(isFirstRun = true))
        assertEquals("Change server", setupTitle(isFirstRun = false))
    }

    @Test
    fun checkServerNeedsNonBlankUrlAndNotCheckingOrSaving() {
        assertTrue(canCheckServer(SetupUiState(url = "https://chat.example.com")))
        assertFalse(canCheckServer(SetupUiState(url = "   ")))
        assertFalse(canCheckServer(SetupUiState(url = "https://chat.example.com", checking = true)))
        assertFalse(canCheckServer(SetupUiState(url = "https://chat.example.com", saving = true)))
    }

    @Test
    fun continueSetupDisabledWhileCheckingOrSaving() {
        assertTrue(canContinueSetup(SetupUiState(canContinue = true)))
        assertFalse(canContinueSetup(SetupUiState(canContinue = false)))
        assertFalse(canContinueSetup(SetupUiState(canContinue = true, checking = true)))
        assertFalse(canContinueSetup(SetupUiState(canContinue = true, saving = true)))
    }

    @Test
    fun signInNeedsEmailPasswordAndNotBusy() {
        assertTrue(canSubmitSignIn(SignInUiState(email = "a@b.c", password = "secret")))
        assertFalse(canSubmitSignIn(SignInUiState(email = "", password = "secret")))
        assertFalse(canSubmitSignIn(SignInUiState(email = "a@b.c", password = "")))
        assertFalse(canSubmitSignIn(SignInUiState(email = "a@b.c", password = "secret", busy = true)))
    }

    @Test
    fun mfaNeedsSixCharactersOrAnyRecoveryCode() {
        assertTrue(canSubmitMfa(SignInUiState(mfaCode = "123456")))
        assertFalse(canSubmitMfa(SignInUiState(mfaCode = "12345")))
        assertFalse(canSubmitMfa(SignInUiState(mfaCode = "123456", busy = true)))
        assertTrue(canSubmitMfa(SignInUiState(mfaCode = "abc", mfaRecovery = true)))
        assertFalse(canSubmitMfa(SignInUiState(mfaCode = "   ", mfaRecovery = true)))
    }

    @Test
    fun mfaPromptUsesServerMessageOrSensibleDefault() {
        assertEquals("Use the code", mfaPrompt(SignInUiState(mfaMessage = "Use the code")))
        assertEquals(
            "Enter the code from your authenticator app.",
            mfaPrompt(SignInUiState()),
        )
        assertEquals(
            "Enter one of your recovery codes.",
            mfaPrompt(SignInUiState(mfaRecovery = true)),
        )
    }
}
