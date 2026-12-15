package app.avoska.player

import app.avoska.engine.FileRef
import app.avoska.engine.OpenTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PlaybackPositionsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val minute = 60_000L
    private val id = "12:700:1790000000.123456789"

    @Test
    fun aVideoResumesAfterARestartAndAnotherFileStartsOver() {
        val file = File(tmp.root, "positions.json")
        PlaybackPositions(file).apply {
            set(id, 20 * minute, 45 * minute)
            write()
        }
        val reopened = PlaybackPositions(file)
        assertEquals(20 * minute, reopened.get(id))
        assertEquals(0L, reopened.get("13:700:1790000000.123456789"))
        val opened = OpenTarget(File("Episode 1.mkv"), "Episode 1.mkv", ref = FileRef("media", "Episode 1.mkv"))
        assertNull("a removed file does not open", opened.published { null })
    }

    @Test
    fun aVideoWatchedToTheEndStartsFromTheBeginning() {
        val positions = PlaybackPositions(null)
        positions.set(id, 44 * minute, 45 * minute)
        assertEquals("a minute is left", 44 * minute, positions.get(id))
        positions.set(id, 45 * minute - 2_000, 45 * minute)
        assertEquals("the last seconds count as watched", 0L, positions.get(id))
        positions.set(id, 20_000, 30_000)
        assertEquals("a short clip is not over 10 seconds before its end", 20_000L, positions.get(id))
    }

    @Test
    fun theOldestPositionsGoFirstAndADamagedFileIsReplaced() {
        val file = File(tmp.root, "positions.json").apply { writeText("{\"a\":") }
        val positions = PlaybackPositions(file)
        repeat(PlaybackPositions.LIMIT) { positions.set("video $it", 1_000, null) }
        positions.set("video 0", 2_000, null)
        positions.set("new", 1_000, null)
        positions.write()
        file.writeText(file.readText().replaceFirst("{", "{\"negative\":-1,\"text\":\"x\","))
        val reopened = PlaybackPositions(file)
        assertEquals("an invalid position is dropped alone", 0L, reopened.get("negative"))
        assertEquals("watched again, so not the oldest", 2_000L, reopened.get("video 0"))
        assertEquals(0L, reopened.get("video 1"))
        assertEquals(1_000L, reopened.get("new"))
    }
}
