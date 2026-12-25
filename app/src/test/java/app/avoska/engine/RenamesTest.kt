package app.avoska.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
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
import java.util.concurrent.ConcurrentHashMap

/**
 * Renames on the computer (docs/decisions.md, "Renames on the computer"): the selection follows
 * the content, and an explicit deselect wins. Each history ends in the file, its catalogue row
 * and its rule, read back from disk.
 */
class RenamesTest {
    @get:Rule val tmp = TemporaryFolder()

    @After
    fun tearDown() = scopes.forEach { it.cancel() }

    /** A name's local copy, whether the catalogue has its row, and whether the selection keeps it. */
    private data class Outcome(val copy: String?, val row: Boolean, val kept: Boolean)

    private val selected = { copy: String -> Outcome(copy, row = true, kept = true) }
    private val absent = Outcome(null, row = false, kept = false)

    @Test
    fun aCopyPublishedDuringARenameFollowsTheChainWithItsSelectionAndTakesALaterEdit() {
        val phone = Phone()
        phone.write("A", "x")
        phone.select("A")
        phone.rename("A", "B")
        phone.publish("A", "x") // the download began before the rename
        phone.rename("B", "C") // the phone reads only the last name
        phone.read()
        assertEquals(selected("x"), phone.outcome("C"))
        assertNull(phone.outcome("A").copy)

        phone.write("C", "y")
        assertEquals(listOf("C"), phone.read().pending.map { it.path })
        phone.publish("C", "y")
        assertEquals(selected("y"), phone.outcome("C"))
    }

    @Test
    fun aDeselectWinsOverTheMoveAndLaterRenamesOfTheContentUntilTheSessionEnds() {
        for (history in listOf("planned after", "planned before", "copy published after", "removed from device")) {
            val phone = Phone(history)
            phone.write("A", "x")
            phone.select("A")
            if (history != "copy published after") {
                phone.publish("A", "x")
                phone.read()
            }
            phone.rename("A", "B")
            when (history) {
                "planned after" -> assertTrue(phone.deselect("B"))
                "removed from device" -> assertTrue(phone.removeLocal("B"))
                "planned before" -> {
                    val planned = phone.plan()
                    assertTrue(phone.deselect("B"))
                    phone.catalogue.apply(FOLDER, planned, phone.selection)
                }
                else -> {
                    assertTrue(phone.deselect("B"))
                    phone.publish("A", "x")
                }
            }
            phone.read()
            assertEquals(history, absent, phone.outcome("B"))
            phone.rename("B", "C")
            phone.read()
            assertEquals(history, absent, phone.outcome("C"))
            assertEquals(history, "x", phone.outcome("A").copy)

            phone.read(cleanup = true)
            val reloaded = SelectionStore(phone.selectionFile)
            assertEquals(history, emptyList<Cancellation>(), reloaded.cancellations(FOLDER))
            assertEquals(history, emptyMap<String, Set<String>>(), reloaded.removals())
            assertEquals(history, Outcome(null, row = false, kept = true), phone.outcome("A"))
            assertEquals(history, absent, phone.outcome("C"))
        }
    }

    @Test
    fun aSelectMakesTheContentAMoveSourceAgainAndIdenticalBytesMoveByTheirOwnSelection() {
        val phone = Phone()
        for (name in listOf("A", "E")) {
            phone.write(name, "x")
            phone.select(name)
            phone.publish(name, "x")
        }
        phone.read()
        phone.rename("A", "B")
        assertTrue(phone.deselect("B"))
        phone.rename("E", "F")
        phone.read()
        assertEquals(absent, phone.outcome("B"))
        assertEquals(selected("x"), phone.outcome("F"))

        phone.rename("B", "C")
        phone.read()
        assertEquals(absent, phone.outcome("C"))
        phone.select("C")
        phone.rename("C", "D")
        phone.read()
        assertEquals(selected("x"), phone.outcome("D"))
    }

    @Test
    fun aSelectOfAnotherFolderOrOfAnUnlistedNameKeepsTheDeselectOfOtherContent() {
        val phone = Phone()
        phone.write("Series/A", "x")
        phone.write("Films/F", "f")
        phone.select("Series/A")
        phone.publish("Series/A", "x")
        phone.read()
        phone.rename("Series/A", "Series/B")
        assertTrue(phone.deselect("Series/B"))
        phone.select("Films")
        phone.select("New") // not listed yet: resolved by a later read
        phone.read()
        assertEquals(absent, phone.outcome("Series/B"))
        phone.write("New", "n")
        phone.read()
        assertEquals(absent, phone.outcome("Series/B"))
        assertEquals(selected("n").copy(copy = null, row = false), phone.outcome("New"))
    }

