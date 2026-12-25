package app.avoska.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class CatalogueTest {
    @get:Rule val tmp = TemporaryFolder()

    private val file get() = File(tmp.root, "catalogue.json")
    private val library get() = File(tmp.root, "library")
    private fun catalogue(onReadError: (Exception) -> Unit = {}) = Catalogue(file, library, onReadError)
    private fun reload(saved: Catalogue) = saved.flush().let { catalogue() }
    private fun selection() = SelectionStore(File(tmp.root, "selection.json"))
    private fun identity(name: String) = FileIdentity(name, 3, "2026-01-01T00:00:00Z", "v1", "hash")

    private fun publish(catalogue: Catalogue, name: String): File =
        checkNotNull(catalogue.localPath(FileRef("media", name))).also { destination ->
            destination.parentFile?.mkdirs()
            destination.writeText("one")
            catalogue.put("media", identity(name))
        }

    @Test
    fun atomicallySavesPublishedCopiesAndKeepsTheLastSnapshotOnWriteFailure() {
        val original = catalogue()
        publish(original, "a")
        original.flush()
        assertFalse(File(file.path + ".tmp").exists())
        assertEquals(mapOf("a" to identity("a")), catalogue().entries("media"))

        publish(original, "b")
        assertTrue(File(file.path + ".tmp").mkdir())
        val failure = runCatching { original.flush() }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(mapOf("a" to identity("a")), catalogue().entries("media"))
    }

    @Test
    fun reportsCorruptCatalogueAndDropsEntriesWhoseFileIsMissing() {
        val original = catalogue()
        val path = publish(original, "gone")
        original.flush()
        Files.delete(path.toPath())
        assertTrue(catalogue().entries("media").isEmpty())

        file.writeText("not JSON")
        val errors = mutableListOf<Exception>()
        assertTrue(catalogue { errors += it }.entries("media").isEmpty())
        assertEquals(1, errors.size)
    }

    @Test
    fun replaysBothSidesOfAnInterruptedMoveAndPersistsTheNewSelection() {
        for (alreadyRenamed in listOf(false, true)) {
            val original = catalogue()
            val old = publish(original, "picked/a")
            val new = checkNotNull(original.localPath(FileRef("media", "elsewhere/a")))
            val savedSelection = File(tmp.root, "selection-${alreadyRenamed}.json")
            val selection = SelectionStore(savedSelection).apply { set("media", "picked", true) }
            file.writeText("""
                {"version":1,"folders":{"media":[
                  {"name":"picked/a","size":3,"modTime":"2026-01-01T00:00:00Z","version":"v1","blocksHash":"hash"},
                  {"name":"elsewhere/a","size":3,"modTime":"2026-01-01T00:00:00Z","version":"v1","blocksHash":"hash","from":"picked/a"}
                ]}}
            """.trimIndent())
            if (alreadyRenamed) {
                new.parentFile?.mkdirs()
                Files.move(old.toPath(), new.toPath())
            }
            catalogue().recoverMoves(selection)
            assertFalse(old.exists())
            assertEquals("one", new.readText())
            assertEquals(mapOf("elsewhere/a" to identity("elsewhere/a")), catalogue().entries("media"))
            val rules = SelectionStore(savedSelection).rules.value.getValue("media")
            assertTrue(SelectionStore.isKept(rules, "elsewhere/a"))
            assertFalse(SelectionStore.isKept(rules, "elsewhere/b"))
            assertFalse(file.readText().contains("\"from\""))
            Files.delete(new.toPath())
        }
    }

    @Test
    fun reconciliationMovesLocalBytesAndOnlyCleansUpUnmatchedTombstonesAtSessionEnd() {
        val store = catalogue()
        val selection = selection().apply { set("media", "old", true) }
        val moved = publish(store, "old/move")
        val gone = publish(store, "old/gone")
        val unsent = publish(store, "unsent")
        val new = identity("new/move")
        val plan = Reconciliation(
            mapOf(new.name to LocalCopy.CURRENT, "unsent" to LocalCopy.CURRENT),
            setOf("old/move", "old/gone"), emptyList(), listOf(LocalMove("old/move", new, carry = true)), emptyList(),
        )

        store.apply("media", plan, selection)
        assertFalse(moved.exists())
        assertTrue(gone.exists())
        assertEquals("one", store.localPath(FileRef("media", new.name))?.readText())
        assertTrue(SelectionStore.isKept(selection.rules.value.getValue("media"), new.name))

        store.apply("media", plan, selection, cleanup = true)
        assertFalse(gone.exists())
        assertFalse(gone.parentFile!!.exists())
        assertTrue(unsent.exists())
        assertEquals(setOf(new.name, "unsent"), catalogue().entries("media").keys)
    }

    @Test
    fun pathsStayInsideTheirOwnLibraryDirectory() {
        val library = catalogue()
        val root = library.targetDirectory("media").apply { mkdirs() }
        val outside = tmp.newFolder("outside")
        Files.createSymbolicLink(File(root, "symlink").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "dangling").toPath(), File(outside, "missing").toPath())

        for (name in listOf("", "../escape", "/absolute", "a//b", "a/./b", "null\u0000path", "symlink/escape", "dangling")) {
            assertNull(name, library.localPath(FileRef("media", name)))
        }
        assertEquals(File(root, "new/[x] #1.txt"), library.localPath(FileRef("media", "new/[x] #1.txt")))
    }

    /** The list the plan has is older than the deletion: the file is under a new name in the present one. */
    @Test
    fun aCleanupLooksForADeletedFileInThePresentListAndRemovesNothingWithoutOne() {
        val catalogue = catalogue()
        val old = publish(catalogue, "old")
        val selection = selection().apply { set("media", "old", true) }
        val moved = identity("new")
        val lookup = { names: List<String> ->
            names.map { if (it == "old") IndexedFile(it, IndexState.DELETED) else IndexedFile(it, IndexState.FILE, moved) }
        }
        fun cleanup(current: () -> List<RemoteEntry>) =
            reconcileFolder("media", listOf(RemoteEntry("old", false, 3, 0)), emptySet(), catalogue, selection, cleanup = true, current = current, lookup = lookup)

        assertTrue(runCatching { cleanup { throw IOException("a page of the file list is cut off") } }.isFailure)
        assertTrue(old.isFile)
        assertEquals(setOf("old"), catalogue.entries("media").keys)

        cleanup { listOf(RemoteEntry("new", false, 3, 0)) }
        assertEquals(setOf("new"), catalogue.entries("media").keys)
        assertTrue(File(old.parentFile, "new").isFile)
        assertFalse(old.exists())
    }

    /** Files as release 0.8.0 wrote them, read late: the first use can be a write, which must keep the rest. */
    @Test
    fun theFilesOfAnEarlierReleaseAreReadBeforeTheFirstWrite() {
        val earlier = catalogue()
        publish(earlier, "kept/a")
        fun row(name: String) = """{"name":"$name","size":3,"modTime":"2026-01-01T00:00:00Z","version":"v1","blocksHash":"hash"}"""
        file.writeText("""{"version":1,"folders":{"media":[${row("back")},${row("gone")},${row("kept/a")}]}}""")
        File(tmp.root, "selection.json").writeText("""{"version":3,"folders":{"media":{"kept":true}},"removing":{"media":["old"]}}""")

        val reads = mutableListOf<String>()
        // A file that an interrupted change left elsewhere comes back before its row is looked for.
        val catalogue = Catalogue(file, library, beforeRead = {
            reads += "before"
            File(earlier.targetDirectory("media"), "back").writeText("one")
        })
        val selection = selection()
        assertTrue(selection.rulesOnceRead.value.isEmpty())
        assertTrue(reads.isEmpty())
        catalogue.flush()
        assertTrue("gone" in file.readText())

        publish(catalogue, "new")
        catalogue.flush()
        selection.set("media", "new", true)
        assertEquals(listOf("before"), reads)
        assertEquals(setOf("back", "kept/a", "new"), catalogue().entries("media").keys)
        assertEquals(mapOf("kept" to true, "new" to true), selection().snapshot("media"))
        assertEquals(mapOf("media" to setOf("old")), selection().removals())
        assertEquals(selection().rules.value, selection.rulesOnceRead.value)
    }

    /** A list is judged by its names and directories; whatever touches a file judges the file again. */
    @Test
    fun namesOfAListFollowNoSymlinkedDirectoryAndRowsNoSymlinkedFile() {
        val catalogue = catalogue()
        for (name in listOf("dir/sub/kept", "dir/replaced", "swapped/copy", "file")) publish(catalogue, name)
        val root = catalogue.targetDirectory("media")
        val outside = tmp.newFolder("outside").apply { File(this, "copy").writeText("one") }
        Files.delete(File(root, "dir/replaced").toPath())
        Files.createSymbolicLink(File(root, "dir/replaced").toPath(), File(outside, "copy").toPath())
        assertTrue(File(root, "swapped").deleteRecursively())
        Files.createSymbolicLink(File(root, "swapped").toPath(), outside.toPath())

        val inLibrary = catalogue.libraryNames("media")
        for (name in listOf("", "../escape", "/absolute", "a//b", "a/./b", "a/..", "a/", "null\u0000path", "swapped/copy", "swapped/a/b", "file/under")) {
            assertFalse(name, inLibrary(name))
            assertNull(name, catalogue.localPath(FileRef("media", name)))
        }
        for (name in listOf("dir", "dir/sub/kept", "dir/sub/new", "not/yet/there", "not/yet/here", "..a/b..", "file")) {
            assertTrue(name, inLibrary(name))
        }
        assertEquals(setOf("dir/sub/kept", "file"), catalogue.entries("media").keys)
        assertNull(catalogue.localPath(FileRef("media", "dir/replaced")))
        assertEquals(setOf("dir/sub/kept", "file"), reload(catalogue).entries("media").keys)

        // The library itself is a symlink.
        assertTrue(root.deleteRecursively())
        Files.createSymbolicLink(root.toPath(), outside.toPath())
        assertFalse(catalogue.libraryNames("media")("copy"))
        assertTrue(catalogue.entries("media").isEmpty())
    }

    @Test
    fun removeDeletesUnkeptCopiesAndUntrackedFilesButNotSymlinkTargets() {
        val original = catalogue()
        val outside = File(tmp.root, "outside.txt").apply { writeText("outside") }
        val a = publish(original, "a")
        val b = publish(original, "dir/b")
        val c = publish(original, "dir/sub/c")
        original.flush()
        val untracked = File(checkNotNull(b.parentFile), "sub/x.part.leftover").apply { writeText("x") }
        val link = File(checkNotNull(b.parentFile), "link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        assertTrue(original.remove("media", "dir", selection()) { it == "dir/sub/c" })
        assertTrue(a.isFile)
        assertFalse(b.exists())
        assertTrue(c.isFile)
        assertFalse(untracked.exists())
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("outside", outside.readText())
        assertEquals(setOf("a", "dir/sub/c"), catalogue().entries("media").keys)

        assertTrue(original.remove("media", "", selection()) { false })
        assertEquals(emptyMap<String, FileIdentity>(), catalogue().entries("media"))
        assertFalse(c.exists())
        assertFalse(checkNotNull(c.parentFile).exists())
    }
}
