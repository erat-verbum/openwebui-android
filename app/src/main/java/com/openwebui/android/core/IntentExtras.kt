package com.openwebui.android.core

import java.net.URLEncoder

/** Intent extras and deep-link constants shared between activities. */
object IntentExtras {
    const val SCHEME = "openwebui-android"
    const val HOST_CHAT = "chat"

    /** MainActivity extra: one-time token for process-local navigation/prefill handoff. */
    const val EXTRA_HANDOFF_TOKEN = "com.openwebui.android.extra.HANDOFF_TOKEN"

    /** Builds the deep link for [chatId], percent-encoding the id as a single path segment. */
    fun chatUri(chatId: String): String {
        val encoded = URLEncoder.encode(chatId, "UTF-8").replace("+", "%20")
        return "$SCHEME://$HOST_CHAT/$encoded"
    }
}
