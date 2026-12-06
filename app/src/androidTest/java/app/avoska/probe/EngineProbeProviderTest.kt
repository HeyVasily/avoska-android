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
        // The event comes before the shell starts waiting or after; either way await answers it.
        val writer = thread { probe.reconciled("probe-test", moves = 0, auto = 0) }
        val start = System.nanoTime()
        val answer = shellRead("$base/await?after=$before&boot=${probe.boot}&timeout=30000")
        writer.join()
        assertTrue("seq ${answer.getLong("seq")} after $before", answer.getLong("seq") > before)
        assertTrue("await took the whole timeout", System.nanoTime() - start < 20_000_000_000L)
    }

    @Test
    fun shellAwaitAnswersAnotherBootAtOnce() {
        val start = System.nanoTime()
        val answer = shellRead("$base/await?after=${Long.MAX_VALUE}&boot=another&timeout=30000")
        assertEquals(EngineProbe.process.boot, answer.getString("boot"))
        assertTrue("await waited for another boot", System.nanoTime() - start < 20_000_000_000L)
    }
}
