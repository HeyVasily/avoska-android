package app.avoska.transfer

import app.avoska.SyncNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundWorkTest {
    private fun tags(tier: UpdateTier, network: SyncNetwork) = setOf("worker", tier.tag, network.tag)

    @Test
    fun aWaitingRunYieldsToOneWithFewerDemandsOrToItsOwnNewNetwork() {
        val wifi = SyncNetwork.WIFI
        val charging = tags(UpdateTier.PERIODIC, wifi)
        val automatic = tags(UpdateTier.AUTOMATIC, wifi)
        assertEquals(UpdateTier.FALLBACK, tierInsteadOf(charging, retrying = false, UpdateTier.FALLBACK, wifi))
        assertEquals(UpdateTier.AUTOMATIC, tierInsteadOf(charging, retrying = false, UpdateTier.AUTOMATIC, wifi))
        assertEquals(null, tierInsteadOf(automatic, retrying = false, UpdateTier.PERIODIC, wifi))
        assertEquals(null, tierInsteadOf(automatic, retrying = false, UpdateTier.AUTOMATIC, wifi))
        assertEquals(UpdateTier.AUTOMATIC, tierInsteadOf(automatic, retrying = true, UpdateTier.PERIODIC, wifi))
        // The network a Sync requires changed: only runs that follow it are installed again.
        assertEquals(UpdateTier.AUTOMATIC, tierInsteadOf(automatic, retrying = false, asked = null, SyncNetwork.ANY))
        assertEquals(null, tierInsteadOf(charging, retrying = false, asked = null, SyncNetwork.ANY))
    }

    @Test
    fun theFallbackIsDueTwelveHoursAfterTheLastSyncAlsoWhenTheClockMoved() {
        val hour = 3_600_000L
        assertEquals(12 * hour, fallbackDelayMillis(lastSync = null, now = 5))
        assertEquals(2 * hour, fallbackDelayMillis(lastSync = 100 * hour, now = 110 * hour))
        assertEquals(0, fallbackDelayMillis(lastSync = 100 * hour, now = 200 * hour))
        assertEquals(12 * hour, fallbackDelayMillis(lastSync = 100 * hour, now = 3 * hour))
    }

    @Test
    fun theWaitingUpdateNoticeNeedsARestrictedAppWithSelectedFilesThatASyncCouldFetch() {
        fun notice(
            restricted: Boolean = true,
            enabled: Boolean = true,
            syncAllowed: Boolean = true,
            pending: Boolean = true,
            transfer: Boolean = false,
        ) = updateWaitingNotice(restricted, enabled, syncAllowed, pending, transfer)

        assertTrue(notice())
        assertFalse(notice(restricted = false))
        assertFalse(notice(enabled = false))
        assertFalse(notice(syncAllowed = false))
        assertFalse(notice(pending = false))
        assertFalse(notice(transfer = true))
    }
}
