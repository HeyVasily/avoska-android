package app.avoska.engine

import app.avoska.Preferences
import app.avoska.backup.BackupComputer
import app.avoska.backup.BackupDocument
import app.avoska.backup.BackupSecrets
import app.avoska.backup.BackupSettings
import app.avoska.backup.DeviceIdentity
import app.avoska.backup.IdentityStore
import app.avoska.backup.PasswordFolder
import app.avoska.backup.PasswordShare
import app.avoska.backup.PendingRestore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch

/** The identity of a restore goes in only while no Syncthing runs, and before one starts. */
class EngineRestoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val syncthing = EngineRunTest.FakeSyncthing()
    private val restore by lazy { PendingRestore(File(tmp.root, "restore.json")) }
    private val cache by lazy { StatusCache(File(tmp.root, "status.json")) }
    private val changes by lazy { PhoneChanges(File(tmp.root, "changes.json"), File(tmp.root, "outbox")) }
    private val refused = CountDownLatch(1)

    private val kept = DeviceIdentity("KEPT", "key of KEPT")
    private val document = BackupDocument(
        BackupSettings.of(Preferences()), listOf(BackupComputer(EngineRunTest.PEER, "Laptop")), emptyList(),
    )

    @After
    fun tearDown() = scope.cancel()

    private fun engine(): RestSyncEngine {
        val selection = SelectionStore(File(tmp.root, "selection.json"))
        selection.set(EngineRunTest.FOLDER, EngineRunTest.A, true)
        return RestSyncEngine(
            scope, syncthing, File(tmp.root, "home"), File(tmp.root, "folders"), selection, cache,
            Catalogue(File(tmp.root, "catalogue.json"), File(tmp.root, "library")),
            transferHost = EngineRunTest.Host(),
            deviceName = "Test phone",
            restApi = { RestApi(it, syncthing.rest) },
            pendingRestore = restore,
            identityRefused = { refused.countDown() },
            changes = changes,
        )
    }

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(30_000) { block() } }

    private suspend fun until(what: () -> Boolean) {
        while (!what()) delay(10)
    }

    @Test
    fun aRestoreInUseWaitsForTheTransferThenChangesTheIdentityBetweenSessions() = test {
        val engine = engine()
        engine.setAppVisible(true)
        engine.status.first { it.listSource == ListSource.LIVE }
        val gate = CountDownLatch(1)
        syncthing.download = gate
        val download = async(Dispatchers.Default) {
            engine.transfers.run(TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(FileRef(EngineRunTest.FOLDER, EngineRunTest.A))))
        }
        // The status shows a transfer before it holds the session.
        until { syncthing.downloading }

        restore.write(document, localApplied = true, secrets = BackupSecrets(kept))
        engine.restoreSaved()
        // A refresh meanwhile leaves the restore alone: it would add its computers under the old ID.
        val refreshes = engine.status.value.offerRefresh
        engine.setKeep(FileRef(EngineRunTest.FOLDER, EngineRunTest.B), true)
        engine.status.first { it.offerRefresh > refreshes }
        assertEquals(listOf("start PHONE"), syncthing.journal)
        assertEquals(kept, restore.read()?.secrets?.identity)

        gate.countDown()
        assertEquals(TransferResult.Finished(1), download.await())
        until { !restore.exists() }
        assertEquals(listOf("start PHONE", "stop PHONE", "install KEPT", "start KEPT"), syncthing.journal)
        val status = engine.status.first { it.thisDeviceId == "KEPT" && it.connection is Connection.Online }
        assertEquals(listOf(EngineRunTest.PEER), status.devices.map { it.id })
        assertEquals("KEPT", cache.load()?.thisDeviceId)
    }

    /** Syncthing downloads through connections that never got the password of a folder added while they were open. */
    @Test
    fun aNewFolderPasswordStartsANewSession() = test {
        val engine = engine()
        engine.setAppVisible(true)
        engine.status.first { it.listSource == ListSource.LIVE }
        fun sessions() = syncthing.journal.count { it == "start PHONE" }
        assertEquals(1, sessions())

        syncthing.offers = """{"plans":{"offeredBy":{"${EngineRunTest.PEER}":{"label":"Plans","remoteEncrypted":true}}}}"""
        assertTrue(engine.acceptFolder(FolderOffer("plans", "Plans", EngineRunTest.PEER, remoteEncrypted = true), "a password"))
        until { sessions() == 2 }

        assertTrue(engine.setFolderPassword("plans", EngineRunTest.PEER, "another password").await())
        until { sessions() == 3 }

        val shared = PasswordFolder("notes", "Notes", emptyMap(), listOf(PasswordShare(EngineRunTest.PEER, "a third password")))
        restore.write(document, localApplied = true, secrets = BackupSecrets(null, listOf(shared)))
        engine.restoreSaved()
        until { sessions() == 4 }
        assertFalse(restore.exists())
    }

    /** Its first attempt can have reached the computers under the replaced ID. */
    @Test
    fun aChangeFromThePhoneKeepsTheIdsOfItsAttempts() = test {
        val change = changes.add(PhoneChange("", EngineRunTest.FOLDER, PhoneChange.Kind.NEW, to = "clip.mp4")).getOrThrow()
        changes.outboxFile(change.id).apply { parentFile?.mkdirs(); writeText("clip") }
        val engine = engine()
        engine.setAppVisible(true)
        engine.status.first { it.listSource == ListSource.LIVE }
        engine.transfers.run(TransferRequest(SyncKind.SYNC))
        assertEquals(listOf(listOf("PHONE")), syncthing.changes.map { it.phoneIds })

        restore.write(document, localApplied = true, secrets = BackupSecrets(kept))
        engine.restoreSaved()
        until { !restore.exists() }
        engine.status.first { it.thisDeviceId == "KEPT" && it.listSource == ListSource.LIVE }
        engine.transfers.run(TransferRequest(SyncKind.SYNC))
        assertEquals(listOf(listOf("PHONE"), listOf("PHONE", "KEPT")), syncthing.changes.map { it.phoneIds })
    }

    @Test
    fun anOfflinePhoneTakesTheIdentityWithoutASession() = test {
        val engine = engine()
        engine.setOffline(true)
        engine.setAppVisible(true)
        restore.write(document, localApplied = true, secrets = BackupSecrets(kept))
        engine.restoreSaved()
        until { restore.read()?.secrets == null }
        assertEquals(listOf("install KEPT"), syncthing.journal)
        assertEquals("the computers wait for a session", document, restore.read()?.document)
        assertEquals("KEPT", engine.status.first { it.thisDeviceId == "KEPT" }.thisDeviceId)
    }

    /** A kill leaves the record before the local part, before the install, or after it, before the rest. */
    @Test
    fun aRestoreAKillInterruptedGoesOnBeforeTheFirstStart() {
        for (local in listOf(false, true)) test {
            syncthing.journal.clear()
            syncthing.deviceId = "PHONE"
            restore.write(document, localApplied = local, secrets = BackupSecrets(kept))
            engine().setAppVisible(true)
            until { syncthing.journal.size == 2 }
            assertEquals(listOf("install KEPT", "start KEPT"), syncthing.journal)
            if (local) until { !restore.exists() } else assertEquals(PendingRestore.Pending(document, false, idInstalled = true), restore.read())
            scope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.cancel() }
            until { !syncthing.isRunning() }
        }
    }

    @Test
    fun anInvalidPairIsDroppedAndThePhoneKeepsItsOwn() = test {
        restore.write(document, localApplied = true, secrets = BackupSecrets(DeviceIdentity("KEPT", "key of another")))
        val engine = engine()
        engine.setAppVisible(true)
        until { !restore.exists() }
        assertEquals(listOf("start PHONE"), syncthing.journal)
        assertEquals(0, refused.count)
        assertEquals("PHONE", engine.status.first { it.connection is Connection.Online }.thisDeviceId)
    }

    @Test
    fun aFailedInstallStartsNothingUntilItSucceeds() = test {
        syncthing.installFails = true
        restore.write(document, localApplied = true, secrets = BackupSecrets(kept))
        val engine = engine()
        engine.setAppVisible(true)
        engine.status.first { it.connection is Connection.Failed }
        assertEquals(emptyList<String>(), syncthing.journal)
        assertEquals(kept, restore.read()?.secrets?.identity)

        syncthing.installFails = false
        engine.retryEngineStart()
        engine.status.first { it.connection is Connection.Online }
        assertEquals(listOf("install KEPT", "start KEPT"), syncthing.journal)
    }

    @Test
    fun theIdentityIsReadOnlyWhileNoneWaitsToBeInstalled() {
        val home = File(tmp.root, "home").apply { mkdirs() }
        val store = IdentityStore(home, restore)
        assertNull("before the first start", store.read())
        File(home, "cert.pem").writeText("PHONE")
        assertNull("half a pair", store.read())
        File(home, "key.pem").writeText("key of PHONE")
        val own = DeviceIdentity("PHONE", "key of PHONE")
        assertEquals(own, store.read())
        restore.write(document, localApplied = true, secrets = BackupSecrets(kept))
        assertNull(store.read())
        restore.identityDone(own, installed = true)
        assertNull("another identity waits", store.read())
        restore.identityDone(kept, installed = true)
        assertEquals(own, store.read())
        File(home, "key.pem").writeText("x".repeat(DeviceIdentity.MAX_PEM + 1))
        assertNull(store.read())
    }

    @Test
    fun finishedStepsLeaveANewerRestoreAlone() {
        val folder = PasswordFolder("books", "Books", mapOf("" to true), listOf(PasswordShare(EngineRunTest.PEER, "secret")))
        restore.write(document, localApplied = false, secrets = BackupSecrets(kept, listOf(folder)))
        val first = checkNotNull(restore.read())
        assertEquals(BackupSecrets(kept, listOf(folder)), first.secrets)
        restore.localApplied(document)
        restore.identityDone(kept, installed = true)
        assertEquals(PendingRestore.Pending(document, true, BackupSecrets(null, listOf(folder)), idInstalled = true), restore.read())

        assertFalse("another restore came", restore.clearIf(first))
        val newer = document.copy(computers = emptyList())
        restore.write(newer, localApplied = false)
        restore.localApplied(document)
        assertEquals(PendingRestore.Pending(newer, false), restore.read())

        File(tmp.root, "restore.json.tmp").writeText("secret")
        assertTrue(restore.clearIf(checkNotNull(restore.read())))
        assertEquals(emptyList<String>(), tmp.root.list().orEmpty().filter { it.startsWith("restore.json") })
    }
}
