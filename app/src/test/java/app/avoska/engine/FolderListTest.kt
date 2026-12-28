package app.avoska.engine

import app.avoska.engine.EngineRunTest.Companion.A
import app.avoska.engine.EngineRunTest.Companion.B
import app.avoska.engine.EngineRunTest.Companion.FOLDER
import app.avoska.Preferences
import app.avoska.ui.files.SyncBar
import app.avoska.ui.files.SyncReason
import app.avoska.ui.files.syncBar
import app.avoska.ui.files.syncReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** When the engine reads a folder's list, and that a list it could not read changes and removes nothing. */
class FolderListTest {
    @get:Rule val tmp = TemporaryFolder()
    /** What a kill leaves on the storage. */
    @get:Rule val killed = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val syncthing = EngineRunTest.FakeSyncthing()

    /** Moves the engine's clock ahead of real time. */
    @Volatile private var ahead = 0L

    /** Times the folder was brought up to date, with or without a read. */
    private val passes = MutableStateFlow(0)

    private val selectionFile by lazy {
        File(tmp.root, "selection.json").also { file -> SelectionStore(file).apply { listOf(A, B).forEach { set(FOLDER, it, true) } } }
    }

    @After
    fun tearDown() = scope.cancel()

    private fun engine(
        root: File = tmp.root,
        syncthing: EngineRunTest.FakeSyncthing = this.syncthing,
        write: (File, JsonObject) -> Unit = ::writeAtomicJson,
        beforeRead: () -> Unit = {},
    ) = RestSyncEngine(
        scope, syncthing, File(root, "home"), File(root, "folders"),
        SelectionStore(if (root == tmp.root) selectionFile else File(root, "selection.json")),
        StatusCache(File(root, "status.json")),
        Catalogue(File(root, "catalogue.json"), File(root, "library"), beforeRead = beforeRead, write = write), MutableStateFlow(Decision.ANYWHERE),
        transferHost = EngineRunTest.Host(),
        deviceName = "Test phone",
        restApi = { RestApi(it, syncthing.rest) },
        monotonicMillis = { System.nanoTime() / 1_000_000 + ahead },
        trace = object : EngineTrace {
            override fun folderReadEnded() { passes.value++ }
        },
    )

    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(60_000) { block() } }

    private suspend fun RestSyncEngine.open() {
        setAppVisible(true)
        status.first { it.listSource == ListSource.LIVE }
    }

    private suspend fun RestSyncEngine.close() {
        setAppVisible(false)
        noSession.first { it }
    }

    private suspend fun RestSyncEngine.shows(vararg names: String) =
        fileList(FOLDER, "").first { list -> list.entries.map { it.ref.path }.toSet() == names.toSet() }

    private suspend fun sync(engine: RestSyncEngine, files: Int) =
        assertEquals(TransferResult.Finished(files), engine.transfers.run(TransferRequest(SyncKind.SYNC)))

    private fun copies() = File(tmp.root, "library").walk().filter { it.isFile }.map { it.name }.toSet()

    private suspend fun nextPass(change: () -> Unit) {
        val before = passes.value
        change()
        passes.first { it > before }
    }

    @Test
    fun aListIsReadOnlyWhenTheIndexChanged() = test {
        val engine = engine()
        engine.open()
        assertEquals(1, syncthing.lists.get())
        nextPass { assertTrue(engine.setKeep(FileRef(FOLDER, A), false)) }
        assertFalse(engine.shows(A, B).entries.single { it.ref.path == A }.keep)
        nextPass { assertTrue(engine.setKeep(FileRef(FOLDER, A), true)) }
        // An event that changed nothing for the phone: the index is compared, not read.
        nextPass { syncthing.events += "FolderSummary" to 0 }
        sync(engine, 2)
        assertEquals(1, syncthing.lists.get())

        syncthing.files = listOf(A, B, "new.txt")
        syncthing.events += "RemoteIndexUpdated" to 0
        engine.shows(A, B, "new.txt")
        assertEquals(2, syncthing.lists.get())
        // The end of the session needs no list, and the next session reads the whole one.
        syncthing.files = listOf(A, B)
        engine.close()
        assertEquals(2, syncthing.lists.get())
        val known = CopyOnWriteArrayList<String?>()
        syncthing.onRead = { known += it }
        engine.open()
        engine.shows(A, B)
        assertEquals(null, known.first())
    }

    @Test
    fun aChangeWhoseEventWasLostIsFoundWithTheNextEvent() = test {
        val engine = engine()
        engine.open()
        engine.shows(A, B)
        syncthing.files = listOf(A, B, "new.txt")
        // It says nothing about the folder, but its number tells that others are missing.
        syncthing.events += "DeviceResumed" to 3
        engine.shows(A, B, "new.txt")
        syncthing.files = listOf(A)
        // So does any change of the configuration.
        syncthing.events += "ConfigSaved" to 0
        engine.shows(A)
    }

    @Test
    fun anUnreadableListChangesNothingAndIsReadWholeLater() = test {
        val engine = engine()
        sync(engine, 2)
        engine.open()
        engine.shows(A, B)
        for (failure in listOf(IOException("a page of the file list is cut off"), OutOfMemoryError("test"))) {
            val known = CopyOnWriteArrayList<String?>()
            syncthing.files = listOf("new.txt")
            syncthing.onRead = {
                known += it
                throw failure
            }
            nextPass { syncthing.events += "RemoteIndexUpdated" to 0 }
            passes.value.let { seen -> if (failure is IOException) passes.first { it > seen } }
            assertEquals(setOf(A, B), engine.fileList(FOLDER, "").first().onDevice.map { it.ref.path }.toSet())
            engine.shows(A, B)
            assertEquals(setOf(A, B), copies())
            // After running out of memory the next read waits.
            if (failure is OutOfMemoryError) assertEquals(1, known.size) else assertEquals(null, known[1])
            syncthing.onRead = {}
            ahead += 30_000
            engine.shows(A, B, "new.txt")
            syncthing.files = listOf(A, B)
            syncthing.events += "RemoteIndexUpdated" to 0
            engine.shows(A, B)
        }
        assertEquals(setOf(A, B), copies())
    }

    /** During an exchange events come all the time: the next read waits nine times as long as the last one took. */
    @Test
    fun anEventAfterASlowReadWaitsForABoundedTime() = test {
        val engine = engine()
        engine.open()
        syncthing.onRead = { ahead += 5_000 }
        syncthing.files = listOf(A, "1.txt")
        syncthing.events += "RemoteIndexUpdated" to 0
        engine.shows(A, "1.txt")
        val reads = syncthing.lists.get()
        syncthing.onRead = { ahead += 100 }
        syncthing.files = listOf(A, "2.txt")
        syncthing.events += "RemoteIndexUpdated" to 0
        // A choice of the user does not wait for the list, nor read it.
        nextPass { assertTrue(engine.setKeep(FileRef(FOLDER, "1.txt"), true)) }
        assertTrue(engine.shows(A, "1.txt").entries.single { it.ref.path == "1.txt" }.keep)
        assertEquals(reads, syncthing.lists.get())
        ahead += 45_000
        syncthing.events += "FolderSummary" to 0
        engine.shows(A, "2.txt")

        // Without another event it is read when the wait ends.
        syncthing.files = listOf(A, "3.txt")
        syncthing.events += "RemoteIndexUpdated" to 0
        engine.shows(A, "3.txt")

        // A run never works with a list that waits.
        syncthing.onRead = { ahead += 5_000 }
        syncthing.files = listOf(A, "4.txt")
        syncthing.events += "RemoteIndexUpdated" to 0
        engine.shows(A, "4.txt")
        syncthing.files = listOf(A, B)
        sync(engine, 2)
    }

    /** The computer went away with half of its index sent: a copy whose name is not in it stays. */
    @Test
    fun aCopyThatHalfAnIndexLacksStays() = test {
        val engine = engine()
        sync(engine, 2)
        syncthing.files = listOf("half.txt")
        engine.open()
        engine.shows(A, B, "half.txt")
        syncthing.events += "DeviceDisconnected" to 0
        syncthing.events += "RemoteIndexUpdated" to 0
        engine.close()
        assertEquals(setOf(A, B), copies())
        assertEquals(setOf(A, B), engine.fileList(FOLDER, "").first().onDevice.map { it.ref.path }.toSet())
    }

    @Test
    fun theEndOfASessionReadsTheListBeforeItRemovesACopy() = test {
        val engine = engine()
        sync(engine, 2)
        engine.open()
        engine.shows(A, B)
        syncthing.files = listOf(B, "new.txt")
        syncthing.deleted = setOf(A)
        // No event about it came. The read of the end fails: nothing is removed.
        syncthing.onRead = { throw IOException("syncthing is not running") }
        engine.close()
        assertEquals(setOf(A, B), copies())

        syncthing.onRead = {}
        engine.open()
        engine.shows(B, "new.txt")
        // Hidden at once, removed at the end.
        assertEquals(setOf(A, B), copies())
        val lists = syncthing.lists.get()
        syncthing.files = listOf(B, "new.txt", "newer.txt")
        engine.close()
        assertEquals(lists + 1, syncthing.lists.get())
        assertEquals(setOf(B), copies())
        engine.shows(B, "new.txt", "newer.txt")
    }

    /** A kill lost the rows of finished files: the next run finds them and their records come back; the bridge fetches nothing for them. */
    @Test
    fun filesWithoutARowAreRecordedAgainAndNotRemoved() = test {
        val first = engine()
        sync(first, 2)
        val catalogue = File(tmp.root, "catalogue.json")
        assertTrue(catalogue.delete())
        val engine = engine()
        val asked = CopyOnWriteArrayList<Set<String>>()
        syncthing.onDownload = { asked += copies() }
        engine.open()
        assertTrue(engine.shows(A, B).onDevice.isEmpty())
        sync(engine, 2)
        // Both files were still there when the bridge was asked for them.
        assertEquals(listOf(setOf(A, B)), asked)
        assertEquals(setOf(A, B), engine.shows(A, B).onDevice.map { it.ref.path }.toSet())
        assertEquals(setOf(A, B), Catalogue(catalogue, File(tmp.root, "library")).entries(FOLDER).keys)
    }

    /** While the copies are read, which another thread does, the status does not say that there are none. */
    @Test
    fun theStatusSaysWhenTheLibraryIsNotReadYet() = test {
        val first = engine()
        sync(first, 2)
        val held = CountDownLatch(1)
        val caller = Thread.currentThread()
        val engine = engine(beforeRead = {
            check(Thread.currentThread() !== caller) { "the creator of the engine reads the catalogue" }
            held.await(30, TimeUnit.SECONDS)
        })
        engine.setAppVisible(true)
        repeat(2) {
            val status = engine.status.value
            assertFalse(status.libraryRead)
            assertTrue(status.hasSelectionOrCopies)
            assertTrue(status.folders.single().inUse)
            assertEquals(0, status.onDeviceBytes)
            assertFalse(syncBar(status).let { it is SyncBar.Idle && it.showSelectionHint })
            delay(300)
        }
        assertEquals(1, syncthing.starts.size)
        held.countDown()
        val status = engine.status.first { it.libraryRead }
        assertEquals(8, status.onDeviceBytes)
        assertTrue(status.hasSelectionOrCopies)
    }

    /** The [name] of the folder in the library or in Syncthing's folder under [root]. */
    private fun place(root: File, top: String, name: String) = File(root, "$top/${folderDirName(FOLDER)}/$name")

    private fun File.moveTo(to: File) {
        checkNotNull(to.parentFile).mkdirs()
        check(renameTo(to)) { "$this did not move" }
    }

    /**
     * Bringing back the file of a deletion can read all of it: the app opens meanwhile, says no wrong
     * reason, and reads its rows only after.
     */
    @Test
    fun theAppOpensWhileTheFileOfADeletionIsBroughtBack() = test {
        val first = engine()
        sync(first, 2)
        first.noSession.first { it }
        place(tmp.root, "library", A).moveTo(place(tmp.root, "folders", A))
        File(tmp.root, "home").mkdirs()
        File(tmp.root, "home/phone-change.json").writeText("{}")
        File(tmp.root, "changes.json").writeText(
            """{"version":1,"changes":[{"id":"1","folder":"$FOLDER","kind":"delete","from":"$A","size":4,"state":"queued","attempted":true}]}""")
        val begun = CountDownLatch(1)
        val held = CountDownLatch(1)
        syncthing.onRestore = {
            begun.countDown()
            check(held.await(30, TimeUnit.SECONDS)) { "the engine waits for it" }
            place(tmp.root, "folders", A).moveTo(place(tmp.root, "library", A))
        }
        val engine = engine(beforeRead = { bringMovedFilesBack(syncthing, File(tmp.root, "home")) })
        engine.setAppVisible(true)
        assertTrue(begun.await(30, TimeUnit.SECONDS))
        // The rule for low storage needs neither the rows nor the selection.
        assertTrue(engine.deletionWaitsNow() && engine.deletionWaits.first())
        repeat(2) {
            val status = engine.status.value
            assertFalse(status.libraryRead)
            assertEquals(listOf(SyncReason.Connecting, SyncReason.Connecting), listOf(null, FOLDER).map { syncReason(status, Preferences(), it) })
            delay(300)
        }
        assertEquals(1, syncthing.starts.size)
        held.countDown()
        engine.status.first { it.libraryRead }
        assertEquals(setOf(A, B), engine.shows(A, B).onDevice.map { it.ref.path }.toSet())
        assertEquals(setOf(A, B), Catalogue(File(tmp.root, "catalogue.json"), File(tmp.root, "library")).entries(FOLDER).keys)
    }

    /** A deletion moves a file only once its row is on the storage, also when the write after the download failed. */
    @Test
    fun aFileDeletedRightAfterItsDownloadComesBackWithItsRowAfterAKill() = test {
        var full = true
        val engine = engine(write = { file, json -> if (full) throw IOException("no space") else writeAtomicJson(file, json) })
        engine.open()
        // The file for the rows of finished downloads cannot be written either.
        val added = File(tmp.root, "catalogue-added.jsonl")
        assertTrue(added.mkdir())
        assertEquals(TransferResult.Failed(SyncFailure.OTHER), engine.transfers.run(TransferRequest(SyncKind.SYNC)))
        assertEquals(setOf(A, B), copies())
        full = false
        assertTrue(added.delete())
        assertFalse(File(tmp.root, "catalogue.json").exists())
        engine.fileList(FOLDER, "").first { list -> list.onDevice.map { it.ref.path }.toSet() == setOf(A, B) }
        assertEquals(null, engine.deleteEverywhere(FOLDER, A))
        syncthing.onChange = { (source) ->
            source.moveTo(place(tmp.root, "folders", A))
            File(tmp.root, "home").mkdirs()
            File(tmp.root, "home/phone-change.json").writeText("{}")
            // Files that another write replaces meanwhile may be missing, as after a kill.
            tmp.root.copyRecursively(killed.root, overwrite = true) { _, _ -> OnErrorAction.SKIP }
            ChangeProgress("failed")
        }
        engine.transfers.run(TransferRequest(SyncKind.SYNC))
        assertFalse(place(killed.root, "library", A).exists())

        val next = EngineRunTest.FakeSyncthing()
        next.onRestore = { place(killed.root, "folders", A).moveTo(place(killed.root, "library", A)) }
        val after = engine(killed.root, next, beforeRead = { bringMovedFilesBack(next, File(killed.root, "home")) })
        after.status.first { it.libraryRead }
        assertEquals(setOf(A, B), after.fileList(FOLDER, "").first().onDevice.map { it.ref.path }.toSet())
        assertEquals(setOf(A, B), Catalogue(File(killed.root, "catalogue.json"), File(killed.root, "library")).entries(FOLDER).keys)
        assertEquals(A, after.phoneChanges.value.single().from)
    }

    /** A computer that connects while the first list is read counts at once, so nothing says that it was not found. */
    @Test
    fun aComputerCountsAsConnectedWhileTheFirstListIsRead() = test {
        val held = CountDownLatch(1)
        val begun = CountDownLatch(1)
        syncthing.answersConnected = false
        syncthing.onRead = {
            begun.countDown()
            check(held.await(30, TimeUnit.SECONDS)) { "the list is held" }
        }
        val engine = engine()
        engine.setAppVisible(true)
        val status = engine.status.first { s -> s.devices.any { it.connected } }
        assertTrue(begun.await(30, TimeUnit.SECONDS))
        assertEquals(ListSource.STARTING, engine.status.value.listSource)
        // Whether it shares the folder is asked a moment later, and before the list is read.
        assertTrue(listOf(null, FOLDER).map { syncReason(status, Preferences(), it) }.all { it == null || it == SyncReason.Connecting })
        engine.status.first { syncReason(it, Preferences(), FOLDER) == null }
        assertEquals(1, held.count)
        held.countDown()
        engine.status.first { it.listSource == ListSource.LIVE }
    }

    /** With no room for the catalogue the app still reads the folder, sends deletions and removes copies, which make room. */
    @Test
    fun onFullStorageTheFolderIsReadAndFilesCanStillGo() = test {
        var full = false
        val engine = engine(write = { file, json ->
            if (full) throw IOException("write failed: ENOSPC (No space left on device)") else writeAtomicJson(file, json)
        })
        engine.open()
        sync(engine, 2)
        val new = "new.txt"
        syncthing.files = listOf(A, B, new)
        nextPass { syncthing.events += "RemoteIndexUpdated" to 0 }
        full = true
        val added = File(tmp.root, "catalogue-added.jsonl")
        assertTrue(added.mkdir())
        assertTrue(engine.setKeep(FileRef(FOLDER, new), true))
        assertEquals(TransferResult.Failed(SyncFailure.OTHER), engine.transfers.run(TransferRequest(SyncKind.SYNC)))
        assertEquals(setOf(A, B, new), copies())

        // The list is read and shown.
        syncthing.files = listOf(A, B, new, "newer.txt")
        nextPass { syncthing.events += "RemoteIndexUpdated" to 0 }
        engine.fileList(FOLDER, "").first { list -> list.entries.size == 4 && list.onDevice.size == 3 }

        // The new file has no row that a kill would leave: it stays in the library. The other one goes.
        assertEquals(null, engine.deleteEverywhere(FOLDER, new))
        assertEquals(null, engine.deleteEverywhere(FOLDER, A))
        syncthing.onChange = { ChangeProgress("applied") }
        engine.transfers.run(TransferRequest(SyncKind.SYNC))
        assertEquals(listOf(A), syncthing.changes.map { it.from })
        assertEquals(setOf(B, new), copies())
        val kept = engine.phoneChanges.value.single()
        assertEquals(new to ChangeProblem.Reason.NO_SPACE, kept.from to kept.problem?.reason)
        assertFalse(kept.attempted)

        // Remove from device.
        assertTrue(engine.removeLocal(FOLDER, listOf(B)))
        while (copies() != setOf(new)) delay(20)

        // A start in this state knows the files, and the deletion goes once there is room.
        full = false
        assertTrue(added.delete())
        engine.transfers.run(TransferRequest(SyncKind.SYNC))
        assertEquals(listOf(A, new), syncthing.changes.map { it.from })
        assertTrue(engine.phoneChanges.value.isEmpty())
        assertEquals(emptySet<String>(), Catalogue(File(tmp.root, "catalogue.json"), File(tmp.root, "library")).entries(FOLDER).keys)
    }

    @Test
    fun onFullStorageAFolderCanBeRemoved() = test {
        val file = File(tmp.root, "catalogue.json")
        var full = false
        val catalogue = Catalogue(file, File(tmp.root, "library"), write = { f, json -> if (full) throw IOException("No space left on device") else writeAtomicJson(f, json) })
        fun publish(name: String) {
            place(tmp.root, "library", name).apply { checkNotNull(parentFile).mkdirs() }.writeText("copy")
            catalogue.put(FOLDER, FileIdentity(name, 4, "2026-01-01T00:00:00Z", "v1", "hash"))
        }
        publish(A)
        catalogue.flush()
        full = true
        publish(B)
        assertTrue(runCatching { catalogue.flush() }.isFailure)
        assertTrue(Removals(SelectionStore(selectionFile), catalogue, syncthing).removeFolderData(FOLDER))
        assertEquals(emptySet<String>(), copies())
    }

    /** The event about a lost connection is among those that Syncthing dropped: its next answer corrects the status. */
    @Test
    fun aComputerWhoseDisconnectionWasLostIsNotConnected() = test {
        val engine = engine()
        engine.open()
        engine.status.first { s -> s.devices.any { it.connected } }
        syncthing.answersConnected = false
        // An event that says nothing about connections comes while Syncthing answers.
        syncthing.beforeAnswer = {
            syncthing.events += "Failure" to 0
            runBlocking { withTimeout(30_000) { engine.status.first { s -> s.devices.any { it.password != null } } } }
        }
        syncthing.events += "FolderSummary" to 3
        engine.status.first { s -> s.devices.none { it.connected } }
    }
}
