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
    fun anAttemptSurvivesARestart() {
        val s = store()
        val entry = s.add(rename("a.mkv", "b.mkv")).getOrThrow()
        assertFalse(entry.attempted)
        assertTrue(s.update(entry.id) { it.copy(attempted = true) })
        assertTrue(store().get(entry.id)!!.attempted)
    }

    @Test
    fun namesAComputerCannotCreateAreRefused() {
        for (bad in listOf("", "/a", "a/", "a//b", "../a", "a/./b", "con", "Com1.txt", "lpt9.mkv", "a.", "a ", "a?b", "a:b", "a\\b",
            "a|b", "a\"b", "a<b", "a*b", "tab\there", "line\nbreak", ".stignore", ".stfolder/x", "d/.syncthing.x.tmp")) {
            assertEquals(bad, ChangeRefusal.INVALID_NAME, PhoneChanges.nameProblem(bad))
        }
        for (good in listOf("a.mkv", "[1080p] x {1}.mkv", "dir/sub/a b.mkv", "Console.txt", "com10.txt", ".hidden")) {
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

    @Test
    fun conflictNamesFollowSyncthing() {
        val millis = java.text.SimpleDateFormat("yyyyMMdd-HHmmss").parse("20261216-101112")!!.time
        assertEquals("d/a.sync-conflict-20261216-101112-ABCDEFG.mkv", PhoneChanges.conflictName("d/a.mkv", millis, "ABCDEFG"))
        assertEquals("noext.sync-conflict-20261216-101112-ABCDEFG", PhoneChanges.conflictName("noext", millis, "ABCDEFG"))
        assertEquals(".hidden.sync-conflict-20261216-101112-ABCDEFG", PhoneChanges.conflictName(".hidden", millis, "ABCDEFG"))
    }
}
