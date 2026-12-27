@file:OptIn(ExperimentalSerializationApi::class)

package com.openwebui.android.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

open class OpenWebUiHttpApi(
    private val baseUrlProvider: suspend () -> String? = { null },
    private val client: OkHttpClient = OkHttpClient(),
    private val json: Json = DEFAULT_JSON,
) : OpenWebUiApi {

    override suspend fun checkServer(baseUrl: String): ServerCheckResult {
        val normalized = ServerUrl.normalize(baseUrl)
            ?: return ServerCheckResult.Unreachable("Enter a valid server address.")
        val url = normalized.toHttpUrlOrNull()
            ?: return ServerCheckResult.Unreachable("Enter a valid server address.")
        return try {
            val body = execute("GET", url.endpoint("api", "version"))
            val version = runCatching { json.parseToJsonElement(body) }.getOrNull()
                ?.let { it as? JsonObject }
                ?.stringOrNull("version")
                ?.takeIf { it.isNotBlank() }
            when {
                version == null ->
                    ServerCheckResult.Unreachable("That server did not return an Open WebUI version.")
                version.startsWith("0.14.") ->
                    ServerCheckResult.Compatible(normalized, version)
                else ->
                    ServerCheckResult.UnsupportedVersion(normalized, version)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            ServerCheckResult.Unreachable(e.message ?: "The server returned an error.")
        } catch (e: IOException) {
            ServerCheckResult.Unreachable("Could not reach the server. Check the address and connection.")
        } catch (e: Exception) {
            ServerCheckResult.Unreachable("Could not reach the server. Check the address and connection.")
        }
    }

    override suspend fun uploadFile(
        accessToken: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
    ): UploadedFile = uploadFile(accessToken, fileName, mimeType, bytes, process = true)

    override suspend fun uploadFile(
        accessToken: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        process: Boolean,
    ): UploadedFile {
        val baseUrl = resolveBaseUrl()
        val mediaType = mimeType.toMediaTypeOrNull() ?: OCTET_STREAM
        val part = MultipartBody.Part.createFormData("file", fileName, bytes.toRequestBody(mediaType))
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addPart(part)
            .build()
        val url = baseUrl.endpoint("api", "v1", "files", "")
            .withQuery("process" to process.toString())
        val response = execute("POST", url, accessToken, body)
        val root = parseObject(response, UNEXPECTED_UPLOAD_RESPONSE)
        val id = root.stringOrNull("id")?.takeIf { it.isNotBlank() }
            ?: throw ApiException(null, UNEXPECTED_UPLOAD_RESPONSE)
        val meta = (root["meta"] as? JsonObject)?.let { element ->
            runCatching { json.decodeFromJsonElement(UploadedFileMeta.serializer(), element) }.getOrNull()
        }
        return UploadedFile(
            id = id,
            filename = root.stringOrNull("filename").orEmpty(),
            meta = meta,
            data = parseUploadData(root),
            raw = root,
        )
    }

    override suspend fun getFileProcessStatus(accessToken: String, fileId: String): FileProcessStatus {
        val url = resolveBaseUrl().endpoint("api", "v1", "files", fileId, "process", "status")
        val response = execute("GET", url, accessToken)
        val root = parseObject(response, UNEXPECTED_FILE_STATUS_RESPONSE)
        val status = root.stringOrNull("status")?.takeIf { it.isNotBlank() }
            ?: throw ApiException(null, UNEXPECTED_FILE_STATUS_RESPONSE)
        return FileProcessStatus(
            status = status,
            error = errorText(root["error"])?.takeIf { it.isNotBlank() },
        )
    }

    override suspend fun startChatCompletion(
        accessToken: String,
        request: ChatCompletionRequest,
    ): ChatRunStarted {
        val baseUrl = resolveBaseUrl()
        val payload = json.encodeToString(ChatCompletionRequest.serializer(), request)
        val response = execute(
            "POST",
            baseUrl.endpoint("api", "chat", "completions"),
            accessToken,
            payload.toRequestBody(JSON_MEDIA_TYPE),
        )
        val root = parseObject(response, "The server returned an unexpected chat response.")
        errorText(root["error"])?.let { throw ApiException(null, it) }
        val chatId = root.stringOrNull("chat_id")?.takeIf { it.isNotBlank() }
            ?: throw ApiException(null, "The server did not return a chat id.")
        val runIds = (root["run_ids"] as? JsonArray)?.mapNotNull { it.stringOrNull() } ?: emptyList()
        val status = (root["status"] as? JsonPrimitive)
            ?.takeIf { it !is JsonNull }
            ?.booleanOrNull
        return ChatRunStarted(status = status, runIds = runIds, chatId = chatId)
    }

    override suspend fun getChat(accessToken: String, chatId: String): ChatSnapshot {
        val baseUrl = resolveBaseUrl()
        val response = try {
            execute("GET", baseUrl.endpoint("api", "v1", "chats", chatId), accessToken)
        } catch (e: ApiException) {
            if (e.statusCode == 401 && isChatNotFoundDetail(e.detail ?: e.message)) {
                throw ChatNotFoundException(e.message ?: CHAT_NOT_FOUND_DETAIL)
            }
            throw e
        }
        val root = runCatching { json.parseToJsonElement(response) }.getOrNull() as? JsonObject
            ?: throw ApiException(null, UNEXPECTED_CHAT_RESPONSE)
        val chat = root["chat"] as? JsonObject
            ?: throw ApiException(null, UNEXPECTED_CHAT_RESPONSE)
        val history = chat["history"] as? JsonObject
            ?: throw ApiException(null, UNEXPECTED_CHAT_RESPONSE)
        val messages = history["messages"] as? JsonObject
            ?: throw ApiException(null, UNEXPECTED_CHAT_RESPONSE)

        val entries = messages.entries.mapNotNull { (key, value) ->
            val obj = value as? JsonObject ?: return@mapNotNull null
            val id = obj.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: key
            MessageEntry(key, id, obj)
        }
        val currentId = history.stringOrNull("currentId") ?: history.stringOrNull("current_id")
        val lastAssistant = selectActiveAssistant(entries, currentId)

        val done = lastAssistant?.obj?.booleanOrNullStrict("done")
        val assistantRunId = ((lastAssistant?.obj?.get("meta") as? JsonObject)
            ?.stringOrNull("run_id"))
            ?.takeIf { it.isNotBlank() }
        val runIds = when (val runIdsElement = root["run_ids"]) {
            is JsonArray -> runIdsElement.mapNotNull { it.stringOrNull() }
            else -> listOfNotNull(assistantRunId)
        }
        val isRunning = if (lastAssistant != null && done != null) {
            !done
        } else {
            runIds.isNotEmpty()
        }

        return ChatSnapshot(
            chatId = root.stringOrNull("id")?.takeIf { it.isNotBlank() } ?: chatId,
            title = root.stringOrNull("title").orEmpty(),
            isRunning = isRunning,
            lastAssistantText = lastAssistant?.let { messageContent(it.obj["content"]) }
                ?.takeIf { it.isNotBlank() },
            lastAssistantError = lastAssistant?.let { errorText(it.obj["error"]) }
                ?.takeIf { it.isNotBlank() },
            lastAssistantMessageId = lastAssistant?.id,
            lastAssistantDone = done,
            runIds = runIds,
        )
    }

    suspend fun signIn(email: String, password: String, baseUrl: String? = null): SignInHttpResult {
        val base = resolveBaseUrl(baseUrl)
        val body = buildJsonObject {
            put("email", email)
            put("password", password)
        }.toString().toRequestBody(JSON_MEDIA_TYPE)
        val response = execute("POST", base.endpoint("api", "v1", "auths", "signin"), body = body)
        return parseSignInResult(response)
    }

    suspend fun verifyMfa(
        challengeToken: String,
        code: String,
        recovery: Boolean = false,
        baseUrl: String? = null,
    ): SignInHttpResult {
        val base = resolveBaseUrl(baseUrl)
        val body = buildJsonObject {
            put("challenge_token", challengeToken)
            put("code", code)
            put("recovery", recovery)
        }.toString().toRequestBody(JSON_MEDIA_TYPE)
        val response = execute("POST", base.endpoint("api", "v1", "auths", "mfa", "verify"), body = body)
        return parseSignInResult(response)
    }

    suspend fun createSession(
        accessToken: String,
        name: String = SESSION_NAME,
        baseUrl: String? = null,
    ): SessionCredentials {
        val base = resolveBaseUrl(baseUrl)
        val body = buildJsonObject { put("name", name) }.toString().toRequestBody(JSON_MEDIA_TYPE)
        val response = execute("POST", base.endpoint("api", "v1", "auths", "sessions"), accessToken, body)
        return parseSessionCredentials(response)
    }

    open suspend fun refresh(
        refreshToken: String,
        requestId: String,
        baseUrl: String? = null,
    ): SessionCredentials {
        val base = resolveBaseUrl(baseUrl)
        val body = buildJsonObject {
            put("refresh_token", refreshToken)
            put("request_id", requestId)
        }.toString().toRequestBody(JSON_MEDIA_TYPE)
        val response = execute("POST", base.endpoint("api", "v1", "auths", "sessions", "refresh"), body = body)
        return parseSessionCredentials(response)
    }

    suspend fun revokeSession(accessToken: String, sessionId: String, baseUrl: String? = null) {
        val base = resolveBaseUrl(baseUrl)
        execute("DELETE", base.endpoint("api", "v1", "auths", "sessions", sessionId), accessToken)
    }

    suspend fun requestBrowserSession(
        name: String,
        redirectUri: String,
        state: String,
        codeChallenge: String,
        baseUrl: String? = null,
    ): String {
        val base = resolveBaseUrl(baseUrl)
        val body = buildJsonObject {
            put("name", name)
            put("redirect_uri", redirectUri)
            put("state", state)
            put("code_challenge", codeChallenge)
        }.toString().toRequestBody(JSON_MEDIA_TYPE)
        val response = execute("POST", base.endpoint("api", "v1", "auths", "sessions", "requests"), body = body)
        val root = parseObject(response, "The server returned an unexpected browser sign-in response.")
        return root.stringOrNull("session_id")?.takeIf { it.isNotBlank() }
            ?: throw ApiException(null, "The server did not return a sign-in request id.")
    }

    suspend fun exchangeBrowserSession(
        sessionId: String,
        code: String,
        codeVerifier: String,
        redirectUri: String,
        baseUrl: String? = null,
    ): SessionCredentials {
        val base = resolveBaseUrl(baseUrl)
        val body = buildJsonObject {
            put("session_id", sessionId)
            put("code", code)
            put("code_verifier", codeVerifier)
            put("redirect_uri", redirectUri)
        }.toString().toRequestBody(JSON_MEDIA_TYPE)
        val response = execute("POST", base.endpoint("api", "v1", "auths", "sessions", "exchange"), body = body)
        return parseSessionCredentials(response)
    }

    suspend fun getUserSettings(accessToken: String, baseUrl: String? = null): JsonObject {
        val base = resolveBaseUrl(baseUrl)
        val response = execute("GET", base.endpoint("api", "v1", "users", "user", "settings"), accessToken)
        val element = runCatching { json.parseToJsonElement(response) }.getOrNull()
        return element as? JsonObject ?: JsonObject(emptyMap())
    }

    suspend fun getConfig(accessToken: String, baseUrl: String? = null): JsonObject {
        val base = resolveBaseUrl(baseUrl)
        val response = execute("GET", base.endpoint("api", "config"), accessToken)
        val root = parseObject(response, "The server returned unexpected configuration.")
        if (isAnonymousConfig(root)) {
            // Open WebUI returns an anonymous 200 for an expired/invalid bearer token. Surface
            // it as 401 so callers refresh once and retry instead of using anonymous defaults.
            throw ApiException(
                statusCode = 401,
                message = defaultErrorMessage(401),
                detail = null,
            )
        }
        return root
    }

    suspend fun getModels(accessToken: String, baseUrl: String? = null): List<ModelInfo> {
        val base = resolveBaseUrl(baseUrl)
        val response = execute("GET", base.endpoint("api", "v1", "models"), accessToken)
        val element = runCatching { json.parseToJsonElement(response) }.getOrNull()
            ?: throw ApiException(null, "The server returned an unexpected model list.")
        val array = when (element) {
            is JsonArray -> element
            is JsonObject -> element["data"] as? JsonArray
            else -> null
        } ?: throw ApiException(null, "The server returned an unexpected model list.")
        return try {
            json.decodeFromJsonElement(ListSerializer(ModelInfo.serializer()), array)
        } catch (e: Exception) {
            throw ApiException(null, "The server returned an unexpected model list.")
        }
    }

    private suspend fun resolveBaseUrl(override: String? = null): HttpUrl {
        val raw = override ?: baseUrlProvider()
        val normalized = ServerUrl.normalize(raw)
            ?: throw ApiException(null, "Server address is not set.")
        return normalized.toHttpUrlOrNull()
            ?: throw ApiException(null, "Server address is not set.")
    }

    private suspend fun execute(
        method: String,
        url: HttpUrl,
        accessToken: String? = null,
        body: RequestBody? = null,
    ): String = suspendCancellableCoroutine { continuation ->
        val builder = Request.Builder().url(url)
        if (accessToken != null) builder.header("Authorization", "Bearer $accessToken")
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            "POST" -> builder.post(body ?: ByteArray(0).toRequestBody(null))
            else -> builder.method(method, body)
        }
        val call = client.newCall(builder.build())
        continuation.invokeOnCancellation {
            runCatching { call.cancel() }
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { res ->
                    try {
                        val text = res.body?.string().orEmpty()
                        if (res.isSuccessful) {
                            if (continuation.isActive) continuation.resume(text)
                        } else {
                            val detail = parseErrorDetail(text)
                            val error = ApiException(
                                statusCode = res.code,
                                message = detail ?: defaultErrorMessage(res.code),
                                detail = detail,
                            )
                            if (continuation.isActive) continuation.resumeWithException(error)
                        }
                    } catch (e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            }
        })
    }

    private fun parseSignInResult(body: String): SignInHttpResult {
        val root = parseObject(body, "The server returned an unexpected sign-in response.")
        val nextStep = root.stringOrNull("next_step")
        val challengeToken = root.stringOrNull("challenge_token")
        val token = root.stringOrNull("token")
        return when {
            nextStep == "pending" -> SignInHttpResult.Pending(
                root.stringOrNull("detail") ?: root.stringOrNull("message"),
            )
            nextStep != null && (challengeToken != null || token.isNullOrBlank()) ->
                SignInHttpResult.MfaChallenge(
                    nextStep = nextStep,
                    challengeToken = challengeToken.orEmpty(),
                    expiresInSeconds = root.longOrNull("expires_in")?.toInt(),
                )
            token != null && token.isNotBlank() -> SignInHttpResult.Tokens(
                token = token,
                expiresAtSeconds = root.longOrNull("expires_at"),
            )
            else -> throw ApiException(null, "The server returned an unexpected sign-in response.")
        }
    }

    private fun parseSessionCredentials(body: String): SessionCredentials {
        val root = parseObject(body, "The server returned an unexpected session response.")
        val sessionId = root.stringOrNull("session_id")?.takeIf { it.isNotBlank() }
            ?: throw ApiException(null, "The server did not return a session id.")
        val token = root.stringOrNull("token")?.takeIf { it.isNotBlank() }
            ?: throw ApiException(null, "The server did not return an access token.")
        val refreshToken = root.stringOrNull("refresh_token")?.takeIf { it.isNotBlank() }
            ?: throw ApiException(null, "The server did not return a refresh token.")
        val expiresAt = root.longOrNull("expires_at")
            ?: throw ApiException(null, "The server did not return a session expiry.")
        val refreshExpiresAt = root.longOrNull("refresh_expires_at")
            ?: throw ApiException(null, "The server did not return a refresh-token expiry.")
        return SessionCredentials(
            sessionId = sessionId,
            token = token,
            expiresAtSeconds = expiresAt,
            refreshToken = refreshToken,
            refreshExpiresAtSeconds = refreshExpiresAt,
        )
    }

    private fun selectActiveAssistant(entries: List<MessageEntry>, currentId: String?): MessageEntry? {
        if (entries.isEmpty()) return null
        val byKey = entries.associateBy { it.key }
        val keyByMessageId = HashMap<String, String>()
        for (entry in entries) {
            keyByMessageId.putIfAbsent(entry.key, entry.key)
            keyByMessageId.putIfAbsent(entry.id, entry.key)
        }
        fun resolveKey(ref: String?): String? {
            if (ref.isNullOrBlank()) return null
            if (ref in byKey) return ref
            return keyByMessageId[ref]
        }

        val inferredChildren = LinkedHashMap<String, MutableList<String>>()
        for (entry in entries) {
            val parentRef = entry.obj.stringOrNull("parentId") ?: continue
            val parentKey = resolveKey(parentRef) ?: continue
            if (parentKey != entry.key) {
                inferredChildren.getOrPut(parentKey) { mutableListOf() }.add(entry.key)
            }
        }
        fun childrenOf(parentKey: String): List<String> {
            val parent = byKey[parentKey] ?: return emptyList()
            val result = LinkedHashSet<String>()
            val explicit = parent.obj["childrenIds"] as? JsonArray
            if (explicit != null) {
                for (element in explicit) {
                    val ref = (element as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
                    val childKey = resolveKey(ref) ?: continue
                    if (childKey != parentKey) result.add(childKey)
                }
            }
            inferredChildren[parentKey]?.let { result.addAll(it) }
            return result.toList()
        }

        val validChildren: Map<String, List<String>> = entries.associate { entry ->
            entry.key to childrenOf(entry.key).filter { childKey ->
                val child = byKey[childKey] ?: return@filter false
                val parentRef = child.obj.stringOrNull("parentId")
                val parentMatches = parentRef == null || resolveKey(parentRef) == entry.key
                if (!parentMatches) return@filter false
                val meta = child.obj["meta"] as? JsonObject
                val pending = meta?.stringOrNull("status") == "pending" &&
                    meta.booleanOrNullStrict("internal") != true
                !pending
            }
        }
        val inferredParent = HashMap<String, String>()
        for (entry in entries) {
            for (childKey in validChildren[entry.key].orEmpty()) {
                inferredParent.putIfAbsent(childKey, entry.key)
            }
        }
        fun parentOf(key: String): String? {
            val entry = byKey[key] ?: return null
            val explicitRef = entry.obj.stringOrNull("parentId")
            val explicit = explicitRef?.let(::resolveKey)
            return explicit ?: inferredParent[key]
        }

        val hasStructure = validChildren.values.any { it.isNotEmpty() } ||
            entries.any { entry ->
                val parentRef = entry.obj.stringOrNull("parentId")
                parentRef != null && resolveKey(parentRef) != null
            }
        if (!hasStructure) {
            val currentAssistant = currentId?.let(::resolveKey)?.let { byKey[it] }
                ?.takeIf { it.obj.stringOrNull("role") == "assistant" }
            return currentAssistant ?: entries.lastOrNull { it.obj.stringOrNull("role") == "assistant" }
        }

        val currentKey = currentId?.let(::resolveKey)
        val leafKey = if (currentKey != null) {
            var cursor = currentKey
            val visited = mutableSetOf(cursor)
            while (true) {
                val next = validChildren[cursor].orEmpty().lastOrNull { it !in visited } ?: break
                visited.add(next)
                cursor = next
            }
            cursor
        } else {
            val leaves = entries.map { it.key }
                .filter { validChildren[it].isNullOrEmpty() }
                .ifEmpty { entries.map { it.key } }
            leaves.maxByOrNull { key ->
                byKey[key]?.obj?.timestampOrNull() ?: Double.NEGATIVE_INFINITY
            }
        }
        var cursor: String? = leafKey
        val seen = mutableSetOf<String>()
        while (cursor != null && seen.add(cursor)) {
            val entry = byKey[cursor] ?: break
            if (entry.obj.stringOrNull("role") == "assistant") return entry
            cursor = parentOf(cursor)
        }
        return null
    }

    private fun isAnonymousConfig(root: JsonObject): Boolean {
        val hasFeatures = root["features"] is JsonObject
        val hasPublicMarker = listOf("status", "version", "name", "oauth").any { root.containsKey(it) }
        val hasAuthenticatedMarker = listOf(
            "default_models",
            "fallback_default_models",
            "permissions",
            "code",
            "audio",
            "file",
        ).any { root.containsKey(it) }
        return hasFeatures && hasPublicMarker && !hasAuthenticatedMarker
    }

    private fun JsonObject.timestampOrNull(): Double? =
        (this["timestamp"] as? JsonPrimitive)
            ?.takeIf { it !is JsonNull }
            ?.doubleOrNull

    private fun parseUploadData(root: JsonObject): UploadedFileData? {
        val data = root["data"] as? JsonObject
        if (data != null) {
            return UploadedFileData(
                status = data.stringOrNull("status"),
                error = errorText(data["error"])?.takeIf { it.isNotBlank() },
            )
        }
        val status = root.stringOrNull("status")
        val error = errorText(root["error"])?.takeIf { it.isNotBlank() }
        return if (status != null || error != null) UploadedFileData(status, error) else null
    }

    private fun parseObject(body: String, errorMessage: String): JsonObject {
        val element = runCatching { json.parseToJsonElement(body) }.getOrNull()
        return element as? JsonObject ?: throw ApiException(null, errorMessage)
    }

    private fun parseErrorDetail(body: String): String? {
        if (body.isBlank()) return null
        val element = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return null
        val root = element as? JsonObject ?: return null
        return errorText(root["detail"]) ?: errorText(root["error"]) ?: errorText(root["message"])
    }

    private fun defaultErrorMessage(code: Int): String = when (code) {
        400 -> "The server rejected the request."
        401 -> "Authentication failed. Sign in again."
        403 -> "Permission denied by the server."
        404 -> "The server endpoint was not found."
        429 -> "Too many requests. Try again shortly."
        in 500..599 -> "The server had a problem. Try again shortly."
        else -> "Server returned HTTP $code."
    }

    private fun isChatNotFoundDetail(text: String?): Boolean =
        text?.trim()?.equals(CHAT_NOT_FOUND_DETAIL, ignoreCase = true) == true

    private fun HttpUrl.endpoint(vararg segments: String): HttpUrl {
        val builder = newBuilder()
        for (segment in segments) builder.addPathSegment(segment)
        return builder.build()
    }

    private fun HttpUrl.withQuery(vararg params: Pair<String, String>): HttpUrl {
        val builder = newBuilder()
        for ((name, value) in params) builder.addQueryParameter(name, value)
        return builder.build()
    }

    private fun JsonObject.stringOrNull(key: String): String? = (this[key] as? JsonPrimitive)
        ?.takeIf { it !is JsonNull }
        ?.contentOrNull

    private fun JsonObject.longOrNull(key: String): Long? = (this[key] as? JsonPrimitive)
        ?.takeIf { it !is JsonNull }
        ?.longOrNull

    private fun JsonObject.booleanOrNullStrict(key: String): Boolean? {
        val element = this[key]
        if (element !is JsonPrimitive || element is JsonNull || element.isString) return null
        return element.booleanOrNull
    }

    private fun JsonElement.stringOrNull(): String? = (this as? JsonPrimitive)
        ?.takeIf { it !is JsonNull }
        ?.contentOrNull

    private fun errorText(element: JsonElement?): String? = when (element) {
        null, is JsonNull -> null
        is JsonPrimitive -> element.contentOrNull?.takeIf { it.isNotBlank() }
        is JsonObject -> {
            errorText(element["message"])
                ?: errorText(element["content"])
                ?: errorText(element["detail"])
                ?: errorText(element["msg"])
                ?: errorText(element["error"])
                ?: element.toString().takeIf { it != "{}" }
        }
        is JsonArray -> element.mapNotNull { errorText(it) }
            .joinToString(" ")
            .takeIf { it.isNotBlank() }
    }

    private fun messageContent(element: JsonElement?): String? = when (element) {
        null, is JsonNull -> null
        is JsonPrimitive -> element.contentOrNull
        is JsonArray -> element.mapNotNull { part ->
            when (part) {
                is JsonPrimitive -> part.contentOrNull
                is JsonObject -> part.stringOrNull("text") ?: part.stringOrNull("content")
                else -> null
            }
        }.joinToString("")
        is JsonObject -> element.stringOrNull("content") ?: element.stringOrNull("text")
    }

    private data class MessageEntry(val key: String, val id: String, val obj: JsonObject)

    companion object {
        const val SESSION_NAME = "Open WebUI Android"

        private const val CHAT_NOT_FOUND_DETAIL = "We could not find what you're looking for :/"
        private const val UNEXPECTED_CHAT_RESPONSE = "The server returned an unexpected chat response."
        private const val UNEXPECTED_UPLOAD_RESPONSE = "The server returned an unexpected upload response."
        private const val UNEXPECTED_FILE_STATUS_RESPONSE = "The server returned an unexpected file status."

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val OCTET_STREAM = "application/octet-stream".toMediaType()

        val DEFAULT_JSON: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = true
            isLenient = true
        }
    }
}
