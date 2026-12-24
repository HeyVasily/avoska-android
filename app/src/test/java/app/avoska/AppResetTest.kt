package app.avoska

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class AppResetTest {
    @get:Rule val tmp = TemporaryFolder()

    private val marker get() = File(tmp.root, "reset")

    /** [clears]: what Android answers; each call is recorded with the marker it found. */
    private inner class Phone(private val clears: () -> Boolean = { true }, private val deletes: () -> Unit = {}) : AppReset.Phone {
        val calls = mutableListOf<String>()
        override var wasReset = false

        override fun requestBackup() { calls += "backup" }

        override fun clear(): Boolean {
            calls += "clear ${marker.readText()}"
            return clears()
        }

        override fun deleteData() {
            calls += "delete"
            deletes()
        }
    }

    @Test
    fun theMarkerAndTheBackupRequestGoBeforeTheClear() {
        val phone = Phone()
        assertEquals(ResetOutcome.STARTED, AppReset(marker, phone).start())
        assertEquals(listOf("backup", "clear 1"), phone.calls)
        assertTrue(phone.wasReset)
        assertTrue(marker.exists())
    }

    @Test
    fun aRefusedClearLeavesEverythingAsItWas() {
        for (refusal in listOf({ false }, { throw SecurityException() })) for (before in listOf(false, true)) {
            val phone = Phone(refusal).apply { wasReset = before }
            assertEquals(ResetOutcome.UNCHANGED, AppReset(marker, phone).start())
            assertEquals(before, phone.wasReset)
            assertFalse(marker.exists())
            assertTrue(AppReset(marker, phone).resume())
            assertFalse("delete" in phone.calls)
        }
    }

    @Test
    fun withoutAMarkerNothingIsCleared() {
        val phone = Phone()
        val nowhere = File(tmp.root, "missing/reset")
        assertEquals(ResetOutcome.UNCHANGED, AppReset(nowhere, phone).start())
        assertFalse(phone.wasReset)
        assertTrue(AppReset(nowhere, phone).resume())
        assertEquals(emptyList<String>(), phone.calls)
    }

    @Test
    fun anInterruptedClearRepeatsOnceThenTheAppDeletesItsData() {
        AppReset(marker, Phone()).start()
        val phone = Phone()
        assertFalse("Android clears again", AppReset(marker, phone).resume())
        assertEquals(listOf("backup", "clear 2"), phone.calls)
        assertTrue(phone.wasReset)
        assertTrue("the app goes on", AppReset(marker, phone).resume())
        assertEquals(listOf("backup", "clear 2", "backup", "delete"), phone.calls)
        assertFalse(marker.exists())
        assertTrue(AppReset(marker, phone).resume())
        assertEquals(4, phone.calls.size)
    }

    @Test
    fun aRepeatThatAndroidRefusesOrAnUnreadableMarkerDeletesTheDataAtOnce() {
        for ((text, clears) in listOf("1" to false, "x" to true)) {
            marker.writeText(text)
            val phone = Phone({ clears })
            assertTrue(AppReset(marker, phone).resume())
            assertEquals("delete", phone.calls.last())
            assertFalse(marker.exists())
        }
    }

    /** Files in the directory can then be written, not deleted; [content]: nor written. */
    private fun lock(content: Boolean) {
        assertTrue(tmp.root.setWritable(false))
        if (content) assertTrue(marker.setWritable(false))
    }

    @After
    fun unlock() {
        tmp.root.setWritable(true)
    }

    @Test
    fun aMarkerThatCannotBeDeletedIsEmptied() {
        val refused = Phone({ lock(content = false); false })
        assertEquals(ResetOutcome.UNCHANGED, AppReset(marker, refused).start())
        assertFalse(refused.wasReset)
        assertEquals("", marker.readText())
        val next = Phone()
        assertTrue(AppReset(marker, next).resume())
        assertEquals("nothing is cleared", emptyList<String>(), next.calls)

        // The same after the app deleted its data: the next start does not delete it again.
        unlock()
        marker.writeText("2")
        lock(content = false)
        assertTrue(AppReset(marker, next).resume())
        assertTrue(AppReset(marker, next).resume())
        assertEquals(1, next.calls.count { it == "delete" })
        unlock()
        assertTrue(AppReset(marker, next).resume())
        assertFalse(marker.exists())
    }

    @Test
    fun aRefusedResetThatCannotBeTakenBackIsAnnounced() {
        val phone = Phone({ lock(content = true); false })
        assertEquals(ResetOutcome.AT_NEXT_START, AppReset(marker, phone).start())
        assertTrue("the backup knows of the coming reset", phone.wasReset)
        unlock()
        assertFalse(AppReset(marker, Phone()).resume())
    }

    @Test
    fun theMarkerStaysUntilAllDataIsDeleted() {
        marker.writeText("2")
        assertThrows(IOException::class.java) { AppReset(marker, Phone(deletes = { throw IOException() })).resume() }
        assertTrue(marker.exists())
        assertTrue(AppReset(marker, Phone()).resume())
        assertFalse(marker.exists())
    }

    @Test
    fun deletingTheDataKeepsOnlyAndroidsOwnDirectories() {
        val outside = tmp.newFile("outside")
        val data = tmp.newFolder("data")
        for (name in listOf("files/syncthing/key.pem", "files/library/a/b.txt", "no_backup/work.db", "shared_prefs/x.xml", "cache/c/d", "code_cache/e", "lib/f.so")) {
            File(data, name).apply { parentFile!!.mkdirs() }.writeText("x")
        }
        Files.createSymbolicLink(File(data, "files/link").toPath(), outside.toPath())
        deleteAppData(data)
        assertEquals(setOf("cache", "code_cache", "lib", "lib/f.so"), data.walk().filter { it != data }.map { it.toRelativeString(data) }.toSet())
        assertTrue(outside.exists())
    }
}
