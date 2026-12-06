package app.avoska.engine

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.MainActivity
import app.avoska.syncthing.bridge.Bridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Syncthing's database after the app was killed while Syncthing ran. dev/instrumented-tests.sh
 * runs this class on its own, after cold starts that end in `am force-stop`, and passes the
 * device ID those starts logged ("deviceId").
 */
@RunWith(AndroidJUnit4::class)
class EngineDatabaseTest {
    @Test
    fun databaseRecoversFromKillsAndCheckpointsOnStop() {
        val deviceId = requireNotNull(InstrumentationRegistry.getArguments().getString("deviceId")) {
            "run through dev/instrumented-tests.sh"
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val home = File(context.filesDir, "syncthing")
        assertFalse("Syncthing runs before the app is visible", Bridge.running())

        val afterKills = Bridge.checkDatabase(home.absolutePath)
        assertTrue(afterKills, afterKills.lines().all { it.endsWith(": ok") })
        assertTrue(afterKills, "main.db: ok" in afterKills.lines())

        ActivityScenario.launch(MainActivity::class.java).use {
            waitUntil("Syncthing runs", 120_000) { Bridge.running() && Bridge.deviceID().isNotEmpty() }
            assertEquals("device ID after the kills", deviceId, Bridge.deviceID())
        }
        // The app is no longer visible, so Syncthing stops and closes its database.
        waitUntil("Syncthing stops", 60_000) { !Bridge.running() }

        val wal = File(home, "index-v2").listFiles().orEmpty().filter { it.name.endsWith("-wal") && it.length() > 0 }
        assertTrue("write-ahead logs left after a clean stop: ${wal.map { "${it.name} ${it.length()}" }}", wal.isEmpty())
        val afterStop = Bridge.checkDatabase(home.absolutePath)
        assertTrue(afterStop, afterStop.lines().all { it.endsWith(": ok") })
    }
}
