package app.avoska.engine

import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import org.junit.Assert.assertEquals
import org.junit.Test

class FolderConnectionsTest {
    @Test
    fun aPeerHandoffKeepsTheOriginalDeadlineWhileAtLeastOneFolderPeerIsConnected() {
        val clock = TestTimeSource()
        val peers = mapOf("movies" to listOf("A", "B"))
        val started = clock.markNow()
        clock += 29.seconds
        val now = clock.markNow()
        val connectB = SyncthingEvent("DeviceConnected", "B")
        val disconnectA = SyncthingEvent("DeviceDisconnected", "A")

        fun elapsed(vararg events: SyncthingEvent) = folderTimesAfterEvents(
            peers, setOf("A", "unrelated"), mapOf("movies" to started), events.toList(), now,
        )["movies"]?.elapsedNow()

        assertEquals(29.seconds, elapsed(connectB, disconnectA))
        assertEquals(0.seconds, elapsed(disconnectA, connectB))
        assertEquals(null, elapsed(disconnectA, SyncthingEvent("DeviceConnected", "other")))
    }

    @Test
    fun theIndexIsCurrentOnceAConnectedComputersExchangeIsQuiet() {
        val quiet = INDEX_QUIET_MILLIS
        assertEquals(true, indexesQuiet(setOf("A", "B"), setOf("B"), 1_000, 1_000 + quiet))
        assertEquals(false, indexesQuiet(setOf("A", "B"), setOf("B"), 1_000, 999 + quiet))
        // A cluster configuration from a computer that is no longer connected does not count.
        assertEquals(false, indexesQuiet(setOf("A"), setOf("B"), 1_000, 1_000 + quiet))
        assertEquals(false, indexesQuiet(emptySet(), emptySet(), null, quiet))
    }
}