    @Test
    fun aMoveIsJudgedByItsContentWhenTheOldNameIsReused() {
        val phone = Phone()
        phone.write("A", "x")
        phone.select("A")
        phone.publish("A", "x")
        phone.read()
        phone.rename("A", "B")
        val planned = phone.plan()
        // The computer reuses the old name and the user deselects it before the move is applied;
        // the removal that the deselect journalled runs after it.
        phone.write("A", "z")
        phone.stopEngine()
        assertTrue(phone.deselect("A", await = false))
        phone.catalogue.apply(FOLDER, planned, phone.selection)
        assertEquals(setOf("A"), Removals(phone.selection, phone.catalogue, NoStaging).finishAll(FOLDER, listOf("A")))
        phone.read()

        assertEquals(selected("x"), phone.outcome("B"))
        assertEquals(absent, phone.outcome("A"))
    }

    @Test
    fun aDeselectIsAnsweredOnlyOnceItsCancellationIsDurable() {
        val phone = Phone()
        phone.write("A", "x")
        phone.select("A")
        phone.publish("A", "x")
        phone.read()

        // An index that cannot be read: the deselect fails and changes nothing.
        phone.indexFails = true
        assertFalse(phone.deselect("A"))
        phone.indexFails = false
        assertEquals(selected("x"), phone.outcome("A"))
        assertTrue(SelectionStore(phone.selectionFile).cancellations(FOLDER).isEmpty())

        // A cancellation that cannot be written: the deselect fails.
        phone.rename("A", "B")
        phone.failWrite = { "cancelled" in it }
        assertFalse(phone.deselect("B"))
        phone.failWrite = { false }
        assertTrue(SelectionStore(phone.selectionFile).cancellations(FOLDER).isEmpty())

        // A name the phone does not list yet: the deselect wins once it does.
        val later = Phone("later")
        later.write("A", "x")
        later.select("A")
        later.publish("A", "x")
        later.read()
        assertTrue(later.deselect("B"))
        assertEquals(listOf(Cancellation("B")), SelectionStore(later.selectionFile).cancellations(FOLDER))
        later.rename("A", "B")
        later.read()
        assertEquals(absent, later.outcome("B"))
        assertEquals(listOf("hash-x"), SelectionStore(later.selectionFile).cancellations(FOLDER).map { it.blocksHash })
    }

