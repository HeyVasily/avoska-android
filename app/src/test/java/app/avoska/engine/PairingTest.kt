package app.avoska.engine

import app.avoska.AppSettings
import app.avoska.ui.Screen
import app.avoska.ui.startStack
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PairingTest {
    @get:Rule val dir = TemporaryFolder()

    private val file get() = File(dir.root, "awaited-device.json")

    @Test
    fun processDeathBeforeOrAfterThePutRestoresBAndNeverRewritesIt() {
        for (afterPut in listOf(false, true)) {
            val pairing = Pairing(file)
            val config = FakeConfig(ConfigDevice(A, "Computer A"))
            pairing.save(Awaited(A, null))
            config.onAdd = { id, untrusted ->
                assertEquals(Awaited(B, true), Pairing(file).record)
                if (afterPut) config.devices += ConfigDevice(id, "Saved name", untrusted)
                throw ProcessDeath()
            }
            assertThrows(ProcessDeath::class.java) { pairing.add(B, true, OWN, config) }

            val restarted = Pairing(file)
            assertEquals(Screen.ConnectFolder(B), startStack(status(restarted)).last())
            config.onAdd = null
            restarted.settle(OWN, config)
            assertEquals(Awaited(B, null), Pairing(file).record)
            assertEquals(if (afterPut) listOf(B) else listOf(B, B), config.attempts)
            assertEquals(if (afterPut) "Saved name" else "", config.devices.last().name)
            assertTrue(config.devices.last().untrusted)
            restarted.settle(OWN, config)
            assertEquals(1, config.devices.count { it.id == B })
        }
    }

    @Test
    fun restartingAfterAPredecessorSettledKeepsBothAdds() {
        val confirmed = mutableListOf<String>()
        val pairing = Pairing(file) { confirmed += it }
        pairing.save(Awaited(A, false))
        val config = FakeConfig()
        config.onAdd = { id, untrusted ->
            if (id == B) {
                assertEquals(Awaited(B, true), Pairing(file).record)
                assertEquals(listOf(A), config.devices.map { it.id })
                throw ProcessDeath()
            }
            assertEquals(Awaited(A, false), Pairing(file).record)
            config.devices += ConfigDevice(id, "", untrusted)
        }

        assertThrows(ProcessDeath::class.java) { pairing.add(B, true, OWN, config) }
        assertEquals(listOf(A), confirmed)
        config.onAdd = null
        Pairing(file) { confirmed += it }.settle(OWN, config)
        assertEquals(listOf(A, B), confirmed)
        assertEquals(listOf(A, B), config.devices.map { it.id })
        assertEquals(listOf(A, B, B), config.attempts)
        assertEquals(Awaited(B, null), Pairing(file).record)
    }

    @Test
    fun conflictingDuplicateTrustLeavesTheAwaitedRecordAndConfigAlone() {
        for (existingTrust in listOf(false, true)) {
            val pairing = Pairing(file)
            val existing = ConfigDevice(B, "Keep this name", existingTrust)
            val config = FakeConfig(ConfigDevice(A, "Computer A"), existing)
            pairing.save(Awaited(A, null))

            assertEquals(AddDeviceResult.TrustConflict(existingTrust), pairing.add(B, !existingTrust, OWN, config))
            assertEquals(Awaited(A, null), Pairing(file).record)
            assertEquals(existing, config.devices.last())
            assertTrue(config.attempts.isEmpty())

            assertEquals(AddDeviceResult.Added, pairing.add(B, existingTrust, OWN, config))
            assertEquals(Awaited(B, null), Pairing(file).record)
            assertTrue(config.attempts.isEmpty())
        }
    }

    @Test
    fun anUnconfirmedPredecessorCannotBeReplacedAfterReadOrWriteFailure() {
        val pairing = Pairing(file)
        pairing.save(Awaited(A, false))
        val config = FakeConfig()
        config.failRead = true
        assertEquals(AddDeviceResult.Failed, pairing.add(B, true, OWN, config))
        assertEquals(Awaited(A, false), Pairing(file).record)
        config.failRead = false
        config.onAdd = { _, _ -> throw IOException("session ended") }
        assertEquals(AddDeviceResult.Failed, pairing.add(B, true, OWN, config))
        assertEquals(Awaited(A, false), Pairing(file).record)
        assertEquals(listOf(A), config.attempts)

        config.onAdd = { id, untrusted ->
            assertEquals(id, Pairing(file).record?.deviceId)
            if (id == B) assertEquals(listOf(A), config.devices.map { it.id })
            config.devices += ConfigDevice(id, "", untrusted)
        }
        assertEquals(AddDeviceResult.Added, pairing.add(B, true, OWN, config))
        assertEquals(listOf(A, A, B), config.attempts)
        assertEquals(Awaited(B, null), Pairing(file).record)
    }

    @Test
    fun twoOfflineAddsReachNeitherTheJournalNorSyncthing() = runTest {
        val engine = RestSyncEngine(
            backgroundScope, BridgeProcess, File(dir.root, "home"), File(dir.root, "folders"),
            SelectionStore(File(dir.root, "selection.json")), StatusCache(File(dir.root, "status.json")),
            Catalogue(File(dir.root, "catalogue.json"), File(dir.root, "library")), MutableStateFlow(null),
            transferHost = object : TransferHost {
                override fun schedule(request: TransferRequest, estimatedBytes: Long) = false
                override fun enqueueUpdate(expediteRetry: Boolean) = Unit
                override fun resumeUpdate() = false
            },
            deviceName = "Test phone",
        )
        engine.setOffline(true)
        assertEquals(AddDeviceResult.Offline, engine.addDevice(A))
        assertEquals(AddDeviceResult.Offline, engine.addDevice(B))
        assertFalse(file.exists())
        assertTrue(engine.status.value.devices.isEmpty())
    }

    @Test
    fun ownIdIsRefusedAndAnOwnIdRecordDoesNotCreateAWaitRoute() {
        val pairing = Pairing(file)
        val config = FakeConfig(ConfigDevice(OWN, "Phone"))
        for (trust in listOf(null, false, true)) {
            pairing.save(Awaited(OWN, trust))
            assertNull(status(pairing).awaitedDeviceId)
            assertEquals(listOf(Screen.AddDevice), startStack(status(pairing)))
            assertEquals(AddDeviceResult.OwnId, pairing.add(OWN, true, OWN, config))
            assertNull(Pairing(file).record)
        }
        assertTrue(config.attempts.isEmpty())
    }

    @Test
    fun aRefusedPutRestoresThePreviousRecordAndARefusedReplayClearsIt() {
        val pairing = Pairing(file)
        pairing.save(Awaited(A, null))
        val config = FakeConfig(ConfigDevice(A, "Computer A"))
        config.onAdd = { _, _ -> throw DeviceAddRejected("refused") }
        assertEquals(AddDeviceResult.Failed, pairing.add(B, true, OWN, config))
        assertEquals(Awaited(A, null), Pairing(file).record)

        pairing.save(Awaited(B, true))
        pairing.settle(OWN, config)
        assertNull(Pairing(file).record)
        pairing.save(Awaited(B, null))
        pairing.settle(OWN, config)
        assertNull(Pairing(file).record)
    }

    @Test
    fun anUnansweredPutReturnsAddedAndLeavesRecoveryInCharge() {
        val confirmed = mutableListOf<String>()
        val pairing = Pairing(file) { confirmed += it }
        val config = FakeConfig().apply { onAdd = { _, _ -> throw IOException("session ended") } }
        assertEquals(AddDeviceResult.Added, pairing.add(B, true, OWN, config))
        assertEquals(Awaited(B, true), Pairing(file).record)
        assertTrue(confirmed.isEmpty())
    }

    @Test
    fun anAppliedWriteWithASaveErrorStaysPendingInAddAndReplay() {
        for (replay in listOf(false, true)) {
            val confirmed = mutableListOf<String>()
            val pairing = Pairing(file) { confirmed += it }
            pairing.save(if (replay) Awaited(B, true) else Awaited(A, null))
            val config = FakeConfig(ConfigDevice(A, "Computer A"))
            config.onAdd = { id, untrusted ->
                config.devices += ConfigDevice(id, "Applied but unsaved", untrusted)
                throw RestHttpError(500, "config save failed")
            }
            config.failPersist = true

            if (replay) assertThrows(IOException::class.java) { pairing.settle(OWN, config) }
            else assertEquals(AddDeviceResult.Added, pairing.add(B, true, OWN, config))
            assertEquals(Awaited(B, true), Pairing(file).record)
            assertEquals(listOf(B), config.attempts)
            assertEquals(1, config.persists)
            assertTrue(config.reads >= 2)

            assertTrue(confirmed.isEmpty())
            config.failPersist = false
            val restarted = Pairing(file) { confirmed += it }
            val saved = restarted.settle(OWN, config)
            restarted.settle(OWN, config)
            assertEquals(listOf(B), confirmed)
            assertEquals(Awaited(B, null), Pairing(file).record)
            assertEquals(ConfigDevice(B, "Applied but unsaved", true), saved.devices.last())
            assertEquals(listOf(B), config.attempts)
            assertEquals(2, config.persists)
        }
    }

    @Test
    fun addingAnExistingDeviceConfirmsOnlyAfterPersistSucceeds() {
        val confirmed = mutableListOf<String>()
        val pairing = Pairing(file) { confirmed += it }
        val config = FakeConfig(ConfigDevice(B, "Existing", untrusted = true))
        config.failPersist = true

        assertEquals(AddDeviceResult.Added, pairing.add(B, true, OWN, config))
        assertEquals(Awaited(B, true), Pairing(file).record)
        assertTrue(confirmed.isEmpty())
        assertEquals(1, config.persists)

        config.failPersist = false
        pairing.settle(OWN, config)
        assertEquals(Awaited(B, null), Pairing(file).record)
        assertEquals(listOf(B), confirmed)
        assertEquals(2, config.persists)
        assertTrue(config.attempts.isEmpty())
    }

    @Test
    fun restartRejectsAnUnsavedUntrustedReAddWhenTheOldTrustedRowReturns() {
        val oldRow = ConfigDevice(B, "Trusted computer", untrusted = false)
        val running = FakeConfig().apply {
            // The DELETE applied only in memory. The untrusted PUT also fails to save.
            onAdd = { id, untrusted ->
                devices += ConfigDevice(id, "", untrusted)
                throw RestHttpError(500, "config save failed")
            }
            failPersist = true
        }
        val confirmed = mutableListOf<String>()
        val original = Pairing(file) { confirmed += it }
        assertEquals(AddDeviceResult.Added, original.add(B, true, OWN, running))
        assertEquals(Awaited(B, true), Pairing(file).record)

        val disk = FakeConfig(oldRow)
        val restarted = Pairing(file) { confirmed += it }
        assertEquals(listOf(oldRow), restarted.settle(OWN, disk).devices)
        assertEquals(AddDeviceResult.TrustConflict(false), restarted.recoveredTrustConflict)
        assertNull(Pairing(file).record)
        assertTrue(confirmed.isEmpty())
        assertTrue(disk.attempts.isEmpty())
        assertEquals(0, disk.persists)
        assertEquals(AddDeviceResult.TrustConflict(false), restarted.add(B, true, OWN, disk))
    }

    private fun status(pairing: Pairing): EngineStatus = DemoData.initialState().let {
        EngineStatus(
            OWN, Connection.Connecting, emptyList(), emptyList(), emptyList(), null, null,
            0, 0, it.freeBytes, awaitedDeviceId = pairing.record?.peerId(OWN),
        )
    }

    private class ProcessDeath : Error()

    private class FakeConfig(vararg initial: ConfigDevice) : DeviceConfig {
        val devices = initial.toMutableList()
        val attempts = mutableListOf<String>()
        var failRead = false
        var failPersist = false
        var persists = 0
        var reads = 0
        var onAdd: ((String, Boolean) -> Unit)? = null

        override fun read(): ConfigSnapshot {
            reads++
            if (failRead) throw IOException("config read failed")
            return ConfigSnapshot(devices.toList(), emptyList())
        }

        override fun persist(id: String) {
            persists++
            if (failPersist) throw RestHttpError(500, "config save failed")
        }

        override fun add(id: String, untrusted: Boolean) {
            attempts += id
            onAdd?.invoke(id, untrusted) ?: run { devices += ConfigDevice(id, "", untrusted) }
        }
    }

    private companion object {
        const val A = DemoData.HOME_PC_ID
        const val B = DemoData.SCANNED_DEVICE_ID
        const val OWN = DemoData.THIS_DEVICE_ID
    }
}
