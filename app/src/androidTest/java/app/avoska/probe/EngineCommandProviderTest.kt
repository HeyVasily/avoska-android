package app.avoska.probe

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AvoskaApp
import app.avoska.MainActivity
import app.avoska.engine.addLocalIndexFolder
import app.avoska.engine.waitUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The resilience suite calls the engine commands from the shell, as `adb shell content call` does. */
@RunWith(AndroidJUnit4::class)
class EngineCommandProviderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val authority = "${context.packageName}.e2e.command"

    /** What `content call` prints; executeShellCommand splits on spaces and runs no shell. */
    private fun shellCall(vararg args: String): String {
        val output = automation.executeShellCommand("content call --uri content://$authority ${args.joinToString(" ")}")
        return ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes().decodeToString() }
    }

    @Test
    fun providerIsExportedOnlyToHoldersOfDump() {
        val info = context.packageManager.resolveContentProvider(authority, PackageManager.ComponentInfoFlags.of(0))
        checkNotNull(info) { "no provider for $authority" }
        assertTrue(info.exported)
        assertEquals(Manifest.permission.DUMP, info.readPermission)
        assertEquals(Manifest.permission.DUMP, info.writePermission)
    }

    /** `call` is not covered by the provider's permission; the provider refuses a caller without DUMP. */
    @Test
    fun aCallerWithoutDumpIsRefused() {
        assertThrows(SecurityException::class.java) {
            context.contentResolver.call(Uri.parse("content://$authority"), "stop", null, null)
        }
    }

    @Test
    fun theShellSelectsAndDeselectsThroughTheEngine() {
        val app = context.applicationContext as AvoskaApp
        val engine = app.container().engine
        val selection = File(context.filesDir, "selection.json")
        val folderId = "command-test"
        val file = "--extra folder:s:$folderId --extra path:s:probe.bin"
        assertTrue(shellCall("--method select $file").contains("ok=false"))
        ActivityScenario.launch(MainActivity::class.java).use {
            val api = addLocalIndexFolder(engine, folderId, File(context.filesDir, "command-index-fixture"))
            try {
                assertTrue(shellCall("--method select $file").contains("ok=true"))
                assertTrue(selection.readText().contains("\"probe.bin\":true"))
                assertTrue(shellCall("--method deselect $file").contains("ok=true"))
                assertFalse(selection.readText().contains("\"probe.bin\":true"))
            } finally {
                api.delete("rest", "config", "folders", folderId)
                waitUntil("the command fixture disappears", 30_000) {
                    engine.status.value.folders.none { it.id == folderId }
                }
            }
        }
    }

    @Test
    fun theShellGetsTheEnginesAnswer() {
        assertTrue(shellCall("--method stop").contains("ok=true"))
        assertTrue(shellCall("--method resume").contains("ok=false"))
    }
}
