package com.openwebui.android.app

import com.openwebui.android.DeferredWebActions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeferredWebActionsTest {
    @Test
    fun queuesWhileInactiveAndFlushesInOrderWhenStarted() {
        var active = false
        val calls = mutableListOf<String>()
        val actions = DeferredWebActions { active }

        actions.run { calls += "ensure" }
        actions.run { calls += "load" }
        assertTrue(calls.isEmpty())

        active = true
        actions.flush()
        assertEquals(listOf("ensure", "load"), calls)
        actions.flush()
        assertEquals(listOf("ensure", "load"), calls)
    }

    @Test
    fun runsImmediatelyWhileActiveAndClearDropsQueuedActions() {
        var active = false
        val calls = mutableListOf<String>()
        val actions = DeferredWebActions { active }

        actions.run { calls += "queued" }
        actions.clear()
        active = true
        actions.flush()
        actions.run { calls += "now" }
        assertEquals(listOf("now"), calls)
    }
}
