package app.avoska.engine

import android.app.Activity
import android.app.ActivityManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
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
fun deliverPendingBroadcasts() = shell("am wait-for-broadcast-barrier")

/**
 * Presses Home and waits until the activity has stopped. `moveToState(CREATED)` covers the activity
 * with a helper activity of the test library instead. The one left by the previous test can still be
 * waiting for its finish broadcast; Android then reuses it, it finishes at once, and the tested
 * activity is back on screen (seen on a busy API 34 emulator).
 */
fun ActivityScenario<out Activity>.goHome() {
    shell("input keyevent KEYCODE_HOME")
    waitUntil("the activity stops after Home", 30_000) { stateNow() == Lifecycle.State.CREATED }
}

/** Brings the activity back after [goHome]. */
fun ActivityScenario<out Activity>.returnToApp() {
    onActivity { activity ->
        activity.getSystemService(ActivityManager::class.java).appTasks.single { it.taskInfo?.taskId == activity.taskId }.moveToFront()
    }
    waitUntil("the activity resumes", 30_000) { stateNow() == Lifecycle.State.RESUMED }
}

/**
 * The activity's state, or null in the middle of a transition: `state` throws while the activity is
 * in a passing stage such as RESTARTED (seen on API 36 on the way back from Home).
 */
private fun ActivityScenario<out Activity>.stateNow(): Lifecycle.State? = try {
    state
} catch (_: NullPointerException) {
    null
}

internal fun shell(command: String) {
    val output = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
}

private const val POLL_MILLIS = 100L
