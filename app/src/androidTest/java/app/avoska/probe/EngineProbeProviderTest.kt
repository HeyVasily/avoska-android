package app.avoska.probe

import android.Manifest
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.concurrent.thread

/** The end-to-end test reads the state probe from the shell, as `adb shell content read` does. */
@RunWith(AndroidJUnit4::class)
class EngineProbeProviderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val base = "content://${context.packageName}.e2e"

    /** executeShellCommand splits on spaces and runs no shell, so the URI goes unquoted, `&` included. */
    private fun shellRead(uri: String): JSONObject {
        val output = automation.executeShellCommand("content read --uri $uri")
        val text = ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes().decodeToString() }
        return JSONObject(text)
    }

    @Test
    fun providerIsExportedOnlyToHoldersOfDump() {
        val info = context.packageManager.resolveContentProvider("${context.packageName}.e2e", PackageManager.ComponentInfoFlags.of(0))
        checkNotNull(info) { "no provider for ${context.packageName}.e2e" }
        assertTrue(info.exported)
        assertEquals(Manifest.permission.DUMP, info.readPermission)
        assertEquals(Manifest.permission.DUMP, info.writePermission)
    }

    @Test
    fun shellReadsTheProcessSnapshot() {
        val state = shellRead("$base/state")
        assertEquals(EngineProbe.process.boot, state.getString("boot"))
        for (group in listOf("engine", "transfer", "job", "downloads", "reconcile")) {
            assertTrue("no $group in $state", state.has(group))
        }
    }

    @Test
    fun shellAwaitAnswersTheNextEvent() {
        val probe = EngineProbe.process
        val before = shellRead("$base/state").getLong("seq")
        val start = System.nanoTime()
        var answer: JSONObject? = null
        val reader = thread { answer = shellRead("$base/await?after=$before&boot=${probe.boot}&timeout=30000") }
        // The event comes only once the provider's answer thread is parked in await, so only the
        // probe's notifyAll can wake it.
        while (!answerThreadWaits()) {
            assertTrue("await never parked", System.nanoTime() - start < 20_000_000_000L)
            Thread.yield()
        }
        val fired = System.nanoTime()
        probe.reconciled("probe-test", moves = 0, auto = 0)
        reader.join(40_000)
        val seq = checkNotNull(answer) { "the shell read did not answer" }.getLong("seq")
        assertTrue("seq $seq after $before", seq > before)
        // The await's timeout is 30 s; an answer within 15 s of the event is the wake-up.
        assertTrue("await woke only at its timeout", System.nanoTime() - fired < 15_000_000_000L)
    }

    private fun answerThreadWaits() = Thread.getAllStackTraces().keys.any {
        it.name == "EngineProbe answer" && it.state == Thread.State.TIMED_WAITING
    }

    @Test
    fun shellAwaitAnswersAnotherBootAtOnce() {
        val start = System.nanoTime()
        val answer = shellRead("$base/await?after=${Long.MAX_VALUE}&boot=another&timeout=30000")
        assertEquals(EngineProbe.process.boot, answer.getString("boot"))
        assertTrue("await waited for another boot", System.nanoTime() - start < 20_000_000_000L)
    }
}
