package app.avoska.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AvoskaApp
import app.avoska.syncthing.bridge.Bridge
import java.io.File
import org.junit.Assert.assertTrue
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
        val numberedCapture = Regex("""go-crash-(\d+)\.txt""")
        val latest = app.filesDir.list().orEmpty().mapNotNull { name ->
            numberedCapture.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull()
        }.maxOrNull() ?: 0L
        val previous = File(app.filesDir, "go-crash-${latest + 1}.txt")
        previous.writeText("panic: older fixture crash\n")
        val blockedArchive = File(app.filesDir, "last-go-crash.txt.tmp")
        assertTrue(blockedArchive.mkdir())
        try {
            app.container() // the archive write fails, but the new output must still be installed
            assertTrue(previous.isFile)
            assertTrue(GoCrashLog.lastTrace(app.filesDir).contains("panic: [message omitted]"))
        } finally {
            assertTrue(blockedArchive.delete())
        }
        Bridge.panicForTest(MARKER)
        waitUntil("the Go panic ends the process", 60_000) { false }
    }

    companion object {
        const val MARKER = "instrumented crash marker"
    }
}
