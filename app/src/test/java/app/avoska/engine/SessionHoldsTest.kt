package app.avoska.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        val holds = SessionHolds({ policy }) {}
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
        val holds = SessionHolds({ policy }) {}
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

    // A starting device is removed and paired again while a local-only Sync runs. The change
    // waits until that run ended and the session runs without local-only mode; a new local-only
    // Sync waits until the change is written. Download now is not held up.
    @Test
    fun removingAndPairingADeviceAgainHappensOutsideTheLocalOnlySession() = runTest {
        var wakes = 0
        val holds = SessionHolds({ wifi }) { wakes++ }
        val sessionLocalOnly = MutableStateFlow(false)
        val events = mutableListOf<String>()
        holds.take(sync)
        sessionLocalOnly.value = true

        val change = launch {
            holds.changeDevices(sessionLocalOnly.map { !it }) {
                events += "remove computer"
                events += "pair computer"
            }
        }
        runCurrent()
        assertEquals(1, wakes)
        assertEquals(TransferPause.NETWORK, holds.gate(sync, offline = false))
        assertTrue(events.isEmpty())

        // The paused run releases its hold; the local-only Syncthing is still stopping.
        holds.drop()
        runCurrent()
        assertTrue(events.isEmpty())
        val next = launch {
            holds.take(sync)
            events += "local-only Sync"
        }
        runCurrent()
        assertTrue(events.isEmpty())

        sessionLocalOnly.value = false
        runCurrent()
        assertEquals(listOf("remove computer", "pair computer", "local-only Sync"), events)
        assertEquals(HeldSession(sync, "wifi"), holds.held.value)
        change.join()
        next.join()

        // Download now joins or takes a normal session while a change waits.
        holds.drop()
        sessionLocalOnly.value = true
        val waiting = launch { holds.changeDevices(sessionLocalOnly.map { !it }) { events += "remove computer" } }
        runCurrent()
        holds.take(SyncKind.SINGLE_DOWNLOAD)
        assertEquals(HeldSession(SyncKind.SINGLE_DOWNLOAD), holds.held.value)
        sessionLocalOnly.value = false
        runCurrent()
        assertEquals("remove computer", events.last())
        waiting.join()
    }
}
