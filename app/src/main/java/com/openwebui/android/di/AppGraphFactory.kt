package com.openwebui.android.di

import android.content.Context
import com.openwebui.android.auth.AuthRepositoryImpl
import com.openwebui.android.auth.TokenManager
import com.openwebui.android.core.SystemClock
import com.openwebui.android.data.DataStoreSettingsStore
import com.openwebui.android.data.EncryptedTokenStore
import com.openwebui.android.net.FreshChatModelResolver
import com.openwebui.android.net.LocalHttpOnlyInterceptor
import com.openwebui.android.net.OpenWebUiHttpApi
import com.openwebui.android.notify.InMemoryPendingChatTracker
import com.openwebui.android.notify.ReplyWatchService
import com.openwebui.android.notify.ReplyWatchStarter
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

object AppGraphFactory {
    fun create(context: Context): AppGraph {
        val appContext = context.applicationContext
        val settingsStore = DataStoreSettingsStore(appContext)
        val baseUrlProvider: suspend () -> String? = { settingsStore.current().serverUrl }
        val api = OpenWebUiHttpApi(
            baseUrlProvider = baseUrlProvider,
            client = createHttpClient(),
        )
        val tokenManager = TokenManager(
            tokenStore = EncryptedTokenStore(appContext),
            clock = SystemClock,
            api = api,
        )
        val authRepository = AuthRepositoryImpl(
            api = api,
            tokenManager = tokenManager,
            settingsStore = settingsStore,
            baseUrlProvider = baseUrlProvider,
        )
        val pendingChatTracker = InMemoryPendingChatTracker(clock = SystemClock)
        val freshChatModel = FreshChatModelResolver(api, tokenManager, baseUrlProvider)
        val replyWatchStarter = ReplyWatchStarter { ReplyWatchService.start(appContext) }

        return object : AppGraph {
            override val settingsStore = settingsStore
            override val tokenProvider = tokenManager
            override val authRepository = authRepository
            override val api = api
            override val pendingChatTracker = pendingChatTracker
            override val freshChatModel = freshChatModel
            override val replyWatchStarter = replyWatchStarter
        }
    }

    internal fun createHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(LocalHttpOnlyInterceptor())
        .build()
}
