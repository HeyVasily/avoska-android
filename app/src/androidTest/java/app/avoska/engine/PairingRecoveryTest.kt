package app.avoska.engine

import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AppSettings
import app.avoska.syncthing.bridge.Bridge
import app.avoska.ui.Screen
import app.avoska.ui.files.FilesViewModel
import app.avoska.ui.files.FirstIndex
import app.avoska.ui.pairing.AddDeviceViewModel
import app.avoska.ui.startStack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class PairingRecoveryTest {
    @get:Rule val temporary = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    private val cache get() = StatusCache(File(temporary.root, "status.json"))
    private val home get() = File(temporary.root, "home")
    private val dataRoot get() = File(temporary.root, "folders")

    @Test
    fun coldStartRestoresTheNewPeerAfterSyncthingSavedItWithAnOldStatusCache() {
        val first = DemoData.HOME_PC_ID
        val second = DemoData.SCANNED_DEVICE_ID
        val phone = prepareSyncthing { configurePeer(it, first) }
        cache.save(CachedStatus(phone, listOf(Device(first, "First", connected = false)), emptyList(), awaitedDeviceId = first))

        // The user navigated after journalling the intent. Syncthing wrote the second peer, then
        // the app process was interrupted before its status snapshot could replace the old cache.
        withEngine { engine ->
            val add = AddDeviceViewModel(engine)
            add.onInput(second)
            add.setUntrusted(true)
            assertEquals(second, add.add())
        }
        prepareSyncthing { configurePeer(it, second, name = "Already saved", untrusted = true) }
        assertEquals(first, cache.load()?.awaitedDeviceId)

        withEngine { restarted ->
            assertEquals(Screen.ConnectFolder(second, firstLaunch = true), startStack(restarted.status.value).last())
            restarted.setAppVisible(true)
            waitUntil("restored pairing is reconciled with the Syncthing configuration", 60_000) {
                val status = restarted.status.value
                status.devices.any { it.id == second } && cache.loadPairing() == null
            }
            val device = restarted.status.value.devices.single { it.id == second }
            assertEquals("Already saved", device.name)
            assertTrue(device.untrusted)
            assertEquals(second, cache.load()?.awaitedDeviceId)
        }
    }

    @Test
    fun offlineColdStartRemembersTheIndexWithoutClaimingTheRemoteListIsAvailable() = runBlocking {
        cache.save(CachedStatus(
            DemoData.THIS_DEVICE_ID, emptyList(), listOf(SharedFolder(FOLDER, "Media", 0)),
            indexedFolders = setOf(FOLDER),
        ))
        withEngine { engine ->
            engine.setOffline(true)
            val model = withContext(Dispatchers.Main) { FilesViewModel(engine, AppSettings(), FOLDER, dir = "") }
            try {
                val state = withTimeout(10_000) {
                    model.uiState.first { it.connection == Connection.Disabled && it.rows?.isEmpty() == true }
                }
                assertEquals(FirstIndex.Offline, state.firstIndex)
                assertTrue(FOLDER in engine.status.value.indexedFolders)
                assertFalse(FOLDER in engine.status.value.browsedFolders)
            } finally {
                withContext(Dispatchers.Main) { model.viewModelScope.cancel() }
            }
        }
    }

    @Test
    fun removingAnIndexedFolderClearsItsReceiptBeforeTheSameIdIsAccepted() {
        val peer = DemoData.SCANNED_DEVICE_ID
        val offer = FolderOffer(FOLDER, "Media", peer)
        val phone = prepareSyncthing { api ->
            configurePeer(api, peer)
            val path = File(temporary.root, "original")
            assertTrue(File(path, ".stfolder").mkdirs())
            val defaults = api.get("rest", "config", "defaults", "folder")
            api.put(
                "rest", "config", "folders", FOLDER,
                body = newFolderConfig(defaults, offer, path.absolutePath).withUnpausedFolder(),
            )
        }
        cache.save(CachedStatus(
            phone, emptyList(), listOf(SharedFolder(FOLDER, "Media", 1, listOf(peer))),
            indexedFolders = setOf(FOLDER),
        ))
        withEngine { engine ->
            engine.setAppVisible(true)
            waitUntil("the original folder has a browse and a remembered index", 60_000) {
                val status = engine.status.value
                FOLDER in status.browsedFolders && FOLDER in status.indexedFolders
            }
            val request = Request.Builder()
                .url("http://${Bridge.apiAddress()}/rest/config/folders/$FOLDER")
                .header("X-API-Key", Bridge.apiKey())
                .delete()
                .build()
            OkHttpClient().newCall(request).execute().use { assertTrue(it.isSuccessful) }
            waitUntil("the folder and its cached receipt are removed", 60_000) {
                val status = engine.status.value
                status.folders.none { it.id == FOLDER } && FOLDER !in status.browsedFolders &&
                    FOLDER !in cache.load()!!.indexedFolders
            }

            engine.acceptFolder(offer)
            waitUntil("Syncthing browses the newly accepted folder", 60_000) {
                FOLDER in engine.status.value.browsedFolders && engine.status.value.folders.any { it.id == FOLDER }
            }
            assertFalse(FOLDER in engine.status.value.indexedFolders)
            assertNull(engine.status.value.folderConnections[FOLDER])
        }
    }

    private fun configurePeer(api: RestApi, id: String, name: String = "", untrusted: Boolean = false) {
        val defaults = newDeviceConfig(api.get("rest", "config", "defaults", "device"), id)
        api.put("rest", "config", "devices", id, body = JsonObject(defaults.toMutableMap().apply {
            put("name", JsonPrimitive(name))
            put("untrusted", JsonPrimitive(untrusted))
        }))
    }

    private fun JsonObject.withUnpausedFolder() = JsonObject(toMutableMap().apply {
        put("paused", JsonPrimitive(false))
    })

    private fun prepareSyncthing(setup: (RestApi) -> Unit): String {
        waitUntil("any previous Syncthing session stops", 60_000) { !Bridge.running() }
        val session = BridgeProcess.start(home, NETWORK, "Test phone")
        try {
            val api = RestApi(session)
            waitUntil("the test REST API starts", 60_000) { runCatching { api.get("rest", "system", "ping") }.isSuccess }
            setup(api)
            return session.deviceId
        } finally {
            BridgeProcess.stop()
        }
    }

    private inline fun withEngine(test: (RestSyncEngine) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = RestSyncEngine(
            scope, BridgeProcess, home, dataRoot,
            SelectionStore(File(temporary.root, "selection.json")), cache,
            Catalogue(File(temporary.root, "catalogue.json"), File(temporary.root, "library")),
            MutableStateFlow(null),
            transferHost = object : TransferHost {
                override fun schedule(request: TransferRequest, estimatedBytes: Long) = false
                override fun enqueueUpdate(expediteRetry: Boolean) = Unit
                override fun resumeUpdate() = false
            },
            network = MutableStateFlow(NETWORK),
            deviceName = "Test phone",
        )
        try {
            test(engine)
        } finally {
            scope.cancel()
            waitUntil("test Syncthing stops", 60_000) { !Bridge.running() }
        }
    }

    private companion object {
        const val FOLDER = "test-media"
        const val NETWORK = """{"listenAddresses":["tcp://127.0.0.1:0"],"discoveryServers":[],"relayServers":[],"stunServers":[]}"""
    }
}
