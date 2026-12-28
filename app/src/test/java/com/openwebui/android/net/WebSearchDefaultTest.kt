package com.openwebui.android.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSearchDefaultTest {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun config(
        enabled: Boolean = true,
        confirmation: Boolean = false,
    ): JsonObject = json.parseToJsonElement(
        """{"features":{"enable_web_search":$enabled,"enable_web_search_confirmation":$confirmation}}""",
    ) as JsonObject

    private fun settings(webSearch: String? = null): JsonObject = json.parseToJsonElement(
        if (webSearch == null) """{"ui":{}}""" else """{"ui":{"webSearch":"$webSearch"}}""",
    ) as JsonObject

    private fun model(
        meta: String = "{}",
    ): ModelInfo = json.decodeFromString(
        ModelInfo.serializer(),
        """{"id":"m","info":{"meta":$meta}}""",
    )

    @Test
    fun enablesWhenModelDefaultsWebSearchAndServerAllows() {
        val model = model("""{"capabilities":{"web_search":true},"defaultFeatureIds":["web_search"]}""")
        assertTrue(shouldEnableWebSearchByDefault(config(), settings(), model))
    }

    @Test
    fun capabilityAbsentDefaultsToTrue() {
        val model = model("""{"defaultFeatureIds":["web_search"]}""")
        assertTrue(shouldEnableWebSearchByDefault(config(), settings(), model))
    }

    @Test
    fun enablesWhenUserSettingIsAlwaysAndCapabilityAbsent() {
        val model = model()
        assertTrue(shouldEnableWebSearchByDefault(config(), settings("always"), model))
    }

    @Test
    fun keepsOffWhenServerWebSearchDisabled() {
        val model = model("""{"defaultFeatureIds":["web_search"]}""")
        assertFalse(shouldEnableWebSearchByDefault(config(enabled = false), settings("always"), model))
    }

    @Test
    fun keepsOffWhenConfirmationRequired() {
        val model = model("""{"defaultFeatureIds":["web_search"]}""")
        assertFalse(shouldEnableWebSearchByDefault(config(confirmation = true), settings("always"), model))
    }

    @Test
    fun keepsOffWhenModelCapabilityDisabled() {
        val model = model("""{"capabilities":{"web_search":false},"defaultFeatureIds":["web_search"]}""")
        assertFalse(shouldEnableWebSearchByDefault(config(), settings("always"), model))
    }

    @Test
    fun keepsOffWhenNotDefaultAndUserSettingIsNotAlways() {
        val model = model("""{"defaultFeatureIds":["other"]}""")
        assertFalse(shouldEnableWebSearchByDefault(config(), settings(), model))
        assertFalse(shouldEnableWebSearchByDefault(config(), settings("default"), model))
    }

    @Test
    fun keepsOffWhenConfigOrUserSettingsOrModelIsMissingOrMalformed() {
        val model = model("""{"defaultFeatureIds":["web_search"]}""")
        assertFalse(shouldEnableWebSearchByDefault(null, settings("always"), model))
        assertFalse(shouldEnableWebSearchByDefault(json.parseToJsonElement("{}") as JsonObject, settings("always"), model))
        assertFalse(
            shouldEnableWebSearchByDefault(
                json.parseToJsonElement("""{"features":"nope"}""") as JsonObject,
                settings("always"),
                model,
            ),
        )
        assertTrue(shouldEnableWebSearchByDefault(config(), null, model))
        assertFalse(shouldEnableWebSearchByDefault(config(), null, this.model()))
        assertFalse(shouldEnableWebSearchByDefault(config(), settings("always"), null))
        assertFalse(
            shouldEnableWebSearchByDefault(
                json.parseToJsonElement("""{"features":{"enable_web_search":"true"}}""") as JsonObject,
                settings("always"),
                model,
            ),
        )
    }
}
