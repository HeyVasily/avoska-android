package app.avoska.transfer

import app.avoska.SyncNetwork
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncJobReplacementTest {
    @Test
    fun aWaitingSyncGetsTheNetworkItNeedsNow() {
        assertEquals(SyncNetwork.WIFI, syncJobReplacement("ANY", SyncNetwork.WIFI, waiting = true))
        assertEquals(SyncNetwork.ANY, syncJobReplacement("WIFI", SyncNetwork.ANY, waiting = true))
    }

    @Test
    fun aJobAndroidHoldsWithTheNeededNetworkStays() {
        for (network in SyncNetwork.entries) {
            assertEquals(network.name, null, syncJobReplacement(network.name, network, waiting = true))
        }
    }

    @Test
    fun aFinishedOrRunningSyncIsNeverScheduledAgain() {
        // Session shutdown after a finished Sync changes the needed network while its job is still registered.
        assertEquals(null, syncJobReplacement("ANY", SyncNetwork.WIFI, waiting = false))
        assertEquals(null, syncJobReplacement(null, SyncNetwork.WIFI, waiting = true))
        assertEquals(null, syncJobReplacement("WIFI", SyncNetwork.OFF, waiting = true))
    }
}
