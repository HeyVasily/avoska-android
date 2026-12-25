package app.avoska.engine

import androidx.work.ListenableWorker
import app.avoska.backup.DeviceIdentity
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.LogNotice
import app.avoska.transfer.NetworkState
import app.avoska.transfer.workResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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
    fun aComputerThatRefusesThePhoneIsFoundAndNotConnected() = runBlocking {
        withTimeout(60_000) {
            // Syncthing still lists the connection the computer is about to close.
            syncthing.refuses = true
            val engine = engine()
            engine.setAppVisible(true)
            val refused = engine.status.first { it.listSource == ListSource.LIVE }
            assertEquals(listOf(false to true), refused.devices.map { it.connected to it.awaitingApproval })
            engine.setAppVisible(false)
            assertEquals(listOf(false), engine.status.first { it.listSource == ListSource.STARTING }.devices.map { it.awaitingApproval })

            syncthing.refuses = false
            engine.setAppVisible(true)
            val accepted = engine.status.first { it.listSource == ListSource.LIVE }
            assertEquals(listOf(true to false), accepted.devices.map { it.connected to it.awaitingApproval })
        }
    }

    /** Syncthing is asked when the computer connects and after each of its cluster configurations; Look again asks nothing. */
    @Test
    fun aFolderTheComputerPausedOrStoppedSharingSaysSo() = runBlocking {
        withTimeout(60_000) {
            syncthing.remoteState = "notSharing"
            val engine = engine()
            engine.setAppVisible(true)
            suspend fun folder(matches: (SharedFolder) -> Boolean) =
                engine.status.first { status -> status.folders.any { it.id == FOLDER && matches(it) } }
            folder { it.notSharedBy == setOf(PEER) && it.pausedOn.isEmpty() }
            val asked = syncthing.asked.get()
            assertTrue(engine.refreshList(FOLDER))
            folder { it.notSharedBy == setOf(PEER) }
            assertEquals(asked, syncthing.asked.get())
            syncthing.remoteState = "paused"
            syncthing.newConfiguration()
            folder { it.pausedOn == setOf(PEER) && it.notSharedBy.isEmpty() }
            syncthing.remoteState = "valid"
            syncthing.newConfiguration()
            folder { it.pausedOn.isEmpty() && it.notSharedBy.isEmpty() && it.sharingUnknown.isEmpty() }
            engine.setAppVisible(false)
            Unit
        }
    }

    /** Syncthing stopped over a deletion it could not end: its file goes back when the session ends, not at the next start of the app. */
    @Test
    fun theEndOfASessionBringsBackTheFilesOfADeletion() = runBlocking {
        withTimeout(60_000) {
            val engine = engine()
            engine.setAppVisible(true)
            engine.status.first { it.listSource == ListSource.LIVE }
            assertEquals(0, syncthing.broughtBack.get())
            File(tmp.root, "home").mkdirs()
            File(tmp.root, "home/phone-change.json").writeText("{}")
            engine.setAppVisible(false)
            engine.noSession.first { it }
            assertEquals(1, syncthing.broughtBack.get())
        }
    }

    /** Syncthing does not answer yet: nothing says that the folder syncs, and the app asks again without an event. */
    @Test
    fun aFolderNobodyAnsweredForIsUnknownAndAskedAboutAgain() = runBlocking {
        withTimeout(60_000) {
            syncthing.remoteState = "paused"
            syncthing.failCompletions = 2
            val engine = engine()
            engine.setAppVisible(true)
            val states = engine.status.mapNotNull { status ->
                status.folders.firstOrNull { it.id == FOLDER }?.let { it to status.devices.any { device -> device.connected } }
            }
            states.first { (folder, connected) -> connected && folder.sharingUnknown == setOf(PEER) }
            states.first { (folder) -> folder.pausedOn == setOf(PEER) && folder.sharingUnknown.isEmpty() }
            assertEquals(3, syncthing.asked.get())
            engine.setAppVisible(false)
            Unit
        }
    }

    @Test
    fun aRunWithoutAComputersListDownloadsWhatItKnowsAndCountsAsNoSync() = runBlocking {
        withTimeout(60_000) { runsWithoutAList() }
    }

    /** The run plans, and only then the computers ask: what the end of the run reads is fresh. */
    @Test
    fun aRunWithTheAppClosedEndsWithTheOpenRequests() = runBlocking {
        withTimeout(60_000) {
            val result = runInWhich {
                syncthing.pendingDevices = """{"NEW-1":{"name":"Office\nPC"}}"""
                syncthing.offers = """{"photos":{"offeredBy":{"$PEER":{"label":"Photos"}}}}"""
            }
            assertEquals(TransferResult.Finished(2), result)
            val open = OpenRequests(
                listOf(PendingDevice("NEW-1", "Office PC")), listOf(FolderOffer("photos", "Photos", PEER)), mapOf(PEER to "Home PC"),
            )
            assertEquals(listOf(open), requests)
            assertFalse(syncthing.isRunning())
        }
    }

    /** Android ends the job, or the user stops it, while a file downloads. */
    @Test
    fun aCancelledRunEndsWithTheOpenRequestsToo() = runBlocking {
        withTimeout(60_000) {
            syncthing.download = CountDownLatch(1)
            syncthing.pendingDevices = """{"NEW-1":{"name":"Office PC"}}"""
            val engine = engine()
            val run = async { engine.transfers.run(TransferRequest(SyncKind.UPDATE)) }
            while (!syncthing.downloading) delay(20)
            run.cancelAndJoin()
            assertEquals(listOf("Office PC"), requests.flatMap { it.devices }.map { it.name })
            assertFalse(syncthing.isRunning())
        }
    }

    @Test
    fun requestsThatCannotBeHandedOverDoNotFailTheRun() = runBlocking {
        withTimeout(60_000) {
            requestsFail = true
            assertEquals(TransferResult.Finished(2), runInWhich {})
            assertFalse(syncthing.isRunning())
        }
    }

    /** An automatic run with [change] while it downloads. */
    private suspend fun runInWhich(change: () -> Unit): TransferResult = coroutineScope {
        val opened = CountDownLatch(1).also { syncthing.download = it }
        val engine = engine()
        val run = async { engine.transfers.run(TransferRequest(SyncKind.UPDATE)) }
        while (!syncthing.downloading) delay(20)
        change()
        opened.countDown()
        run.await()
    }

    @Test
    fun aChangeFromThePhoneIsBackgroundWorkAlsoWithNothingSelected() = runBlocking {
        withTimeout(60_000) {
            StatusCache(File(tmp.root, "status.json")).save(CachedStatus(
                "PHONE", listOf(Device(PEER, "Home PC", connected = false)), listOf(SharedFolder(FOLDER, "Films", 1, listOf(PEER))),
            ))
            val changes = changes()
            val engine = engine(selected = emptyList(), changes)
            assertFalse("nothing to do", engine.hasBackgroundWork())
            val added = changes.add(PhoneChange("", FOLDER, PhoneChange.Kind.NEW, to = "new.mkv", size = 4)).getOrThrow()
            changes.outbox.mkdirs()
            changes.outboxFile(added.id).writeText("copy")
            assertTrue("the change waits", engine.hasBackgroundWork())

            // The run that a check then starts sends it.
            engine.transfers.run(TransferRequest(SyncKind.UPDATE))
            assertEquals(listOf(added.id), syncthing.changes.map { it.id })

            // A change that failed too often waits for a Sync by the user; a run would do nothing with it.
            changes.update(added.id) { it.copy(failures = Transfers.MAX_CHANGE_FAILURES) }
            assertFalse(engine.hasBackgroundWork())
        }
    }

    /** Only a deletion that an automatic run can send lets runs start on low storage, and only for the changes. */
    @Test
    fun aDeletionThatARunCanSendWaitsAndLowStorageHoldsTheDownloads() = runBlocking {
        withTimeout(60_000) {
            val cache = StatusCache(File(tmp.root, "status.json"))
            fun shared(password: Boolean) = CachedStatus(
                "PHONE", listOf(Device(PEER, "Home PC", connected = false)),
                listOf(SharedFolder(FOLDER, "Films", 1, listOf(PEER), if (password) setOf(PEER) else emptySet())),
            )
            assertEquals(TransferResult.Finished(2), engine().transfers.run(TransferRequest(SyncKind.SYNC)))
            assertTrue(File(tmp.root, "library").walk().single { it.name == B }.delete())
            queue("""{"id":"1","folder":"$FOLDER","kind":"delete","from":"$A","size":4,"state":"queued"}""")

            // Only a computer with a password shares the folder: it never takes a change.
            cache.save(shared(password = true))
            val untrusted = engine()
            assertFalse(untrusted.deletionWaitsNow() || untrusted.deletionWaits.first())

            cache.save(shared(password = false))
            val changes = changes()
            val engine = engine(changes = changes, storageLow = { low })
            assertTrue(engine.deletionWaitsNow() && engine.deletionWaits.first())
            low = true
            val before = syncthing.downloads.size
            assertEquals(TransferResult.Finished(0), engine.transfers.run(TransferRequest(SyncKind.UPDATE)))
            assertEquals(listOf("1"), syncthing.changes.map { it.id })
            assertEquals(before, syncthing.downloads.size)

            // Once it failed too often, or is gone, none waits.
            changes.update("1") { it.copy(failures = Transfers.MAX_CHANGE_FAILURES) }
            assertFalse(engine.deletionWaits.first { !it })
            low = false
            assertEquals(TransferResult.Finished(1), engine.transfers.run(TransferRequest(SyncKind.UPDATE)))
        }
    }

    @Volatile private var low = false

    @Test
    fun aRenameIsQueuedUnderTheNameSyncthingAnnounces() = runBlocking {
        withTimeout(60_000) {
            val changes = changes()
            val engine = engine(changes = changes)
            assertEquals(TransferResult.Finished(2), engine.transfers.run(TransferRequest(SyncKind.SYNC)))
            engine.setAppVisible(true)
            engine.status.first { it.listSource == ListSource.LIVE }
            engine.fileList(FOLDER, "").first { it.entries.size == 2 }
            assertEquals(null, engine.renameFile(FOLDER, A, "Cafe\u0301.mkv"))
            assertEquals("Caf\u00e9.mkv", changes.changes.value.single().to)
        }
    }

    /** Release 0.8.0 queued temporary names, which Syncthing never announces. */
    @Test
    fun aQueuedTemporaryNameFailsAloneAndCanBeCancelled() = runBlocking {
        withTimeout(60_000) {
            assertEquals(TransferResult.Finished(2), engine().transfers.run(TransferRequest(SyncKind.SYNC)))
            queue(
                """{"id":"1","folder":"$FOLDER","kind":"new","to":"~syncthing~n.mkv","size":4,"state":"queued"}""",
                """{"id":"2","folder":"$FOLDER","kind":"delete","from":"$A","size":4,"state":"queued"}""",
            )
            val changes = changes()
            changes.outbox.mkdirs()
            changes.outboxFile("1").writeText("copy")
            val engine = engine(changes = changes)
            engine.transfers.run(TransferRequest(SyncKind.SYNC))
            assertEquals(listOf("2"), syncthing.changes.map { it.id })
            assertEquals(1 to false, changes.get("1")?.let { it.failures to it.attempted })
            assertTrue(engine.cancelChange("1"))
            assertEquals(null, changes.get("1"))
        }
    }

    /** An attempt of 0.8.0 deleted the old name on the computers: the phone has the only copy. */
    @Test
    fun aRenameToATemporaryNameWhoseOldNameIsGoneIsSentUnderAConflictName() = runBlocking {
        withTimeout(60_000) {
            assertEquals(TransferResult.Finished(2), engine().transfers.run(TransferRequest(SyncKind.SYNC)))
            queue("""{"id":"1","folder":"$FOLDER","kind":"rename","from":"$A","to":"~syncthing~a.mkv","size":4,"state":"queued","attempted":true}""")
            syncthing.deleted = setOf(A)
            engine(changes = changes()).transfers.run(TransferRequest(SyncKind.SYNC))
            val sent = checkNotNull(syncthing.changes.single().to)
            assertTrue(sent, Regex("a\\.sync-conflict-.*\\.mkv").matches(sent))
        }
    }

    /**
     * A computer deleted the file while a deletion had it in Syncthing's folder, and the app was
     * killed: neither place has it, and nothing is left to send.
     */
    @Test
    fun aDeletionOfAFileAComputerDeletedMeanwhileEnds() = runBlocking {
        withTimeout(60_000) {
            assertEquals(TransferResult.Finished(2), engine().transfers.run(TransferRequest(SyncKind.SYNC)))
            queue("""{"id":"1","folder":"$FOLDER","kind":"delete","from":"$A","size":4,"state":"queued","attempted":true}""")
            assertTrue(File(tmp.root, "library").walk().single { it.name == A }.delete())
            val changes = changes()
            val engine = engine(changes = changes)
            // The index does not say what happened to the file: the entry stays.
            syncthing.unknown = setOf(A)
            engine.transfers.run(TransferRequest(SyncKind.SYNC))
            assertEquals(1, changes.get("1")?.failures)
            syncthing.deleted = setOf(A)
            engine.transfers.run(TransferRequest(SyncKind.SYNC))
            assertEquals(emptyList<PhoneChange>(), changes.changes.value)
            assertEquals(emptyList<PhoneChange>(), syncthing.changes)
        }
    }

    /**
     * Computers replaced the file while a deletion had it in Syncthing's folder, so the phone has
     * its copy no more: like an update, whether the bridge says so or the app was killed before.
     */
    @Test
    fun aFileReplacedDuringItsDeletionDownloadsAgainAndTheDeletionEnds() = runBlocking {
        withTimeout(60_000) {
            DiagnosticLog.open(tmp.newFolder("log"))
            fun copy() = File(tmp.root, "library").walk().singleOrNull { it.name == A }
            assertEquals(TransferResult.Finished(2), engine().transfers.run(TransferRequest(SyncKind.SYNC)))
            for (killed in listOf(false, true)) {
                queue("""{"id":"1","folder":"$FOLDER","kind":"delete","from":"$A","size":4,"state":"queued","attempted":$killed}""")
                if (killed) assertTrue(checkNotNull(copy()).delete())
                syncthing.onChange = {
                    assertTrue(it.single().delete())
                    ChangeProgress("refused", reason = "changed-before-switch")
                }
                val changes = changes()
                assertEquals(TransferResult.Finished(1), engine(changes = changes).transfers.run(TransferRequest(SyncKind.UPDATE)))
                assertEquals(emptyList<PhoneChange>(), changes.changes.value)
                assertEquals("copy", copy()?.readText())
            }
            assertEquals("after the kill nothing was sent", 1, syncthing.changes.size)
            assertEquals(
                List(2) { LogNotice.Reason.FILE_CHANGED },
                DiagnosticLog.events().mapNotNull { it.notice }.filter { it.kind == LogNotice.Kind.CHANGE_DROPPED }.map { it.reason },
            )
        }
    }

    private fun queue(vararg entries: String) =
        File(tmp.root, "changes.json").writeText("""{"version":1,"changes":[${entries.joinToString()}]}""")

    @Test
    fun afterTheSelectionIsLostTheCopiesOnThePhoneStaySelected() = runBlocking {
        withTimeout(60_000) {
            assertEquals(TransferResult.Finished(2), engine().transfers.run(TransferRequest(SyncKind.SYNC)))
            File(tmp.root, "selection.json").writeText("{not json")
            val engine = engine(selected = emptyList())
            // The index lists both files: they are kept, current, and nothing is left to download.
            engine.setAppVisible(true)
            engine.status.first { it.listSource == ListSource.LIVE }
            val files = engine.fileList(FOLDER, "").first { it.entries.size == 2 }
            assertEquals(listOf(true, true), files.entries.map { it.keep })
            assertTrue(engine.selectionLost.value)
            assertTrue(engine.confirmSelection())
            assertFalse(engine.selectionLost.value)
        }
    }

    @Test
    fun filesThatGoBecauseAComputerDeletedThemLeaveOneLineInTheLog() = runBlocking {
        withTimeout(60_000) {
            DiagnosticLog.open(tmp.newFolder("log"))
            val engine = engine()
            assertEquals(TransferResult.Finished(2), engine.transfers.run(TransferRequest(SyncKind.SYNC)))
            suspend fun removed() = DiagnosticLog.events().map { it.message }.filter { "removed from this phone" in it }
            assertEquals(emptyList<String>(), removed())
            syncthing.deleted = setOf(A, B)
            repeat(2) { engine.transfers.run(TransferRequest(SyncKind.UPDATE)) }
            assertFalse(File(tmp.root, "library").walk().any { it.isFile })
            assertEquals(listOf("Deleted or renamed on a computer, so removed from this phone: 2 files"), removed())
        }
    }

    @Test
    fun anIgnoredFolderIsListedAndOfferedAgainInANewSession() = runBlocking {
        withTimeout(60_000) {
            val engine = engine()
            assertFalse("needs Syncthing", engine.stopIgnoringFolder(PEER, "photos"))
            engine.setAppVisible(true)
            engine.status.first { it.listSource == ListSource.LIVE }
            engine.ignoreFolder(FolderOffer("photos", "Photos", PEER))
            engine.ignoreFolder(FolderOffer("music", "Music", PEER))
            suspend fun ignored(vararg labels: String) =
                engine.status.first { s -> s.devices.single().ignoredFolders.map { it.label }.toSet() == labels.toSet() }
            ignored("Photos", "Music")

            // The computer names its folders at each connection: a new session brings the offer back.
            val sessions = syncthing.connections.value
            assertTrue(engine.stopIgnoringFolder(PEER, "photos"))
            ignored("Music")
            assertEquals(listOf("music"), syncthing.ignored.map { it.jsonObject.getValue("id").jsonPrimitive.content })
            syncthing.connections.first { it > sessions }
            engine.status.first { it.listSource == ListSource.LIVE }
            ignored("Music")
            Unit
        }
    }

    @Test
    fun syncthingDoesNotRunForAVideoAndComesBackWithTheAppsOtherScreens() = runBlocking {
        withTimeout(60_000) {
            val holds = UserHoldInMemory()
            val engine = engine(holds = holds)
            engine.setAppVisible(true)
            engine.status.first { it.listSource == ListSource.LIVE }
            val stop = UserHold(SyncKind.UPDATE, paused = false)
            holds.save(stop)

            engine.setPlayerOnly(true)
            withTimeout(10_000) { engine.noSession.first { it } }
            assertFalse(syncthing.isRunning())
            // Home and back into the video.
            engine.setAppVisible(false)
            engine.setAppVisible(true)
            assertEquals("opening the app lifts a Stop", null, holds.current)
            assertTrue(engine.noSession.value)

            holds.save(stop)
            engine.setPlayerOnly(false)
            engine.status.first { it.listSource == ListSource.LIVE }
            assertEquals("the app was open all the time", stop, holds.current)
        }
    }

    @Test
    fun openingAVideoDoesNotCutOffADownload() = runBlocking {
        withTimeout(60_000) {
            val opened = CountDownLatch(1).also { syncthing.download = it }
            val engine = engine(selected = listOf(A))
            engine.setAppVisible(true)
            engine.status.first { it.listSource == ListSource.LIVE }
            val run = async { engine.transfers.run(TransferRequest(SyncKind.SYNC)) }
            while (!syncthing.downloading) delay(20)
            val stops = syncthing.stops.get()
            engine.setPlayerOnly(true)
            opened.countDown()
            assertEquals(TransferResult.Finished(1), run.await())
            assertEquals("one session carried the whole download", listOf(1), syncthing.downloads.distinct())
            withTimeout(10_000) { engine.noSession.first { it } }
            assertEquals(stops + 1, syncthing.stops.get())
        }
    }

    @Test
    fun aChoiceMadeJustBeforeAVideoOpensIsCarriedByAnAutomaticRun() = runBlocking {
        withTimeout(60_000) {
            val engine = engine(selected = emptyList())
            engine.setAppVisible(true)
            engine.status.first { it.listSource == ListSource.LIVE }
            // Refreshes run one at a time: after a failed one, none that began earlier can still offer the choice.
            syncthing.failConfig = true
            engine.ignoreFolder(FolderOffer("photos", "Photos", PEER))
            while (syncthing.failedConfigs.get() == 0) delay(20)

            assertTrue(engine.setKeep(FileRef(FOLDER, B), true))
            assertEquals("no refresh offered it", 0, host.updates)
            engine.setPlayerOnly(true)
            engine.noSession.first { it }
            assertEquals(1, host.updates)
        }
    }

    /** Otherwise a full phone would start Syncthing again and again. */
    @Test
    fun anAutomaticRunThatFindsNoSpaceStartsNoOther() = runBlocking {
        withTimeout(60_000) {
            syncthing.fileSize = 1L shl 60
            val engine = engine()
            assertEquals(TransferResult.Failed(SyncFailure.OUT_OF_SPACE), engine.transfers.run(TransferRequest(SyncKind.UPDATE)))
            engine.noSession.first { it }
            assertEquals(0, host.updates)
        }
    }

    @Test
    fun aRunThatFailsAfterTheScreensLeftStartsNoOther() = runBlocking {
        withTimeout(60_000) {
            val fails = CountDownLatch(1).also { syncthing.failDownload = it }
            val engine = engine()
            engine.setAppVisible(true)
            engine.status.first { it.listSource == ListSource.LIVE }
            val run = async { engine.transfers.run(TransferRequest(SyncKind.UPDATE)) }
            // The run holds the session.
            while (!syncthing.downloading) delay(20)
            engine.setAppVisible(false)
            val updates = host.updates
            fails.countDown()
            assertEquals(TransferResult.Failed(SyncFailure.OTHER), run.await())
            engine.noSession.first { it }
            assertEquals(updates, host.updates)
        }
    }

    @Test
    fun aComputerKeepsTheUsersNameAndAnEmptyOneReturnsItsOwn() = runBlocking {
        withTimeout(60_000) {
            val engine = engine()
            engine.setAppVisible(true)
            engine.status.first { it.listSource == ListSource.LIVE }
            suspend fun shown(name: String) = engine.status.first { it.devices.singleOrNull()?.name == name }
            shown("Home PC")
            assertTrue(engine.renameDevice(PEER, "  Attic\u202E server "))
            shown("Attic server")
            assertEquals("Attic server", syncthing.peerName)

            // Known without Syncthing, in the next session and in the document of a backup.
            engine.setAppVisible(false)
            assertEquals("Attic server", engine.status.first { it.listSource == ListSource.STARTING }.devices.single().name)
            assertEquals("Attic server", StatusCache(File(tmp.root, "status.json")).load()?.devices?.single()?.name)
            assertFalse("nothing to save it in", engine.renameDevice(PEER, "Other"))
            engine.setAppVisible(true)
            engine.status.first { it.listSource == ListSource.LIVE }
            shown("Attic server")

            assertTrue(engine.renameDevice(PEER, " "))
            shown("Home PC")
            assertEquals("Home PC", syncthing.peerName)
            assertFalse(engine.renameDevice("NEW-1", "Unknown computer"))
        }
    }

    private val requests = CopyOnWriteArrayList<OpenRequests>()
    private var requestsFail = false
    private val syncthing = FakeSyncthing()
    private val host = Host()
    private var decision: () -> Decision = { Decision.ANYWHERE }
    private val found = MutableStateFlow<LocalFound?>(null)

    /** Moves the engine's clock ahead of real time. */
    @Volatile private var ahead = 0L

    private fun engine(selected: List<String> = listOf(A, B), changes: PhoneChanges = changes(), holds: UserHolds = UserHoldInMemory(),
        storageLow: () -> Boolean = { false }): RestSyncEngine {
        val selection = SelectionStore(File(tmp.root, "selection.json"))
        selected.forEach { selection.set(FOLDER, it, true) }
        var clock = 1_000L
        return RestSyncEngine(
            scope, syncthing, File(tmp.root, "home"), File(tmp.root, "folders"), selection,
            StatusCache(File(tmp.root, "status.json")),
            Catalogue(File(tmp.root, "catalogue.json"), File(tmp.root, "library")), MutableStateFlow(Decision.ANYWHERE),
            transferHost = host,
            userHolds = holds,
            deviceName = "Test phone",
            storageLow = storageLow,
            restApi = { RestApi(it, syncthing.rest) },
            wallClock = { ++clock },
            monotonicMillis = { System.nanoTime() / 1_000_000 + ahead },
            decide = { decision() },
            localFound = found,
            changes = changes,
            requestsRead = { if (requestsFail) throw IOException("not shown") else requests += it },
        )
    }

    private fun changes() = PhoneChanges(File(tmp.root, "changes.json"), File(tmp.root, "outbox"))

    /** The saved times of the last sync and of the folder's. */
    private fun syncTimes(): Pair<Long?, Long?> =
        checkNotNull(StatusCache(File(tmp.root, "status.json")).load()).let { it.lastSyncMillis to it.folders.single().syncedAtMillis }

    /** An automatic run whose connect window ends in each of its [passes] once the computer is connected. */
    private suspend fun RestSyncEngine.updatePastItsWindow(passes: Int = 1, noList: () -> Unit = {}): TransferResult = coroutineScope {
        val before = syncthing.connections.value
        val run = async { transfers.run(TransferRequest(SyncKind.UPDATE), noList = noList) }
        for (pass in 1..passes) {
            syncthing.connections.first { it >= before + pass }
            ahead += Transfers.CONNECT_WINDOW_MILLIS
        }
        run.await()
    }

    private suspend fun runsWithoutAList() {
        val engine = engine()
        val sync = TransferRequest(SyncKind.SYNC)
        // The computer holds dead connections of the phone: it accepts a new one and sends no list.
        syncthing.sendsList = false
        var withoutList = 0
        assertEquals(TransferResult.Finished(2), engine.updatePastItsWindow { withoutList++ })
        assertEquals(1, withoutList)
        assertEquals(null to null, syncTimes())
        assertEquals(TransferResult.Finished(0), engine.transfers.run(sync))
        assertEquals(null to null, syncTimes())

        // A local pass without the list does not stand in for the internet pass.
        val metered = decide(SyncLevels(), NetworkState(metered = true, roaming = false, key = "mobile data"), local = true)
        decision = { metered }
        syncthing.starts.clear()
        assertEquals(TransferResult.Finished(0), engine.updatePastItsWindow(passes = 2))
        assertEquals(listOf(localOnlyOptions(""), ""), syncthing.starts)
        assertEquals(null to null, syncTimes())
        decision = { Decision.ANYWHERE }

        syncthing.sendsList = true
        assertEquals(TransferResult.Finished(0), engine.transfers.run(sync))
        assertEquals(TransferResult.Finished(0), engine.updatePastItsWindow { withoutList++ })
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
        assertEquals(TransferResult.Failed(SyncFailure.LIST_UNREAD), unread)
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
        val before = syncthing.connections.value
        engine.setAppVisible(true)
        syncthing.connections.first { it > before }
        val metered = decide(SyncLevels(), NetworkState(metered = true, roaming = false, key = "mobile data"), local = true)
        decision = { metered }
        assertEquals(TransferResult.Finished(0), engine.transfers.run(TransferRequest(SyncKind.UPDATE)))
        assertEquals(listOf("", localOnlyOptions("")), syncthing.starts.take(2))
    }

    internal class Host : TransferHost {
        @Volatile var updates = 0
        override fun schedule(request: TransferRequest, estimatedBytes: Long, attempt: String?) = true
        override fun enqueueUpdate() { updates++ }
        override fun resumeUpdate() = true
    }

    internal class FakeSyncthing : SyncthingProcess {
        /** Starts, stops and installs in order, with the device ID each one used. */
        val journal = CopyOnWriteArrayList<String>()
        @Volatile var deviceId = "PHONE"
        @Volatile var installFails = false
        val failedInstalls = AtomicInteger()
        /** Set: downloads stay running until it opens. */
        @Volatile var download: CountDownLatch? = null
        /** Set: no download starts; the first waits until it opens. */
        @Volatile var failDownload: CountDownLatch? = null

        override fun identityId(identity: DeviceIdentity) = identity.cert.takeIf { identity.key == "key of $it" }

        override fun installIdentity(home: File, identity: DeviceIdentity): String {
            check(!running) { "Syncthing runs" }
            if (installFails) {
                failedInstalls.incrementAndGet()
                throw IOException("no space")
            }
            deviceId = identity.cert
            journal += "install $deviceId"
            return deviceId
        }

        @Volatile var readable = true
        /** Events about the folder to report, each with the number of events lost before it. */
        val events = LinkedBlockingQueue<Pair<String, Int>>()
        /** The files of the index; others are absent from it, except [deleted] ones. Null: [A] and [B]. */
        @Volatile var files: List<String>? = null
        /** Runs in each read of the index, with the revision the engine knows. */
        @Volatile var onRead: (String?) -> Unit = {}
        /** Runs when a download is asked for. */
        @Volatile var onDownload: () -> Unit = {}
        /** Reads that returned a list, not those that found it unchanged. */
        val lists = AtomicInteger()
        /** Files a computer has deleted. */
        @Volatile var deleted = emptySet<String>()
        /** Files whose index entry says nothing about a file. */
        @Volatile var unknown = emptySet<String>()
        @Volatile var sendsList = true
        /** The computer has not accepted the phone: it closes each connection at once. */
        @Volatile var refuses = false
        /** What the computer does with the folder, as Syncthing says it. */
        @Volatile var remoteState = "valid"
        /** How often it was asked, and how many of the next questions fail. */
        val asked = AtomicInteger()
        @Volatile var failCompletions = 0
        private val configurations = AtomicInteger()

        /** The computer sends a new cluster configuration, as after a change of a folder. */
        fun newConfiguration() {
            configurations.incrementAndGet()
        }
        /** Whether the connection is in Syncthing's answer; events report it in any case. */
        @Volatile var answersConnected = true
        /** Runs once, before the next answer about connections is sent. */
        @Volatile var beforeAnswer: (() -> Unit)? = null
        val starts = CopyOnWriteArrayList<String>()
        /** Sessions whose first events the engine handled: the connection, and the list if one came. */
        val connections = MutableStateFlow(0)
        @Volatile private var connected = CountDownLatch(1)
        @Volatile private var running = false
        @Volatile private var batch = emptyList<String>()
        /** A download has begun, so its transfer holds the session. */
        val downloading get() = batch.isNotEmpty()

        /** The configured folders, which a write changes, and the offers of the computer. */
        val folders = ConcurrentHashMap(mapOf(
            FOLDER to Json.parseToJsonElement("""{"id":"$FOLDER","path":"/elsewhere","devices":[{"deviceID":"$PEER"}]}""").jsonObject,
        ))
        @Volatile var offers = "{}"
        @Volatile var pendingDevices = "{}"
        /** The folders of the computer that the user ignores, as in the config. */
        @Volatile var ignored = JsonArray(emptyList())
        /** The computer's name in the config, and the one it gives itself. */
        @Volatile var peerName = "Home PC"

        /** Set: a stop does not end until it opens. */
        @Volatile var stopping: CountDownLatch? = null
        val stops = AtomicInteger()
        /** The next write of ignores fails. */
        @Volatile var failIgnores = false
        /** The next write of a folder is applied and fails. */
        @Volatile var failFolderWrite = false
        /** Every read of the config fails. */
        @Volatile var failConfig = false
        val failedConfigs = AtomicInteger()
        /** The size of each file of the computer. */
        @Volatile var fileSize = 4L
        /** Reads of the config fail while this folder is in it and runs. */
        @Volatile var failConfigWith: String? = null
        /** The passwords in the config when each session started, and the session of each download. */
        val passwords = CopyOnWriteArrayList<Set<String>>()
        val downloads = CopyOnWriteArrayList<Int>()

        private fun configuredPasswords() = folders.values.flatMap { it.getValue("devices").jsonArray }
            .mapNotNull { it.jsonObject["encryptionPassword"]?.jsonPrimitive?.content }.toSet()

        private fun folder(request: Request): JsonObject {
            val id = request.url.pathSegments.last()
            if (request.method == "DELETE") return folders.remove(id) ?: JsonObject(emptyMap())
            val written = request.body?.let { body -> Json.parseToJsonElement(Buffer().also(body::writeTo).readUtf8()).jsonObject }
            if (written != null) folders[id] = JsonObject(folders[id].orEmpty() + written)
            return folders.getValue(id)
        }

        private fun identity(name: String) = FileIdentity(name, fileSize, "2026-01-01T00:00:00Z", "v1", "hash-$name")

        val rest: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            // The first refresh waits for the events, so no run plans or ends before them.
            if (url.encodedPath == "/rest/config") check(connected.await(30, TimeUnit.SECONDS)) { "no events were handled" }
            val body = when (url.encodedPath) {
                "/rest/config" -> """{"devices":[{"deviceID":"$PEER","name":"$peerName","ignoredFolders":$ignored}],"folders":${folders.values}}"""
                "/rest/cluster/pending/folders" -> offers
                "/rest/cluster/pending/devices" -> pendingDevices
                "/rest/config/devices/$PEER" -> """{"ignoredFolders":$ignored}""".also {
                    if (chain.request().method == "PATCH") {
                        val patch = Json.parseToJsonElement(Buffer().also(checkNotNull(chain.request().body)::writeTo).readUtf8())
                        patch.jsonObject["name"]?.let { peerName = it.jsonPrimitive.content }
                        patch.jsonObject["ignoredFolders"]?.let { ignored = it.jsonArray }
                    }
                }
                "/rest/db/completion" -> """{"completion":100,"remoteState":"$remoteState"}"""
                "/rest/system/connections" -> """{"connections":{"$PEER":{"connected":$answersConnected,"isLocal":true}}}""".also {
                    beforeAnswer?.let { run ->
                        beforeAnswer = null
                        run()
                    }
                }
                "/rest/events" -> if (url.queryParameter("since") == "0") {
                    val list = """,{"id":2,"type":"ClusterConfigReceived","data":{"device":"$PEER"}}"""
                    val close = """,{"id":2,"type":"DeviceDisconnected","data":{"id":"$PEER","error":"EOF"}}"""
                    // A computer tells its name only to devices it knows.
                    val name = if (refuses) "" else ""","deviceName":"Home PC""""
                    val next = if (refuses) close else if (sendsList) list else ""
                    """[{"id":1,"type":"DeviceConnected","data":{"id":"$PEER"$name}}$next]"""
                } else {
                    // The engine asks for more once it handled the first ones.
                    if (connected.count > 0) {
                        connected.countDown()
                        connections.value++
                    }
                    val since = url.queryParameter("since")!!.toLong()
                    val event = events.poll(100, TimeUnit.MILLISECONDS)
                    if (event != null) {
                        val (type, lost) = event
                        """[{"id":${since + 1 + lost},"type":"$type","data":${if (type == "Failure") "\"different encryption passwords used\"" else """{"folder":"$FOLDER"}"""}}]"""
                    } else if (configurations.getAndUpdate { maxOf(it - 1, 0) } > 0) {
                        """[{"id":${since + 1},"type":"ClusterConfigReceived","data":{"device":"$PEER"}}]"""
                    } else {
                        "[]"
                    }
                }
                else -> if (url.encodedPath.startsWith("/rest/config/folders/")) folder(chain.request()).toString() else "{}"
            }
            val ignores = failIgnores && url.encodedPath == "/rest/db/ignores"
            if (ignores) failIgnores = false
            val write = failFolderWrite && chain.request().method == "PATCH"
            if (write) failFolderWrite = false
            val config = url.encodedPath == "/rest/config" && failConfigWith?.let { folders[it]?.get("paused").toString() } == "false"
            val anyConfig = url.encodedPath == "/rest/config" && failConfig
            if (anyConfig) failedConfigs.incrementAndGet()
            val completion = url.encodedPath == "/rest/db/completion" && asked.incrementAndGet() <= failCompletions
            val fails = ignores || write || config || anyConfig || completion
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (fails) 500 else 200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()

        @Volatile var startFails = false

        override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession {
            if (startFails) throw IOException("cannot start")
            running = true
            connected = CountDownLatch(1)
            starts += networkJson
            passwords += configuredPasswords()
            journal += "start $deviceId"
            return SyncthingSession("127.0.0.1:1", "key", deviceId)
        }

        @Volatile var heard = emptyMap<String, List<String>>()
        val probes = CopyOnWriteArrayList<List<String>>()
        override fun probeLocal(deviceIds: List<String>, timeoutMillis: Long): Map<String, List<String>> {
            check(!running) { "the probe needs Syncthing stopped" }
            probes += deviceIds
            return heard.filterKeys { it in deviceIds }
        }

        override fun stop() {
            stops.incrementAndGet()
            stopping?.await(30, TimeUnit.SECONDS)
            running = false
            journal += "stop $deviceId"
        }
        val broughtBack = AtomicInteger()
        /** Runs when the files of a deletion are to come back. */
        @Volatile var onRestore: () -> Unit = {}
        override fun restoreMoved(home: File) {
            check(!running) { "Syncthing is running" }
            broughtBack.incrementAndGet()
            onRestore()
        }
        override fun isRunning() = running
        override fun failure() = ""
        override fun validateNetwork(networkJson: String): String? = null
        override fun readIndex(folderId: String, known: String?): RemoteIndex? {
            if (!readable) throw IOException("index not readable")
            onRead(known)
            return remoteIndex((files ?: listOf(A, B) - deleted).map { RemoteEntry(it, false, fileSize, 0) }, known)?.also { lists.incrementAndGet() }
        }

        override fun globalFiles(folderId: String, names: List<String>) =
            names.map {
                when {
                    it in deleted -> IndexedFile(it, IndexState.DELETED)
                    it in unknown -> IndexedFile(it, IndexState.OTHER)
                    files?.contains(it) == false -> IndexedFile(it, IndexState.ABSENT)
                    else -> IndexedFile(it, IndexState.FILE, identity(it))
                }
            }

        /** What a change does with its files and how it ends: with a failure unless set. */
        @Volatile var onChange: (List<File>) -> ChangeProgress = { ChangeProgress("failed") }
        @Volatile private var changeEnd = ChangeProgress("failed")
        /** The changes from the phone that were started; none ends with a result of a computer. */
        val changes = CopyOnWriteArrayList<PhoneChange>()
        override fun startChange(folderId: String, change: PhoneChange, sources: List<File>): String {
            changes += change
            changeEnd = onChange(sources)
            return "change"
        }
        override fun changeProgress(id: String) = changeEnd

        override fun startDownload(folderId: String, names: List<String>, target: File): String {
            batch = names
            onDownload()
            downloads += starts.size
            failDownload?.let {
                it.await(30, TimeUnit.SECONDS)
                throw IOException("cannot download")
            }
            names.forEach { name -> File(target, name).apply { parentFile?.mkdirs() }.writeText("copy") }
            return "batch"
        }

        override fun downloadProgress(id: String) = TransferProgress(if (download.let { it == null || it.count == 0L }) "completed" else "running", files = batch.map { name ->
            with(identity(name)) { TransferFileProgress(name, size, size, true, blocksHash, modTime, version) }
        })

        override fun cancelDownload(id: String) = Unit
        override fun stagedBytes(target: File) = 0L
        override fun stagedFiles(target: File): List<StagedFile> = emptyList()
        override fun discardStaged(target: File, folderId: String, names: List<String>, orphans: Boolean) = emptyList<String>()
    }

    internal companion object {
        const val FOLDER = "films"
        const val A = "a.mkv"
        const val B = "b.mkv"
        const val PEER = "L3WA3RA-ZVKBTPX-P3SL4BG-7WU4PDT-A4WHDEF-3VP7HLR-OCEJPG5-4D5FBAC"
    }
}
