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

    /**
     * The shell follows the probe with successive cursors, as the end-to-end script does, until it
     * sees this test's own event. Other events of the process may come first. Each await may block
     * for 30 s, longer than the whole deadline, so a lost wake-up fails the test. That await parks
     * and wakes is proven in isolation by EngineProbeTest.
     */
    @Test
    fun shellAwaitFollowsCursorsToTheNextEvent() {
        val probe = EngineProbe.process
        val folder = "probe-test-${System.nanoTime()}"
        val deadline = System.nanoTime() + 20_000_000_000L
        var cursor = shellRead("$base/state").getLong("seq")
        probe.reconciled(folder, moves = 0, auto = 0)
        while (true) {
            val answer = shellRead("$base/await?after=$cursor&boot=${probe.boot}&timeout=30000")
            assertTrue("no event after the 20 s deadline", System.nanoTime() < deadline)
            val seq = answer.getLong("seq")
            assertTrue("seq $seq after $cursor", seq > cursor)
            if (answer.getJSONObject("reconcile").getJSONObject("auto").has(folder)) break
            cursor = seq
        }
    }

    @Test
    fun shellAwaitAnswersAnotherBootAtOnce() {
        val start = System.nanoTime()
        val answer = shellRead("$base/await?after=${Long.MAX_VALUE}&boot=another&timeout=30000")
        assertEquals(EngineProbe.process.boot, answer.getString("boot"))
        assertTrue("await waited for another boot", System.nanoTime() - start < 20_000_000_000L)
    }
}
