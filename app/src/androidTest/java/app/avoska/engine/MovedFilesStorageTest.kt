package app.avoska.engine

import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.syncthing.bridge.Bridge
import java.io.File
import java.io.RandomAccessFile
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A deletion renames its file between the library and Syncthing's folder: here on the app's own
 * storage, with less room than the file needs. The bridge is stopped, as at a start after a kill.
 */
@RunWith(AndroidJUnit4::class)
class MovedFilesStorageTest {
    private val root = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "moved-files-test")
    private val inLibrary = File(root, "library/x/Films/a.mkv")
    private val inFolder = File(root, "folders/x/Films/a.mkv")
    private val filler = File(root, "filler")
    private val ends = ByteArray(4096) { (it * 31).toByte() }

    @Before
    fun aFileInTheLibrary() {
        root.deleteRecursively()
        listOf(inLibrary, inFolder).forEach { assertTrue(it.parentFile!!.mkdirs()) }
        RandomAccessFile(inLibrary, "rw").use { file ->
            Os.posix_fallocate(file.fd, 0, SIZE)
            file.write(ends)
            file.seek(SIZE - ends.size)
            file.write(ends)
            file.fd.sync()
        }
    }

    @After
    fun freeTheStorage() {
        root.deleteRecursively()
    }

    @Test
    fun aFileLargerThanTheFreeSpaceGoesToTheFolderAndBack() {
        val inode = Os.stat(inLibrary.path).st_ino
        RandomAccessFile(filler, "rw").use { Os.posix_fallocate(it.fd, 0, root.usableSpace - SIZE / 2) }
        assertTrue("${root.usableSpace} bytes are free", root.usableSpace < SIZE)

        val time = Os.stat(inLibrary.path).st_mtim.run { tv_sec * 1_000_000_000 + tv_nsec }
        // As the bridge moves it in; a kill now leaves the file there, with this journal.
        Os.rename(inLibrary.path, inFolder.path)
        val home = File(root, "syncthing").apply { mkdirs() }
        File(home, "phone-change.json").writeText(
            """{"version":2,"id":"1","folder":"x","kind":"delete","from":"Films/a.mkv","paths":["Films/a.mkv"],"dirs":["Films"],""" +
                """"dir":"folders/x","moved":[{"path":"Films/a.mkv","source":"library/x/Films/a.mkv","size":$SIZE,"time":$time}]}""",
        )
        // The directory it left can be gone by then.
        assertTrue(inLibrary.parentFile!!.delete())
        waitUntil("Syncthing is stopped", 60_000) { !Bridge.running() }
        BridgeProcess.restoreMoved(home, "[]")

        assertFalse(inFolder.exists())
        assertEquals("the file was moved, not copied", inode, Os.stat(inLibrary.path).st_ino)
        assertEquals(SIZE, inLibrary.length())
        RandomAccessFile(inLibrary, "r").use { file ->
            for (at in listOf(0L, SIZE - ends.size)) {
                val read = ByteArray(ends.size)
                file.seek(at)
                file.readFully(read)
                assertArrayEquals(ends, read)
            }
        }
    }

    private companion object {
        const val SIZE = 128L shl 20
    }
}
