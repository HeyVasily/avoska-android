package app.avoska.engine

import app.avoska.transfer.NetworkState
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionHoldsTest {
    private val sync = SyncKind.SYNC
    private fun roaming(key: String) = decide(SyncLevels(), NetworkState(metered = true, roaming = true, key = key), local = true)
    private val open = decide(SyncLevels(), NetworkState(metered = false, roaming = false, key = "wifi"), local = true)

    // The levels change between the flows' last emission and the hold: the hold and the dispatch
    // gate read the decision when they decide.
    @Test
    fun theHoldAndTheDispatchGateReadTheDecisionWhenTheyDecide() = runTest {
        var decision = open
        val holds = SessionHolds({ decision })
        decision = roaming("roaming")
        holds.take(sync, SessionMode.LOCAL)
        assertEquals(HeldSession(sync, SessionMode.LOCAL, "roaming"), holds.held.value)
        assertNull(holds.gate(sync, offline = false))
        holds.drop()
        assertNull(holds.held.value)
        holds.take(sync)
        assertEquals(HeldSession(sync), holds.held.value)
        assertEquals(TransferPause.NETWORK, holds.gate(sync, offline = false))
    }

    @Test
    fun aLocalOnlyRunEndsWhenTheDefaultNetworkOrItsLinksChange() = runTest {
        var decision = roaming("roaming")
        val holds = SessionHolds({ decision })
        holds.take(sync, SessionMode.LOCAL)
        decision = roaming("roaming with a new prefix")
        assertEquals(TransferPause.NETWORK, holds.gate(sync, offline = false))
        holds.drop()
        holds.take(sync, SessionMode.LOCAL)
        assertEquals(HeldSession(sync, SessionMode.LOCAL, "roaming with a new prefix"), holds.held.value)
        assertNull(holds.gate(sync, offline = false))
    }

    @Test
    fun aLocalPassKeepsToTheSubnetsTheProbeHeardOnItsNetwork() = runTest {
        var found: LocalFound? = LocalFound("roaming", listOf("192.168.43.0/24"))
        val holds = SessionHolds({ roaming("roaming") }) { found }
        holds.take(sync, SessionMode.LOCAL)
        assertEquals(listOf("192.168.43.0/24"), holds.held.value?.subnets)
        holds.drop()
        // Heard on another network: every local network.
        found = LocalFound("home wifi", listOf("192.168.1.0/24"))
        holds.take(sync, SessionMode.LOCAL)
        assertNull(holds.held.value?.subnets)
    }

    // A drop without a hold leaves the count at zero, so the next Sync still picks its session.
    @Test
    fun anUnbalancedDropNeverLetsTheNextSyncSkipItsSession() = runTest {
        val holds = SessionHolds({ roaming("roaming") })
        holds.drop()
        assertEquals(0, holds.holds.value)
        var counted = 0
        holds.take(sync, SessionMode.LOCAL) { counted = holds.holds.value }
        assertEquals(1, counted)
        assertEquals(HeldSession(sync, SessionMode.LOCAL, "roaming"), holds.held.value)
    }
}
