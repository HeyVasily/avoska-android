package app.avoska.engine

import kotlinx.serialization.json.JsonObject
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

    private val added get() = File(tmp.root, "catalogue-added.jsonl")

    private fun deleted(name: String) = Reconciliation(emptyMap(), setOf(name), emptyList(), emptyList(), emptyList())

    /** A kill in a download, then a delete and a rename on the computer before the next run. */
    @Test
    fun finishedFilesAreKnownAfterAKillWithoutAFullWrite() {
        val first = catalogue()
        publish(first, "old")
        first.flush()
        val saved = file.readText()
        val files = listOf("deleted", "renamed", "stays").associateWith { publish(first, it) }
        first.saveAdded()
        assertEquals(saved, file.readText())

        val next = catalogue()
        val selection = selection().apply { set("media", "", true) }
        next.recoverMoves(selection)
        next.apply("media", deleted("deleted"), selection, cleanup = true)
        next.apply("media", deleted("renamed").copy(moves = listOf(LocalMove("renamed", identity("new name")))), selection, cleanup = true)
        assertFalse(files.getValue("deleted").exists())
        assertFalse(files.getValue("renamed").exists())
        assertEquals(setOf("old", "stays", "new name"), catalogue().entries("media").keys)
        assertFalse(added.exists())
    }

    @Test
    fun aTornLastLineOfTheFinishedFilesLosesOnlyThatLine() {
        val first = catalogue()
        publish(first, "a")
        first.saveAdded()
        publish(first, "b")
        first.saveAdded()
        added.writeText(added.readText().dropLast(5))

        val next = catalogue()
        assertEquals(setOf("a"), next.entries("media").keys)
        // Nothing is added behind the torn line, where no reader would find it.
        publish(next, "c")
        next.saveAdded()
        publish(next, "d")
        next.saveAdded()
        assertEquals(setOf("a", "c", "d"), catalogue().entries("media").keys)
    }

    /** A kill after the full write and before the finished files go: their rows are older than the catalogue's. */
    @Test
    fun finishedFilesOfAnEarlierCatalogueAreNotReadAgain() {
        val first = catalogue()
        publish(first, "a")
        first.saveAdded()
        val old = added.readText()
        val newer = identity("a").copy(version = "v2")
        first.put("media", newer)
        first.flush()
        assertFalse(added.exists())
        added.writeText(old)
        assertEquals(mapOf("a" to newer), catalogue().entries("media"))

        // The left file does not take rows of this catalogue either.
        val next = catalogue()
        publish(next, "b")
        next.saveAdded()
        assertEquals(mapOf("a" to newer, "b" to identity("b")), catalogue().entries("media"))
    }

    @Test
    fun aFailedAppendIsFollowedByAFullWrite() {
        val first = catalogue()
        publish(first, "a")
        assertTrue(added.mkdir())
        assertTrue(runCatching { first.saveAdded() }.exceptionOrNull() is IOException)
        first.saveAdded()
        assertEquals(setOf("a"), catalogue().entries("media").keys)
    }

    /** Files that were removed or left out after they finished do not come back with the finished files. */
    @Test
    fun aFinishedFileThatIsRemovedLeavesNoRow() {
        val first = catalogue()
        publish(first, "a")
        publish(first, "b")
        first.saveAdded()
        first.forget("media", "a")
        assertEquals(setOf("b"), catalogue().entries("media").keys)
        publish(first, "a")
        first.saveAdded()
        first.dropFolder("media")
        assertTrue(catalogue().entries("media").isEmpty())
    }

    /** 10,000 downloads: what the catalogue writes in all, saved every 60 files as in a run of some minutes. */
    @Test
    fun recordingADownloadWritesAboutTwiceItsRows() {
        var bytes = 0L
        val catalogue = Catalogue(file, library, onWritten = { count, _ -> bytes += count })
        val directory = File(catalogue.targetDirectory("media"), "Notes/000 Archive/0000").apply { mkdirs() }
        repeat(10_000) { n ->
            val name = "Note %05d meeting summary.md".format(n)
            File(directory, name).createNewFile()
            catalogue.put("media", FileIdentity("Notes/000 Archive/0000/$name", 2048, "2026-01-01T00:00:00.123456789Z", "6HMU4RS:1", "a".repeat(64)))
            if (n % 60 == 0) catalogue.saveAdded()
        }
        catalogue.flush()
        println("RESULT 10,000 downloads wrote $bytes bytes of catalogue, the file has ${file.length()}")
        assertTrue("$bytes", bytes in file.length()..file.length() * 9 / 4)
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

    /** While set, no write of the catalogue succeeds: the storage is full. */
    private var full = false
    private val noSpace = { target: File, json: JsonObject -> if (full) throw IOException("write failed: ENOSPC (No space left on device)") else writeAtomicJson(target, json) }
    private fun onFullStorage() = Catalogue(file, library, write = noSpace)

    private fun fill() {
        full = true
        assertTrue(added.isDirectory || added.mkdir())
    }

    private fun free() {
        full = false
        if (added.isDirectory) assertTrue(added.delete())
    }

    /** The app frees storage without any to write its catalogue; the write follows, and until then a start drops the rows. */
    @Test
    fun onFullStorageCopiesAreStillRemovedAndTheirRowsFollow() {
        val catalogue = onFullStorage()
        val a = publish(catalogue, "a")
        val b = publish(catalogue, "b")
        publish(catalogue, "kept")
        catalogue.flush()
        fill()
        val new = publish(catalogue, "new")
        assertTrue(runCatching { catalogue.saveAdded() }.isFailure)
        assertTrue(runCatching { catalogue.flush() }.isFailure)

        assertTrue(catalogue.remove("media", "a", selection()) { false })
        catalogue.forget("media", "b")
        assertTrue(catalogue.remove("media", "new", selection()) { false })
        // No file on the phone lacks a row on the storage, so the end of a run is no failure.
        catalogue.save()
        assertFalse(a.exists() || b.exists() || new.exists())
        assertEquals(setOf("kept"), catalogue.entries("media").keys)
        assertEquals(setOf("kept"), catalogue().entries("media").keys)

        publish(catalogue, "other")
        free()
        catalogue.flush()
        assertEquals(setOf("kept", "other"), catalogue().entries("media").keys)
        assertFalse("\"a\"" in file.readText())

        fill()
        publish(catalogue, "last")
        assertTrue(runCatching { catalogue.flush() }.isFailure)
        catalogue.dropFolder("media")
        assertFalse(catalogue.targetDirectory("media").exists())
        assertTrue(catalogue().entries("media").isEmpty())
    }

    /** A start on a full phone, with rows that a killed run added: nothing of them is lost, and copies can go. */
    @Test
    fun onFullStorageAStartKeepsTheRowsOfAKilledRun() {
        val killed = catalogue()
        val a = publish(killed, "a")
        publish(killed, "b")
        killed.saveAdded()
        full = true
        repeat(2) { start ->
            val catalogue = onFullStorage()
            catalogue.recoverMoves(selection())
            assertTrue(catalogue.remove("media", "a", selection()) { false })
            assertFalse("start $start", a.exists())
            assertEquals(setOf("b"), catalogue.entries("media").keys)
        }
        full = false
        onFullStorage().recoverMoves(selection())
        assertFalse(added.exists())
        assertEquals(setOf("b"), catalogue().entries("media").keys)
    }

    /** A rename needs its journal on the storage first: without it the copy stays, also through a cleanup, until there is space. */
    @Test
    fun onFullStorageARenamedFileKeepsItsCopyUntilItCanMove() {
        val catalogue = onFullStorage()
        val old = publish(catalogue, "old")
        val gone = publish(catalogue, "gone")
        catalogue.put("media", identity("gone").copy(blocksHash = "other"))
        catalogue.flush()
        val selection = selection().apply { set("media", "", true) }
        val new = identity("new")
        val index = mapOf("new" to IndexedFile("new", IndexState.FILE, new),
            "old" to IndexedFile("old", IndexState.DELETED), "gone" to IndexedFile("gone", IndexState.DELETED))
        fun read(cleanup: Boolean) = reconcileFolder("media", listOf(RemoteEntry("new", false, 3, 0)), emptySet(), catalogue, selection, cleanup) { names ->
            names.map { index[it] ?: IndexedFile(it, IndexState.ABSENT) }
        }
        fill()
        for (cleanup in listOf(false, true)) {
            val result = read(cleanup)
            assertEquals(listOf("new"), result.pending.map { it.path })
            assertFalse("new" in result.local)
            assertTrue(old.isFile)
        }
        assertFalse(gone.exists())
        assertEquals(setOf("old"), catalogue.entries("media").keys)
        assertEquals(setOf("old"), catalogue().entries("media").keys)

        free()
        assertTrue(read(cleanup = false).pending.isEmpty())
        assertFalse(old.exists())
        assertEquals(setOf("new"), catalogue().entries("media").keys)
    }

    /** A rename made on the phone that could not be journalled leaves nothing behind that would stop a removal. */
    @Test
    fun onFullStorageAFailedRenameChangesNothing() {
        val catalogue = onFullStorage()
        val a = publish(catalogue, "a")
        catalogue.flush()
        fill()
        assertTrue(runCatching { catalogue.moveLocal("media", "a", identity("b"), selection()) }.isFailure)
        assertTrue(a.isFile)
        assertEquals(setOf("a"), catalogue.entries("media").keys)
        assertTrue(catalogue.remove("media", "a", selection()) { false })
        assertFalse(a.exists())
    }

    /** The same when the phone has an older version under the new name: it stays too, and counts as outdated. */
    @Test
    fun onFullStorageARenameOverAnOutdatedCopyWaitsWithBothCopies() {
        val catalogue = onFullStorage()
        val old = publish(catalogue, "old")
        val outdated = publish(catalogue, "new").apply { writeText("two") }
        catalogue.put("media", identity("new").copy(blocksHash = "other"))
        catalogue.flush()
        val selection = selection().apply { set("media", "", true) }
        val index = mapOf("new" to IndexedFile("new", IndexState.FILE, identity("new")), "old" to IndexedFile("old", IndexState.DELETED))
        fun read() = reconcileFolder("media", listOf(RemoteEntry("new", false, 3, 0)), emptySet(), catalogue, selection, cleanup = true) { names ->
            names.map { index[it] ?: IndexedFile(it, IndexState.ABSENT) }
        }
        fill()
        val result = read()
        assertTrue(old.isFile)
        assertEquals("two", outdated.readText())
        assertEquals(mapOf("new" to LocalCopy.OUTDATED), result.local)
        assertEquals(listOf("new"), result.pending.map { it.path })
        free()
        read()
        assertFalse(old.exists())
        assertEquals("one", outdated.readText())
        assertEquals(mapOf("new" to identity("new")), catalogue().entries("media"))
    }

    private class Killed : Error()

    /** What a rename of `old` to `new` on a computer meets in [catalogue]. */
    private fun follow(catalogue: Catalogue, new: FileIdentity = identity("new")) = reconcileFolder(
        "media", listOf(RemoteEntry("new", false, 3, 0)), emptySet(), catalogue, selection().apply { set("media", "", true) }, cleanup = false,
    ) { names ->
        names.map { if (it == "new") IndexedFile(it, IndexState.FILE, new) else IndexedFile(it, IndexState.DELETED) }
    }

    /**
     * `old` was renamed to `new`: the journal is on the storage, and [end] is what comes of the write
     * after it. With [outdated], the phone had an older version under the new name.
     */
    private fun renamed(outdated: Boolean = false, killedBeforeTheMove: Boolean = false, new: FileIdentity = identity("new"), end: () -> Unit = {}): Catalogue {
        var writes = 0
        val catalogue = Catalogue(file, library, write = { target, json ->
            if (writes++ == 2) end()
            writeAtomicJson(target, json)
            if (writes == 2 && killedBeforeTheMove) throw Killed()
        })
        publish(catalogue, "old").setLastModified(1_000_000)
        if (outdated) {
            publish(catalogue, "new").apply { writeText("two") }.setLastModified(2_000_000)
            catalogue.put("media", identity("new").copy(blocksHash = "outdated"))
        }
        catalogue.flush()
        try {
            follow(catalogue, new)
        } catch (_: Killed) {
        }
        return catalogue
    }

    private fun disk(name: String) = File(catalogue().targetDirectory("media"), name)

    /** The next start of the app, with the rows it then knows. */
    private fun restarted() = catalogue().also { it.recoverMoves(selection()) }.entries("media")

    /** A journal that could not be cleared names a file, not whatever its old name holds later. */
    @Test
    fun aMoveThatWasMadeIsNotRepeatedWithAnotherFileOfTheOldName() {
        for (removed in listOf(false, true)) {
            val catalogue = renamed(end = { throw IOException("No space left on device") })
            assertFalse(disk("old").exists())
            if (removed) assertTrue(disk("new").delete())
            // The computer has another file of the old name, which the phone downloads.
            disk("old").writeText("TWO")
            catalogue.put("media", identity("old").copy(blocksHash = "another"))
            val rows = restarted()
            assertEquals("TWO", disk("old").readText())
            assertFalse(rows["old"]?.blocksHash == "hash")
            assertEquals(!removed, disk("new").exists())
            assertEquals(if (removed) null else identity("new"), rows["new"])
            if (!removed) assertEquals("one", disk("new").readText())
            assertEquals(rows, catalogue().entries("media"))
            assertTrue(library.deleteRecursively() && file.delete())
        }
    }

    @Test
    fun aMoveCutShortByAKillIsMadeOnce() {
        for (outdated in listOf(false, true)) for (beforeTheMove in listOf(true, false)) {
            renamed(outdated, killedBeforeTheMove = beforeTheMove, end = { throw Killed() })
            assertEquals(beforeTheMove, disk("old").exists())
            assertEquals(mapOf("new" to identity("new")), restarted())
            assertFalse(disk("old").exists())
            assertEquals("one", disk("new").readText())
            assertTrue(library.deleteRecursively() && file.delete())
        }
    }

    /** The row of a file can change without the file: the journal goes by the file. */
    @Test
    fun aMoveAfterAnUpdateOfTheRowIsRepeated() {
        val new = identity("new").copy(modTime = "2026-12-01T00:00:00Z", version = "v7")
        renamed(killedBeforeTheMove = true, new = new)
        assertEquals(mapOf("new" to new), restarted())
        assertEquals("one", disk("new").readText())
    }

    /** The copy went while its move waited: the older version under the new name is not the renamed file. */
    @Test
    fun aMoveWhoseFileIsGoneIsNotRecorded() {
        renamed(outdated = true, killedBeforeTheMove = true)
        assertTrue(disk("old").delete())
        assertNull(restarted()["new"])
        assertEquals("two", disk("new").readText())
    }

    /** A row for another file of the old name stays when the journalled move ends. */
    @Test
    fun theRowOfAnotherFileOfTheOldNameStays() {
        renamed(killedBeforeTheMove = true)
        disk("old").writeText("TWO")
        val id = checkNotNull(Regex("\"id\":\"([^\"]+)\"").find(file.readText())).groupValues[1]
        added.writeText("""{"id":"$id"}
{"folder":"media","name":"old","size":3,"modTime":"2026-01-01T00:00:00Z","version":"v2","blocksHash":"another"}
""")
        assertEquals(mapOf("old" to identity("old").copy(version = "v2", blocksHash = "another")), restarted())
        assertEquals("TWO", disk("old").readText())
    }

    /** Release 0.8.0 wrote no stamp. */
    @Test
    fun aJournalOfAnEarlierReleaseGoesByTheNames() {
        renamed(killedBeforeTheMove = true)
        file.writeText(file.readText().replace(Regex(",\"stamp\":[0-9]+"), ""))
        assertFalse("stamp" in file.readText())
        assertEquals(mapOf("new" to identity("new")), restarted())
        assertEquals("one", disk("new").readText())
    }

    /** Files deleted or renamed as one folder do not write the catalogue once each. */
    @Test
    fun manyFilesOfAChangeFromThePhoneNeedFewWrites() {
        var writes = 0
        val catalogue = Catalogue(file, library, write = { target, json -> writes++; writeAtomicJson(target, json) })
        for (n in 1..50) publish(catalogue, "Album/$n")
        catalogue.flush()
        writes = 0
        catalogue.moveLocal("media", (1..50).map { "Album/$it" to identity("Moved/$it") }, selection().apply { set("media", "", true) })
        assertEquals(2, writes)
        assertEquals((1..50).map { "Moved/$it" }.toSet(), catalogue().entries("media").keys)
        writes = 0
        for (n in 1..50) catalogue.forget("media", "Moved/$n")
        assertEquals(0, writes)
        assertTrue(catalogue().entries("media").isEmpty())
    }
}
