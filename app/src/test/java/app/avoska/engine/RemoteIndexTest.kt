package app.avoska.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** What Syncthing's index answers when it holds [entries], for a fake process. */
internal fun remoteIndex(entries: List<RemoteEntry>, known: String?): RemoteIndex? =
    RemoteIndex(entries.toString(), entries).takeUnless { it.revision == known }

class RemoteIndexTest {
    /** The page of the bridge's TestListPageFormat. */
    private val page = "010002c3a900010002062f612e747874ac02f6a1abfef962000302c3a80000".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val entries = listOf(
        RemoteEntry("é", true, 0, -1), RemoteEntry("é/a.txt", false, 300, 1_700_000_000_123), RemoteEntry("é/è", false, 0, 0),
    )

    private fun read(count: Long, vararg pages: ByteArray?) = pages.iterator().let { left ->
        RemoteIndex.read("r", count) { if (left.hasNext()) left.next() else null }
    }

    @Test
    fun readsEveryPageOfTheBridge() {
        assertEquals(entries, read(3, page).entries)
        assertEquals(entries + entries, read(6, page, page, byteArrayOf()).entries)
        assertTrue(read(0).entries.isEmpty())
        val long = "x".repeat(300)
        val wide = byteArrayOf(0, 0, 0xac.toByte(), 2) + long.toByteArray() + byteArrayOf(5, 6)
        assertEquals(listOf(RemoteEntry(long, false, 5, 3)), read(1, wide).entries)
    }

    @Test
    fun aListThatIsNotWholeIsNone() {
        for (cut in 1 until page.size) {
            assertThrows("$cut bytes", IOException::class.java) { read(3, page.copyOf(cut)) }
        }
        assertThrows(IOException::class.java) { read(4, page) }
        assertThrows(IOException::class.java) { read(2, page) }
        assertThrows(IOException::class.java) { read(6, page) }
        assertThrows(IOException::class.java) { read(-1) }
        assertThrows(IOException::class.java) { read(3, byteArrayOf(7) + page) }
        // A path that shares more than the one before it has.
        assertThrows(IOException::class.java) { read(1, byteArrayOf(0, 1, 0, 0, 0)) }
        val failure = IOException("syncthing is not running")
        assertEquals(failure, runCatching { RemoteIndex.read("r", 6) { throw failure } }.exceptionOrNull())
    }
}
