package com.openwebui.android.core

/**
 * One-time, process-local handoff for internal navigation/prefill extras passed from
 * [com.openwebui.android.share.ShareActivity] to the exported MainActivity. The exported
 * activity only honours the opaque token, so other apps cannot inject composer text or
 * arbitrary internal extras by launching it directly. Entries are consumed once.
 */
data class InternalNavigation(
    val chatId: String? = null,
    val prefillText: String? = null,
    val openSettings: Boolean = false,
)

object InternalHandoff {
    private const val MAX_PENDING = 16
    private val pending = LinkedHashMap<String, InternalNavigation>()

    @Synchronized
    fun issue(navigation: InternalNavigation): String {
        val token = java.util.UUID.randomUUID().toString()
        pending[token] = navigation
        while (pending.size > MAX_PENDING) {
            val oldest = pending.keys.firstOrNull() ?: break
            pending.remove(oldest)
        }
        return token
    }

    @Synchronized
    fun consume(token: String?): InternalNavigation? {
        val key = token?.trim().orEmpty()
        if (key.isEmpty()) return null
        return pending.remove(key)
    }

    @Synchronized
    internal fun resetForTest() {
        pending.clear()
    }
}
