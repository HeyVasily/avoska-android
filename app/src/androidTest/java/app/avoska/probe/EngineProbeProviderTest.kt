package app.avoska.probe

import android.Manifest
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.concurrent.thread

/** The end-to-end test reads the state probe from the shell, as `adb shell content read` does. */
@RunWith(AndroidJUnit4::class)
class EngineProbeProviderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val base = "content://${context.packageName}.e2e"

    /**
     * What `content read` prints for the URI, read on a helper thread and bounded by [deadline]
     * (System.nanoTime): a read still running then fails the test, and its descriptor is closed.
     * executeShellCommand splits on spaces and runs no shell, so the URI goes unquoted, `&` included.
     */
    private fun shellRead(uri: String, deadline: Long = System.nanoTime() + READ_LIMIT_NANOS): JSONObject {
        val output = automation.executeShellCommand("content read --uri $uri")
        var text: String? = null
        val reader = thread(isDaemon = true) {
            text = runCatching { ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes().decodeToString() } }.getOrNull()
        }
        reader.join(((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(1))
        if (reader.isAlive) {
            output.close()
            fail("no answer from $uri by the deadline")
        }
        return JSONObject(checkNotNull(text) { "the read of $uri failed" })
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
        assertEquals(android.os.Process.myPid(), state.getInt("pid"))
        for (group in listOf("engine", "transfer", "job", "downloads", "reconcile")) {
            assertTrue("no $group in $state", state.has(group))
        }
    }

    /**
     * With no event of its own, the shell's await either answers a later seq (another event of the
     * process) or blocks for its whole timeout and answers the same seq. A read that answers at once
     * with the same seq, as `/state` does, fails. That await wakes on an event is proven in isolation
     * by EngineProbeTest.
     */
    @Test
    fun shellAwaitBlocksUntilAnEventOrItsTimeout() {
        val probe = EngineProbe.process
        val cursor = shellRead("$base/state").getLong("seq")
        val start = System.nanoTime()
        val answer = shellRead("$base/await?after=$cursor&boot=${probe.boot}&timeout=$AWAIT_MILLIS")
        val elapsed = System.nanoTime() - start
        val seq = answer.getLong("seq")
        assertTrue(
            "await answered seq $seq after cursor $cursor in ${elapsed / 1_000_000} ms",
            seq > cursor || (seq == cursor && elapsed >= AWAIT_MILLIS * 1_000_000),
        )
    }

    @Test
    fun shellAwaitAnswersAnotherBootAtOnce() {
        val start = System.nanoTime()
        // The read's deadline is shorter than the await's timeout: waiting for another boot fails it.
        val answer = shellRead("$base/await?after=${Long.MAX_VALUE}&boot=another&timeout=30000", start + READ_LIMIT_NANOS)
        assertEquals(EngineProbe.process.boot, answer.getString("boot"))
    }

    private companion object {
        const val READ_LIMIT_NANOS = 20_000_000_000L
        const val AWAIT_MILLIS = 2_000L
    }
}
