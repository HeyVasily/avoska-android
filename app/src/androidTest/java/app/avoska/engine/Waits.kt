package app.avoska.engine

import android.os.SystemClock

/** Polls [condition] until it holds; fails with [what] after [timeoutMillis]. */
fun waitUntil(what: String, timeoutMillis: Long, condition: () -> Boolean) {
    val deadline = SystemClock.uptimeMillis() + timeoutMillis
    while (!condition()) {
        if (SystemClock.uptimeMillis() > deadline) throw AssertionError("timed out after $timeoutMillis ms: $what")
        Thread.sleep(POLL_MILLIS)
    }
}

private const val POLL_MILLIS = 100L
