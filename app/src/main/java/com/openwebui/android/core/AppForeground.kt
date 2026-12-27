package com.openwebui.android.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tracks whether any app activity is visible. The reply watcher suppresses notifications while
 * the app is in the foreground (R13). Counting is fed by application lifecycle callbacks so
 * ShareActivity and MainActivity are both covered.
 */
object AppForeground {
    private val startedActivities = AtomicInteger(0)
    private val _isForeground = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

    fun onActivityStarted() {
        if (startedActivities.incrementAndGet() == 1) {
            _isForeground.value = true
        }
    }

    fun onActivityStopped() {
        val remaining = startedActivities.decrementAndGet()
        if (remaining <= 0) {
            startedActivities.set(0)
            _isForeground.value = false
        }
    }

    internal fun resetForTest() {
        startedActivities.set(0)
        _isForeground.value = false
    }
}
