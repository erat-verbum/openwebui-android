package com.openwebui.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.openwebui.android.share.PromptTemplates

/**
 * Presentational state for Settings (R3, R15, R17, D2).
 *
 * - [notificationPermissionGranted] is false on Android 13+ while the POST_NOTIFICATIONS
 *   permission is missing; the notification section then offers "Allow notifications".
 * - [nativeFeaturesAvailable] false or a non-null [nativeFeaturesMessage] shows the D2
 *   compatibility card. [nativeFeaturesMessage] should explain that chat still works while
 *   reply notifications and sharing are disabled.
 * - [busy] disables actions while an operation runs.
 */
data class SettingsUiState(
    val serverUrl: String = "",
    val notificationsEnabled: Boolean = true,
    val appVersion: String = "",
    val nativeFeaturesAvailable: Boolean = true,
    val nativeFeaturesMessage: String? = null,
    val busy: Boolean = false,
    val notificationPermissionGranted: Boolean = true,
    val explainPrompt: String = PromptTemplates.DEFAULT_EXPLAIN_PROMPT,
    val summarizePrompt: String = PromptTemplates.DEFAULT_SUMMARIZE_PROMPT,
    val translateLanguage: String = PromptTemplates.DEFAULT_TRANSLATE_LANGUAGE,
    val boldText: Boolean = false,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    state: SettingsUiState,
    onBack: () -> Unit,
    onChangeServer: () -> Unit,
    onNotificationsChange: (Boolean) -> Unit,
    onSignOut: () -> Unit,
    onRequestNotificationPermission: () -> Unit = {},
    onExplainPromptChange: (String) -> Unit = {},
    onSummarizePromptChange: (String) -> Unit = {},
    onTranslateLanguageChange: (String) -> Unit = {},
    onBoldTextChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var showSignOutDialog by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "Settings",
                        modifier = Modifier.semantics { heading() },
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack, enabled = !state.busy) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 16.dp),
            ) {
                if (state.busy) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp)
                            .semantics { contentDescription = "Updating settings" },
                    )
                }

                if (!state.nativeFeaturesAvailable || state.nativeFeaturesMessage != null) {
                    val warning = state.nativeFeaturesMessage?.takeIf { it.isNotBlank() }
                        ?: "Chat still works, but reply notifications and sharing are disabled " +
                        "because this server does not support the features they need."
                    NoticeCard(
                        text = warning,
                        icon = Icons.Filled.WarningAmber,
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        liveRegion = LiveRegionMode.Polite,
                        modifier = Modifier.padding(bottom = 16.dp),
                    )
                }

                SettingsSection(title = "Server") {
                    Text(
                        text = "Server address",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = state.serverUrl,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Changing the server signs you out and clears local data from this device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(16.dp))
                    OutlinedButton(
                        onClick = onChangeServer,
                        enabled = !state.busy,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("Change server")
                    }
                }

                SettingsSection(title = "Display") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = state.boldText,
                                enabled = !state.busy,
                                role = Role.Switch,
                                onValueChange = onBoldTextChange,
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Bold text",
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "Show all text in Open WebUI in bold. Helps readability on e-readers.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = state.boldText,
                            onCheckedChange = null,
                            enabled = !state.busy,
                        )
                    }
                }

                SettingsSection(title = "Share menu") {
                    Text(
                        text = "Prompts sent when you choose Explain or Summarize from the share sheet, " +
                            "and the language used by Translate. Shared text or a file caption is quoted " +
                            "above the prompt; attachments are uploaded with it. Leave a field blank to use " +
                            "its default.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = state.explainPrompt,
                        onValueChange = onExplainPromptChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !state.busy && state.nativeFeaturesAvailable,
                        label = { Text("Explain prompt") },
                        placeholder = { Text(PromptTemplates.DEFAULT_EXPLAIN_PROMPT) },
                        supportingText = { Text("Default: ${PromptTemplates.DEFAULT_EXPLAIN_PROMPT}") },
                        minLines = 2,
                        maxLines = 4,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = state.summarizePrompt,
                        onValueChange = onSummarizePromptChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !state.busy && state.nativeFeaturesAvailable,
                        label = { Text("Summarize prompt") },
                        placeholder = { Text(PromptTemplates.DEFAULT_SUMMARIZE_PROMPT) },
                        supportingText = { Text("Default: ${PromptTemplates.DEFAULT_SUMMARIZE_PROMPT}") },
                        minLines = 2,
                        maxLines = 4,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = state.translateLanguage,
                        onValueChange = onTranslateLanguageChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !state.busy && state.nativeFeaturesAvailable,
                        singleLine = true,
                        label = { Text("Translate language") },
                        placeholder = { Text(PromptTemplates.DEFAULT_TRANSLATE_LANGUAGE) },
                        supportingText = {
                            Text("Target language for Translate. Default: ${PromptTemplates.DEFAULT_TRANSLATE_LANGUAGE}")
                        },
                    )
                }

                SettingsSection(title = "Notifications") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = state.notificationsEnabled,
                                enabled = !state.busy && state.nativeFeaturesAvailable,
                                role = Role.Switch,
                                onValueChange = onNotificationsChange,
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Reply notifications",
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "Notify when a reply finishes while the app is in the background.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = state.notificationsEnabled,
                            onCheckedChange = null,
                            enabled = !state.busy && state.nativeFeaturesAvailable,
                        )
                    }

                    if (!state.notificationPermissionGranted &&
                        state.notificationsEnabled &&
                        state.nativeFeaturesAvailable
                    ) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = "Android notification permission is off. Allow notifications so " +
                                "replies can alert you while the app is in the background.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = onRequestNotificationPermission,
                            enabled = !state.busy,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("Allow notifications")
                        }
                    }
                }

                SettingsSection(title = "About") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "App version",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Spacer(Modifier.width(16.dp))
                        Text(
                            text = state.appVersion,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                OutlinedButton(
                    onClick = { showSignOutDialog = true },
                    enabled = !state.busy,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    if (state.busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = LocalContentColor.current,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Logout,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text("Sign out")
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (showSignOutDialog) {
        AlertDialog(
            onDismissRequest = { if (!state.busy) showSignOutDialog = false },
            icon = {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Logout,
                    contentDescription = null,
                )
            },
            title = { Text("Sign out?") },
            text = {
                Text(
                    "This removes your session, tokens and local data from this device " +
                        "except the server address.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSignOutDialog = false
                        onSignOut()
                    },
                    enabled = !state.busy,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text("Sign out")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showSignOutDialog = false },
                    enabled = !state.busy,
                ) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun SettingsSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    SectionHeading(title)
    Spacer(Modifier.height(8.dp))
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            content = content,
        )
    }
    Spacer(Modifier.height(24.dp))
}
