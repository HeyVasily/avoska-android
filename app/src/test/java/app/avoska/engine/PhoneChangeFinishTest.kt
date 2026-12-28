package app.avoska.engine

import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.DiagnosticText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.Instant

/** Finishing confirmed changes from the phone and guarding unfinished ones, without Syncthing running. */
class PhoneChangeFinishTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val library get() = File(tmp.root, "library")
    private fun selection(failWrites: Boolean = false) = SelectionStore(File(tmp.root, "selection.json")) { file, json ->
        if (failWrites) throw IOException("no space")
        writeAtomicJson(file, json)
    }
    private fun catalogue() = Catalogue(File(tmp.root, "catalogue.json"), library)
    private fun changes() = PhoneChanges(File(tmp.root, "changes.json"), File(tmp.root, "outbox"))

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun aStartFinishesConfirmedChangesWhereverAStopInterruptedThem() {
        val selection = selection()
        val catalogue = catalogue()
        val changes = changes()
        selection.set(FOLDER, "Album", true)
        selection.set(FOLDER, "Old.mkv", true)
        val deleted = publish(catalogue, "Album/gone.jpg")
        val kept = publish(catalogue, "Album/kept.jpg")
        publish(catalogue, "Old.mkv")
        // Stopped before the outbox file moved.
        val added = confirm(changes, PhoneChange("", FOLDER, PhoneChange.Kind.NEW, to = "New/clip.mp4"))
        changes.outboxFile(added.id).apply { parentFile?.mkdirs(); writeText("clip") }
        // Stopped after the move and its row, before the entry went.
        val published = confirm(changes, PhoneChange("", FOLDER, PhoneChange.Kind.NEW, to = "Done.mp4"))
        publish(catalogue, "Done.mp4")
        confirm(changes, PhoneChange("", FOLDER, PhoneChange.Kind.RENAME, from = "Old.mkv", to = "Films/New.mkv"))
        confirm(changes, PhoneChange("", FOLDER, PhoneChange.Kind.DELETE, from = "Album/gone.jpg"))
        assertEquals(4, changes.changes.value.size)

        val restarted = changes()
        engine(selection(), catalogue(), restarted)
        awaitEmpty(restarted)

        val after = catalogue()
        assertEquals(setOf("Album/kept.jpg", "New/clip.mp4", "Done.mp4", "Films/New.mkv"), after.entries(FOLDER).keys)
        assertEquals("clip", after.localPath(FileRef(FOLDER, "New/clip.mp4"))?.readText())
        assertFalse(changes.outboxFile(added.id).exists())
        assertFalse(changes.outboxFile(published.id).exists())
        assertFalse(deleted.exists())
        assertTrue(kept.exists())
        val rules = SelectionStore(File(tmp.root, "selection.json")).snapshot(FOLDER)
        assertTrue("a delete leaves its directory's rule", SelectionStore.isKept(rules, "Album/other.jpg"))
        assertTrue(listOf("New/clip.mp4", "Done.mp4", "Films/New.mkv").all { SelectionStore.isKept(rules, it) })
        assertFalse("the old name keeps no rule", "Old.mkv" in rules)
    }

    @Test
    fun aStartFinishesARenameOrDeleteStoppedBetweenItsSteps() {
        val selection = selection()
        val catalogue = catalogue()
        val changes = changes()
        selection.set(FOLDER, "Films", true)
        for (name in listOf("Films/a.mkv", "Films/b.mkv", "Films/c.mkv", "Films/d.mkv")) publish(catalogue, name)
        // Stopped after the selection steps of a rename, before the move.
        val selected = confirm(changes, PhoneChange("", FOLDER, PhoneChange.Kind.RENAME, from = "Films/a.mkv", to = "Kept/a.mkv"))
        selection.select(FOLDER, "Kept/a.mkv", selected.result)
        selection.forget(FOLDER, "Films/a.mkv")
        // Stopped after the move of a rename, before its entry went.
        val moved = confirm(changes, PhoneChange("", FOLDER, PhoneChange.Kind.RENAME, from = "Films/b.mkv", to = "Kept/b.mkv"))
        selection.select(FOLDER, "Kept/b.mkv", moved.result)
        catalogue.moveLocal(FOLDER, "Films/b.mkv", checkNotNull(moved.result), selection)
        // Stopped after the file of a delete went, before its row.
        confirm(changes, PhoneChange("", FOLDER, PhoneChange.Kind.DELETE, from = "Films/c.mkv"))
        assertTrue(checkNotNull(catalogue.localPath(FileRef(FOLDER, "Films/c.mkv"))).delete())

        val restarted = changes()
        engine(selection(), catalogue(), restarted)
        awaitEmpty(restarted)

        val after = catalogue()
        assertEquals(setOf("Films/d.mkv", "Kept/a.mkv", "Kept/b.mkv"), after.entries(FOLDER).keys)
        assertTrue(listOf("Films/d.mkv", "Kept/a.mkv", "Kept/b.mkv").all { checkNotNull(after.localPath(FileRef(FOLDER, it))).isFile })
        assertFalse(checkNotNull(after.localPath(FileRef(FOLDER, "Films/a.mkv"))).exists())
        val rules = SelectionStore(File(tmp.root, "selection.json")).snapshot(FOLDER)
        assertTrue(listOf("Films/d.mkv", "Kept/a.mkv", "Kept/b.mkv").all { SelectionStore.isKept(rules, it) })
    }

    @Test
    fun aConfirmedFolderChangeMovesOrDeletesItsCopiesAndRulesAlsoWhenRepeated() {
        val selection = selection()
        val catalogue = catalogue()
        val changes = changes()
        // Trip is kept by its parent, with a rule inside; Old has its own rule.
        selection.set(FOLDER, "Photos", true)
        selection.set(FOLDER, "Photos/Trip/Day 2/skip.jpg", false)
        selection.set(FOLDER, "Old", true)
        for (name in listOf("Photos/Trip/a.jpg", "Photos/Trip/Day 2/b.jpg", "Old/c.jpg", "Old/d/e.jpg")) publish(catalogue, name)
        val renamed = changes.add(PhoneChange("", FOLDER, PhoneChange.Kind.RENAME, from = "Photos/Trip", to = "Trip", directory = true,
            files = listOf("a.jpg", "Day 2/b.jpg"), dirs = listOf("Day 2"))).getOrThrow()
        val results = listOf("Trip/a.jpg", "Trip/Day 2/b.jpg").map { FileIdentity(it, 4, "2026-12-16T10:00:00Z", "v-phone", "hash-$it") }
        assertTrue(changes.update(renamed.id) { it.copy(state = PhoneChange.State.CONFIRMED, results = results) })
        // Stopped after its rules moved, before the copies did.
        selection.moveTree(FOLDER, "Photos/Trip", "Trip")
        val deleted = changes.add(PhoneChange("", FOLDER, PhoneChange.Kind.DELETE, from = "Old", directory = true,
            files = listOf("c.jpg", "d/e.jpg"), dirs = listOf("d"))).getOrThrow()
        assertTrue(changes.update(deleted.id) { it.copy(state = PhoneChange.State.CONFIRMED) })

        val restarted = changes()
        engine(selection(), catalogue(), restarted)
        awaitEmpty(restarted)

        assertEquals(setOf("Trip/a.jpg", "Trip/Day 2/b.jpg"), catalogue().entries(FOLDER).keys)
        val after = catalogue()
        assertTrue(listOf("Trip/a.jpg", "Trip/Day 2/b.jpg").all { checkNotNull(after.localPath(FileRef(FOLDER, it))).isFile })
        assertFalse(listOf("Photos/Trip/a.jpg", "Old/c.jpg", "Old/d/e.jpg").any { checkNotNull(after.localPath(FileRef(FOLDER, it))).exists() })
        val rules = SelectionStore(File(tmp.root, "selection.json")).snapshot(FOLDER)
        assertEquals(mapOf("Photos" to true, "Trip" to true, "Trip/Day 2/skip.jpg" to false), rules)
    }

    @Test
    fun aFolderRenameWhoseNewNamesAComputerTookSendsThoseFilesUnderConflictNames() {
        val selection = selection()
        val catalogue = catalogue()
        val changes = changes()
        selection.set(FOLDER, "Trip", true)
        for (name in listOf("Trip/a.jpg", "Trip/b.jpg")) publish(catalogue, name)
        val entry = changes.add(PhoneChange("", FOLDER, PhoneChange.Kind.RENAME, from = "Trip", to = "Tour", directory = true,
            files = listOf("a.jpg", "b.jpg"))).getOrThrow()
        val engine = engine(selection, catalogue, changes)
        assertFalse("a file of the folder stays on the phone", engine.setKeep(FileRef(FOLDER, "Trip/a.jpg"), false))

        // Both old names are deleted everywhere; a computer's file took Tour/b.jpg.
        runBlocking { engine.endChange(entry, ChangeProgress("superseded", mine = listOf("Trip/a.jpg", "Trip/b.jpg", "Tour/a.jpg"))) }
        val again = changes.changes.value.single()
        assertEquals(PhoneChange.Kind.RENAME to "Trip/b.jpg", again.kind to again.from)
        assertTrue(again.to.orEmpty(), again.to.orEmpty().matches(Regex("""Tour/b\.sync-conflict-\d{8}-\d{6}-.*\.jpg""")))
        assertFalse(again.directory)
    }

    @Test
    fun anAddedFileKeepsItsEntryUntilItsSelectionIsSaved() {
        val changes = changes()
        val added = confirm(changes, PhoneChange("", FOLDER, PhoneChange.Kind.NEW, to = "clip.mp4"))
        changes.outboxFile(added.id).apply { parentFile?.mkdirs(); writeText("clip") }

        val first = changes()
        val engine = engine(selection(failWrites = true), catalogue(), first)
        // The file list shows once the start's recovery ended.
        runBlocking { withTimeout(10_000) { engine.fileList(FOLDER, "").first() } }
        assertTrue(checkNotNull(catalogue().localPath(FileRef(FOLDER, "clip.mp4"))).isFile)
        assertEquals("the entry keeps the file guarded", listOf(added.id), changes().changes.value.map { it.id })

        val second = changes()
        engine(selection(), catalogue(), second)
        awaitEmpty(second)
        assertTrue(SelectionStore.isKept(SelectionStore(File(tmp.root, "selection.json")).snapshot(FOLDER), "clip.mp4"))
    }

    @Test
    fun aRenameWhoseNewNameAComputerTookIsSentUnderAConflictName() {
        val selection = selection()
        val catalogue = catalogue()
        val changes = changes()
        selection.set(FOLDER, "a.mkv", true)
        val copy = publish(catalogue, "a.mkv")
        val entry = changes.add(PhoneChange("", FOLDER, PhoneChange.Kind.RENAME, from = "a.mkv", to = "b.mkv")).getOrThrow()
        val engine = engine(selection, catalogue, changes)

        // The bridge's error can hold a path; the log never holds a name of a file.
        DiagnosticLog.open(tmp.root)
        runBlocking { engine.endChange(entry, ChangeProgress("failed", error = "rename a.mkv b.mkv: invalid argument")) }
        val events = runBlocking { DiagnosticLog.events() }
        assertEquals(listOf("Change from the phone not sent (rename): unexpected error"), events.map { it.message }.filter { "not sent" in it })
        assertFalse(File(tmp.root, "events.log").readText().contains(".mkv"))
        runBlocking { engine.endChange(entry, ChangeProgress("failed", error = "chmod b.mkv: x", cause = "scan: folder marker missing")) }
        val caused = runBlocking { DiagnosticLog.events() }.last()
        assertEquals("Change from the phone not sent (rename): unexpected error, scan: folder marker missing", caused.message)
        assertTrue(DiagnosticText.logs(listOf(caused), Instant.EPOCH).contains("scan: folder marker missing"))
        assertTrue(changes.update(entry.id) { it.copy(failures = 0) })

        runBlocking { engine.endChange(entry, ChangeProgress("failed", reason = "no-space", spaceNeeded = 3, spaceFree = 2)) }
        val failed = changes.changes.value.single()
        assertEquals(1 to ChangeProblem(ChangeProblem.Reason.NO_SPACE, 3, 2), failed.failures to failed.problem)

        runBlocking { engine.endChange(entry, ChangeProgress("superseded", mine = listOf("a.mkv"))) }
        val requeued = changes.changes.value.single()
        assertEquals("an attempt with a result ends the row of failures", 0 to null, requeued.failures to requeued.problem)
        assertEquals("a.mkv", requeued.from)
        assertTrue(requeued.to.orEmpty(), requeued.to.orEmpty().matches(Regex("""b\.sync-conflict-\d{8}-\d{6}-.*\.mkv""")))
        assertTrue("the only copy stays guarded", copy.exists())
        assertFalse(engine.setKeep(FileRef(FOLDER, "a.mkv"), false))

        // A partial rename: both names are on the computers, nothing is left to send.
        runBlocking { engine.endChange(requeued, ChangeProgress("superseded", partial = true, mine = listOf(checkNotNull(requeued.to)))) }
        assertEquals(emptyList<PhoneChange>(), changes.changes.value)

        // A retry refused at the new name after an earlier attempt deleted the old name everywhere.
        val retried = changes.add(PhoneChange("", FOLDER, PhoneChange.Kind.RENAME, from = "a.mkv", to = "b.mkv")).getOrThrow()
        runBlocking { engine.endChange(retried, ChangeProgress("refused", reason = "not-adopted", mine = listOf("a.mkv"))) }
        assertTrue(changes.changes.value.single().to.orEmpty().startsWith("b.sync-conflict-"))
    }

    @Test
    fun aChangeThatRanBeforeIsCancelledOnlyWhileTheIndexShowsNoneOfItsResult() {
        val selection = selection()
        val catalogue = catalogue()
        val changes = changes()
        selection.set(FOLDER, "a.mkv", true)
        publish(catalogue, "a.mkv")
        changes.add(PhoneChange("", FOLDER, PhoneChange.Kind.DELETE, from = "a.mkv")).getOrThrow()
        val id = changes.changes.value.single().id
        // Killed after the change was applied, or paused after a computer took it.
        assertTrue(changes.update(id) { it.copy(attempted = true) })
        val process = FakeProcess()
        val engine = engine(selection, catalogue, changes, process)

        assertFalse("the index is unknown while Syncthing is stopped", runBlocking { engine.cancelChange(id) })
        process.running = true
        process.globals = listOf(IndexedFile("a.mkv", IndexState.DELETED))
        assertFalse("a computer has the delete", runBlocking { engine.cancelChange(id) })
        process.globals = listOf(IndexedFile("a.mkv", IndexState.FILE, FileIdentity("a.mkv", 4, "2026-01-01T00:00:00Z", "v1", "hash-a.mkv")))
        assertTrue(runBlocking { engine.cancelChange(id) })
        assertEquals(emptyList<PhoneChange>(), changes.changes.value)
    }

    @Test
    fun anUnreadableQueueGuardsEverythingUntilTheUserResetsIt() {
        val selection = selection()
        val catalogue = catalogue()
        selection.set(FOLDER, "a.mkv", true)
        val copy = publish(catalogue, "a.mkv")
        val outboxFile = File(tmp.root, "outbox/kept").apply { parentFile?.mkdirs(); writeText("added") }
        File(tmp.root, "changes.json").writeText("{not json")
        val engine = engine(selection, catalogue, changes())

        assertFalse(engine.changeQueueReadable.value)
        assertFalse(engine.setKeep(FileRef(FOLDER, "a.mkv"), false))
        assertTrue(runBlocking { engine.resetChanges() })
        assertTrue(engine.changeQueueReadable.value)
        assertEquals("{not json", File(tmp.root, "changes.json.unreadable").readText())
        assertTrue(outboxFile.exists())
        assertTrue(engine.setKeep(FileRef(FOLDER, "a.mkv"), false))
        awaitTrue { !copy.exists() }
    }

    @Test
    fun aFileWithAnUnfinishedChangeCannotBeDeselectedOrRemoved() {
        val selection = selection()
        val catalogue = catalogue()
        val changes = changes()
        selection.set(FOLDER, "Album", true)
        val renamed = publish(catalogue, "Album/a.jpg")
        val other = publish(catalogue, "Album/b.jpg")
        changes.add(PhoneChange("", FOLDER, PhoneChange.Kind.RENAME, from = "Album/a.jpg", to = "Album/c.jpg", state = PhoneChange.State.QUEUED))
            .getOrThrow()
        val engine = engine(selection, catalogue, changes)

        assertFalse(engine.setKeep(FileRef(FOLDER, "Album"), false))
        assertFalse(engine.setKeep(FileRef(FOLDER, "Album/a.jpg"), false))
        assertFalse(engine.removeLocal(FOLDER, listOf("Album")))
        assertFalse(engine.removeFolder(FOLDER))
        assertTrue(SelectionStore.isKept(selection.snapshot(FOLDER), "Album/a.jpg"))
        assertTrue(engine.setKeep(FileRef(FOLDER, "Album/b.jpg"), false))
        awaitTrue { !other.exists() }
        assertTrue(renamed.exists())

        // Once the change is cancelled, the file can go.
        val id = changes.changes.value.single().id
        assertTrue(runBlocking { engine.cancelChange(id) })
        assertTrue(engine.setKeep(FileRef(FOLDER, "Album"), false))
        awaitTrue { !renamed.exists() }
    }

    private fun confirm(changes: PhoneChanges, change: PhoneChange): PhoneChange {
        val entry = changes.add(change.copy(state = PhoneChange.State.QUEUED)).getOrThrow()
        val name = checkNotNull(entry.to ?: entry.from)
        val result = FileIdentity(name, 4, "2026-12-16T10:00:00Z", "v-phone", "hash-$name")
        assertTrue(changes.update(entry.id) { it.copy(state = PhoneChange.State.CONFIRMED, result = result) })
        return checkNotNull(changes.get(entry.id))
    }

    /** Waits for the queue's own updates until it is empty. */
    private fun awaitEmpty(changes: PhoneChanges) = runBlocking {
        withTimeout(10_000) { changes.changes.first { it.isEmpty() } }
    }

    private fun awaitTrue(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "the engine did not get there" }
            Thread.sleep(20)
        }
    }

    private fun engine(
        selection: SelectionStore,
        catalogue: Catalogue,
        changes: PhoneChanges,
        process: SyncthingProcess = FakeProcess(),
    ): RestSyncEngine {
        val cache = StatusCache(File(tmp.root, "status.json"))
        cache.save(CachedStatus(PEER, emptyList(), listOf(SharedFolder(FOLDER, "Photos", 1, listOf(PEER)))))
        return RestSyncEngine(
            scope, process, File(tmp.root, "home"), File(tmp.root, "folders"), selection, cache, catalogue, MutableStateFlow(Decision.ANYWHERE),
            transferHost = object : TransferHost {
                override fun schedule(request: TransferRequest, estimatedBytes: Long, attempt: String?) = false
                override fun enqueueUpdate() = Unit
                override fun resumeUpdate() = false
            },
            deviceName = "Test phone",
            changes = changes,
        )
    }

    private fun publish(catalogue: Catalogue, name: String): File =
        checkNotNull(catalogue.localPath(FileRef(FOLDER, name))).also { file ->
            file.parentFile?.mkdirs()
            file.writeText("copy")
            catalogue.put(FOLDER, FileIdentity(name, 4, "2026-01-01T00:00:00Z", "v1", "hash-$name"))
            catalogue.flush()
        }

    /** Syncthing is never started here; [running] and [globals] stand for a session's index. */
    private class FakeProcess : SyncthingProcess {
        @Volatile var running = false
        @Volatile var globals = emptyList<IndexedFile>()
        override fun stagedFiles(target: File): List<StagedFile> = emptyList()
        override fun discardStaged(target: File, folderId: String, names: List<String>, orphans: Boolean) = emptyList<String>()
        override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession = throw IOException("not here")
        override fun validateNetwork(networkJson: String): String? = null
        override fun stop() = Unit
        override fun isRunning() = running
        override fun failure() = ""
        override fun readIndex(folderId: String, known: String?) = remoteIndex(emptyList(), known)
        override fun globalFiles(folderId: String, names: List<String>): List<IndexedFile> = globals.filter { it.name in names }
        override fun startDownload(folderId: String, names: List<String>, target: File): String = throw IOException("not here")
        override fun downloadProgress(id: String): TransferProgress = throw IOException("not here")
        override fun cancelDownload(id: String) = Unit
        override fun stagedBytes(target: File) = 0L
    }

    private companion object {
        const val FOLDER = "photos"
        const val PEER = "L3WA3RA-ZVKBTPX-P3SL4BG-7WU4PDT-A4WHDEF-3VP7HLR-OCEJPG5-4D5FBAC"
    }
}
