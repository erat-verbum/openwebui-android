package com.openwebui.android.net

import com.openwebui.android.auth.TokenProvider
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

private fun JsonObject.strictBooleanOrNull(key: String): Boolean? {
    val element = this[key]
    if (element !is JsonPrimitive || element is JsonNull || element.isString) return null
    return element.booleanOrNull
}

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
/**
 * Mirrors Open WebUI's fresh-chat Web Search default (R20, D6): server Web Search enabled,
 * model capability and default feature/user "Always" setting, and no server-required
 * confirmation (native shares cannot show Open WebUI's confirmation prompt).
 */
internal fun shouldEnableWebSearchByDefault(
    config: JsonObject?,
    userSettings: JsonObject?,
    model: ModelInfo?,
): Boolean {
    if (model == null) return false
    val features = config?.get("features") as? JsonObject ?: return false
    if (features.strictBooleanOrNull("enable_web_search") != true) return false
    if (features.strictBooleanOrNull("enable_web_search_confirmation") == true) return false
    if (model.info?.meta?.capabilities?.webSearch == false) return false

    val modelDefault = model.info?.meta?.defaultFeatureIds?.contains("web_search") == true
    val userAlways = ((userSettings?.get("ui") as? JsonObject)
        ?.get("webSearch") as? JsonPrimitive)
        ?.contentOrNull == "always"
    return modelDefault || userAlways
}

class FreshChatModelResolver(
    private val api: OpenWebUiHttpApi,
    private val tokenProvider: TokenProvider,
    private val baseUrlProvider: suspend () -> String?,
) : FreshChatModelProvider {
    override suspend fun resolve(): FreshChatSelection? {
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
        val resolved = FreshChatModel.resolve(models, userPreferences, defaultModels, fallbackDefaultModels)
            ?: return null
        val selectedModel = models.firstOrNull { it.id == resolved }
        return FreshChatSelection(
            model = resolved,
            webSearchByDefault = shouldEnableWebSearchByDefault(config, userSettings, selectedModel),
        )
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
