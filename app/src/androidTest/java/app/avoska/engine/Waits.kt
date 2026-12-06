package app.avoska.engine

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry

/** Polls [condition] until it holds; fails with [what] after [timeoutMillis]. */
fun waitUntil(what: String, timeoutMillis: Long, condition: () -> Boolean) {
    val deadline = SystemClock.uptimeMillis() + timeoutMillis
    while (!condition()) {
        if (SystemClock.uptimeMillis() > deadline) throw AssertionError("timed out after $timeoutMillis ms: $what")
        Thread.sleep(POLL_MILLIS)
    }
}

/**
 * Waits until the system has delivered every broadcast sent before this call. A force-stop, as
 * `am instrument` does when it starts, sends ACTION_PACKAGE_RESTARTED; JobScheduler cancels the
 * app's jobs when it receives it. The broadcast can arrive seconds late and then cancel a job
 * scheduled after the force-stop (seen on API 34: STOP_REASON_USER, "app force stopped").
 */
fun deliverPendingBroadcasts() {
    val output = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("am wait-for-broadcast-barrier")
    ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
}

private const val POLL_MILLIS = 100L
