package app.avoska.transfer

import app.avoska.Preferences
import app.avoska.engine.NetworkLevel
import app.avoska.engine.SyncLevels
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferClass
import app.avoska.engine.UserHold
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundWorkTest {
    private companion object {
        const val HOUR = 3_600_000L
    }

    @Test
    fun anAutomaticRunNeedsTheSwitchAndNoStopPauseOrOfflineMode() {
        val on = Preferences()
        val off = on.copy(backgroundSync = false)
        for (tier in UpdateTier.entries) {
            assertTrue(tier.name, updateAllowed(on, tier))
            // Local only still runs: the probe and a local pass decide.
            assertTrue(tier.name, updateAllowed(on.copy(levels = SyncLevels(NetworkLevel.LOCAL, NetworkLevel.LOCAL)), tier))
            assertEquals(tier.name, tier == UpdateTier.AUTOMATIC, updateAllowed(off, tier))
            for (held in listOf(
                on.copy(offlineMode = true),
                on.copy(userHold = UserHold(SyncKind.UPDATE, paused = false)),
                on.copy(userHold = UserHold(SyncKind.SINGLE_DOWNLOAD, paused = true)),
            )) assertFalse("$tier $held", updateAllowed(held, tier))
        }
    }

    @Test
    fun theChecksComeAnHourAfterAProbeAndTwelveAndTwentyFourHoursAfterASyncOrTheirLastRun() {
        val now = 1_000 * HOUR
        // Never run, nothing synced: all due now.
        assertEquals(BackgroundPlan(now, now, now), backgroundPlan(now, lastSync = null, BackgroundChecks()))
        val synced = now - 2 * HOUR
        assertEquals(
            BackgroundPlan(charge = now + HOUR / 2, battery = synced + 12 * HOUR, tick = synced + 24 * HOUR),
            backgroundPlan(now, synced, BackgroundChecks(probe = now - HOUR / 2)),
        )
        // A check that ran without a sync waits its own period, not a new run every minute.
        val ran = BackgroundChecks(probe = now, battery = now - HOUR, tick = now - HOUR)
        assertEquals(BackgroundPlan(now + HOUR, now + 11 * HOUR, now + 23 * HOUR), backgroundPlan(now, now - 30 * HOUR, ran))
        // A time ahead of the clock counts as passed.
        assertEquals(BackgroundPlan(now, now, now), backgroundPlan(now, now + 5 * HOUR, BackgroundChecks(probe = now + HOUR)))
    }

    @Test
    fun theTickRunsTheChangesFromADayAndNotifiesBetweenThreeAndFourDays() {
        val now = 1_000 * HOUR
        assertEquals(TickAction(urgent = false, notify = false), tickAction(now - 23 * HOUR, now))
        assertEquals(TickAction(urgent = true, notify = false), tickAction(now - 24 * HOUR, now))
        assertEquals(TickAction(urgent = true, notify = true), tickAction(now - 72 * HOUR, now))
        assertEquals(TickAction(urgent = true, notify = false), tickAction(now - 96 * HOUR, now))
        assertEquals(TickAction(urgent = true, notify = false), tickAction(null, now))
    }

    @Test
    fun eachTierHasItsRequestNetworkAndBudget() {
        val urgent = UpdateRun(UpdateTier.URGENT)
        assertEquals(setOf(TransferClass.CHANGES), urgent.request.classes)
        assertEquals(NetworkLevel.WIFI_MOBILE, urgent.network(NetworkLevel.WIFI_MOBILE))
        // Soon after a sync a charging run stays local and needs no network; later it takes the Changes level's.
        val local = UpdateRun(UpdateTier.CHARGE, internet = false)
        assertFalse(local.request.internet)
        assertNull(local.network(NetworkLevel.WIFI))
        assertEquals(NetworkLevel.WIFI, UpdateRun(UpdateTier.CHARGE).network(NetworkLevel.WIFI))
        assertEquals(NetworkLevel.EVERYWHERE, UpdateRun(UpdateTier.BATTERY, anyNetwork = true).network(NetworkLevel.WIFI))
        for (run in listOf(local, urgent.copy(setAside = setOf("f"), again = true), UpdateRun(UpdateTier.BATTERY, anyNetwork = true))) {
            assertEquals(run, UpdateRun.of(run.tags))
        }
        assertEquals(CHARGE_BUDGET_MILLIS, updateBudget(UpdateTier.CHARGE, chargeTimedOut = false))
        assertEquals(UPDATE_BUDGET_MILLIS, updateBudget(UpdateTier.CHARGE, chargeTimedOut = true))
        assertEquals(URGENT_BUDGET_MILLIS, updateBudget(UpdateTier.URGENT, chargeTimedOut = false))
        assertEquals(UPDATE_BUDGET_MILLIS, updateBudget(UpdateTier.BATTERY, chargeTimedOut = false))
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
