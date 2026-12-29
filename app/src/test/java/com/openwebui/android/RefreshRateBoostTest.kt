package com.openwebui.android

import android.content.Context
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RefreshRateBoostTest {
    @Test
    fun fallbackWindowRateUsesMaxOnlyForHighRefreshDisplays() {
        assertEquals(120f, fallbackRefreshRate(120f))
        assertEquals(90f, fallbackRefreshRate(90f))
        assertEquals(0f, fallbackRefreshRate(60f))
        assertEquals(0f, fallbackRefreshRate(59.94f))
        assertEquals(0f, fallbackRefreshRate(60.000004f))
        assertEquals(0f, fallbackRefreshRate(0f))
    }

    @Test
    fun requestsMaxFrameRateThroughViewApiOnAndroid15Plus() {
        val view = FakeFrameRateView(ApplicationProvider.getApplicationContext())
        assertTrue(requestMaxFrameRate(view, 120f, apiLevel = 35))
        assertEquals(120f, view.requested)
    }

    @Test
    fun reportsFailureWhenViewApiRequestIsNotAccepted() {
        val view = FakeFrameRateView(ApplicationProvider.getApplicationContext())
        view.supported = false
        assertFalse(requestMaxFrameRate(view, 120f, apiLevel = 36))
    }

    @Test
    fun skipsViewApiRequestOnOldApisOrLowRefreshDisplays() {
        val view = FakeFrameRateView(ApplicationProvider.getApplicationContext())
        assertFalse(requestMaxFrameRate(view, 120f, apiLevel = 34))
        assertFalse(requestMaxFrameRate(view, 60f, apiLevel = 36))
        assertFalse(requestMaxFrameRate(view, 60.000004f, apiLevel = 36))
        assertEquals(0f, view.requested)
    }

    class FakeFrameRateView(context: Context) : View(context) {
        var supported = true
        var requested = 0f
        fun setRequestedFrameRate(rate: Float) {
            if (supported) requested = rate
        }
        fun getRequestedFrameRate(): Float = if (supported) requested else 0f
    }
}
