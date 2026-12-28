package app.avoska.probe

import app.avoska.AppSettings
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.FileRef
import app.avoska.engine.NetworkLevel
import app.avoska.engine.SyncLevels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineCommandsTest {
    private val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false).apply {
        connectPendingDevices()
    }
    private val settings = AppSettings()
    private val commands = EngineCommands(engine, settings)
    private val folder = DemoData.FOLDER_ID

    private fun keep(path: String) = runBlocking {
        engine.fileList(folder, FileRef(folder, path).parent).first().entries.single { it.ref.path == path }.keep
    }

    private fun file(path: String) = mapOf("folder" to folder, "path" to path)

    @Test
    fun selectAndDeselectChangeTheKeepChoice() = runBlocking {
        val path = "Drone footage raw.mov"
        assertFalse(keep(path))
        assertEquals(EngineCommands.Result(true), commands.run("select", file(path)))
        assertTrue(keep(path))
        assertEquals(EngineCommands.Result(true), commands.run("deselect", file(path)))
        assertFalse(keep(path))
    }

    @Test
    fun syncStopAndResumeDriveTheTransfer() = runBlocking {
        assertTrue(commands.run("sync", emptyMap()).ok)
        assertNotNull(engine.status.value.sync)
        engine.pauseSync()
        assertTrue(commands.run("resume", emptyMap()).ok)
        assertEquals(false, engine.status.value.sync?.paused)
        assertTrue(commands.run("stop", emptyMap()).ok)
        assertNull(engine.status.value.sync)
        assertFalse(commands.run("resume", emptyMap()).ok)
    }

    @Test
    fun syncLevelsSetsBothLevelsButNeverLargeWiderThanChanges() = runBlocking {
        val everywhere = mapOf("changes" to "EVERYWHERE", "large" to "EVERYWHERE")
        assertEquals(EngineCommands.Result(true), commands.run("syncLevels", everywhere))
        assertEquals(SyncLevels(NetworkLevel.EVERYWHERE, NetworkLevel.EVERYWHERE), settings.preferences.value.levels)
        assertFalse(commands.run("syncLevels", mapOf("changes" to "CABLE", "large" to "WIFI")).ok)
        assertFalse(commands.run("syncLevels", mapOf("changes" to "WIFI", "large" to "EVERYWHERE")).ok)
        assertEquals(SyncLevels(NetworkLevel.EVERYWHERE, NetworkLevel.EVERYWHERE), settings.preferences.value.levels)
    }

    @Test
    fun pairingAddsTheDeviceAndAcceptsOnlyAnOfferedFolder() = runBlocking {
        val device = DemoData.SCANNED_DEVICE_ID
        val accept = mapOf("folder" to DemoData.OFFERED_FOLDER_ID, "device" to device)
        assertFalse(commands.run("acceptFolder", accept).ok)
        assertFalse(commands.run("addDevice", mapOf("device" to "not-an-id")).ok)
        assertTrue(commands.run("addDevice", mapOf("device" to device.replace("-", "").lowercase())).ok)
        engine.connectPendingDevices()
        assertTrue(engine.status.value.pendingOffers.any { it.folderId == DemoData.OFFERED_FOLDER_ID })
        assertTrue(commands.run("acceptFolder", accept).ok)
        assertTrue(engine.status.value.folders.any { it.id == DemoData.OFFERED_FOLDER_ID })
    }

    @Test(expected = IllegalArgumentException::class)
    fun aSelectWithoutAPathIsRefused() {
        runBlocking {
            commands.run("select", mapOf("folder" to folder))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun anUnknownCommandIsRefused() {
        runBlocking {
            commands.run("format", emptyMap())
        }
    }
}
