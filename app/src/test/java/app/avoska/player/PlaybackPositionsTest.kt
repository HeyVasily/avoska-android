package app.avoska.player

import app.avoska.engine.FileIdentity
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
    private val episode = FileIdentity("Episode 1.mkv", 700, "2026-12-01T10:00:00Z", "v1", "hash-1")
    private val id = episode.contentId!!

    @Test
    fun aRenamedVideoResumesAfterARestartAndAnUpdatedOneStartsOver() {
        val file = File(tmp.root, "positions.json")
        PlaybackPositions(file).apply {
            set(id, 20 * minute, 45 * minute)
            write()
        }
        val reopened = PlaybackPositions(file)
        assertEquals(20 * minute, reopened.get(episode.copy(name = "Series/Episode 1.mkv", version = "v2").contentId!!))
        assertEquals(0L, reopened.get(episode.copy(blocksHash = "hash-2").contentId!!))
        val ref = FileRef("media", episode.name)
        val opened = OpenTarget(File(episode.name), episode.name, contentId = id, ref = ref)
        val updated = opened.copy(contentId = episode.copy(blocksHash = "hash-2").contentId)
        assertEquals("a restored player opens the update", updated, opened.published { updated.takeIf { _ -> it == ref } })
        assertNull("a removed file does not open", opened.published { null })
        assertNull("without a hash the content is unknown", episode.copy(blocksHash = "").contentId)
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
