package com.openwebui.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/**
 * Presentational state for server setup (R1, R2, D2, N1).
 *
 * - [version] is the version reported by the server once a check succeeds.
 * - [versionSupported] is false when the server is reachable but not a supported v0.14.x
 *   release; chat still works, native features do not.
 * - [httpWarning] non-null opens the explicit unencrypted-connection warning dialog.
 * - [isFirstRun] switches between first-run setup and change-server mode.
 * - [saving] is true while Continue is saving the server and clearing old session data.
 */
data class SetupUiState(
    val url: String = "",
    val checking: Boolean = false,
    val error: String? = null,
    val version: String? = null,
    val httpWarning: String? = null,
    val canContinue: Boolean = false,
    val isFirstRun: Boolean = true,
    val versionSupported: Boolean = true,
    val saving: Boolean = false,
)

private const val HttpWarningCopy =
    "Anyone on this network can see your traffic and tokens. " +
        "Use HTTPS unless this is a trusted local server."

@Composable
fun SetupScreen(
    state: SetupUiState,
    onUrlChange: (String) -> Unit,
    onCheck: () -> Unit,
    onConfirmHttp: () -> Unit,
    onCancelHttpWarning: () -> Unit,
    onContinue: () -> Unit,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()

    Scaffold(modifier = modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(scrollState)
                .padding(horizontal = 24.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth(),
            ) {
                if (onBack != null) {
                    IconButton(onClick = onBack, enabled = !state.checking && !state.saving) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                }

                Text(
                    text = setupTitle(state.isFirstRun),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = if (state.isFirstRun) {
                        "Enter your Open WebUI server address. We'll check that it's reachable before you continue."
                    } else {
                        "Enter the server you want to use. Changing the server signs you out and clears this device's session."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(24.dp))

                OutlinedTextField(
                    value = state.url,
                    onValueChange = onUrlChange,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !state.checking && !state.saving,
                    label = { Text("Server address") },
                    placeholder = { Text("https://chat.example.com") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { if (canCheckServer(state)) onCheck() },
                    ),
                )
                Spacer(Modifier.height(12.dp))

                Button(
                    onClick = onCheck,
                    enabled = canCheckServer(state),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    if (state.checking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = LocalContentColor.current,
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(if (state.checking) "Checking…" else "Check server")
                }

                val error = state.error
                if (error != null) {
                    Spacer(Modifier.height(16.dp))
                    NoticeCard(
                        text = error,
                        icon = Icons.Outlined.ErrorOutline,
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        liveRegion = LiveRegionMode.Assertive,
                    )
                }

                val version = state.version
                if (version != null) {
                    Spacer(Modifier.height(16.dp))
                    if (state.versionSupported) {
                        NoticeCard(
                            text = "Connected · Open WebUI $version",
                            icon = Icons.Filled.CheckCircle,
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            liveRegion = LiveRegionMode.Polite,
                        )
                    } else {
                        NoticeCard(
                            text = "Connected to Open WebUI $version. Chat still works, but reply " +
                                "notifications and sharing are disabled because they need Open WebUI v0.14.x.",
                            icon = Icons.Filled.WarningAmber,
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            liveRegion = LiveRegionMode.Polite,
                        )
                    }
                }

                Spacer(Modifier.height(24.dp))
                Button(
                    onClick = onContinue,
                    enabled = canContinueSetup(state),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    if (state.saving) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = LocalContentColor.current,
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(if (state.saving) "Continuing…" else "Continue")
                }

                if (onBack != null) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onBack,
                        enabled = !state.checking && !state.saving,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("Cancel")
                    }
                }
            }
        }
    }

    if (state.httpWarning != null) {
        AlertDialog(
            onDismissRequest = onCancelHttpWarning,
            icon = {
                Icon(
                    imageVector = Icons.Filled.WarningAmber,
                    contentDescription = null,
                )
            },
            title = { Text("Unencrypted connection") },
            text = { Text(HttpWarningCopy) },
            confirmButton = {
                TextButton(onClick = onConfirmHttp) {
                    Text("Use HTTP anyway")
                }
            },
            dismissButton = {
                TextButton(onClick = onCancelHttpWarning) {
                    Text("Cancel")
                }
            },
        )
    }
}
