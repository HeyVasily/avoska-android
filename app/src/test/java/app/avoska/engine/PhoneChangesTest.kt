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

class PhoneChangesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val file get() = File(tmp.root, "changes.json")
    private fun store() = PhoneChanges(file, File(tmp.root, "outbox"))

    private fun rename(from: String, to: String, folder: String = "media") =
        PhoneChange("", folder, PhoneChange.Kind.RENAME, from = from, to = to)

    @Test
    fun entriesSurviveARestartAndGuardBothNames() {
        val s = store()
        val entry = s.add(rename("a/b.mkv", "c/b.mkv")).getOrThrow()
        s.update(entry.id) { it.copy(state = PhoneChange.State.CONFIRMED, result = FileIdentity("c/b.mkv", 3, "2026-12-16T10:00:00Z", "v", "h")) }

        val again = store()
        assertTrue(again.intact)
        assertEquals(listOf(entry.copy(state = PhoneChange.State.CONFIRMED, result = FileIdentity("c/b.mkv", 3, "2026-12-16T10:00:00Z", "v", "h"))), again.changes.value)
        assertEquals(mapOf("media" to setOf("a/b.mkv", "c/b.mkv")), again.guarded())
        assertEquals(emptySet<String>(), again.guarded("other"))
    }

    @Test
    fun theReasonAChangeWasNotSentSurvivesARestart() {
        val s = store()
        val entry = s.add(rename("a.mkv", "b.mkv")).getOrThrow()
        val problem = ChangeProblem(ChangeProblem.Reason.NO_SPACE, neededBytes = 300, freeBytes = 100)
        s.update(entry.id) { it.copy(failures = 1, problem = problem) }
        assertEquals(problem, store().changes.value.single().problem)

        // Release 0.8.0 counted failures without a reason; a later release may name one this one does not know.
        val saved = file.readText()
        for ((known, reason) in listOf("\"problem\"" to null, "\"no_space\"" to ChangeProblem.Reason.OTHER)) {
            assertTrue(known in saved)
            file.writeText(saved.replace(known, "\"unknown\""))
            val old = store()
            assertTrue(old.intact)
            assertEquals(1, old.changes.value.single().failures)
            assertEquals(reason, old.changes.value.single().problem?.reason)
        }
    }

    @Test
    fun aFolderChangeSurvivesARestartAndGuardsEverythingInsideAtBothEnds() {
        val s = store()
        val entry = s.add(PhoneChange("", "media", PhoneChange.Kind.RENAME, from = "Trip", to = "Archive/Trip", directory = true,
            files = listOf("a.jpg", "Day 2/b.jpg"), dirs = listOf("Day 2", "empty"))).getOrThrow()
        val results = listOf(FileIdentity("Archive/Trip/a.jpg", 3, "2026-12-16T10:00:00Z", "v", "h"))
        s.update(entry.id) { it.copy(state = PhoneChange.State.CONFIRMED, results = results) }

        val again = store().changes.value.single()
        assertEquals(entry.copy(state = PhoneChange.State.CONFIRMED, results = results), again)
        assertEquals(listOf("Trip/a.jpg" to "Archive/Trip/a.jpg", "Trip/Day 2/b.jpg" to "Archive/Trip/Day 2/b.jpg"), again.moves)
        assertTrue(store().guarded("media")!!.containsAll(listOf("Trip", "Trip/empty", "Trip/Day 2/b.jpg", "Archive/Trip", "Archive/Trip/a.jpg")))
    }

    @Test
    fun aFolderChangeAndAChangeInsideItExcludeEachOther() {
        val folder = PhoneChange("", "media", PhoneChange.Kind.DELETE, from = "Trip", directory = true, files = listOf("a.jpg"))
        val s = store()
        s.add(rename("Trip/b.jpg", "b.jpg")).getOrThrow()
        assertEquals(ChangeRefusal.PENDING_CHANGE, (s.add(folder).exceptionOrNull() as PhoneChanges.RefusedChange).refusal)

        val t = PhoneChanges(File(tmp.root, "other.json"), File(tmp.root, "outbox"))
        t.add(folder).getOrThrow()
        for (change in listOf(rename("TRIP/new.jpg", "x.jpg"), PhoneChange("", "media", PhoneChange.Kind.NEW, to = "trip/new.jpg"))) {
            assertEquals(ChangeRefusal.PENDING_CHANGE, (t.add(change).exceptionOrNull() as PhoneChanges.RefusedChange).refusal)
        }
        assertEquals(true, t.underRoot("media", "trip/new.jpg"))
        assertEquals(false, t.underRoot("media", "Trips/new.jpg"))
    }

    @Test
    fun aFolderTakesAChangeOnlyWithEveryFileCurrentOnThePhone() {
        fun file(path: String) = RemoteEntry(path, false, 4, 0)
        val tree = listOf(RemoteEntry("Trip", true, 0, 0), file("Trip/a.jpg"), RemoteEntry("Trip/Day 2", true, 0, 0), file("Trip/Day 2/b.jpg"), file("Other.jpg"))
        val names = listOf("Trip/a.jpg", "Trip/Day 2/b.jpg")
        val held = names.associateWith { FileIdentity(it, 4, "2026-01-01T00:00:00Z", "v", "h") }
        val local = names.associateWith { LocalCopy.CURRENT }
        val rules = mapOf("Trip" to true)

        assertEquals(FolderContent(listOf("a.jpg", "Day 2/b.jpg"), listOf("Day 2"), 8), FolderContent.of(tree, local, held, rules, "Trip"))
        assertNull("outdated", FolderContent.of(tree, local + ("Trip/a.jpg" to LocalCopy.OUTDATED), held, rules, "Trip"))
        assertNull("only on a computer", FolderContent.of(tree, local - "Trip/a.jpg", held - "Trip/a.jpg", rules, "Trip"))
        assertNull("not selected", FolderContent.of(tree, local, held, rules + ("Trip/Day 2" to false), "Trip"))
        assertNull("no file", FolderContent.of(tree, local, held, rules, "Trip/Day 2/none"))
    }

    @Test
    fun aSecondChangeOfAQueuedNameIsRefusedIgnoringCase() {
        val s = store()
        s.add(rename("a.mkv", "b.mkv")).getOrThrow()
        for (change in listOf(rename("A.MKV", "x.mkv"), rename("y.mkv", "B.mkv"), PhoneChange("", "media", PhoneChange.Kind.DELETE, from = "b.mkv"))) {
            val refusal = (s.add(change).exceptionOrNull() as PhoneChanges.RefusedChange).refusal
            assertEquals(ChangeRefusal.PENDING_CHANGE, refusal)
        }
        assertTrue(s.add(rename("a.mkv", "b.mkv", folder = "other")).isSuccess)
    }

    @Test
    fun namesAnIgnoreLineCannotHoldAreRefusedAlsoAsOldNames() {
        for (bad in listOf("x\n!/a.mkv", "a.mkv ", " a.mkv", "a\u0001.mkv", "a\u007f.mkv")) {
            val refusal = (store().add(PhoneChange("", "media", PhoneChange.Kind.DELETE, from = bad)).exceptionOrNull() as PhoneChanges.RefusedChange).refusal
            assertEquals(bad, ChangeRefusal.INVALID_NAME, refusal)
        }
        // A computer's name that Windows refuses can still be deleted or renamed.
        assertTrue(store().add(PhoneChange("", "media", PhoneChange.Kind.RENAME, from = "a:b?.mkv", to = "ab.mkv")).isSuccess)
    }

    @Test
    fun aChangeTheQueueCouldNotReadAgainIsRefusedAndTheQueueStaysReadable() {
        val s = store()
        val good = s.add(rename("a.mkv", "b.mkv")).getOrThrow()
        val bad = listOf(
            rename("c.mkv", "c.mkv"),
            rename("Trip", "Archive").copy(directory = true),
            rename("d.mkv", "e.mkv").copy(files = listOf("x")),
            PhoneChange("", "media", PhoneChange.Kind.DELETE, from = "f.mkv", to = "g.mkv"),
            PhoneChange("", "media", PhoneChange.Kind.NEW, from = "h.mkv", to = "i.mkv"),
        )
        for (change in bad) {
            assertEquals("$change", ChangeRefusal.INVALID_NAME, (s.add(change).exceptionOrNull() as? PhoneChanges.RefusedChange)?.refusal)
            assertFalse("$change", s.replace(good.id, listOf(change)))
            assertFalse("$change", s.update(good.id) { change.copy(id = it.id) })
        }
        val again = store()
        assertTrue(again.intact)
        assertEquals(listOf(good), again.changes.value)
    }

    @Test
    fun anAttemptSurvivesARestart() {
        val s = store()
        val entry = s.add(rename("a.mkv", "b.mkv")).getOrThrow()
        assertFalse(entry.attempted)
        assertTrue(s.update(entry.id) { it.copy(attempted = true, phoneIds = listOf("PHONE", "KEPT")) })
        assertTrue(store().get(entry.id)!!.attempted)
        assertEquals(listOf("PHONE", "KEPT"), store().get(entry.id)!!.phoneIds)
    }

    @Test
    fun namesAComputerCannotCreateAreRefused() {
        for (bad in listOf("", "/a", "a/", "a//b", "../a", "a/./b", "con", "Com1.txt", "lpt9.mkv", "a.", "a ", "a?b", "a:b", "a\\b",
            "a|b", "a\"b", "a<b", "a*b", "tab\there", "line\nbreak", ".stignore", ".stfolder/x", "d/.syncthing.x.tmp", "~syncthing~x", "d/~syncthing~x")) {
            assertEquals(bad, ChangeRefusal.INVALID_NAME, PhoneChanges.nameProblem(bad))
        }
        for (good in listOf("a.mkv", "[1080p] x {1}.mkv", "dir/sub/a b.mkv", "Console.txt", "com10.txt", ".hidden",
            // Syncthing announces the files of such a folder.
            "~syncthing~d/x", ".syncthing.e/f/x")) {
            assertNull(good, PhoneChanges.nameProblem(good))
        }
        val refusal = (store().add(PhoneChange("", "media", PhoneChange.Kind.NEW, to = "a?.mkv")).exceptionOrNull() as PhoneChanges.RefusedChange).refusal
        assertEquals(ChangeRefusal.INVALID_NAME, refusal)
    }

    @Test
    fun anUnreadableQueueGuardsUnknownPathsAndAcceptsNothing() {
        file.writeText("{")
        File(tmp.root, "outbox").mkdirs()
        val orphan = File(tmp.root, "outbox/123").apply { writeText("only copy") }
        val s = store()
        assertFalse(s.intact)
        assertNull(s.guarded())
        assertNull(s.guarded("media"))
        assertTrue(s.add(rename("a", "b")).isFailure)
        assertTrue(orphan.exists())
        assertEquals("{", file.readText())
    }

    @Test
    fun outboxFilesWithoutAnEntryAreKeptAndListed() {
        val s = store()
        val entry = s.add(PhoneChange("", "media", PhoneChange.Kind.NEW, to = "n.mkv", state = PhoneChange.State.COPYING)).getOrThrow()
        s.outbox.mkdirs()
        s.outboxFile(entry.id).writeText("new")
        val orphan = File(s.outbox, "lost").apply { writeText("orphan") }
        assertEquals(listOf(orphan), s.orphans())
        assertTrue(s.remove(entry.id))
        assertFalse(s.outboxFile(entry.id).exists())
        assertTrue(orphan.exists())
    }

    @Test
    fun aFailedWriteKeepsTheEntryAndItsOutboxFile() {
        var fail = false
        val s = PhoneChanges(file, File(tmp.root, "outbox")) { f, json -> if (fail) throw IOException("disk") else writeAtomicJson(f, json) }
        val entry = s.add(PhoneChange("", "media", PhoneChange.Kind.NEW, to = "n.mkv")).getOrThrow()
        s.outbox.mkdirs()
        s.outboxFile(entry.id).writeText("new")
        fail = true
        assertFalse(s.remove(entry.id))
        assertTrue(s.outboxFile(entry.id).exists())
        assertEquals(listOf(entry), store().changes.value)
    }

    /** Release 0.8.0 queued the name as another app gave it, which Syncthing never announces. */
    @Test
    fun aDecomposedDestinationInAnOlderQueueIsComposed() {
        val same = """{"id":"3","folder":"media","kind":"rename","from":"caf\u00e9.txt","to":"cafe\u0301.txt","size":1,"state":"queued"}"""
        file.writeText("""{"version":1,"changes":[
            {"id":"1","folder":"media","kind":"new","to":"cafe\u0301.mkv","size":1,"state":"queued","attempted":true},
            {"id":"2","folder":"media","kind":"rename","from":"Trip","to":"E\u0301te\u0301","size":1,"state":"queued","directory":true,"files":["a.jpg"],"dirs":[]},
            $same]}""")
        val s = store()
        assertTrue(s.intact)
        assertEquals(listOf("caf\u00e9.mkv", "\u00c9t\u00e9"), s.changes.value.take(2).map { it.to })
        assertEquals("\u00c9t\u00e9/a.jpg", s.changes.value[1].moves.single().second)
        // Composed, a rename to its own name would be no change, and would make the queue unreadable.
        assertEquals("cafe\u0301.txt", s.changes.value[2].to)
    }

    @Test
    fun conflictNamesFollowSyncthing() {
        val millis = java.text.SimpleDateFormat("yyyyMMdd-HHmmss").parse("20261216-101112")!!.time
        assertEquals("d/a.sync-conflict-20261216-101112-ABCDEFG.mkv", PhoneChanges.conflictName("d/a.mkv", millis, "ABCDEFG"))
        assertEquals("noext.sync-conflict-20261216-101112-ABCDEFG", PhoneChanges.conflictName("noext", millis, "ABCDEFG"))
        assertEquals(".hidden.sync-conflict-20261216-101112-ABCDEFG", PhoneChanges.conflictName(".hidden", millis, "ABCDEFG"))
    }
}
