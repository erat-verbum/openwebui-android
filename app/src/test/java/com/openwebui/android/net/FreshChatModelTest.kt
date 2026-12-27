package com.openwebui.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FreshChatModelTest {
    private fun model(id: String, hidden: Boolean = false) =
        ModelInfo(id = id, info = ModelInfoDetails(meta = ModelMeta(hidden = hidden)))

    private val models = listOf(
        model("first"),
        model("hidden", hidden = true),
        model("second"),
        model("third"),
    )

    @Test
    fun prefersUserPreferenceThenConfigDefaultThenFallbackThenFirstVisible() {
        assertEquals("third", FreshChatModel.resolve(models, listOf("third"), listOf("second"), listOf("first")))
        assertEquals("second", FreshChatModel.resolve(models, listOf("unknown"), listOf("second"), listOf("first")))
        assertEquals("first", FreshChatModel.resolve(models, emptyList(), listOf("unknown"), listOf("first")))
        assertEquals("first", FreshChatModel.resolve(models, null, null, null))
    }

    @Test
    fun filtersHiddenAndUnknownIds() {
        assertEquals("second", FreshChatModel.resolve(models, listOf("hidden", "missing", "second")))
        assertEquals("first", FreshChatModel.resolve(models, listOf("hidden", "missing"), listOf("hidden")))
    }

    @Test
    fun dedupesAndIgnoresBlankPreferences() {
        assertEquals("second", FreshChatModel.resolve(models, listOf(" ", "", "second", "second")))
        assertEquals("third", FreshChatModel.resolve(models, listOf("", "  "), listOf("third", "third")))
    }

    @Test
    fun returnsNullWhenNoVisibleModels() {
        val allHidden = listOf(model("a", hidden = true), model("b", hidden = true))
        assertNull(FreshChatModel.resolve(allHidden, listOf("a"), listOf("b")))
        assertNull(FreshChatModel.resolve(emptyList()))
    }

    @Test
    fun nullHiddenMetaIsTreatedAsVisible() {
        val models = listOf(
            ModelInfo(id = "unknown-hidden", info = ModelInfoDetails(meta = ModelMeta(hidden = null))),
            ModelInfo(id = "no-info"),
            model("hidden", hidden = true),
        )
        assertEquals("unknown-hidden", FreshChatModel.resolve(models, listOf("hidden")))
        assertEquals("unknown-hidden", FreshChatModel.resolve(models, listOf("unknown-hidden")))
        assertEquals("no-info", FreshChatModel.resolve(listOf(ModelInfo(id = "no-info"), model("hidden", true))))
    }
}
