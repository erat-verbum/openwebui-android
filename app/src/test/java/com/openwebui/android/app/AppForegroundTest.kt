package com.openwebui.android.app

import com.openwebui.android.core.AppForeground
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppForegroundTest {
    @Before
    fun setUp() {
        AppForeground.resetForTest()
    }

    @After
    fun tearDown() {
        AppForeground.resetForTest()
    }

    @Test
    fun countsNestedActivityStartsAndStops() {
        assertFalse(AppForeground.isForeground.value)

        AppForeground.onActivityStarted()
        assertTrue(AppForeground.isForeground.value)

        AppForeground.onActivityStarted()
        AppForeground.onActivityStopped()
        assertTrue(AppForeground.isForeground.value)

        AppForeground.onActivityStopped()
        assertFalse(AppForeground.isForeground.value)

        // An extra stop must not underflow the count.
        AppForeground.onActivityStopped()
        AppForeground.onActivityStarted()
        assertTrue(AppForeground.isForeground.value)
        AppForeground.onActivityStopped()
        assertFalse(AppForeground.isForeground.value)
    }
}
