package com.openwebui.android.net

import com.openwebui.android.auth.TokenProvider
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Mirrors Open WebUI's `resolveDefaultModelIds` for a fresh chat (R10, D6). */
object FreshChatModel {
    fun resolve(models: List<ModelInfo>, vararg preferences: List<String>?): String? {
        val available = models
            .filter { it.info?.meta?.hidden != true }
            .map { it.id }
        val availableIds = available.toSet()
        for (preference in preferences) {
            val selected = preference.orEmpty()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .filter { it in availableIds }
            if (selected.isNotEmpty()) return selected.first()
        }
        return available.firstOrNull()
    }
}

/**
 * Resolves the fresh-chat model on every send, never caching or persisting it (R10, D6).
 */
class FreshChatModelResolver(
    private val api: OpenWebUiHttpApi,
    private val tokenProvider: TokenProvider,
    private val baseUrlProvider: suspend () -> String?,
) : FreshChatModelProvider {
    override suspend fun resolve(): String? {
        val baseUrl = ServerUrl.normalize(baseUrlProvider()) ?: return null

        val userSettings = withToken { token -> api.getUserSettings(token, baseUrl) }
        val userPreferences = userSettings
            ?.get("ui")?.let { it as? JsonObject }
            ?.get("models")
            .let(::parseStringList)

        val config = withToken { token -> api.getConfig(token, baseUrl) }
        val defaultModels = parseStringList(config?.get("default_models"))
        val fallbackDefaultModels = parseStringList(config?.get("fallback_default_models"))

        val models = withToken { token -> api.getModels(token, baseUrl) } ?: return null

        return FreshChatModel.resolve(models, userPreferences, defaultModels, fallbackDefaultModels)
    }

    private suspend fun <T> withToken(call: suspend (String) -> T): T? {
        val token = tokenProvider.accessToken() ?: return null
        return try {
            call(token)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isUnauthorizedError(e)) return null
            tokenProvider.onUnauthorized(token)
            val refreshed = tokenProvider.accessToken() ?: return null
            try {
                call(refreshed)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun parseStringList(element: JsonElement?): List<String>? = when (element) {
        null, is JsonNull -> null
        is JsonArray -> element.mapNotNull { part ->
            (part as? JsonPrimitive)
                ?.takeIf { it !is JsonNull }
                ?.contentOrNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }
        is JsonPrimitive -> element.contentOrNull
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
        else -> null
    }
}
