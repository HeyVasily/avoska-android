package app.avoska.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Finishing confirmed changes from the phone and guarding unfinished ones, without Syncthing running. */
class PhoneChangeFinishTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val library get() = File(tmp.root, "library")
    private fun selection() = SelectionStore(File(tmp.root, "selection.json"))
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
        awaitTrue { restarted.changes.value.isEmpty() }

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

    private fun awaitTrue(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "the engine did not get there" }
            Thread.sleep(20)
        }
    }

    private fun engine(selection: SelectionStore, catalogue: Catalogue, changes: PhoneChanges): RestSyncEngine {
        val cache = StatusCache(File(tmp.root, "status.json"))
        cache.save(CachedStatus(PEER, emptyList(), listOf(SharedFolder(FOLDER, "Photos", 1, listOf(PEER)))))
        return RestSyncEngine(
            scope, NoProcess, File(tmp.root, "home"), File(tmp.root, "folders"), selection, cache, catalogue, MutableStateFlow(null),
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

    private object NoProcess : SyncthingProcess {
        override fun stagedFiles(target: File): List<StagedFile> = emptyList()
        override fun discardStaged(target: File, folderId: String, names: List<String>, orphans: Boolean) = emptyList<String>()
        override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession = throw IOException("not here")
        override fun validateNetwork(networkJson: String): String? = null
        override fun stop() = Unit
        override fun isRunning() = false
        override fun failure() = ""
        override fun globalTree(folderId: String): List<RemoteEntry> = emptyList()
        override fun globalFiles(folderId: String, names: List<String>): List<IndexedFile> = emptyList()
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
