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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import java.util.concurrent.TimeUnit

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

    /** The holds the engine last decided its session with. */
    private val holds = MutableStateFlow(0)
    private val trace = object : EngineTrace {
        override fun session(visible: Boolean, offline: Boolean, holds: Int, start: Boolean) {
            this@EngineRestoreTest.holds.value = holds
        }
    }

    /** Set: the session, which reads the time after each wait for events, cannot end until it opens. */
    @Volatile private var session: CountDownLatch? = null
    @Volatile private var held = false
    private fun time(): Long {
        session?.let {
            held = true
            it.await(30, TimeUnit.SECONDS)
        }
        return System.currentTimeMillis()
    }

    /** Keeps the running session from ending until the returned function is called. */
    private suspend fun holdSession(): () -> Unit {
        val gate = CountDownLatch(1)
        session = gate
        until { held }
        return {
            session = null
            gate.countDown()
        }
    }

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
            trace = trace,
            wallClock = ::time,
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

    private suspend fun liveEngine() = engine().also { engine ->
        engine.setAppVisible(true)
        engine.status.first { it.listSource == ListSource.LIVE }
    }

    private fun offer(id: String, encrypted: Boolean) = FolderOffer(id, id, EngineRunTest.PEER, remoteEncrypted = encrypted)

    private fun offered(vararg offers: FolderOffer) = offers.joinToString(",", "{", "}") {
        """"${it.folderId}":{"offeredBy":{"${it.deviceId}":{"label":"${it.label}","remoteEncrypted":${it.remoteEncrypted}}}}"""
    }

    /** The old session cannot end yet, though its restart is on the way. */
    @Test
    fun aTransferLeavesASessionThatIsAboutToEnd() = test {
        val engine = liveEngine()
        val release = holdSession()
        assertTrue(engine.setFolderPassword(EngineRunTest.FOLDER, EngineRunTest.PEER, "a password").await())

        val run = async(Dispatchers.Default) {
            engine.transfers.run(TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(FileRef(EngineRunTest.FOLDER, EngineRunTest.A))))
        }
        holds.first { it == 1 }
        // A run that took the old session downloads there: this ends the wait at once. The right one cannot, however slow.
        withTimeoutOrNull(1_000) { until { syncthing.downloading } }
        assertEquals("downloads in the old session", emptyList<Int>(), syncthing.downloads)
        release()
        assertEquals(TransferResult.Finished(1), run.await())
        assertEquals(listOf(2), syncthing.downloads)
    }

    @Test
    fun anAcceptWaitsForTheNextSession() = test {
        val engine = liveEngine()
        val (secret, plain) = offer("secret", true) to offer("plain", false)
        syncthing.offers = offered(secret, plain)
        val stopping = CountDownLatch(1)
        syncthing.stopping = stopping
        assertTrue(engine.acceptFolder(secret, "a password"))
        until { syncthing.stops.get() == 1 }

        val accept = async(start = CoroutineStart.UNDISPATCHED) { engine.acceptFolder(plain) }
        syncthing.stopping = null
        stopping.countDown()
        assertTrue(accept.await())
        assertEquals(listOf(emptySet(), setOf("a password")), syncthing.passwords)
        assertTrue(syncthing.folders.containsKey("plain"))
    }

    @Test
    fun anAutomaticAcceptAsksSyncthingAndNeverJoinsAFolderInUse() = test {
        val engine = liveEngine()
        val offers = listOf(offer("books", false), offer("music", false), offer("secret", true))
        suspend fun accepts(offer: FolderOffer) = engine.acceptFolderAutomatically(offer) == AutomaticFolderAcceptResult.Accepted
        assertFalse("not offered", accepts(offers[0]))
        syncthing.offers = offered(*offers.toTypedArray())
        assertTrue(accepts(offers[0]))
        assertTrue(accepts(offers[1]))
        assertFalse(accepts(offers[2]))
        assertEquals(setOf(EngineRunTest.FOLDER, "books", "music"), syncthing.folders.keys.toSet())

        // Another computer shares the folder already, and this one offers it.
        fun sharedWithAnother(id: String) = syncthing.folders.computeIfPresent(id) { _, folder ->
            JsonObject(folder + ("devices" to Json.parseToJsonElement("""[{"deviceID":"another"}]""")))
        }
        fun devices(id: String) = syncthing.folders.getValue(id).getValue("devices").jsonArray.map { it.jsonObject.getValue("deviceID").jsonPrimitive.content }
        sharedWithAnother("books")
        assertTrue(accepts(offers[0]))
        assertEquals(listOf("another", EngineRunTest.PEER), devices("books"))

        sharedWithAnother("books")
        assertTrue(engine.setKeep(FileRef("books", "a.pdf"), true))
        assertFalse(accepts(offers[0]))
        assertEquals(listOf("another"), devices("books"))
        assertEquals(mapOf("books" to true, "music" to false), engine.status.first { s -> s.folders.any { it.id == "books" && it.inUse } }
            .folders.filter { it.id != EngineRunTest.FOLDER }.associate { it.id to it.inUse })

        assertTrue(engine.removeFolder("music"))
        engine.status.first { "music" in it.removedFolders && "music" !in it.removingFolders }
        assertFalse(accepts(offers[1]))
        assertFalse(syncthing.folders.containsKey("music"))
    }

    @Test
    fun aComputerThatRefusesThePhoneGetsNothingByItself() = test {
        syncthing.refuses = true
        val engine = liveEngine()
        // The offer is from an earlier connection, and Syncthing lists the connection that is about to close.
        syncthing.offers = offered(offer("books", false))
        assertTrue(engine.acceptFolderAutomatically(offer("books", false)) is AutomaticFolderAcceptResult.OfferChanged)
        assertFalse(syncthing.folders.containsKey("books"))
    }

    @Test
    fun passwordsSavedInARowShareOneNewSession() = test {
        val engine = liveEngine()
        val offers = listOf("one", "two", "three").map { offer(it, true) }
        syncthing.offers = offered(*offers.toTypedArray())
        val release = holdSession()
        for (offer in offers) assertTrue(engine.acceptFolder(offer, "password ${offer.folderId}"))
        assertTrue(engine.setFolderPassword("one", EngineRunTest.PEER, "another password").await())
        release()

        // A run ends in the last session: one that a further restart replaces would not take it.
        until { syncthing.passwords.size > 1 }
        engine.transfers.run(TransferRequest(SyncKind.SYNC))
        assertEquals(listOf(emptySet(), setOf("another password", "password two", "password three")), syncthing.passwords)
    }

    @Test
    fun commandsThatWaitForASessionThatCannotStartFail() = test {
        val engine = liveEngine()
        fun save(password: String) = engine.setFolderPassword(EngineRunTest.FOLDER, EngineRunTest.PEER, password)
        val stopping = CountDownLatch(1)
        syncthing.stopping = stopping
        syncthing.startFails = true
        assertTrue(save("a password").await())
        until { syncthing.stops.get() == 1 }
        val saved = save("another password")
        val accepted = async(start = CoroutineStart.UNDISPATCHED) { engine.acceptFolder(offer("plans", true), "a password") }
        assertTrue(saved.isActive && accepted.isActive)
        stopping.countDown()
        assertFalse(saved.await())
        assertFalse(accepted.await())
        assertFalse("after the failure", save("another password").await())

        // With the app away no session is to start, so a save waits for the next one.
        engine.setAppVisible(false)
        engine.status.first { it.connection !is Connection.Failed }
        syncthing.startFails = false
        val queued = save("another password")
        engine.setAppVisible(true)
        assertTrue(queued.await())
    }

    @Test
    fun onlyASaveThatIsDoneAndChangedThePasswordGetsANewSession() = test {
        val engine = liveEngine()
        fun save(password: String) = engine.setFolderPassword(EngineRunTest.FOLDER, EngineRunTest.PEER, password)
        // A run waits for a session that was asked for, so afterwards every one has started.
        suspend fun sessions(): Int {
            engine.transfers.run(TransferRequest(SyncKind.SYNC))
            return syncthing.passwords.size
        }
        assertTrue(save("a password").await())
        assertEquals(2, sessions())

        assertTrue("the same again", save("a password").await())
        assertEquals(2, sessions())
        // Syncthing took the password but could not save its config: a new session would lose it.
        syncthing.failFolderWrite = true
        assertFalse(save("another password").await())
        assertEquals(2, sessions())
        // The retry changes nothing itself, but saves what the computers have not got yet.
        assertTrue(save("another password").await())
        assertEquals(3, sessions())
        assertEquals(listOf(emptySet(), setOf("a password"), setOf("another password")), syncthing.passwords)
    }

    /** The write with the password is done; the ignores after it fail, and a refresh finishes the accept. */
    @Test
    fun anAcceptThatFailsAfterItsPasswordStillGetsANewSession() = test {
        val engine = liveEngine()
        val secret = offer("secret", true)
        syncthing.offers = offered(secret)
        syncthing.failIgnores = true
        assertFalse(engine.acceptFolder(secret, "a password"))
        until { syncthing.passwords.size == 2 }
        assertEquals(setOf("a password"), syncthing.passwords.last())
        until { syncthing.folders.getValue("secret")["paused"].toString() == "false" }
        assertTrue("the retry finds it done", engine.acceptFolder(secret, "a password"))
    }

    /** Nothing is left for a refresh to finish, so only the accept itself can ask for the session. */
    @Test
    fun anAcceptWhoseLastReadFailsStillGetsANewSession() = test {
        val engine = liveEngine()
        val secret = offer("secret", true)
        syncthing.offers = offered(secret)
        syncthing.failConfigWith = "secret"
        assertFalse(engine.acceptFolder(secret, "a password"))
        syncthing.failConfigWith = null
        until { syncthing.passwords.size == 2 }
        assertEquals(setOf("a password"), syncthing.passwords.last())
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
        // The engine tries while the app is hidden, and again for its session: the retry comes after both.
        until { syncthing.failedInstalls.get() == 1 }
        engine.setAppVisible(true)
        until { syncthing.failedInstalls.get() == 2 }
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
