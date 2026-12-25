package app.avoska.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Removing local copies at the engine boundary, without Syncthing running. */
class RemoveLocalTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val selectionFile get() = File(tmp.root, "selection.json")
    private val library get() = File(tmp.root, "library")

    /** Fails any write that journals a removal, while the smaller rules-only file would still fit. */
    @Volatile private var failJournal = false
    private val write: (File, JsonObject) -> Unit = { file, json ->
        if (failJournal && (json["removing"] as? JsonObject).orEmpty().isNotEmpty()) throw IOException("no space for the journal")
        writeAtomicJson(file, json)
    }

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun aGroupRemovalHappensOnlyOnceItsJournalIsCommitted() {
        val selection = SelectionStore(selectionFile, write)
        val catalogue = Catalogue(File(tmp.root, "catalogue.json"), library)
        selection.set(FOLDER, "Album", true)
        val photos = listOf("Album/a.jpg", "Album/b.jpg").map { publish(catalogue, it) }
        val other = publish(catalogue, "Album/c.jpg")
        val engine = engine(selection, catalogue)
        // The start's recovery would finish the journal written below; the file list shows once it ended.
        runBlocking { withTimeout(10_000) { engine.fileList(FOLDER, "").first() } }
        val group = listOf("Album/a.jpg", "Album/b.jpg")

        failJournal = true
        assertFalse(engine.removeLocal(FOLDER, group))
        // Nothing changed, in memory or on disk, so a restart has nothing half done.
        assertTrue(group.all { SelectionStore.isKept(selection.snapshot(FOLDER), it) })
        val restarted = SelectionStore(selectionFile)
        assertEquals(emptyMap<String, Set<String>>(), restarted.removals())
        assertTrue(group.all { SelectionStore.isKept(restarted.snapshot(FOLDER), it) })
        assertTrue(Removals(restarted, Catalogue(File(tmp.root, "catalogue.json"), library), NoProcess).recover(listOf(FOLDER)))
        assertTrue(photos.all { it.exists() })

        // The user tries again once the journal fits.
        failJournal = false
        assertTrue(selection.beginRemovals(FOLDER, group))
        assertTrue("its copy waits for the cleanup", photos[0].exists())
        assertNull("a removed file does not open", engine.openTarget(FileRef(FOLDER, group[0])))
        assertEquals(other, engine.openTarget(FileRef(FOLDER, "Album/c.jpg"))?.file)
        assertTrue(engine.removeLocal(FOLDER, group))
        val deadline = System.nanoTime() + 10_000_000_000L
        while (photos.any { it.exists() } || selection.removals().isNotEmpty()) {
            check(System.nanoTime() < deadline) { "the removal did not finish" }
            Thread.sleep(20)
        }
        assertEquals(setOf("Album/c.jpg"), catalogue.entries(FOLDER).keys)
        assertTrue(other.exists())
        assertTrue(SelectionStore.isKept(SelectionStore(selectionFile).snapshot(FOLDER), "Album/c.jpg"))
    }

    @Test
    fun aDeselectedFileWaitingForItsCleanupDoesNotOpenEvenWithoutAJournal() {
        val selection = SelectionStore(selectionFile, write)
        val catalogue = Catalogue(File(tmp.root, "catalogue.json"), library)
        selection.set(FOLDER, "Films", true)
        val film = FileRef(FOLDER, "Films/Film.mp4")
        val subtitle = FileRef(FOLDER, "Films/Film.en.srt")
        val copies = listOf(film, subtitle).map { publish(catalogue, it.path) }
        val engine = engine(selection, catalogue)
        // No cleanup runs, so the copies stay.
        scope.cancel()
        failJournal = true

        engine.setKeep(subtitle, false)
        assertEquals(OpenTarget(copies[0], film.name, emptyList(), film), engine.openTarget(film))
        engine.setKeep(subtitle, true)
        assertEquals(listOf(copies[1]), engine.openTarget(film)?.subtitles)
        engine.setKeep(film, false)
        assertNull(engine.openTarget(film))
        engine.setKeep(film, true)
        assertEquals(copies[0], engine.openTarget(film)?.file)
    }

    private fun engine(selection: SelectionStore, catalogue: Catalogue): RestSyncEngine {
        val cache = StatusCache(File(tmp.root, "status.json"))
        cache.save(CachedStatus(PEER, emptyList(), listOf(SharedFolder(FOLDER, "Photos", 1, listOf(PEER)))))
        return RestSyncEngine(
            scope, NoProcess, File(tmp.root, "home"), File(tmp.root, "folders"), selection, cache, catalogue, MutableStateFlow(Decision.ANYWHERE),
            transferHost = object : TransferHost {
                override fun schedule(request: TransferRequest, estimatedBytes: Long, attempt: String?) = false
                override fun enqueueUpdate() = Unit
                override fun resumeUpdate() = false
            },
            deviceName = "Test phone",
        )
    }

    private fun publish(catalogue: Catalogue, name: String): File =
        checkNotNull(catalogue.localPath(FileRef(FOLDER, name))).also { file ->
            file.parentFile?.mkdirs()
            file.writeText("copy")
            catalogue.put(FOLDER, FileIdentity(name, 4, "2026-01-01T00:00:00Z", "v1", "hash-$name"))
            catalogue.flush()
        }

    /** Syncthing never starts here; the removal only lists and discards staged parts. */
    private object NoProcess : SyncthingProcess {
        override fun stagedFiles(target: File): List<StagedFile> = emptyList()
        override fun discardStaged(target: File, folderId: String, names: List<String>, orphans: Boolean) = emptyList<String>()
        override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession = throw IOException("not here")
        override fun validateNetwork(networkJson: String): String? = null
        override fun stop() = Unit
        override fun isRunning() = false
        override fun failure() = ""
        override fun readIndex(folderId: String, known: String?) = remoteIndex(emptyList(), known)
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
