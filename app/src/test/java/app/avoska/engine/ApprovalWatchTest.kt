package app.avoska.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class ApprovalWatchTest {
    private fun connected(id: String, name: String? = null) = SyncthingEvent("DeviceConnected", device = id, deviceName = name)
    private fun disconnected(id: String) = SyncthingEvent("DeviceDisconnected", device = id)
    private fun configured(id: String) = SyncthingEvent("ClusterConfigReceived", device = id)
    private fun awaiting(vararg events: SyncthingEvent) = ApprovalWatch().reduce(events.toList()).awaiting

    @Test
    fun aComputerThatClosesBeforeItsClusterConfigurationAwaitsApprovalUntilItSendsOne() {
        assertEquals(emptySet<String>(), awaiting(connected(A)))
        val refused = ApprovalWatch().reduce(listOf(connected(A), disconnected(A)))
        assertEquals(setOf(A), refused.awaiting)
        // It stays found while Syncthing dials it again, and through the approval's own connection.
        assertEquals(setOf(A), refused.reduce(listOf(connected(A), disconnected(A), connected(A, "PC"))).awaiting)
        assertEquals(emptySet<String>(), refused.reduce(listOf(connected(A, "PC"), configured(A))).awaiting)
        assertEquals(setOf(A), refused.reduce(listOf(connected(B), configured(B), disconnected(B))).awaiting)
    }

    @Test
    fun aCloseAfterTheClusterConfigurationOrOfAComputerThatNamesItselfIsNoRefusal() {
        assertEquals(emptySet<String>(), awaiting(connected(A), configured(A), disconnected(A)))
        assertEquals(emptySet<String>(), awaiting(connected(A, "PC"), disconnected(A)))
        // A further connection of a connected computer, whose own name is empty.
        assertEquals(emptySet<String>(), awaiting(connected(A), configured(A), connected(A), disconnected(A)))
        assertEquals(emptySet<String>(), awaiting(disconnected(A)))
    }

    private companion object {
        const val A = "A"
        const val B = "B"
    }
}
