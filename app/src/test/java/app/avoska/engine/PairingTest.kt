package app.avoska.engine

import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PairingTest {
    @get:Rule val dir = TemporaryFolder()

    @Test
    fun addChecksFreshTrustAndMakesOnlyTheRequiredWrite() {
        data class Case(val id: String, val requested: Boolean, val existing: Boolean?, val result: AddDeviceResult, val writes: List<String>)
        val cases = listOf(
            Case(OWN, false, null, AddDeviceResult.OwnId, emptyList()),
            Case(A, true, null, AddDeviceResult.Added, listOf("PUT:$A:true")),
            Case(A, false, false, AddDeviceResult.Added, listOf("PATCH:$A")),
            Case(A, true, true, AddDeviceResult.Added, listOf("PATCH:$A")),
            Case(A, false, true, AddDeviceResult.TrustConflict(true), emptyList()),
            Case(A, true, false, AddDeviceResult.TrustConflict(false), emptyList()),
        )
        for (case in cases) {
            val config = FakeConfig(case.existing?.let { ConfigDevice(case.id, "Existing computer", it) })
            assertEquals(case.result, addDevice(config, case.id, case.requested, OWN))
            assertEquals(case.writes, config.writes)
            assertEquals(1, config.reads)
        }
        val unreadable = FakeConfig().apply { failRead = true }
        assertEquals(AddDeviceResult.Failed, addDevice(unreadable, A, true, OWN))
        assertTrue(unreadable.writes.isEmpty())
    }

    @Test
    fun unsavedPutFailsAndEachRetryUsesTheRunningConfig() {
        val config = FakeConfig().apply { failWrites = true }
        assertEquals(AddDeviceResult.Failed, addDevice(config, A, true, OWN))
        assertEquals(AddDeviceResult.Failed, addDevice(config, A, true, OWN))
        assertEquals(AddDeviceResult.TrustConflict(true), addDevice(config, A, false, OWN))
        config.failWrites = false
        assertEquals(AddDeviceResult.Added, addDevice(config, A, true, OWN))
        assertEquals(listOf("PUT:$A:true", "PATCH:$A", "PATCH:$A"), config.writes)
    }

    @Test
    fun offlineAddsDoNotStartSyncthing() = runTest {
        val engine = RestSyncEngine(
            backgroundScope, BridgeProcess, File(dir.root, "home"), File(dir.root, "folders"),
            SelectionStore(File(dir.root, "selection.json")), StatusCache(File(dir.root, "status.json")),
            Catalogue(File(dir.root, "catalogue.json"), File(dir.root, "library")), MutableStateFlow(null),
            transferHost = object : TransferHost {
                override fun schedule(request: TransferRequest, estimatedBytes: Long, ticket: String) = false
                override fun enqueueUpdate(expediteRetry: Boolean) = Unit
                override fun resumeUpdate() = false
            },
            deviceName = "Test phone",
        )
        engine.setOffline(true)
        assertEquals(AddDeviceResult.Offline, engine.addDevice(A))
        assertEquals(AddDeviceResult.Offline, engine.addDevice(B))
        assertTrue(engine.status.value.devices.isEmpty())
    }

    private class FakeConfig(private var device: ConfigDevice? = null) : DeviceConfig {
        val writes = mutableListOf<String>()
        var failWrites = false
        var failRead = false
        var reads = 0

        override fun read(): ConfigSnapshot {
            reads++
            if (failRead) throw IOException("could not read")
            return ConfigSnapshot(listOfNotNull(device), emptyList())
        }

        override fun add(id: String, untrusted: Boolean) {
            writes += "PUT:$id:$untrusted"
            device = ConfigDevice(id, "Computer", untrusted)
            if (failWrites) throw RestHttpError(500, "could not save")
        }

        override fun persist(id: String) {
            writes += "PATCH:$id"
            if (failWrites) throw RestHttpError(500, "could not save")
        }
    }

    private companion object {
        const val A = DemoData.SCANNED_DEVICE_ID
        const val B = DemoData.HOME_PC_ID
        const val OWN = DemoData.THIS_DEVICE_ID
    }
}
