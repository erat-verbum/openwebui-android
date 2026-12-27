package com.openwebui.android.net

/**
 * Native Open WebUI v0.14.x HTTP calls. Implementations authenticate with the bearer access token
 * passed in; callers get tokens from [com.openwebui.android.auth.TokenProvider].
 */
interface OpenWebUiApi {
    /** GET {baseUrl}/api/version; used by setup (R1) and settings. */
    suspend fun checkServer(baseUrl: String): ServerCheckResult

    /** POST /api/v1/files/ (multipart, field `file`). */
    suspend fun uploadFile(
        accessToken: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
    ): UploadedFile

    /**
     * Upload with an explicit server `process` flag. `false` skips RAG extraction for raster
     * images/media; `true` (default) parses documents and may return with status pending.
     */
    suspend fun uploadFile(
        accessToken: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        process: Boolean,
    ): UploadedFile = uploadFile(accessToken, fileName, mimeType, bytes)

    /** GET /api/v1/files/{id}/process/status; status is pending/processing/completed/failed. */
    suspend fun getFileProcessStatus(accessToken: String, fileId: String): FileProcessStatus =
        FileProcessStatus(status = "completed")

    /** POST /api/chat/completions with `parent_id: null` and `session_id`. */
    suspend fun startChatCompletion(accessToken: String, request: ChatCompletionRequest): ChatRunStarted

    /**
     * GET /api/v1/chats/{chatId}; reduced to the fields needed for previews and polling.
     * Throws [ChatNotFoundException] when the server reports the chat as missing/inaccessible.
     */
    suspend fun getChat(accessToken: String, chatId: String): ChatSnapshot
}

/** Resolves the model Open WebUI would pick for a fresh chat, per send, never persisted (R10, D6). */
fun interface FreshChatModelProvider {
    suspend fun resolve(): String?
}
