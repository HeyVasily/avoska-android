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
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.time.Instant

class CatalogueTest {
    @get:Rule val tmp = TemporaryFolder()

    private val file get() = File(tmp.root, "catalogue.json")
    private val library get() = File(tmp.root, "library")
    private fun catalogue(onReadError: (Exception) -> Unit = {}) = Catalogue(file, library, onReadError)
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
    fun aFileReplacedBeforeItsRowIsUpdatedHasNoContentIdAndAMovedOneKeepsIts() {
        val store = catalogue()
        val selection = selection().apply { set("media", "", true) }
        fun open(store: Catalogue, name: String) = checkNotNull(store.copyWithSiblings(FileRef("media", name)) { false })
        fun File.modified(time: String) = Files.setLastModifiedTime(toPath(), FileTime.from(Instant.parse(time)))
        publish(store, "a").modified(identity("a").modTime)
        // Touched and renamed on the computer: the local file keeps its own time.
        val moved = identity("b").copy(modTime = "2026-02-02T00:00:00Z")
        store.apply("media", Reconciliation(emptyMap(), emptySet(), emptyList(), emptyList(), listOf(LocalMove("a", moved)), emptyList()), selection)
        store.apply("media", Reconciliation(emptyMap(), emptySet(), emptyList(), emptyList(), emptyList(), listOf(moved.copy(version = "v2"))), selection)
        store.flush()

        val opened = open(catalogue(), "b")
        assertEquals(moved.contentId, opened.contentId)
        assertFalse(opened.stamp.isReplaced(opened.file))

        // A download publishes the update under the same name; its row still describes the old file.
        val update = File(library, "update").apply {
            writeText("two")
            modified("2026-03-03T00:00:00.123Z")
        }
        Files.move(update.toPath(), opened.file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        assertNull(open(catalogue(), "b").contentId)
        assertTrue("its position is not saved as the old file's", opened.stamp.isReplaced(opened.file))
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
            setOf("old/move", "old/gone"), emptyList(), emptyList(), listOf(LocalMove("old/move", new)), emptyList(),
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
