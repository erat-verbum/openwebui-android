package com.openwebui.android.core

/** Wall-clock abstraction so timeouts and expiry are testable. */
fun interface Clock {
    fun nowMillis(): Long
}

object SystemClock : Clock {
    override fun nowMillis(): Long = System.currentTimeMillis()
}
