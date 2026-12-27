package com.openwebui.android.di

import com.openwebui.android.auth.AuthRepository
import com.openwebui.android.auth.TokenProvider
import com.openwebui.android.data.SettingsStore
import com.openwebui.android.net.FreshChatModelProvider
import com.openwebui.android.net.OpenWebUiApi
import com.openwebui.android.notify.PendingChatTracker
import com.openwebui.android.notify.ReplyWatchStarter

/** Application-wide services, created once in [com.openwebui.android.OpenWebUiApp]. */
interface AppGraph {
    val settingsStore: SettingsStore
    val tokenProvider: TokenProvider
    val authRepository: AuthRepository
    val api: OpenWebUiApi
    val pendingChatTracker: PendingChatTracker
    val freshChatModel: FreshChatModelProvider
    val replyWatchStarter: ReplyWatchStarter
}
