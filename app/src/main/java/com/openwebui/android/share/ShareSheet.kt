package com.openwebui.android.share

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

sealed interface ShareUiState {
    data object Loading : ShareUiState

    data class Unavailable(
        val message: String,
        val showOpenApp: Boolean,
    ) : ShareUiState

    data class Ready(
        val payload: SharePayload,
        val stage: ShareStage = ShareStage.Sending,
        val preview: AttachmentPreview? = null,
    ) : ShareUiState
}

sealed interface ShareStage {
    data class Asking(val error: String? = null) : ShareStage
    data object Sending : ShareStage
    data class Error(val message: String) : ShareStage
}

/** Bottom sheet drawn over the translucent share activity (R7, D5). */
@Composable
fun ShareSheet(
    state: ShareUiState,
    question: String,
    onQuestionChange: (String) -> Unit,
    onSendQuestion: (String) -> Unit,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onOpenApp: () -> Unit,
) {
    BackHandler(onBack = onBack)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.32f)),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding(),
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 3.dp,
            shadowElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 24.dp, vertical = 20.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                when (state) {
                    ShareUiState.Loading -> LoadingContent(onCancel = onCancel)
                    is ShareUiState.Unavailable -> UnavailableContent(
                        state = state,
                        onOpenApp = onOpenApp,
                        onCancel = onCancel,
                    )
                    is ShareUiState.Ready -> ReadyContent(
                        state = state,
                        question = question,
                        onQuestionChange = onQuestionChange,
                        onSendQuestion = onSendQuestion,
                        onRetry = onRetry,
                        onCancel = onCancel,
                    )
                }
            }
        }
    }
}

@Composable
private fun LoadingContent(onCancel: () -> Unit) {
    Row(
        modifier = Modifier.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            modifier = Modifier
                .size(24.dp)
                .semantics { contentDescription = "Loading" },
            strokeWidth = 2.dp,
        )
        Spacer(Modifier.width(16.dp))
        Text("Loading…", style = MaterialTheme.typography.titleMedium)
    }
    Spacer(Modifier.height(8.dp))
    TextButton(
        onClick = onCancel,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
    ) {
        Text("Cancel")
    }
}

@Composable
private fun UnavailableContent(
    state: ShareUiState.Unavailable,
    onOpenApp: () -> Unit,
    onCancel: () -> Unit,
) {
    Text(
        text = if (state.showOpenApp) "Open WebUI" else "Can't share this",
        style = MaterialTheme.typography.titleLarge,
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = state.message,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(20.dp))
    if (state.showOpenApp) {
        Button(
            onClick = onOpenApp,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Text("Open app")
        }
        Spacer(Modifier.height(8.dp))
        TextButton(
            onClick = onCancel,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Text("Cancel")
        }
    } else {
        Button(
            onClick = onCancel,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Text("Close")
        }
    }
}

@Composable
private fun ReadyContent(
    state: ShareUiState.Ready,
    question: String,
    onQuestionChange: (String) -> Unit,
    onSendQuestion: (String) -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
) {
    when (val stage = state.stage) {
        is ShareStage.Asking -> AskingContent(
            payload = state.payload,
            preview = state.preview,
            question = question,
            onQuestionChange = onQuestionChange,
            error = stage.error,
            onSendQuestion = onSendQuestion,
            onCancel = onCancel,
        )
        ShareStage.Sending -> SendingContent(
            payload = state.payload,
            preview = state.preview,
            onCancel = onCancel,
        )
        is ShareStage.Error -> ErrorContent(
            payload = state.payload,
            preview = state.preview,
            message = stage.message,
            onRetry = onRetry,
            onCancel = onCancel,
        )
    }
}

@Composable
private fun AskingContent(
    payload: SharePayload,
    preview: AttachmentPreview?,
    question: String,
    onQuestionChange: (String) -> Unit,
    error: String?,
    onSendQuestion: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val isText = payload.content is SharedContent.Text
    Text(
        if (isText) "Ask a question" else "Ask about this file",
        style = MaterialTheme.typography.titleLarge,
    )
    Spacer(Modifier.height(16.dp))
    PreviewCard(payload, preview)
    Spacer(Modifier.height(16.dp))
    OutlinedTextField(
        value = question,
        onValueChange = onQuestionChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text("Your question") },
        placeholder = { Text(if (isText) "Ask about this…" else "Ask about this file…") },
        isError = error != null,
        supportingText = error?.let { message -> { Text(message) } },
        minLines = 2,
        maxLines = 4,
    )
    Spacer(Modifier.height(12.dp))
    Button(
        onClick = { onSendQuestion(question) },
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
    ) {
        Text("Send")
    }
    Spacer(Modifier.height(4.dp))
    TextButton(
        onClick = onCancel,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
    ) {
        Text("Cancel")
    }
}

@Composable
private fun SendingContent(
    payload: SharePayload,
    preview: AttachmentPreview?,
    onCancel: () -> Unit,
) {
    PreviewCard(payload, preview)
    Spacer(Modifier.height(16.dp))
    Row(
        modifier = Modifier.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            modifier = Modifier
                .size(28.dp)
                .semantics { contentDescription = "Starting chat" },
            strokeWidth = 3.dp,
        )
        Spacer(Modifier.width(16.dp))
        Text("Starting chat…", style = MaterialTheme.typography.titleMedium)
    }
    Spacer(Modifier.height(8.dp))
    Text(
        text = "This can take a few seconds for large files.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))
    TextButton(
        onClick = onCancel,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
    ) {
        Text("Cancel")
    }
}

@Composable
private fun ErrorContent(
    payload: SharePayload,
    preview: AttachmentPreview?,
    message: String,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
) {
    PreviewCard(payload, preview)
    Spacer(Modifier.height(16.dp))
    Text("Couldn't start the chat", style = MaterialTheme.typography.titleLarge)
    Spacer(Modifier.height(8.dp))
    Text(
        text = message,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(20.dp))
    Button(
        onClick = onRetry,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
    ) {
        Text("Try again")
    }
    Spacer(Modifier.height(8.dp))
    TextButton(
        onClick = onCancel,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
    ) {
        Text("Cancel")
    }
}

@Composable
private fun PreviewCard(payload: SharePayload, preview: AttachmentPreview?) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            when (val content = payload.content) {
                is SharedContent.Text -> {
                    Text(
                        text = if (content.isLink) "Shared link" else "Shared text",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = content.text,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                is SharedContent.Attachment -> {
                    val fileName = preview?.fileName ?: content.displayName ?: "File"
                    val details = preview?.let(::attachmentPreviewDetails)
                        ?.takeIf { it.isNotEmpty() }
                        ?: content.mimeType
                    Text(
                        text = "Shared file",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = fileName,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = details,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    payload.text?.let { sharedText ->
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = sharedText,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
