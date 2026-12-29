package com.openwebui.android.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatOutputTextTest {
    private fun array(json: String): JsonArray = Json.parseToJsonElement(json) as JsonArray

    @Test
    fun joinsTrailingMessageBlockAfterToolWork() {
        val output = array(
            """
            [
              {"type":"message","role":"assistant","content":[{"type":"output_text","text":"Let me check."}]},
              {"type":"reasoning","content":[{"type":"output_text","text":"Hidden reasoning"}]},
              {"type":"function_call","id":"call-1","name":"search","arguments":"{}"},
              {"type":"function_call_output","call_id":"call-1","output":[{"type":"input_text","text":"raw result"}]},
              {"type":"message","role":"assistant","content":[{"type":"output_text","text":"Part one."}]},
              {"type":"message","role":"assistant","content":[{"type":"output_text","text":"Part two."}]}
            ]
            """.trimIndent(),
        )

        assertEquals("Part one. Part two.", extractChatOutputText(output))
    }

    @Test
    fun keepsAllMessageItemsWhenThereIsNoWorkBoundary() {
        val output = array(
            """
            [
              {"type":"message","content":[{"type":"output_text","text":"First"}]},
              {"type":"message","content":[{"type":"output_text","text":"Second"}]}
            ]
            """.trimIndent(),
        )

        assertEquals("First Second", extractChatOutputText(output))
    }

    @Test
    fun fallsBackToLastMessageWhenOutputEndsWithWork() {
        val output = array(
            """
            [
              {"type":"message","content":[{"type":"output_text","text":"Earlier reply"}]},
              {"type":"function_call","id":"call-1","name":"search","arguments":"{}"}
            ]
            """.trimIndent(),
        )

        assertEquals("Earlier reply", extractChatOutputText(output))
    }

    @Test
    fun ignoresReasoningAndToolTextAndSupportsLegacyStringArrays() {
        assertNull(
            extractChatOutputText(
                array(
                    """[{"type":"reasoning","content":[{"type":"output_text","text":"Hidden"}]}]""",
                ),
            ),
        )
        assertEquals(
            "First part second part",
            extractChatOutputText(array("""["First part","second part"]""")),
        )
    }
}
