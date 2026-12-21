package app.avoska.transfer

import app.avoska.Preferences
import app.avoska.engine.NetworkLevel
import app.avoska.engine.SyncLevels
import app.avoska.engine.SyncKind
import app.avoska.engine.UserHold
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundWorkTest {
    @Test
    fun anAutomaticRunNeedsANetworkLevelAndNoStopPauseOrOfflineMode() {
        val on = Preferences()
        val off = on.copy(backgroundSync = false)
        for (tier in UpdateTier.entries) {
            assertTrue(tier.name, updateAllowed(on, tier))
            assertEquals(tier.name, tier == UpdateTier.AUTOMATIC, updateAllowed(off, tier))
            for (held in listOf(
                on.copy(levels = SyncLevels(NetworkLevel.LOCAL, NetworkLevel.LOCAL)), on.copy(offlineMode = true),
                on.copy(userHold = UserHold(SyncKind.UPDATE, paused = false)),
                on.copy(userHold = UserHold(SyncKind.SINGLE_DOWNLOAD, paused = true)),
            )) assertFalse("$tier $held", updateAllowed(held, tier))
        }
    }

    @Test
    fun theFallbackIsDueTwelveHoursAfterTheLastSyncAlsoWhenTheClockMoved() {
        val hour = 3_600_000L
        assertTrue(fallbackDue(lastSync = null, now = 5))
        assertFalse(fallbackDue(lastSync = 100 * hour, now = 112 * hour - 1))
        assertTrue(fallbackDue(lastSync = 100 * hour, now = 112 * hour))
        assertTrue(fallbackDue(lastSync = 100 * hour, now = 3 * hour))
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
