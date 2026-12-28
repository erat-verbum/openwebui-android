package com.openwebui.android.net

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject

/** Result of validating a server address against GET /api/version (R1, D2). */
sealed interface ServerCheckResult {
    /** Reachable and v0.14.x; native features are available. */
    data class Compatible(val baseUrl: String, val version: String) : ServerCheckResult

    /** Reachable but a different Open WebUI version; chat works, native features are disabled (D2). */
    data class UnsupportedVersion(val baseUrl: String, val version: String) : ServerCheckResult

    data class Unreachable(val message: String) : ServerCheckResult
}

@Serializable
data class UploadedFileMeta(
    val content_type: String? = null,
    val collection_name: String? = null,
    val size: Long? = null,
)

@Serializable
data class UploadedFileData(
    val status: String? = null,
    val error: String? = null,
)

/** Subset of the Open WebUI file model returned by POST /api/v1/files/ that the app needs. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class UploadedFile(
    val id: String,
    val filename: String = "",
    val meta: UploadedFileMeta? = null,
    val data: UploadedFileData? = null,
    /** The complete upload response JSON, embedded as the file item's `file` field. */
    @Transient val raw: JsonObject? = null,
)

/** Result of GET /api/v1/files/{id}/process/status. */
data class FileProcessStatus(
    val status: String,
    val error: String? = null,
)

@Serializable
data class UserMessageRequest(
    val id: String,
    val role: String = "user",
    val content: String,
    val files: List<JsonObject>? = null,
    /** Unix epoch seconds, matching the web UI's user message timestamp. */
    val timestamp: Long? = null,
)

@Serializable
data class BackgroundTasksRequest(
    @SerialName("title_generation") val titleGeneration: Boolean = true,
    @SerialName("tags_generation") val tagsGeneration: Boolean = true,
    @SerialName("follow_up_generation") val followUpGeneration: Boolean = true,
)

/**
 * Body for POST /api/chat/completions (D6). Must be serialized with defaults and explicit nulls
 * enabled so `parent_id: null` is present: the server creates a new chat only when the key exists.
 */
@Serializable
data class ChatFeaturesRequest(
    @SerialName("web_search") val webSearch: Boolean = false,
)

@Serializable
data class ChatCompletionRequest(
    val model: String,
    /** Match the web UI: stream the provider response even for background runs. */
    val stream: Boolean = true,
    /** Feature flags Open WebUI uses to add built-in tools (web search/fetch_url). */
    val features: ChatFeaturesRequest? = null,
    @SerialName("parent_id") val parentId: String? = null,
    @SerialName("user_message") val userMessage: UserMessageRequest,
    /** Assistant placeholder message id. */
    val id: String,
    /** Presence of session_id makes this a background run that returns immediately. */
    @SerialName("session_id") val sessionId: String,
    /** Top-level files list, matching what the web UI sends. */
    val files: List<JsonObject>? = null,
    @SerialName("background_tasks") val backgroundTasks: BackgroundTasksRequest? = BackgroundTasksRequest(),
)

@Serializable
data class ChatRunStarted(
    val status: Boolean? = null,
    @SerialName("run_ids") val runIds: List<String> = emptyList(),
    @SerialName("chat_id") val chatId: String = "",
)

/** Minimal chat snapshot used for notification previews and polling fallback (D8). */
data class ChatSnapshot(
    val chatId: String,
    val title: String = "",
    /** True while the latest assistant reply is still generating (ignores title/tag/follow-up runs). */
    val isRunning: Boolean = false,
    val lastAssistantText: String? = null,
    val lastAssistantError: String? = null,
    val lastAssistantMessageId: String? = null,
    val lastAssistantDone: Boolean? = null,
    val runIds: List<String> = emptyList(),
)

/** One model from GET /api/v1/models, reduced to what fresh-chat resolution needs (R10). */
@Serializable
data class ModelInfo(
    val id: String,
    val info: ModelInfoDetails? = null,
)

@Serializable
data class ModelInfoDetails(
    val meta: ModelMeta? = null,
)

@Serializable
data class ModelCapabilities(
    @SerialName("web_search") val webSearch: Boolean? = null,
)

@Serializable
data class ModelMeta(
    val hidden: Boolean? = null,
    val capabilities: ModelCapabilities? = null,
    val defaultFeatureIds: List<String>? = null,
)
