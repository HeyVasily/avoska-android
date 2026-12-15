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
    fun anIndexIsCurrentOnceOneComputersExchangeOnItsPresentConnectionIsQuiet() {
        val quiet = INDEX_QUIET_MILLIS
        fun configured(device: String) = SyncthingEvent("ClusterConfigReceived", device)
        fun index(device: String) = SyncthingEvent("RemoteIndexUpdated", device)
        val both = indexActivityAfterEvents(emptyMap(), listOf(configured("A"), configured("B")), 1_000)
        assertEquals(false, indexesQuiet(both, 999 + quiet))
        // B keeps sending; A is quiet, which is enough.
        val busy = indexActivityAfterEvents(both, listOf(index("B")), 999 + quiet)
        assertEquals(true, indexesQuiet(busy, 1_000 + quiet))

        // A reconnects: its earlier exchange does not count, nor does an index before the new configuration.
        val again = indexActivityAfterEvents(
            mapOf("A" to 1_000L), listOf(SyncthingEvent("DeviceDisconnected", "A"), SyncthingEvent("DeviceConnected", "A"), index("A")), 9_000,
        )
        assertEquals(false, indexesQuiet(again, 9_000 + quiet))
        assertEquals(true, indexesQuiet(indexActivityAfterEvents(again, listOf(configured("A")), 10_000), 10_000 + quiet))
    }
}