    /** The phone: its index of the computer's folder, its stores and the engine's select and deselect, while Syncthing runs. */
    private inner class Phone(name: String = "phone") {
        private val dir = File(tmp.root, name).apply { mkdirs() }
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        val selectionFile = File(dir, "selection.json")
        val catalogueFile = File(dir, "catalogue.json")
        private val library = File(dir, "library")
        private val index = ConcurrentHashMap<String, IndexedFile>()
        @Volatile var indexFails = false
        @Volatile var failWrite: (JsonObject) -> Boolean = { false }
        val selection = SelectionStore(selectionFile) { file, json ->
            if (failWrite(json)) throw IOException("no space")
            writeAtomicJson(file, json)
        }
        val catalogue = Catalogue(catalogueFile, library)
        private val engine = engine()

        /** No removal runs any more, as if the process were busy with it; work already in flight ends first. */
        fun stopEngine() = runBlocking {
            withTimeout(10_000) { checkNotNull(scope.coroutineContext[Job]).cancelAndJoin() }
        }

        fun write(path: String, content: String) {
            index[path] = IndexedFile(path, IndexState.FILE, identity(path, content))
        }

        fun rename(old: String, new: String) {
            val content = checkNotNull(index.getValue(old).identity)
            index[old] = IndexedFile(old, IndexState.DELETED)
            index[new] = IndexedFile(new, IndexState.FILE, content.copy(name = new))
        }

        /** A download pinned to [content] publishes its copy. */
        fun publish(path: String, content: String) {
            checkNotNull(catalogue.localPath(FileRef(FOLDER, path))).apply { parentFile?.mkdirs() }.writeText(content)
            catalogue.put(FOLDER, identity(path, content))
            catalogue.flush()
        }

        fun select(path: String) = assertTrue(engine.setKeep(FileRef(FOLDER, path), true))

        /** A deselect through the engine; the removal it starts runs to its end. */
        fun deselect(path: String, await: Boolean = true): Boolean = engine.setKeep(FileRef(FOLDER, path), false).also {
            if (await) awaitRemovals()
        }

        /** Remove from device through the engine, run to its end. */
        fun removeLocal(path: String): Boolean = engine.removeLocal(FOLDER, listOf(path)).also { awaitRemovals() }

        private fun awaitRemovals() {
            val deadline = System.nanoTime() + 10_000_000_000L
            while (selection.removals().isNotEmpty()) {
                check(System.nanoTime() < deadline) { "the removal did not finish" }
                Thread.sleep(10)
            }
        }

        fun read(cleanup: Boolean = false) = reconcileFolder(FOLDER, tree(), emptySet(), catalogue, selection, cleanup, lookup = ::lookup)

        /** The plan a read makes now, not applied yet. */
        fun plan(): Reconciliation {
            val held = catalogue.entries(FOLDER)
            val indexed = lookup(index.keys.toList()).associateBy { it.name }
            return Reconciler.plan(tree(), held, indexed, selection.snapshot(FOLDER), emptySet(), selection.cancellations(FOLDER))
        }

        fun outcome(path: String) = Outcome(
            catalogue.localPath(FileRef(FOLDER, path))?.takeIf { it.isFile }?.readText(),
            path in Catalogue(catalogueFile, library).entries(FOLDER),
            SelectionStore.isKept(SelectionStore(selectionFile).snapshot(FOLDER), path),
        )

        private fun tree() = index.values.mapNotNull { entry ->
            entry.identity?.takeIf { entry.state == IndexState.FILE }?.let { RemoteEntry(it.name, false, it.size, 0) }
        }

        private fun lookup(names: List<String>): List<IndexedFile> {
            if (indexFails) throw IOException("the index cannot be read")
            return names.map { name ->
                index[name] ?: IndexedFile(name, if (index.keys.any { it.startsWith("$name/") }) IndexState.OTHER else IndexState.ABSENT)
            }
        }

        private fun engine(): RestSyncEngine {
            val cache = StatusCache(File(dir, "status.json"))
            cache.save(CachedStatus(PEER, emptyList(), listOf(SharedFolder(FOLDER, "Media", 1, listOf(PEER)))))
            val process = object : SyncthingProcess {
                override fun isRunning() = true
                override fun globalFiles(folderId: String, names: List<String>) = lookup(names)
                override fun stagedFiles(target: File): List<StagedFile> = emptyList()
                override fun discardStaged(target: File, folderId: String, names: List<String>, orphans: Boolean) = emptyList<String>()
                override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession = throw IOException("not here")
                override fun validateNetwork(networkJson: String): String? = null
                override fun stop() = Unit
                override fun failure() = ""
                override fun readIndex(folderId: String, known: String?) = remoteIndex(tree(), known)
                override fun startDownload(folderId: String, names: List<String>, target: File): String = throw IOException("not here")
                override fun downloadProgress(id: String): TransferProgress = throw IOException("not here")
                override fun cancelDownload(id: String) = Unit
                override fun stagedBytes(target: File) = 0L
            }
            return RestSyncEngine(
                scope, process, File(dir, "home"), File(dir, "folders"), selection, cache, catalogue, MutableStateFlow(Decision.ANYWHERE),
                transferHost = object : TransferHost {
                    override fun schedule(request: TransferRequest, estimatedBytes: Long, attempt: String?) = false
                    override fun enqueueUpdate() = Unit
                    override fun resumeUpdate() = false
                },
                deviceName = "Test phone",
            )
        }
    }

    private val scopes = mutableListOf<CoroutineScope>()

    private object NoStaging : Staging {
        override fun stagedFiles(target: File): List<StagedFile> = emptyList()
        override fun discardStaged(target: File, folderId: String, names: List<String>, orphans: Boolean) = emptyList<String>()
    }

    private fun identity(name: String, content: String) =
        FileIdentity(name, content.length.toLong(), TIME, "v-$content", "hash-$content")

    private companion object {
        const val FOLDER = "media"
        const val TIME = "2026-01-01T00:00:00Z"
        const val PEER = "L3WA3RA-ZVKBTPX-P3SL4BG-7WU4PDT-A4WHDEF-3VP7HLR-OCEJPG5-4D5FBAC"
    }
}
