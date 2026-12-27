package com.openwebui.android.ui

/** Title for the setup screen in first-run versus change-server mode. */
internal fun setupTitle(isFirstRun: Boolean): String =
    if (isFirstRun) "Connect your Open WebUI server" else "Change server"

/** Whether the setup screen's Check server button and IME action are active. */
internal fun canCheckServer(state: SetupUiState): Boolean =
    !state.checking && !state.saving && state.url.isNotBlank()

/** Whether the setup screen's Continue button is active. */
internal fun canContinueSetup(state: SetupUiState): Boolean =
    state.canContinue && !state.checking && !state.saving

/** Whether the sign-in form can be submitted. */
internal fun canSubmitSignIn(state: SignInUiState): Boolean =
    !state.busy && state.email.isNotBlank() && state.password.isNotEmpty()

/** Whether the MFA form can be submitted. Authenticator codes have at least six characters. */
internal fun canSubmitMfa(state: SignInUiState): Boolean =
    !state.busy &&
        if (state.mfaRecovery) state.mfaCode.isNotBlank() else state.mfaCode.trim().length >= 6

/** Prompt shown above the MFA code field. */
internal fun mfaPrompt(state: SignInUiState): String {
    state.mfaMessage?.takeIf { it.isNotBlank() }?.let { return it }
    return if (state.mfaRecovery) {
        "Enter one of your recovery codes."
    } else {
        "Enter the code from your authenticator app."
    }
}
