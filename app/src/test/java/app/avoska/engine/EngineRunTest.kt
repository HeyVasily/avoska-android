package app.avoska.engine

import androidx.work.ListenableWorker
import app.avoska.transfer.NetworkState
import app.avoska.transfer.workResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** Transfer runs through the real engine with the app closed, on a fake Syncthing with one connected computer. */
class EngineRunTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun aRunThatStopsSyncthingStillHandsItsRestOverAndOnlyAReadFolderCountsAsSynced() = runBlocking {
        withTimeout(60_000) { runs() }
    }

    @Test
    fun aRunWithoutAComputersListDownloadsWhatItKnowsAndCountsAsNoSync() = runBlocking {
        withTimeout(60_000) { runsWithoutAList() }
    }

    private val syncthing = FakeSyncthing()
    private val host = Host()
    private var decision: () -> Decision = { Decision.ANYWHERE }
    private val found = MutableStateFlow<LocalFound?>(null)

    private fun engine(): RestSyncEngine {
        val selection = SelectionStore(File(tmp.root, "selection.json"))
        listOf(A, B).forEach { selection.set(FOLDER, it, true) }
        var clock = 1_000L
        return RestSyncEngine(
            scope, syncthing, File(tmp.root, "home"), File(tmp.root, "folders"), selection,
            StatusCache(File(tmp.root, "status.json")),
            Catalogue(File(tmp.root, "catalogue.json"), File(tmp.root, "library")), MutableStateFlow(Decision.ANYWHERE),
            transferHost = host,
            deviceName = "Test phone",
            restApi = { RestApi(it, syncthing.rest) },
            wallClock = { ++clock },
            decide = { decision() },
            localFound = found,
        )
    }

    /** The saved times of the last sync and of the folder's. */
    private fun syncTimes(): Pair<Long?, Long?> =
        checkNotNull(StatusCache(File(tmp.root, "status.json")).load()).let { it.lastSyncMillis to it.folders.single().syncedAtMillis }

    private suspend fun runsWithoutAList() {
        val engine = engine()
        val update = TransferRequest(SyncKind.UPDATE)
        val sync = TransferRequest(SyncKind.SYNC)
        // The computer holds dead connections of the phone: it accepts a new one and sends no list.
        syncthing.sendsList = false
        var withoutList = 0
        assertEquals(TransferResult.Finished(2), engine.transfers.run(update, connectMillis = 1_000, noList = { withoutList++ }))
        assertEquals(1, withoutList)
        assertEquals(null to null, syncTimes())
        assertEquals(TransferResult.Finished(0), engine.transfers.run(sync))
        assertEquals(null to null, syncTimes())

        // A local pass without the list does not stand in for the internet pass.
        val metered = decide(SyncLevels(), NetworkState(metered = true, roaming = false, key = "mobile data"), local = true)
        decision = { metered }
        syncthing.starts.clear()
        assertEquals(TransferResult.Finished(0), engine.transfers.run(update, connectMillis = 1_000))
        assertEquals(listOf(localOnlyOptions(""), ""), syncthing.starts)
        assertEquals(null to null, syncTimes())
        decision = { Decision.ANYWHERE }

        syncthing.sendsList = true
        assertEquals(TransferResult.Finished(0), engine.transfers.run(sync))
        assertEquals(TransferResult.Finished(0), engine.transfers.run(update, noList = { withoutList++ }))
        assertEquals(1, withoutList)
        val (last, folder) = syncTimes()
        assertEquals(true, last != null && folder != null)
    }

    private suspend fun runs() {
        val engine = engine()

        // Download now of one file ends with the app closed, so Syncthing stops with it: the other
        // selected file is offered to an automatic run all the same.
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(FileRef(FOLDER, A)))
        assertEquals(TransferResult.Finished(1), engine.transfers.run(download))
        assertFalse(syncthing.isRunning())
        assertEquals(1, host.updates)
        assertEquals(null, StatusCache(File(tmp.root, "status.json")).load()?.lastSyncMillis)

        val sync = TransferRequest(SyncKind.SYNC)
        assertEquals(TransferResult.Finished(1), engine.transfers.run(sync))
        val synced = checkNotNull(StatusCache(File(tmp.root, "status.json")).load()?.lastSyncMillis)
        assertEquals(1, host.updates)

        // The list cannot be read: that is no finished sync, and WorkManager tries an automatic run again.
        syncthing.readable = false
        val unread = engine.transfers.run(sync)
        assertEquals(TransferResult.Failed(SyncFailure.OTHER), unread)
        assertEquals(ListenableWorker.Result.retry(), workResult(unread))
        assertEquals(synced, StatusCache(File(tmp.root, "status.json")).load()?.lastSyncMillis)
        syncthing.readable = true
        assertEquals(TransferResult.Finished(0), engine.transfers.run(sync))
        assertEquals(true, checkNotNull(StatusCache(File(tmp.root, "status.json")).load()?.lastSyncMillis) > synced)

        // With the app closed and the phone sharing its mobile data as a hotspot, the probe hears
        // the computer on the hotspot's subnet: the run is local-only to that subnet alone, so
        // nothing goes over mobile data.
        val mobile = NetworkState(metered = true, roaming = true, key = "mobile data")
        val hotspot = listOf("192.168.43.0/24")
        syncthing.heard = mapOf(PEER to hotspot)
        withTimeout(10_000) { engine.noSession.first { it } }
        syncthing.starts.clear()
        syncthing.probes.clear()
        decision = { decide(SyncLevels(), mobile, local = found.value?.networkKey == mobile.key) }
        assertEquals(emptyList<Pass>(), decision().passes)
        assertEquals(TransferResult.Finished(0), engine.transfers.run(TransferRequest(SyncKind.UPDATE)))
        assertEquals(listOf(listOf(PEER)), syncthing.probes)
        assertEquals(listOf(localOnlyOptions("", hotspot)), syncthing.starts)
        syncthing.heard = emptyMap()
        decision = { Decision.ANYWHERE }

        // On mobile data with the computer on the local network an automatic run takes over from the
        // open app's session with one restart into its local pass: no start in between may reach
        // out over mobile data. With every folder's list read there, the internet pass is left out.
        syncthing.starts.clear()
        engine.setAppVisible(true)
        withTimeout(10_000) { while (syncthing.starts.isEmpty()) delay(10) }
        val metered = decide(SyncLevels(), NetworkState(metered = true, roaming = false, key = "mobile data"), local = true)
        decision = { metered }
        assertEquals(TransferResult.Finished(0), engine.transfers.run(TransferRequest(SyncKind.UPDATE)))
        assertEquals(listOf("", localOnlyOptions("")), syncthing.starts.take(2))
    }

    private class Host : TransferHost {
        @Volatile var updates = 0
        override fun schedule(request: TransferRequest, estimatedBytes: Long, attempt: String?) = true
        override fun enqueueUpdate() { updates++ }
        override fun resumeUpdate() = true
    }

    private class FakeSyncthing : SyncthingProcess {
        @Volatile var readable = true
        @Volatile var sendsList = true
        val starts = CopyOnWriteArrayList<String>()
        @Volatile private var running = false
        @Volatile private var batch = emptyList<String>()

        private fun identity(name: String) = FileIdentity(name, 4, "2026-01-01T00:00:00Z", "v1", "hash-$name")

        val rest: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val body = when (url.encodedPath) {
                "/rest/config" -> """{"devices":[{"deviceID":"$PEER"}],
                    "folders":[{"id":"$FOLDER","path":"/elsewhere","devices":[{"deviceID":"$PEER"}]}]}"""
                "/rest/system/connections" -> """{"connections":{"$PEER":{"connected":true,"isLocal":true}}}"""
                "/rest/events" -> if (url.queryParameter("since") == "0") {
                    val list = """,{"id":2,"type":"ClusterConfigReceived","data":{"device":"$PEER"}}"""
                    """[{"id":1,"type":"DeviceConnected","data":{"id":"$PEER"}}${if (sendsList) list else ""}]"""
                } else "[]".also { Thread.sleep(100) }
                else -> "{}"
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()

        override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession {
            running = true
            starts += networkJson
            return SyncthingSession("127.0.0.1:1", "key", "PHONE")
        }

        @Volatile var heard = emptyMap<String, List<String>>()
        val probes = CopyOnWriteArrayList<List<String>>()
        override fun probeLocal(deviceIds: List<String>, timeoutMillis: Long): Map<String, List<String>> {
            check(!running) { "the probe needs Syncthing stopped" }
            probes += deviceIds
            return heard.filterKeys { it in deviceIds }
        }

        override fun stop() { running = false }
        override fun isRunning() = running
        override fun failure() = ""
        override fun validateNetwork(networkJson: String): String? = null
        override fun globalTree(folderId: String): List<RemoteEntry> {
            if (!readable) throw IOException("index not readable")
            return listOf(A, B).map { RemoteEntry(it, false, 4, 0) }
        }

        override fun globalFiles(folderId: String, names: List<String>) =
            names.map { IndexedFile(it, IndexState.FILE, identity(it)) }

        override fun startDownload(folderId: String, names: List<String>, target: File): String {
            batch = names
            names.forEach { name -> File(target, name).apply { parentFile?.mkdirs() }.writeText("copy") }
            return "batch"
        }

        override fun downloadProgress(id: String) = TransferProgress("completed", files = batch.map { name ->
            with(identity(name)) { TransferFileProgress(name, size, size, true, blocksHash, modTime, version) }
        })

        override fun cancelDownload(id: String) = Unit
        override fun stagedBytes(target: File) = 0L
        override fun stagedFiles(target: File): List<StagedFile> = emptyList()
        override fun discardStaged(target: File, folderId: String, names: List<String>, orphans: Boolean) = emptyList<String>()
    }

    private companion object {
        const val FOLDER = "films"
        const val A = "a.mkv"
        const val B = "b.mkv"
        const val PEER = "L3WA3RA-ZVKBTPX-P3SL4BG-7WU4PDT-A4WHDEF-3VP7HLR-OCEJPG5-4D5FBAC"
    }
}
