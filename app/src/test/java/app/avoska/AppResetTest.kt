package app.avoska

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
        assertTrue(AppReset(marker, phone).start())
        assertEquals(listOf("backup", "clear 1"), phone.calls)
        assertTrue(phone.wasReset)
        assertTrue(marker.exists())
    }

    @Test
    fun aRefusedClearLeavesEverythingAsItWas() {
        for (refusal in listOf({ false }, { throw SecurityException() })) for (before in listOf(false, true)) {
            val phone = Phone(refusal).apply { wasReset = before }
            assertFalse(AppReset(marker, phone).start())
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
        assertFalse(AppReset(nowhere, phone).start())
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
        for ((text, clears) in listOf("1" to false, "" to true, "x" to true)) {
            marker.writeText(text)
            val phone = Phone({ clears })
            assertTrue(AppReset(marker, phone).resume())
            assertEquals("delete", phone.calls.last())
            assertFalse(marker.exists())
        }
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
