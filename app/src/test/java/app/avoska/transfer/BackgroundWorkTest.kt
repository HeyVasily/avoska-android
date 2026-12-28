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
    fun aRunComesAgainOnceForFilesItLeftAndExceptOnChargeForAMissingList() {
        for (switch in listOf(true, false)) for (tier in UpdateTier.entries) {
            val background = updateAllowed(Preferences(backgroundSync = switch), UpdateTier.BATTERY)
            val run = UpdateRun(tier)
            val case = "$tier, Background sync $switch"
            assertTrue(case, run.comesAgain(leftReachable = true, noList = false, background))
            // With the switch off a missing list starts nothing later, when the app may be closed.
            assertEquals(case, switch && tier != UpdateTier.CHARGE, run.comesAgain(leftReachable = false, noList = true, background))
            assertFalse(case, run.comesAgain(leftReachable = false, noList = false, background))
            assertFalse("the second try is the last: $case", run.copy(again = true).comesAgain(leftReachable = true, noList = true, background))
        }
    }

    @Test
    fun aNetworkPauseWaitsRetriesOrEndsByWhereTheRunStopped() {
        val battery = UpdateRun(UpdateTier.BATTERY, anyNetwork = true)
        val continued = battery.copy(anyNetwork = false)
        val charge = UpdateRun(UpdateTier.CHARGE, anyNetwork = true)
        val anyNetwork: (NetworkLevel?) -> Boolean = { true }
        val noNetwork: (NetworkLevel?) -> Boolean = { it == null }
        // A first try on any network found no computer: the run waits for the Changes level's network.
        assertEquals(AfterNetworkPause.WAIT, afterNetworkPause(battery, NetworkLevel.WIFI, noPass = true, anyNetwork))
        assertEquals(AfterNetworkPause.WAIT, afterNetworkPause(charge, NetworkLevel.WIFI_MOBILE, noPass = true, anyNetwork))
        // Local only, no computer near, on a network the run accepts: no retries until the next check.
        for (run in listOf(battery, continued, UpdateRun(UpdateTier.URGENT), UpdateRun(UpdateTier.CHARGE, internet = false))) {
            assertEquals(AfterNetworkPause.DONE, afterNetworkPause(run, NetworkLevel.EVERYWHERE, noPass = true, anyNetwork))
        }
        // The network went away or the phone began roaming in the middle of a pass: the run goes on when it returns.
        assertEquals(AfterNetworkPause.RETRY, afterNetworkPause(continued, NetworkLevel.WIFI_MOBILE, noPass = false, noNetwork))
        assertEquals(AfterNetworkPause.RETRY, afterNetworkPause(continued, NetworkLevel.WIFI_MOBILE, noPass = false, anyNetwork))
        // Gone before its first pass: it waits for a network its constraint accepts.
        assertEquals(AfterNetworkPause.RETRY, afterNetworkPause(continued, NetworkLevel.WIFI_MOBILE, noPass = true, noNetwork))
        // A local-only run whose default network changed mid-pass looks again on the new one.
        assertEquals(AfterNetworkPause.RETRY, afterNetworkPause(continued, NetworkLevel.EVERYWHERE, noPass = false, anyNetwork))
        // A local-only charging run with no network at all waits for any network, then ends once it finds no computer.
        val localCharge = UpdateRun(UpdateTier.CHARGE, internet = false)
        assertEquals(AfterNetworkPause.WAIT, afterNetworkPause(localCharge, NetworkLevel.WIFI, noPass = true, noNetwork))
        assertEquals(AfterNetworkPause.RETRY, afterNetworkPause(localCharge, NetworkLevel.WIFI, noPass = false, noNetwork))
        val waitingCharge = UpdateRun.of(localCharge.waiting(NetworkLevel.WIFI).tags)
        assertEquals(NetworkLevel.EVERYWHERE, waitingCharge.network(NetworkLevel.WIFI))
        assertEquals(localCharge.request, waitingCharge.request)
        assertEquals(AfterNetworkPause.DONE, afterNetworkPause(waitingCharge, NetworkLevel.WIFI, noPass = true, anyNetwork))
        // Still no network: it retries under its constraint rather than continuing itself again.
        assertEquals(AfterNetworkPause.RETRY, afterNetworkPause(waitingCharge, NetworkLevel.WIFI, noPass = true, noNetwork))
        // It gives way to a charging run that may use the internet, not to another local-only one.
        val internetCharge = UpdateRun(UpdateTier.CHARGE, anyNetwork = true)
        assertTrue(waitingCharge.givesWayTo(internetCharge, NetworkLevel.WIFI))
        assertFalse(waitingCharge.givesWayTo(localCharge, NetworkLevel.WIFI))
        assertTrue(continued.givesWayTo(battery, NetworkLevel.WIFI))
        assertFalse(internetCharge.givesWayTo(internetCharge, NetworkLevel.WIFI))
        assertEquals(continued, battery.waiting(NetworkLevel.WIFI))
        // A run that tries now lets a check displace one that waits for a network; a waiting one does not.
        assertTrue(charge.triesNow(NetworkLevel.WIFI))
        assertTrue(UpdateRun(UpdateTier.CHARGE, internet = false).triesNow(NetworkLevel.WIFI))
        assertFalse(continued.triesNow(NetworkLevel.WIFI))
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
