package com.openwebui.android.share

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.openwebui.android.MainActivity
import com.openwebui.android.OpenWebUiApp
import com.openwebui.android.core.InternalHandoff
import com.openwebui.android.core.InternalNavigation
import com.openwebui.android.core.IntentExtras
import com.openwebui.android.data.AppSettings
import com.openwebui.android.di.AppGraph
import com.openwebui.android.ui.OpenWebUiTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Transparent share target (R6, R7, D5). The concrete subclasses map each Android share/Process
 * text menu item to its action; this base starts native sends or hands off to [MainActivity].
 */
abstract class ShareActivity : ComponentActivity() {
    abstract val shareTarget: ShareTarget

    private lateinit var viewModel: ShareViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val graph = (application as OpenWebUiApp).graph
        val attachmentLoader = SharedContentReader(contentResolver, cacheDir)
        viewModel = createShareViewModel(graph, attachmentLoader)
        if (!viewModel.hasSession) {
            val restored = savedInstanceState?.let(::restoreShareSessionState)
            if (restored != null) {
                viewModel.restore(restored)
            } else {
                viewModel.onParseResult(ShareIntentParser.parse(intent))
            }
        }
        setContent {
            val session by viewModel.state.collectAsState()
            OpenWebUiTheme {
                ShareSheet(
                    state = session.uiState,
                    question = session.question,
                    onQuestionChange = viewModel::onQuestionChange,
                    onSendQuestion = viewModel::onSendQuestion,
                    onBack = viewModel::onBack,
                    onRetry = viewModel::onRetry,
                    onCancel = viewModel::cancel,
                    onOpenApp = { launchMain(Intent(this, MainActivity::class.java)) },
                )
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { session ->
                    val navigation = session.navigation ?: return@collect
                    if (isChangingConfigurations) return@collect
                    viewModel.onNavigationHandled()
                    handleNavigation(navigation)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewModel.onParseResult(ShareIntentParser.parse(intent))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::viewModel.isInitialized) {
            saveShareSessionState(outState, viewModel.state.value)
        }
    }

    private fun handleNavigation(navigation: ShareNavigation) {
        when (navigation) {
            is ShareNavigation.OpenChat -> {
                val token = InternalHandoff.issue(InternalNavigation(chatId = navigation.chatId))
                val intent = Intent(this, MainActivity::class.java)
                    .putExtra(IntentExtras.EXTRA_HANDOFF_TOKEN, token)
                launchMain(intent)
            }
            is ShareNavigation.OpenAskText -> {
                val token = InternalHandoff.issue(InternalNavigation(prefillText = navigation.text))
                val intent = Intent(this, MainActivity::class.java)
                    .putExtra(IntentExtras.EXTRA_HANDOFF_TOKEN, token)
                launchMain(intent)
            }
            ShareNavigation.Close -> finish()
        }
    }

    private fun launchMain(intent: Intent) {
        if (shouldLaunchMain(lifecycle.currentState)) {
            startActivity(intent)
        }
        finish()
    }

    private fun createShareViewModel(
        graph: AppGraph,
        attachmentLoader: SharedContentReader,
    ): ShareViewModel {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val sender = ExplainSender(
                    tokenProvider = graph.tokenProvider,
                    api = graph.api,
                    modelProvider = graph.freshChatModel,
                    pendingTracker = graph.pendingChatTracker,
                    replyWatchStarter = graph.replyWatchStarter,
                    attachmentLoader = attachmentLoader,
                    canWatchReplies = {
                        val settings = graph.settingsStore.current()
                        settings.notificationsEnabled && settings.nativeFeaturesAvailable
                    },
                    promptProvider = {
                        val settings = graph.settingsStore.current()
                        SharePrompts(
                            explain = settings.explainPrompt,
                            summarize = settings.summarizePrompt,
                            translateLanguage = settings.translateLanguage,
                        )
                    },
                )
                return ShareViewModel(
                    sender = sender,
                    attachmentLoader = attachmentLoader,
                    target = shareTarget,
                    resolveStartupState = { payload -> resolveStartupShareState(graph, payload) },
                ) as T
            }
        }
        return ViewModelProvider(this, factory)[ShareViewModel::class.java]
    }
}

internal fun shouldLaunchMain(lifecycleState: Lifecycle.State): Boolean =
    lifecycleState.isAtLeast(Lifecycle.State.STARTED)

private suspend fun resolveStartupShareState(
    graph: AppGraph,
    payload: SharePayload,
): ShareUiState {
    val settings = graph.settingsStore.current()
    val hasServer = !settings.serverUrl.isNullOrBlank()
    val signedIn = graph.authRepository.isSignedIn.value
    val tokenAvailable = if (!hasServer || signedIn) false else tokenAvailable(graph)
    val hasSession = hasServer && (signedIn || tokenAvailable)
    val hasStoredSession = if (!hasServer || hasSession) false else storedSessionExists(graph)
    return resolveShareUiState(settings, signedIn, hasSession, payload, hasStoredSession)
}

private suspend fun tokenAvailable(graph: AppGraph): Boolean =
    try {
        graph.tokenProvider.accessToken() != null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

private suspend fun storedSessionExists(graph: AppGraph): Boolean =
    try {
        graph.tokenProvider.hasSession()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

internal fun resolveShareUiState(
    settings: AppSettings,
    signedIn: Boolean,
    tokenAvailable: Boolean,
    payload: SharePayload,
    hasStoredSession: Boolean = false,
): ShareUiState {
    if (settings.serverUrl.isNullOrBlank() || (!signedIn && !tokenAvailable)) {
        return ShareUiState.Unavailable(
            if (hasStoredSession && !settings.serverUrl.isNullOrBlank()) {
                "Couldn't reach the server. Check your connection and try again."
            } else {
                "Set up Open WebUI and sign in first."
            },
            showOpenApp = true,
        )
    }
    if (!settings.nativeFeaturesAvailable) {
        return ShareUiState.Unavailable(
            "This server version doesn't support sharing from the app. Chat still works.",
            showOpenApp = true,
        )
    }
    return ShareUiState.Ready(payload)
}

internal fun blankQuestionStage(): ShareStage =
    ShareStage.Asking(error = PromptTemplates.BLANK_QUESTION)
