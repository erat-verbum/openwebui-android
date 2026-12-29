package com.openwebui.android.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SocketIoCodecTest {
    private fun eventFrame(wrapperJson: String) = "42[\"events\",$wrapperJson]"

    @Test
    fun connectPacketContainsToken() {
        assertEquals("40{\"token\":\"abc.def\"}", EngineIoCodec.connectPacket("abc.def"))
        assertEquals("40{}", EngineIoCodec.connectPacket(null))
    }

    @Test
    fun enginePacketClassificationAndPong() {
        assertTrue(EngineIoCodec.isOpen("0{\"sid\":\"x\"}"))
        assertTrue(EngineIoCodec.isPing("2"))
        assertTrue(EngineIoCodec.isPing("2probe"))
        assertEquals("3", EngineIoCodec.pongFor("2"))
        assertEquals("3probe", EngineIoCodec.pongFor("2probe"))
        assertNull(EngineIoCodec.pongFor("42[\"events\",{}]"))
        assertTrue(EngineIoCodec.isSocketConnect("40{\"sid\":\"s\"}"))
        assertTrue(EngineIoCodec.isSocketConnectError("44{\"message\":\"bad\"}"))
        assertTrue(EngineIoCodec.isSocketDisconnect("41"))
        assertTrue(EngineIoCodec.isClose("1"))
        assertTrue(EngineIoCodec.isSocketEvent("42[\"events\",{}]"))
        assertFalse(EngineIoCodec.isSocketEvent("41"))
    }

    @Test
    fun parsesCompletionDoneWithContent() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","message_id":"msg-1","data":{"type":"chat:completion","data":{"done":true,"content":"Here is the answer"}}}""",
        )

        val event = SocketIoCodec.parseEvent(frame)

        assertEquals(
            ChatEvent("chat-1", "chat:completion", true, "Here is the answer", null),
            event,
        )
    }

    @Test
    fun parsesCompletionNotDone() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","message_id":"msg-1","data":{"type":"chat:completion","data":{"done":false,"content":"Partial"}}}""",
        )

        val event = SocketIoCodec.parseEvent(frame)

        assertEquals(
            ChatEvent("chat-1", "chat:completion", false, "Partial", null),
            event,
        )
    }

    @Test
    fun parsesCompletionWithoutDoneAsFalse() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"content":"Partial"}}}""",
        )

        val event = SocketIoCodec.parseEvent(frame)

        assertEquals(false, event?.done)
    }

    @Test
    fun parsesErrorString() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","message_id":"msg-1","data":{"type":"chat:message:error","data":{"error":"Model unavailable"}}}""",
        )

        val event = SocketIoCodec.parseEvent(frame)

        assertEquals(
            ChatEvent("chat-1", "chat:message:error", false, null, "Model unavailable"),
            event,
        )
    }

    @Test
    fun parsesErrorObjectWithContentOrMessage() {
        val contentFrame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:message:error","data":{"error":{"content":"Quota exceeded"}}}}""",
        )
        val messageFrame = eventFrame(
            """{"chat_id":"chat-2","data":{"type":"chat:message:error","data":{"error":{"message":"Upstream failed"}}}}""",
        )

        assertEquals("Quota exceeded", SocketIoCodec.parseEvent(contentFrame)?.error)
        assertEquals("Upstream failed", SocketIoCodec.parseEvent(messageFrame)?.error)
    }

    @Test
    fun extractsTextFromOutputListOfParts() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"output":[{"type":"text","text":"Hello"},{"type":"text","text":"world"}]}}}""",
        )

        assertEquals("Hello world", SocketIoCodec.parseEvent(frame)?.replyText)
    }

    @Test
    fun extractsTextFromOutputListOfStringsAndNestedContent() {
        val stringsFrame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"output":["First part","second part"]}}}""",
        )
        val nestedFrame = eventFrame(
            """{"chat_id":"chat-2","data":{"type":"chat:completion","data":{"done":true,"output":[{"type":"message","content":[{"type":"output_text","text":"Nested text"}]}]}}}""",
        )
        val stringFrame = eventFrame(
            """{"chat_id":"chat-3","data":{"type":"chat:completion","data":{"done":true,"output":"Plain output"}}}""",
        )

        assertEquals("First part second part", SocketIoCodec.parseEvent(stringsFrame)?.replyText)
        assertEquals("Nested text", SocketIoCodec.parseEvent(nestedFrame)?.replyText)
        assertEquals("Plain output", SocketIoCodec.parseEvent(stringFrame)?.replyText)
    }

    @Test
    fun prefersFinalOutputMessageOverJoinedContentAndIntermediateMessages() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"content":"Let me check that for you.\nThe final answer is 42.","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Let me check that for you."}]},{"type":"function_call","id":"call-1","name":"get_current_timestamp","arguments":"{}"},{"type":"function_call_output","call_id":"call-1","output":[{"type":"input_text","text":"raw tool result"}]},{"type":"message","role":"assistant","content":[{"type":"output_text","text":"The final answer is 42."}]}]}}}""",
        )

        assertEquals("The final answer is 42.", SocketIoCodec.parseEvent(frame)?.replyText)
    }

    @Test
    fun fillsContentWhenOutputHasNoAnswerText() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"content":"Fallback content","output":[{"type":"reasoning","content":[{"type":"output_text","text":"Hidden"}]}]}}}""",
        )

        assertEquals("Fallback content", SocketIoCodec.parseEvent(frame)?.replyText)
    }

    @Test
    fun completionWithoutAnyTextHasNullReplyText() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true}}}""",
        )

        val event = SocketIoCodec.parseEvent(frame)

        assertNotNull(event)
        assertNull(event?.replyText)
    }

    @Test
    fun ignoresInternalEvents() {
        val wrapperInternal = eventFrame(
            """{"chat_id":"chat-1","internal":true,"data":{"type":"chat:completion","data":{"done":true,"content":"Hidden"}}}""",
        )
        val innerInternal = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"internal":true,"content":"Hidden"}}}""",
        )

        assertNull(SocketIoCodec.parseEvent(wrapperInternal))
        assertNull(SocketIoCodec.parseEvent(innerInternal))
    }

    @Test
    fun ignoresMissingOrBlankChatId() {
        assertNull(
            SocketIoCodec.parseEvent(
                eventFrame("""{"data":{"type":"chat:completion","data":{"done":true,"content":"X"}}}"""),
            ),
        )
        assertNull(
            SocketIoCodec.parseEvent(
                eventFrame("""{"chat_id":"  ","data":{"type":"chat:completion","data":{"done":true,"content":"X"}}}"""),
            ),
        )
    }

    @Test
    fun ignoresUnrelatedEventsAndMalformedFrames() {
        assertNull(SocketIoCodec.parseEvent("42[\"other\",{\"chat_id\":\"chat-1\"}]"))
        assertNull(
            SocketIoCodec.parseEvent(
                eventFrame("""{"chat_id":"chat-1","data":{"type":"chat:status","data":{"done":true}}}"""),
            ),
        )
        assertNull(
            SocketIoCodec.parseEvent(
                eventFrame("""{"chat_id":"chat-1","data":{"type":"chat:completion"}}"""),
            ),
        )
        assertNull(SocketIoCodec.parseEvent("42["))
        assertNull(SocketIoCodec.parseEvent("not-json"))
        assertNull(SocketIoCodec.parseEvent("43[1,2]"))
        assertNull(SocketIoCodec.parseEvent("42[\"events\"]"))
        assertNull(SocketIoCodec.parseEvent(""))
    }

    @Test
    fun parsesStringifiedWrapperObject() {
        val frame = "42[\"events\"," + "\"{\\\"chat_id\\\":\\\"chat-1\\\",\\\"data\\\":{\\\"type\\\":\\\"chat:completion\\\",\\\"data\\\":{\\\"done\\\":true,\\\"content\\\":\\\"From string\\\"}}}\"" + "]"

        assertEquals("From string", SocketIoCodec.parseEvent(frame)?.replyText)
    }

    @Test
    fun buildsWebSocketUrlForHttpAndHttpsWithBasePath() {
        assertEquals(
            "wss://chat.example.com/ws/socket.io/?EIO=4&transport=websocket",
            SocketIoClient.buildWebSocketUrl("https://chat.example.com"),
        )
        assertEquals(
            "wss://chat.example.com/ws/socket.io/?EIO=4&transport=websocket",
            SocketIoClient.buildWebSocketUrl("https://chat.example.com/"),
        )
        assertEquals(
            "ws://192.168.1.5:8080/ws/socket.io/?EIO=4&transport=websocket",
            SocketIoClient.buildWebSocketUrl("http://192.168.1.5:8080"),
        )
        assertEquals(
            "wss://example.com/openwebui/ws/socket.io/?EIO=4&transport=websocket",
            SocketIoClient.buildWebSocketUrl("https://example.com/openwebui/"),
        )
    }

    @Test
    fun parsesCompletionErrorObjectBackendShape() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","message_id":"msg-1","data":{"type":"chat:completion","data":{"done":true,"error":{"content":"Context length exceeded"}}}}""",
        )

        val event = SocketIoCodec.parseEvent(frame)

        assertEquals("chat:completion", event?.type)
        assertEquals(true, event?.done)
        assertEquals("Context length exceeded", event?.error)
        assertNull(event?.replyText)
    }

    @Test
    fun parsesCompletionStringError() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"error":"Model failed"}}}""",
        )

        val event = SocketIoCodec.parseEvent(frame)

        assertEquals("chat:completion", event?.type)
        assertEquals("Model failed", event?.error)
    }

    @Test
    fun parsesCompletionErrorObjectWithMessageOrErrorKey() {
        val messageFrame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"error":{"message":"Bad request"}}}}""",
        )
        val nestedFrame = eventFrame(
            """{"chat_id":"chat-2","data":{"type":"chat:completion","data":{"done":true,"error":{"error":"Upstream error"}}}}""",
        )

        assertEquals("Bad request", SocketIoCodec.parseEvent(messageFrame)?.error)
        assertEquals("Upstream error", SocketIoCodec.parseEvent(nestedFrame)?.error)
    }

    @Test
    fun completionWithoutErrorHasNullError() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"content":"Fine","error":null}}}""",
        )

        val event = SocketIoCodec.parseEvent(frame)

        assertEquals("Fine", event?.replyText)
        assertNull(event?.error)
    }

    @Test
    fun parsesTitleFromCompletion() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"content":"Done","title":"Trip planning"}}}""",
        )
        val blankFrame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"title":"   "}}}""",
        )

        val event = SocketIoCodec.parseEvent(frame)
        assertEquals("Trip planning", event?.title)
        assertEquals("Done", event?.replyText)
        assertNull(SocketIoCodec.parseEvent(blankFrame)?.title)
    }

    @Test
    fun parsesTitleEventWithStringDataAndProducesNoOutcome() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","message_id":"msg-1","data":{"type":"chat:title","data":"Trip planning"}}""",
        )

        val event = SocketIoCodec.parseEvent(frame)

        assertEquals(
            ChatEvent(chatId = "chat-1", type = "chat:title", title = "Trip planning"),
            event,
        )
        assertNull(chatEventOutcome(event!!))
    }

    @Test
    fun ignoresTitleEventsWithBlankOrMissingTitle() {
        assertNull(
            SocketIoCodec.parseEvent(
                eventFrame("""{"chat_id":"chat-1","data":{"type":"chat:title","data":"   "}}"""),
            ),
        )
        assertNull(
            SocketIoCodec.parseEvent(
                eventFrame("""{"chat_id":"chat-1","data":{"type":"chat:title"}}"""),
            ),
        )
    }

    @Test
    fun parsesCompletionHasUpcomingReplyFlag() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","message_id":"msg-1","data":{"type":"chat:completion","data":{"done":true,"has_upcoming_reply":true,"content":"Intermediate reply","title":"Planning"}}}""",
        )

        val event = SocketIoCodec.parseEvent(frame)

        assertEquals(true, event?.done)
        assertEquals(true, event?.hasUpcomingReply)
        assertEquals("Planning", event?.title)
        assertEquals("Intermediate reply", event?.replyText)
        assertNull(chatEventOutcome(event!!))
    }

    @Test
    fun intermediateDoneThenFinalDoneOnlyCompletesOnFinal() {
        val intermediate = SocketIoCodec.parseEvent(
            eventFrame(
                """{"chat_id":"chat-1","message_id":"msg-1","data":{"type":"chat:completion","data":{"done":true,"has_upcoming_reply":true,"content":"Subagent result","title":"Trip"}}}""",
            ),
        )!!
        val final = SocketIoCodec.parseEvent(
            eventFrame(
                """{"chat_id":"chat-1","message_id":"msg-2","data":{"type":"chat:completion","data":{"done":true,"has_upcoming_reply":false,"content":"Final answer","title":"Trip"}}}""",
            ),
        )!!

        assertNull(chatEventOutcome(intermediate))
        assertEquals(ReplyOutcome.Ready("chat-1", "Final answer"), chatEventOutcome(final))
    }

    @Test
    fun errorWinsOverUpcomingReplyAndDone() {
        val event = SocketIoCodec.parseEvent(
            eventFrame(
                """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"has_upcoming_reply":true,"error":{"content":"Quota exceeded"}}}}""",
            ),
        )!!

        assertEquals(ReplyOutcome.Failed("chat-1", "Quota exceeded"), chatEventOutcome(event))
    }

    @Test
    fun prefersMessageOutputAndIgnoresReasoning() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","message_id":"msg-1","data":{"type":"chat:completion","data":{"done":true,"output":[{"type":"reasoning","id":"r1","status":"completed","content":[{"type":"output_text","text":"Private chain of thought"}]},{"type":"message","id":"m1","role":"assistant","status":"completed","content":[{"type":"output_text","text":"Clean answer"}]}]}}}""",
        )

        val event = SocketIoCodec.parseEvent(frame)

        assertEquals("Clean answer", event?.replyText)
    }

    @Test
    fun prefersMessageOutputAndIgnoresToolItems() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"output":[{"type":"function_call","id":"call-1","name":"search","arguments":"{}"},{"type":"function_call_output","call_id":"call-1","output":[{"type":"input_text","text":"raw tool result"}]},{"type":"message","id":"m1","role":"assistant","status":"completed","content":[{"type":"output_text","text":"Tool answer"}]}]}}}""",
        )

        val event = SocketIoCodec.parseEvent(frame)

        assertEquals("Tool answer", event?.replyText)
    }

    @Test
    fun extractsPlainMessageContentAndJoinsParts() {
        val stringFrame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"output":[{"type":"message","role":"assistant","content":"Simple message"}]}}}""",
        )
        val partsFrame = eventFrame(
            """{"chat_id":"chat-2","data":{"type":"chat:completion","data":{"done":true,"output":[{"type":"message","role":"assistant","content":[{"type":"text","text":"Hello "},{"type":"output_text","text":"world"}]},{"type":"reasoning","content":[{"type":"output_text","text":"Ignored"}]}]}}}""",
        )

        assertEquals("Simple message", SocketIoCodec.parseEvent(stringFrame)?.replyText)
        assertEquals("Hello world", SocketIoCodec.parseEvent(partsFrame)?.replyText)
    }

    @Test
    fun reasoningOnlyOutputDoesNotLeakIntoReplyText() {
        val frame = eventFrame(
            """{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"output":[{"type":"reasoning","content":[{"type":"output_text","text":"Hidden reasoning"}]}]}}}""",
        )

        val event = SocketIoCodec.parseEvent(frame)

        assertNotNull(event)
        assertNull(event?.replyText)
    }
}
