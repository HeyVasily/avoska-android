package app.avoska.engine

import app.avoska.engine.TransferClass.CHANGES
import app.avoska.engine.TransferClass.LARGE
import app.avoska.transfer.NetworkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OneTimeAllowanceTest {
    private val mobile = NetworkState(metered = true, roaming = false, key = "mobile")
    private val other = NetworkState(metered = true, roaming = false, key = "other")
    private val roaming = NetworkState(metered = true, roaming = true, key = "roaming")
    private val levels = SyncLevels(NetworkLevel.WIFI, NetworkLevel.WIFI)
    private val sync = TransferRequest(SyncKind.SYNC)

    /** What a Sync may carry over the internet on [network], by the levels and the allowance. */
    private fun OneTimeAllowance.internet(network: NetworkState, kind: SyncKind? = SyncKind.SYNC) =
        decide(levels, network, local = false, override(kind, network)).internet

    @Test
    fun theUsersPermissionEndsWithItsSyncAndNotBefore() {
        val allowance = OneTimeAllowance(levels)
        allowance.allow(setOf(LARGE), mobile.key)
        allowance.transfer(TransferState())
        assertEquals(setOf(CHANGES, LARGE), allowance.internet(mobile))
        allowance.transfer(TransferState(TransferPhase.STARTING, sync))
        allowance.transfer(TransferState(TransferPhase.RUNNING, sync))
        // A pause, by the user or for the network, keeps the Sync and its permission.
        allowance.transfer(TransferState(TransferPhase.PAUSED, sync))
        assertEquals(setOf(CHANGES, LARGE), allowance.internet(mobile))
        allowance.transfer(TransferState(TransferPhase.RUNNING, sync))
        allowance.transfer(TransferState())
        assertEquals(emptySet<TransferClass>(), allowance.internet(mobile))
    }

    @Test
    fun anotherNetworkOrAChangeOfTheLevelsEndsThePermission() {
        val allowance = OneTimeAllowance(levels)
        allowance.allow(setOf(CHANGES), mobile.key)
        allowance.network(mobile.key)
        allowance.levels(levels)
        assertEquals(setOf(CHANGES), allowance.internet(mobile))
        allowance.network(other.key)
        allowance.network(mobile.key)
        assertEquals(emptySet<TransferClass>(), allowance.internet(mobile))

        allowance.allow(setOf(CHANGES), mobile.key)
        allowance.levels(levels.copy(largeBytes = SyncLevels.LARGE_SIZES.first()))
        assertEquals(emptySet<TransferClass>(), allowance.internet(mobile))
    }

    @Test
    fun anAutomaticRunNeverGetsAPermission() {
        val allowance = OneTimeAllowance(levels)
        allowance.allow(setOf(CHANGES, LARGE), mobile.key)
        allowance.visible(true)
        allowance.hold()
        assertNull(allowance.override(SyncKind.UPDATE, mobile))
        assertEquals(emptySet<TransferClass>(), allowance.internet(mobile, SyncKind.UPDATE))
    }

    @Test
    fun aScreensHoldAllowsChangesOnAnyNetworkOnlyWhileAvoskaIsOnScreen() {
        val allowance = OneTimeAllowance(levels)
        val release = allowance.hold()
        assertEquals(emptySet<TransferClass>(), allowance.internet(mobile, kind = null))
        allowance.visible(true)
        assertEquals(setOf(CHANGES), allowance.internet(mobile, kind = null))
        assertEquals(setOf(CHANGES), allowance.internet(mobile))
        // Roaming too, without a question; large files keep their level and automatic runs get nothing.
        assertEquals(setOf(CHANGES), allowance.internet(roaming, kind = null))
        assertEquals(setOf(CHANGES), allowance.internet(roaming))
        assertNull(allowance.override(SyncKind.UPDATE, roaming))
        // Leaving the foreground ends it, coming back resumes it while the screen is open.
        allowance.visible(false)
        assertEquals(emptySet<TransferClass>(), allowance.internet(mobile, kind = null))
        assertEquals(emptySet<TransferClass>(), allowance.internet(roaming))

        allowance.visible(true)
        val second = allowance.hold()
        release()
        release()
        assertEquals(setOf(CHANGES), allowance.internet(roaming, kind = null))
        // Closing the last screen ends it.
        second()
        assertEquals(emptySet<TransferClass>(), allowance.internet(mobile, kind = null))
        assertEquals(emptySet<TransferClass>(), allowance.internet(roaming, kind = null))
    }
}
