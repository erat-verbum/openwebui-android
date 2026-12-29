package com.openwebui.android

import org.junit.Assert.assertEquals
import org.junit.Test

class RefreshRateBoostTest {
    @Test
    fun boostsToMaxOnlyForHighRefreshDisplaysDuringTouchWindow() {
        assertEquals(120f, preferredRefreshRate(120f, boost = true))
        assertEquals(90f, preferredRefreshRate(90f, boost = true))
        assertEquals(0f, preferredRefreshRate(120f, boost = false))
    }

    @Test
    fun doesNotBoost60HzOrUnknownDisplays() {
        assertEquals(0f, preferredRefreshRate(60f, boost = true))
        assertEquals(0f, preferredRefreshRate(59.94f, boost = true))
        assertEquals(0f, preferredRefreshRate(0f, boost = true))
    }
}
