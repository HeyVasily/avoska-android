package app.avoska.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class RemovalsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val library get() = File(tmp.root, "library")
    private val staging = FakeStaging()

    /** A fresh set of objects over the same files, as after a process restart. */
    private inner class Engine(failSelectionWrites: Boolean = false, guarded: (String) -> Set<String>? = { emptySet() }) {
        var catalogueWrites = 0
        var selectionWrites = 0
        /** Runs once, right after the next catalogue write: something the user does meanwhile. */
        var afterCatalogueWrite: (() -> Unit)? = null
        val selection = SelectionStore(File(tmp.root, "selection.json")) { file, json ->
            selectionWrites++
            if (failSelectionWrites) throw IOException("the process died before this write")
            writeAtomicJson(file, json)
        }
        val catalogue = Catalogue(File(tmp.root, "catalogue.json"), library) { file, json ->
            catalogueWrites++
            writeAtomicJson(file, json)
            afterCatalogueWrite?.also { afterCatalogueWrite = null }?.invoke()
        }
        val removals = Removals(selection, catalogue, staging, guarded = guarded)

        /** Many copies with one catalogue write. */
        fun publishAll(names: List<String>): List<File> = names.map { name ->
            checkNotNull(catalogue.localPath(FileRef(FOLDER, name))).also { file ->
                file.parentFile?.mkdirs()
                file.writeText("copy")
                catalogue.put(FOLDER, FileIdentity(name, 4, "2026-01-01T00:00:00Z", "v1", "hash-$name"))
            }
        }.also { catalogue.flush() }

        fun publish(name: String): File = checkNotNull(catalogue.localPath(FileRef(FOLDER, name))).also { file ->
            file.parentFile?.mkdirs()
            file.writeText("copy")
            catalogue.put(FOLDER, FileIdentity(name, 4, "2026-01-01T00:00:00Z", "v1", "hash-$name"))
            catalogue.flush()
        }

        fun held() = catalogue.entries(FOLDER).keys

        /** A copy on disk that no catalogue row records. */
        fun untracked(name: String): File = checkNotNull(catalogue.localPath(FileRef(FOLDER, name))).also { file ->
            file.parentFile?.mkdirs()
            file.writeText("copy")
        }
    }

    @Test
    fun aDeselectedCopyPublishedJustBeforeTheProcessDiedIsRemovedAtStart() {
        val before = Engine()
        before.selection.set(FOLDER, "Kept", true)
        before.selection.set(FOLDER, "Late", true)
        // The transfer published Late/one.mkv after its deselect, then died before recording it.
        before.selection.set(FOLDER, "Late", false)
        val late = before.untracked("Late/one.mkv")
        val kept = before.untracked("Kept/two.mkv")

        assertTrue(Engine().removals.recover(listOf(FOLDER)))
        assertFalse(late.exists())
        assertTrue("an untracked copy that is still selected stays", kept.exists())
    }

    @Test
    fun aFileWithAnUnfinishedChangeFromThePhoneSurvivesItsDirectoryCleanup() {
        val before = Engine()
        before.selection.set(FOLDER, "Album", true)
        val renamed = before.publish("Album/a.jpg")
        val other = before.publish("Album/b.jpg")
        assertTrue(before.selection.beginRemoval(FOLDER, "Album"))

        val after = Engine(guarded = { setOf("Album/a.jpg") })
        after.removals.recover(listOf(FOLDER))
        assertTrue(renamed.exists())
        assertFalse(other.exists())
        assertEquals(setOf("Album/a.jpg"), after.held())
    }

    @Test
    fun whileTheQueueOfChangesIsUnreadableNothingIsRemoved() {
        val before = Engine()
        before.selection.set(FOLDER, "Album", true)
        val copy = before.publish("Album/a.jpg")
        val untracked = before.untracked("Late/one.mkv")
        assertTrue(before.selection.beginRemoval(FOLDER, "Album"))

        val after = Engine(guarded = { null })
        assertFalse(after.removals.recover(listOf(FOLDER)))
        assertTrue(copy.exists())
        assertTrue(untracked.exists())
        assertEquals("the journal waits for a readable queue", mapOf(FOLDER to setOf("Album")), after.selection.removals())
    }

    @Test
    fun withoutAnIntactSelectionNothingUntrackedIsRemoved() {
        val copy = Engine().untracked("one.mkv")
        File(tmp.root, "selection.json").writeText("{not json")
        assertTrue(Engine().removals.recover(listOf(FOLDER)))
        assertTrue(copy.exists())
        File(tmp.root, "selection.json").delete()
        assertTrue(Engine().removals.recover(listOf(FOLDER)))
        assertTrue(copy.exists())
    }

    @Test
    fun afterTheSelectionIsLostNoPartialDownloadIsDiscardedForNotBeingSelected() {
        File(tmp.root, "selection.json").writeText("{not json")
        fun partial() = StagedFile(FOLDER, "Series/one.mkv", 10, busy = false)
        // Twice: also after a choice and a restart.
        repeat(2) {
            staging.parts.clear()
            staging.parts += listOf(partial(), StagedFile(FOLDER, "deleted.mkv", 1, busy = false))
            val engine = Engine()
            engine.selection.set(FOLDER, "Movies", true)
            engine.removals.discardUnkept(FOLDER)
            assertEquals(2, staging.parts.size)
            engine.removals.sweep(FOLDER) { setOf("deleted.mkv") }
            assertEquals(listOf(partial()), staging.parts)
        }
        // What the user turns off goes all the same.
        val engine = Engine()
        assertTrue(engine.selection.beginRemoval(FOLDER, "Series"))
        assertTrue(engine.removals.finish(FOLDER, "Series"))
        assertTrue(staging.parts.isEmpty())
    }

    @Test
    fun aRemovalInterruptedAfterTheJournalFinishesAtTheNextStart() {
        val before = Engine()
        before.selection.set(FOLDER, "Series", true)
        val one = before.publish("Series/one.mkv")
        val two = before.publish("Series/two.mkv")
        staging.parts += StagedFile(FOLDER, "Series/three.mkv", 10, busy = false)
        assertTrue(before.selection.beginRemoval(FOLDER, "Series"))

        // The process dies here: nothing is deleted yet.
        val after = Engine()
        assertEquals(setOf("Series/one.mkv", "Series/two.mkv"), after.held())
        assertTrue(after.removals.recover())
        assertFalse(one.exists())
        assertFalse(two.exists())
        assertEquals(emptySet<String>(), Engine().held())
        assertEquals(emptyMap<String, Set<String>>(), Engine().selection.removals())
        assertEquals(listOf(listOf("Series/three.mkv")), staging.discarded)
    }

    @Test
    fun aGroupRemovalInterruptedAfterItsJournalFinishesExactlyThoseFilesAtTheNextStart() {
        val before = Engine()
        before.selection.set(FOLDER, "Series", true)
        val one = before.publish("Series/one.mkv")
        val two = before.publish("Series/two.mkv")
        val nested = before.publish("Series/Season 2/one.mkv")
        // Selected, still waiting for its download.
        before.selection.set(FOLDER, "Series/three.mkv", true)
        assertTrue(before.selection.beginRemovals(FOLDER, listOf("Series/one.mkv", "Series/two.mkv")))

        // The process dies here: nothing is deleted yet.
        val after = Engine()
        assertEquals(mapOf(FOLDER to setOf("Series/one.mkv", "Series/two.mkv")), after.selection.removals())
        assertTrue(after.removals.recover())
        assertFalse(one.exists())
        assertFalse(two.exists())
        assertTrue("a nested group's file stays", nested.exists())
        val restarted = Engine()
        assertEquals(setOf("Series/Season 2/one.mkv"), restarted.held())
        assertEquals(emptyMap<String, Set<String>>(), restarted.selection.removals())
        assertTrue(restarted.removals.isKept(FOLDER, "Series/three.mkv"))
        assertTrue(restarted.removals.isKept(FOLDER, "Series/Season 2/one.mkv"))
    }

    @Test
    fun aGroupCleanupThatDiesMidwayFinishesTheRestAtTheNextStart() {
        val before = Engine()
        before.selection.set(FOLDER, "Album", true)
        val names = (1..6).map { "Album/photo $it.jpg" }
        val photos = before.publishAll(names)
        val kept = before.publishAll(listOf("Album/photo 7.jpg")).single()
        assertTrue(before.selection.beginRemovals(FOLDER, names))
        // The cleanup deleted three files, each before its row, then the process died.
        photos.take(3).forEach { assertTrue(it.delete()) }

        val after = Engine()
        assertEquals(names.toSet(), after.selection.removals()[FOLDER])
        assertTrue(after.removals.recover())
        assertTrue(photos.none { it.exists() })
        assertTrue(kept.exists())
        assertEquals(setOf("Album/photo 7.jpg"), Engine().held())
        assertEquals(emptyMap<String, Set<String>>(), Engine().selection.removals())
    }

    @Test
    fun aFileDeselectedAgainDuringAnOlderCleanupStaysJournalledAndGoesAtTheNextStart() {
        val before = Engine()
        before.selection.set(FOLDER, "Album", true)
        val (a, b) = before.publishAll(listOf("Album/a.jpg", "Album/b.jpg"))
        assertTrue(before.selection.beginRemovals(FOLDER, listOf("Album/a.jpg", "Album/b.jpg")))
        // Kept again before its cleanup ran, so this cleanup spares it.
        before.selection.set(FOLDER, "Album/a.jpg", true)
        // Deselected again while the cleanup saves the catalogue; its own cleanup never runs.
        before.afterCatalogueWrite = { assertTrue(before.selection.beginRemoval(FOLDER, "Album/a.jpg")) }
        before.removals.finishAll(FOLDER, listOf("Album/a.jpg", "Album/b.jpg"))
        assertTrue(a.exists())
        assertFalse(b.exists())
        assertEquals(mapOf(FOLDER to setOf("Album/a.jpg")), Engine().selection.removals())

        val after = Engine()
        assertTrue(after.removals.recover(listOf(FOLDER)))
        assertFalse(a.exists())
        assertEquals(emptySet<String>(), Engine().held())
        assertEquals(emptyMap<String, Set<String>>(), Engine().selection.removals())
    }

    @Test
    fun aGroupCleanupThatDiesBeforeClearingItsJournalRepeatsHarmlessly() {
        val before = Engine()
        before.selection.set(FOLDER, "Album", true)
        val names = (1..3).map { "Album/photo $it.jpg" }
        val photos = before.publishAll(names)
        assertTrue(before.selection.beginRemovals(FOLDER, names))
        // Everything is deleted and the catalogue saved, but the journal write never lands.
        val dying = Engine(failSelectionWrites = true)
        assertEquals(names.toSet(), dying.removals.finishAll(FOLDER, names))
        assertTrue(photos.none { it.exists() })

        val after = Engine()
        assertEquals(names.toSet(), after.selection.removals()[FOLDER])
        assertTrue(after.removals.recover())
        assertEquals(emptySet<String>(), Engine().held())
        assertEquals(emptyMap<String, Set<String>>(), Engine().selection.removals())
    }

    @Test
    fun aLargeGroupCleanupSavesEachFileOnce() {
        val engine = Engine()
        engine.selection.set(FOLDER, "Album", true)
        val names = (1..12_000).map { "Album/photo $it.jpg" }
        val photos = engine.publishAll(names)
        assertTrue(engine.selection.beginRemovals(FOLDER, names))
        engine.catalogueWrites = 0
        engine.selectionWrites = 0

        assertEquals(names.toSet(), engine.removals.finishAll(FOLDER, names))
        assertEquals(1, engine.catalogueWrites)
        assertEquals(1, engine.selectionWrites)
        assertTrue(photos.none { it.exists() })
        assertEquals(emptySet<String>(), Engine().held())
        assertEquals(emptyMap<String, Set<String>>(), Engine().selection.removals())
    }

    @Test
    fun aRowWhoseFileWasAlreadyUnlinkedIsDroppedAndTheRestRemoved() {
        val before = Engine()
        val one = before.publish("one.mkv")
        val two = before.publish("two.mkv")
        assertTrue(before.selection.beginRemoval(FOLDER, ""))
        // The process died after one unlink, before the catalogue flush.
        assertTrue(one.delete())

        val after = Engine()
        assertEquals(setOf("two.mkv"), after.held())
        assertTrue(after.removals.recover())
        assertFalse(two.exists())
        assertEquals(emptySet<String>(), Engine().held())
    }

    @Test
    fun aChildSelectedAgainBeforeTheRemovalRunsIsSpared() {
        val engine = Engine()
        engine.selection.set(FOLDER, "Series", true)
        val one = engine.publish("Series/one.mkv")
        val two = engine.publish("Series/two.mkv")
        staging.parts += StagedFile(FOLDER, "Series/one.mkv", 10, busy = false)
        assertTrue(engine.selection.beginRemoval(FOLDER, "Series"))
        engine.selection.set(FOLDER, "Series/one.mkv", true)

        assertTrue(engine.removals.finish(FOLDER, "Series"))
        assertTrue(one.isFile)
        assertFalse(two.exists())
        assertEquals(setOf("Series/one.mkv"), Engine().held())
        assertTrue(staging.discarded.isEmpty())
    }

    @Test
    fun aFailedUnlinkKeepsTheJournalForTheNextStart() {
        val engine = Engine()
        val one = engine.publish("dir/one.mkv")
        val dir = checkNotNull(one.parentFile)
        assertTrue(dir.setWritable(false))
        try {
            assumeTrue("needs a user that file permissions bind", !dir.canWrite())
            assertTrue(engine.selection.beginRemoval(FOLDER, "dir"))
            assertFalse(engine.removals.finish(FOLDER, "dir"))
            assertTrue(one.isFile)
            assertEquals(mapOf(FOLDER to setOf("dir")), Engine().selection.removals())
        } finally {
            dir.setWritable(true)
        }
        val after = Engine()
        assertTrue(after.removals.recover())
        assertFalse(one.exists())
        assertEquals(emptyMap<String, Set<String>>(), Engine().selection.removals())
    }

    @Test
    fun busyPartsStayAndUnkeptPartsAreDiscardedAfterACancel() {
        val engine = Engine()
        engine.selection.set(FOLDER, "keep.mkv", true)
        staging.parts += listOf(
            StagedFile(FOLDER, "keep.mkv", 10, busy = false),
            StagedFile(FOLDER, "drop.mkv", 10, busy = true),
            StagedFile("other", "drop.mkv", 10, busy = false),
        )
        engine.removals.discardUnkept(FOLDER)
        assertEquals(listOf(listOf("drop.mkv")), staging.discarded)
        assertEquals(listOf("drop.mkv"), staging.skipped)
    }

    @Test
    fun theSessionSweepDropsUnselectedAndDeletedPartsAndKeepsUnknownOnes() {
        val staged = listOf(
            StagedFile(FOLDER, "kept.mkv", 1, busy = false),
            StagedFile(FOLDER, "deleted.mkv", 1, busy = false),
            StagedFile(FOLDER, "unselected.mkv", 1, busy = false),
            StagedFile(FOLDER, "running.mkv", 1, busy = true),
        )
        val kept = setOf("kept.mkv", "deleted.mkv", "running.mkv")
        assertEquals(
            listOf("deleted.mkv", "unselected.mkv"),
            Removals.sweepNames(staged, { it in kept }, tombstoned = setOf("deleted.mkv", "running.mkv")),
        )

        val engine = Engine()
        engine.selection.set(FOLDER, "kept.mkv", true)
        staging.parts += staged
        engine.removals.sweep(FOLDER) { names -> names.filter { it == "deleted.mkv" }.toSet() }
        assertEquals(listOf(listOf("deleted.mkv", "unselected.mkv")), staging.discarded)
        assertEquals(listOf(true), staging.orphanSweeps)
    }

    private class FakeStaging : Staging {
        val parts = mutableListOf<StagedFile>()
        val discarded = mutableListOf<List<String>>()
        val skipped = mutableListOf<String>()
        val orphanSweeps = mutableListOf<Boolean>()

        override fun stagedFiles(target: File): List<StagedFile> = parts.toList()

        override fun discardStaged(target: File, folderId: String, names: List<String>, orphans: Boolean): List<String> {
            if (orphans) orphanSweeps += true
            val busy = parts.filter { it.folderId == folderId && it.name in names && it.busy }.map { it.name }
            skipped += busy
            discarded += names
            parts.removeAll { it.folderId == folderId && it.name in names && !it.busy }
            return busy
        }
    }

    private companion object {
        const val FOLDER = "media"
    }
}
