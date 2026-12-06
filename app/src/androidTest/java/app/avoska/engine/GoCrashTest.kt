package app.avoska.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AvoskaApp
import app.avoska.syncthing.bridge.Bridge
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Ends the app process with a Go panic. dev/instrumented-tests.sh runs this class on its own,
 * expects the process to die, then checks that the next start writes the trace to logcat.
 */
@RunWith(AndroidJUnit4::class)
class GoCrashTest {
    @Test
    fun goPanicEndsTheProcess() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AvoskaApp
        app.container() // sets up the crash output, as every start does
        Bridge.panicForTest(MARKER)
        waitUntil("the Go panic ends the process", 60_000) { false }
    }

    companion object {
        const val MARKER = "instrumented crash marker"
    }
}
