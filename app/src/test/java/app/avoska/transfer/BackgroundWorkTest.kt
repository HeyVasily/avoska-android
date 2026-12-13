package app.avoska.transfer

import app.avoska.SyncNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundWorkTest {
    @Test
    fun eachTierRequiresItsNetworkAndOnlyThePeriodicOneCharging() {
        for (setting in SyncNetwork.entries) {
            val off = setting == SyncNetwork.OFF
            assertEquals(if (off) null else SyncNetwork.WIFI, UpdateTier.PERIODIC.network(setting))
            assertEquals(setting.takeUnless { off }, UpdateTier.FALLBACK.network(setting))
            assertEquals(setting.takeUnless { off }, UpdateTier.AUTOMATIC.network(setting))
            assertEquals(!off, backgroundScheduled(enabled = true, setting))
            assertFalse(backgroundScheduled(enabled = false, setting))
        }
        assertEquals(listOf(UpdateTier.PERIODIC), UpdateTier.entries.filter { it.charging })
        assertEquals(UpdateTier.FALLBACK, UpdateTier.ofTags(setOf("other", UpdateTier.FALLBACK.tag)))
        assertEquals(UpdateTier.AUTOMATIC, UpdateTier.ofTags(emptySet()))
    }

    @Test
    fun theWaitingUpdateNoticeNeedsARestrictedAppWithSelectedFilesWaiting() {
        fun notice(
            restricted: Boolean = true,
            enabled: Boolean = true,
            setting: SyncNetwork = SyncNetwork.WIFI,
            offline: Boolean = false,
            pending: Boolean = true,
            transfer: Boolean = false,
        ) = updateWaitingNotice(restricted, enabled, setting, offline, pending, transfer)

        assertTrue(notice())
        assertFalse(notice(restricted = false))
        assertFalse(notice(enabled = false))
        assertFalse(notice(setting = SyncNetwork.OFF))
        assertFalse(notice(offline = true))
        assertFalse(notice(pending = false))
        assertFalse(notice(transfer = true))
    }
}
