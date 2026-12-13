package app.avoska.engine

import app.avoska.probe.EngineProbe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RestSyncEngineRequestTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `native download sees the names already persisted by the probe`() = runTest {
        val journal = File(folder.root, "download-requests.jsonl")
        val probe = EngineProbe(log = {})
        probe.openRequestHistory(journal)
        val requested = listOf("Series/Café 001.mkv", "Series/Clip 002.mkv")
        val process = object : SyncthingProcess by BridgeProcess {
            override fun setLocalOnly(on: Boolean) = Unit
            override fun startDownload(folderId: String, names: List<String>, target: File, sync: Boolean): String {
                val reopened = EngineProbe(log = {})
                reopened.openRequestHistory(journal)
                val downloads = reopened.snapshot().getValue("downloads").jsonObject
                val history = downloads.getValue("history").jsonObject
                assertEquals(requested, names)
                assertEquals(requested, history.getValue("names").jsonArray.map { it.jsonPrimitive.content })
                return "native-download"
            }
        }
        val host = object : TransferHost {
            override fun schedule(request: TransferRequest, estimatedBytes: Long) = false
            override fun enqueueUpdate(expediteRetry: Boolean) = Unit
            override fun resumeUpdate() = false
        }
        val engine = RestSyncEngine(
            scope = backgroundScope,
            process = process,
            home = File(folder.root, "syncthing"),
            dataRoot = File(folder.root, "folders"),
            selection = SelectionStore(File(folder.root, "selection.json")),
            cache = StatusCache(File(folder.root, "status.json")),
            catalogue = Catalogue(File(folder.root, "catalogue.json"), File(folder.root, "library")),
            networkBlock = MutableStateFlow(null),
            transferHost = host,
            trace = probe,
            deviceName = "Test phone",
        )
        assertEquals("native-download", engine.startDownload("resilience", requested))
    }
}
