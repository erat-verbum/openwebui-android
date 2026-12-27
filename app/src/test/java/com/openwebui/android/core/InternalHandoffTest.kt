package com.openwebui.android.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InternalHandoffTest {
    @After
    fun tearDown() {
        InternalHandoff.resetForTest()
    }

    @Test
    fun tokenIsConsumedOnce() {
        val token = InternalHandoff.issue(
            InternalNavigation(chatId = "chat-1", prefillText = "hello"),
        )
        assertEquals(
            InternalNavigation(chatId = "chat-1", prefillText = "hello"),
            InternalHandoff.consume(token),
        )
        assertNull(InternalHandoff.consume(token))
        assertNull(InternalHandoff.consume(null))
        assertNull(InternalHandoff.consume(""))
        assertNull(InternalHandoff.consume("not-a-token"))
    }

    @Test
    fun oldEntriesAreBounded() {
        val first = InternalHandoff.issue(InternalNavigation(prefillText = "first"))
        repeat(20) { index ->
            InternalHandoff.issue(InternalNavigation(prefillText = "item-$index"))
        }
        assertNull(InternalHandoff.consume(first))
        val latest = InternalHandoff.issue(InternalNavigation(openSettings = true))
        assertEquals(InternalNavigation(openSettings = true), InternalHandoff.consume(latest))
    }
}
