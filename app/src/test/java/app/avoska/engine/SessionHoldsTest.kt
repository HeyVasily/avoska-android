package app.avoska.engine

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionHoldsTest {
    private val sync = SyncKind.SYNC
    private val wifi = SyncPolicy(blocked = false, localNetwork = "wifi")
    private val any = SyncPolicy(blocked = false)

    // On metered Wi-Fi with a local and an internet peer, the setting changes from Any to Wi-Fi.
    // Both allow the Sync, but only Wi-Fi needs a local-only session. No flow has published the
    // change when the Sync takes its hold and dispatches: both read the inputs then.
    @Test
    fun theHoldAndTheDispatchGateReadThePolicyWhenTheyDecide() = runTest {
        var policy = any
        val holds = SessionHolds { policy }
        policy = wifi
        holds.take(sync)
        assertEquals(HeldSession(sync, "wifi"), holds.held.value)
        assertNull(holds.gate(sync, offline = false))
        policy = any
        assertEquals(TransferPause.NETWORK, holds.gate(sync, offline = false))
        holds.drop()
        assertNull(holds.held.value)
        holds.take(sync)
        assertEquals(HeldSession(sync), holds.held.value)
    }

    @Test
    fun aLocalOnlyRunEndsWhenTheDefaultNetworkOrItsLinksChange() = runTest {
        var policy = wifi
        val holds = SessionHolds { policy }
        holds.take(sync)
        policy = wifi.copy(localNetwork = "wifi with a new prefix")
        assertEquals(TransferPause.NETWORK, holds.gate(sync, offline = false))
        policy = wifi.copy(localNetwork = "cellular")
        assertEquals(TransferPause.NETWORK, holds.gate(sync, offline = false))
        holds.drop()
        holds.take(sync)
        assertEquals(HeldSession(sync, "cellular"), holds.held.value)
        assertNull(holds.gate(sync, offline = false))
    }

    // A drop without a hold leaves the count at zero, so the next Sync still picks its session.
    @Test
    fun anUnbalancedDropNeverLetsTheNextSyncSkipItsSession() = runTest {
        val holds = SessionHolds { wifi }
        holds.drop()
        assertEquals(0, holds.holds.value)
        var counted = 0
        holds.take(sync) { counted = holds.holds.value }
        assertEquals(1, counted)
        assertEquals(HeldSession(sync, "wifi"), holds.held.value)
    }
}
