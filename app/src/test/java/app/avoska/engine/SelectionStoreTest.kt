package app.avoska.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SelectionStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun store(file: File = File(tmp.root, "selection.json")) = SelectionStore(file)

    private fun SelectionStore.kept(folder: String, path: String) = SelectionStore.isKept(rules.value[folder].orEmpty(), path)

    @Test
    fun nothingIsKeptByDefault() {
        val s = store()
        assertFalse(s.kept("media", "a.mkv"))
        assertEquals(emptyMap<String, Map<String, Boolean>>(), s.rules.value)
    }

    @Test
    fun keepingAFolderKeepsEverythingInsideIncludingLaterFiles() {
        val s = store()
        s.set("media", "Series", true)
        assertTrue(s.kept("media", "Series"))
        assertTrue(s.kept("media", "Series/Episode 01.mkv"))
        assertTrue(s.kept("media", "Series/Season 2/new file.mkv"))
        assertFalse(s.kept("media", "Series 2/x.mkv")) // a sibling with the same prefix
        assertFalse(s.kept("other", "Series/Episode 01.mkv"))
    }

    @Test
    fun manyPathsAreDecidedAsOneByOne() {
        val paths = listOf("", "a.mkv", "Series", "Series/1.mkv", "Series/2.mkv", "Series/Season 2", "Series/Season 2/1.mkv", "Series 2/x.mkv")
        for (rules in listOf(
            emptyMap(), mapOf("" to true), mapOf("" to true, "Series" to false, "Series/Season 2" to true),
            mapOf("Series" to true, "Series/2.mkv" to false, "Series/Season 2" to false), mapOf("Series/Season 2/1.mkv" to true),
        )) {
            val expected = paths.map { SelectionStore.isKept(rules, it) }
            assertEquals("$rules", expected, paths.map(SelectionStore.keeper(rules)))
            assertEquals("$rules", expected.reversed(), paths.reversed().map(SelectionStore.keeper(rules)))
        }
    }

    @Test
    fun aFileInsideAKeptFolderCanBeLeftOutAndBackIn() {
        val s = store()
        s.set("media", "Series", true)
        s.set("media", "Series/Episode 02.mkv", false)
        assertFalse(s.kept("media", "Series/Episode 02.mkv"))
        assertTrue(s.kept("media", "Series/Episode 01.mkv"))
        s.set("media", "Series/Episode 02.mkv", true)
        // Back to the folder rule alone: no redundant rule is left.
        assertEquals(mapOf("Series" to true), s.rules.value["media"])
    }

    @Test
    fun choosingAFolderReplacesTheRulesInsideIt() {
        val s = store()
        s.set("media", "Series/Episode 01.mkv", true)
        s.set("media", "Series/Season 2", true)
        s.set("media", "Series", false)
        assertFalse(s.kept("media", "Series/Episode 01.mkv"))
        assertEquals(null, s.rules.value["media"]) // nothing kept, so the folder has no rules
    }

    @Test
    fun selectionSurvivesARestartAndIgnoresACorruptFile() {
        val file = File(tmp.root, "selection.json")
        store(file).apply {
            set("media", "Notes #1 [draft].txt", true)
            set("media", "Series", true)
            set("media", "Series/Episode 02.mkv", false)
        }
        val reloaded = store(file)
        assertTrue(reloaded.kept("media", "Notes #1 [draft].txt"))
        assertTrue(reloaded.kept("media", "Series/Episode 01.mkv"))
        assertFalse(reloaded.kept("media", "Series/Episode 02.mkv"))
        assertFalse(File(file.path + ".tmp").exists())

        file.writeText("{not json")
        assertEquals(emptyMap<String, Map<String, Boolean>>(), store(file).rules.value)
    }

    @Test
    fun removingAFolderDropsItsRules() {
        val file = File(tmp.root, "selection.json")
        val s = store(file)
        s.set("media", "a.mkv", true)
        s.set("photos", "b.jpg", true)
        assertTrue(s.beginFolderRemoval("media"))
        val recovered = store(file)
        assertEquals(setOf("media"), recovered.folderRemovals())
        recovered.set("media", "a.mkv", true)
        assertFalse(recovered.beginRemoval("media", ""))
        assertTrue(recovered.followMove("media", FileIdentity("new.mkv", 1, "t", "v", "h"), "a.mkv", carry = true))
        assertTrue(recovered.snapshot("media").isEmpty())
        recovered.endFolderRemoval("media")
        assertTrue(store(file).folderRemovals().isEmpty())
        assertEquals(setOf("media"), store(file).removedFolders())
        assertEquals(setOf("photos"), store(file).rules.value.keys)
    }

    @Test
    fun anotherFormatVersionIsNotReadAndCountsAsNotIntact() {
        val file = File(tmp.root, "selection.json").apply {
            writeText("""{"version":2,"folders":{"media":{"Series":true}},"manual":{"media":["Series"]}}""")
        }
        val s = store(file)
        assertTrue(s.rules.value.isEmpty())
        assertFalse("nothing may be deleted for being unselected", s.intact)
        assertTrue(store(File(tmp.root, "other.json").apply { writeText("""{"version":3}""") }).intact)
    }

    @Test
    fun aCorruptFileIsSetAsideAtTheNextChangeAndStaysRecognisedAsCorrupt() {
        val file = File(tmp.root, "selection.json").apply { writeText("{not json") }
        val aside = File(tmp.root, "selection.json.unreadable")
        assertFalse(store(file).intact)
        assertEquals("reading changes nothing", "{not json", file.readText())

        store(file).set("media", "Series", true)
        assertEquals("{not json", aside.readText())
        val again = store(file)
        assertTrue("the new choice counts", again.kept("media", "Series"))
        assertFalse("the rest of the selection is still lost", again.intact)
        again.set("media", "Movies", true)
        assertFalse(store(file).intact)
        assertEquals("the lost file is not replaced", "{not json", aside.readText())

        assertTrue(again.lost.value)
        assertTrue(again.confirm())
        val confirmed = store(file)
        assertTrue(again.intact && confirmed.intact)
        assertFalse(again.lost.value || confirmed.lost.value)
        assertTrue(confirmed.kept("media", "Movies"))
    }

    @Test
    fun afterALossTheCopiesOnThePhoneAreSelectedAndABackupAddsItsRules() {
        val file = File(tmp.root, "selection.json").apply { writeText("{not json") }
        val held = mapOf("media" to setOf("Series/1.mkv", "Series/2.mkv"))
        val s = store(file)
        s.keepHeld(held)
        assertTrue(s.kept("media", "Series/1.mkv") && s.kept("media", "Series/2.mkv"))
        // Turned off since: the next start, still before the user confirms, leaves it off.
        assertTrue(s.beginRemoval("media", "Series/2.mkv"))
        val again = store(file)
        again.keepHeld(held)
        assertFalse(again.kept("media", "Series/2.mkv"))

        assertTrue(again.restore("media", mapOf("Series" to true, "Series/1.mkv" to false)))
        assertTrue(again.kept("media", "Series/3.mkv"))
        assertTrue("the phone's own choice wins", again.kept("media", "Series/1.mkv"))
        assertTrue(again.confirm())
        assertFalse("a folder with rules keeps them", again.restore("media", mapOf("Movies" to true)))
        again.keepHeld(mapOf("media" to setOf("Other.mkv")))
        assertFalse(store(file).kept("media", "Other.mkv"))
    }

    @Test
    fun aChoiceMadeAfterALossWinsOverABackupForAllThatIsUnderIt() {
        val file = File(tmp.root, "selection.json").apply { writeText("{not json") }
        store(file).run {
            // Turned off, which leaves no rule: once with its copies removed, once in memory only.
            assertTrue(beginRemoval("media", "Series/2.mkv"))
            set("media", "Talks", false)
            select("media", "Trips", content = null, directory = true)
            assertTrue(beginRemoval("media", "Trips/2024"))
        }
        val s = store(file)
        assertTrue(s.restore("media", mapOf(
            "Series" to true, "Talks/1.mkv" to true, "Trips/1.mkv" to false, "Trips/2024/2.mkv" to true, "Music" to true, "Music/1.mp3" to false,
        )))
        for (kept in listOf(s, store(file))) {
            fun kept(vararg paths: String) = paths.filter { kept.kept("media", it) }
            assertEquals(listOf("Series/1.mkv", "Trips/1.mkv", "Music/2.mp3"), kept(
                "Series/1.mkv", "Series/2.mkv", "Talks/1.mkv", "Trips/1.mkv", "Trips/2024/2.mkv", "Music/1.mp3", "Music/2.mp3",
            ))
        }
        assertTrue(s.confirm())
        assertFalse("nothing but the selection stays", "chosen" in file.readText())
    }

    /** Such as a file with a change from the phone that waits: its copy stays, and its removal is done. */
    @Test
    fun aFileTurnedOffAfterALossStaysOffWhenItsCopyStays() {
        val file = File(tmp.root, "selection.json").apply { writeText("{not json") }
        val held = mapOf("media" to setOf("Series/1.mkv", "Series/2.mkv"))
        store(file).run {
            keepHeld(held)
            assertTrue(beginRemoval("media", "Series/2.mkv"))
            endRemoval("media", "Series/2.mkv")
        }
        val again = store(file)
        again.keepHeld(held)
        assertFalse(again.kept("media", "Series/2.mkv"))
        assertTrue(again.kept("media", "Series/1.mkv"))
    }

    @Test
    fun aLostFileThatCannotBeSetAsideStaysAndTheChoicesHoldInMemory() {
        val file = File(tmp.root, "selection.json").apply { writeText("{not json") }
        // A directory in the way of the copy.
        File(tmp.root, "selection.json.unreadable/x").mkdirs()
        val s = store(file)
        s.set("media", "Series", true)
        assertTrue(s.kept("media", "Series"))
        assertFalse(s.saved)
        assertFalse(s.beginRemoval("media", "Series"))
        assertFalse(s.confirm())
        assertTrue(s.lost.value)
        assertEquals("{not json", file.readText())
    }

    @Test
    fun aMoveKeepsTheSelectionAndAnOlderManualListIsIgnored() {
        val file = File(tmp.root, "selection.json")
        file.writeText("""{"version":3,"folders":{"media":{"Series":true}},"manual":{"media":["Series"]}}""")
        val s = store(file)
        assertTrue(s.intact)
        s.set("media", "Series/episode", false)
        s.set("media", "Series/episode", true)
        assertTrue(s.followMove("media", FileIdentity("Archive/episode", 1, "t", "v", "h"), "Series/episode", carry = true))

        val reloaded = store(file)
        assertTrue(reloaded.kept("media", "Series/other"))
        assertTrue(reloaded.kept("media", "Archive/episode"))
        assertFalse(reloaded.kept("media", "Archive/future"))
        assertFalse("manual" in file.readText())
    }

    @Test
    fun aFileWithoutRemovalsLoadsAndARemovalIsJournalledWithItsRule() {
        val file = File(tmp.root, "selection.json").apply {
            writeText("""{"version":3,"folders":{"media":{"Series":true}},"manual":{"media":["Series"]}}""")
        }
        val s = store(file)
        assertEquals(emptyMap<String, Set<String>>(), s.removals())
        assertTrue(s.beginRemoval("media", "Series/Episode 01.mkv"))

        val reloaded = store(file)
        assertEquals(mapOf("media" to setOf("Series/Episode 01.mkv")), reloaded.removals())
        assertFalse(reloaded.kept("media", "Series/Episode 01.mkv"))
        assertTrue(reloaded.kept("media", "Series/Episode 02.mkv"))
        // A folder removal replaces the journalled roots inside it.
        assertTrue(reloaded.beginRemoval("media", "Series"))
        assertEquals(mapOf("media" to setOf("Series")), store(file).removals())

        reloaded.endRemoval("media", "Series")
        assertEquals(emptyMap<String, Set<String>>(), store(file).removals())
        assertEquals(null, store(file).rules.value["media"])
    }

    @Test
    fun severalFilesAreDeselectedAndJournalledTogetherOrNotAtAll() {
        val file = File(tmp.root, "selection.json")
        val s = store(file)
        s.set("media", "Series", true)
        val season = listOf("Series/Episode 01.mkv", "Series/Episode 02.mkv")
        // A failed write leaves every file selected and nothing journalled.
        assertTrue(File(file.path + ".tmp").mkdir())
        assertFalse(s.beginRemovals("media", season))
        assertTrue(season.all { s.kept("media", it) })
        assertEquals(emptyMap<String, Set<String>>(), store(file).removals())
        assertTrue(File(file.path + ".tmp").delete())

        assertTrue(s.beginRemovals("media", season))
        val reloaded = store(file)
        assertEquals(mapOf("media" to season.toSet()), reloaded.removals())
        assertTrue(season.none { reloaded.kept("media", it) })
        // Only those files: the rest of the folder, and files added to it later, stay selected.
        assertTrue(reloaded.kept("media", "Series/Episode 03.mkv"))
        assertTrue(reloaded.kept("media", "Series/Season 2/Episode 01.mkv"))
    }

    @Test
    fun aLargeAlbumIsJournalledInOnePassWhileOtherCallsKeepGoing() {
        val file = File(tmp.root, "selection.json")
        val s = store(file)
        s.set("media", "Album", true)
        val photos = (1..12_000).map { "Album/photo $it.jpg" }
        var slowest = 0L
        var done = false
        val batch = Thread {
            assertTrue(s.beginRemovals("media", photos))
            done = true
        }
        batch.start()
        // Another selection action meanwhile, as a Keep tap does through the engine.
        while (batch.isAlive) {
            val start = System.nanoTime()
            s.folderRemovals()
            slowest = maxOf(slowest, System.nanoTime() - start)
        }
        batch.join()
        assertTrue(done)
        assertTrue("a call waited ${slowest / 1_000_000} ms", slowest < 1_000_000_000L)
        val reloaded = store(file)
        assertEquals(photos.toSet(), reloaded.removals()["media"])
        assertTrue(photos.none { reloaded.kept("media", it) })
        assertTrue("the album's other photos stay selected", reloaded.kept("media", "Album/photo 12001.jpg"))
    }

    @Test
    fun aBatchKeepsInheritedChoicesAndCoversNestedPaths() {
        val file = File(tmp.root, "selection.json")
        val s = store(file)
        s.set("media", "Series", true)
        s.set("media", "Series/Season 2", false)
        s.set("media", "Series/Season 2/e1.mkv", true)
        assertTrue(s.beginRemovals("media", listOf("Series/Season 1", "Series/Season 1/e1.mkv", "Series/Season 2/e1.mkv")))
        val reloaded = store(file)
        // A requested path inside another requested path is covered by it.
        assertEquals(setOf("Series/Season 1", "Series/Season 2/e1.mkv"), reloaded.removals()["media"])
        // Season 2 was already off, so its file needs no rule of its own.
        assertEquals(mapOf("Series" to true, "Series/Season 2" to false, "Series/Season 1" to false), reloaded.rules.value["media"])
        assertTrue(reloaded.kept("media", "Series/Season 3/e1.mkv"))
    }

    @Test
    fun aPathIsAtOrUnderAnyOfSeveralRoots() {
        val roots = setOf("Series/Season 1", "a.mkv")
        assertTrue("Series/Season 1/e.mkv".isAtOrUnderAny(roots))
        assertTrue("a.mkv".isAtOrUnderAny(roots))
        assertFalse("Series/Season 10/e.mkv".isAtOrUnderAny(roots))
        assertFalse("Series".isAtOrUnderAny(roots))
        assertTrue("anything".isAtOrUnderAny(setOf("")))
    }

    @Test
    fun aRemovalOfSomethingNotSelectedIsStillJournalled() {
        val file = File(tmp.root, "selection.json")
        val s = store(file)
        assertTrue(s.beginRemoval("media", "left over.mkv"))
        assertEquals(mapOf("media" to setOf("left over.mkv")), store(file).removals())
    }

    @Test
    fun aFailedJournalWriteChangesNothing() {
        val file = File(tmp.root, "selection.json")
        val s = store(file)
        s.set("media", "a.mkv", true)
        assertTrue(File(file.path + ".tmp").mkdir())
        assertFalse(s.beginRemoval("media", "a.mkv"))
        assertTrue(s.kept("media", "a.mkv"))
        assertEquals(emptyMap<String, Set<String>>(), s.removals())
        s.set("media", "a.mkv", false)
        assertFalse(s.saved)
        assertFalse(s.kept("media", "a.mkv"))
    }

    @Test
    fun aCorruptFileHasNoRemovals() {
        val file = File(tmp.root, "selection.json").apply { writeText("""{"version":3,"removing":{"media":""") }
        assertEquals(emptyMap<String, Set<String>>(), store(file).removals())
    }
}
