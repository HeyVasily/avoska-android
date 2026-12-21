package app.avoska.transfer

import app.avoska.engine.NetworkLevel
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncJobReplacementTest {
    @Test
    fun aWaitingSyncGetsTheNetworkItNeedsNow() {
        assertEquals(NetworkLevel.WIFI, syncJobReplacement("EVERYWHERE", NetworkLevel.WIFI, waiting = true))
        assertEquals(NetworkLevel.EVERYWHERE, syncJobReplacement("WIFI", NetworkLevel.EVERYWHERE, waiting = true))
    }

    @Test
    fun aJobAndroidHoldsWithTheNeededNetworkStays() {
        for (network in NetworkLevel.entries) {
            assertEquals(network.name, null, syncJobReplacement(network.name, network, waiting = true))
        }
    }

    @Test
    fun aFinishedOrRunningSyncIsNeverScheduledAgain() {
        // Session shutdown after a finished Sync changes the needed network while its job is still registered.
        assertEquals(null, syncJobReplacement("EVERYWHERE", NetworkLevel.WIFI, waiting = false))
        assertEquals(null, syncJobReplacement(null, NetworkLevel.WIFI, waiting = true))
    }
}
