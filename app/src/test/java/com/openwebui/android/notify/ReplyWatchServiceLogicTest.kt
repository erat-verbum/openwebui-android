package com.openwebui.android.notify

import android.app.ForegroundServiceStartNotAllowedException
import android.app.InvalidForegroundServiceTypeException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyWatchServiceLogicTest {
    @Test
    fun foregroundStartFailureIsReportedWithoutCrashing() {
        assertTrue(attemptForegroundStart { })
        assertFalse(attemptForegroundStart { throw SecurityException("not allowed") })
        assertFalse(
            attemptForegroundStart { throw ForegroundServiceStartNotAllowedException("not allowed") },
        )
        assertFalse(
            attemptForegroundStart { throw InvalidForegroundServiceTypeException("bad type") },
        )
    }

    private fun postable(
        stopping: Boolean = false,
        appForeground: Boolean = false,
        expectedGeneration: Long = 1L,
        currentGeneration: Long = 1L,
        notificationsEnabled: Boolean = true,
        nativeFeaturesAvailable: Boolean = true,
        notificationsAllowed: Boolean = true,
    ): Boolean = isOutcomePostable(
        stopping = stopping,
        appForeground = appForeground,
        expectedGeneration = expectedGeneration,
        currentGeneration = currentGeneration,
        notificationsEnabled = notificationsEnabled,
        nativeFeaturesAvailable = nativeFeaturesAvailable,
        notificationsAllowed = notificationsAllowed,
    )

    @Test
    fun outcomeIsPostableOnlyWhenEveryConditionHolds() {
        assertTrue(postable())
        assertFalse(postable(stopping = true))
        assertFalse(postable(appForeground = true))
        assertFalse(postable(expectedGeneration = 1L, currentGeneration = 2L))
        assertFalse(postable(notificationsEnabled = false))
        assertFalse(postable(nativeFeaturesAvailable = false))
        assertFalse(postable(notificationsAllowed = false))
    }
}
