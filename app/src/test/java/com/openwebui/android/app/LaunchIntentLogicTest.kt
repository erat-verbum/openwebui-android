package com.openwebui.android.app

import com.openwebui.android.shouldParseLaunchIntent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchIntentLogicTest {
    @Test
    fun freshStartAlwaysParsesIntent() {
        assertTrue(shouldParseLaunchIntent(false, null, "intent"))
        assertTrue(shouldParseLaunchIntent(false, null, null))
    }

    @Test
    fun recreationOnlyParsesWhenIntentChanged() {
        assertFalse(shouldParseLaunchIntent(true, "old", "old"))
        assertTrue(shouldParseLaunchIntent(true, "old", "new"))
        assertTrue(shouldParseLaunchIntent(true, null, "new"))
        assertFalse(shouldParseLaunchIntent(true, "old", null))
    }
}
