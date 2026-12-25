package app.avoska.transfer

import android.content.Context
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.engine.NetworkLevel
import app.avoska.engine.SyncLevels
import app.avoska.engine.shell
import app.avoska.engine.waitUntil
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * The background checks and the automatic runs they start, on WorkManager's test implementation.
 * It replaces the process's WorkManager, so dev/instrumented-tests.sh runs this class on its own.
 */
@RunWith(AndroidJUnit4::class)
class BackgroundScheduleTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var work: WorkManager

    @Before
    fun testWorkManager() {
        val configuration = Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, configuration)
        work = WorkManager.getInstance(context)
    }

    private fun infos(name: String): List<WorkInfo> = work.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS)

    private fun waiting(name: String): List<WorkInfo> = infos(name).filterNot { it.state.isFinished }

    private var setting = NetworkLevel.WIFI
    private val host = AndroidTransferHost(
        context, updateNetwork = { updateConstraint(SyncLevels(setting, NetworkLevel.LOCAL)) },
    ) { permissionRequests++ }

    private var permissionRequests = 0

    private fun WorkInfo.needs(capability: Int) = checkNotNull(constraints.requiredNetworkRequest).hasCapability(capability)

    @Test
    fun theChecksFollowThePlanAndReplaceTheWorksOfEarlierVersions() {
        val hour = TimeUnit.HOURS.toMillis(1)
        val now = System.currentTimeMillis()
        OLD_WORKS.forEach { name ->
            work.enqueueUniqueWork(name, androidx.work.ExistingWorkPolicy.KEEP,
                androidx.work.OneTimeWorkRequestBuilder<BackgroundWorker>().setInitialDelay(1, TimeUnit.DAYS).build()).result.get()
        }
        val synced = now - 2 * hour
        host.scheduleBackground(enabled = true, backgroundPlan(now, synced, BackgroundChecks(probe = now)), now)
        OLD_WORKS.forEach { assertTrue(it, waiting(it).isEmpty()) }
        with(waiting(CHECK_CHARGE).single()) {
            // On charge with no network: the run it starts probes first.
            assertTrue(constraints.requiresCharging() && constraints.requiresStorageNotLow())
            assertNull(constraints.requiredNetworkRequest)
            assertEquals(hour, initialDelayMillis)
        }
        with(waiting(CHECK_BATTERY).single()) {
            assertTrue(!constraints.requiresCharging() && constraints.requiresBatteryNotLow())
            assertFalse(needs(NET_CAPABILITY_NOT_METERED) || needs(NET_CAPABILITY_NOT_ROAMING))
            assertEquals(10 * hour, initialDelayMillis)
        }
        with(waiting(CHECK_TICK).single()) {
            assertTrue(TICK_TAG in tags)
            assertEquals(22 * hour, initialDelayMillis)
        }
        // A sync moves the battery check and the tick.
        host.scheduleBackground(enabled = true, backgroundPlan(now, now, BackgroundChecks(probe = now)), now)
        assertEquals(12 * hour, waiting(CHECK_BATTERY).single().initialDelayMillis)
        assertEquals(24 * hour, waiting(CHECK_TICK).single().initialDelayMillis)

        host.scheduleBackground(enabled = false, backgroundPlan(now, now, BackgroundChecks()), now)
        listOf(CHECK_CHARGE, CHECK_BATTERY, CHECK_TICK).forEach { assertTrue(it, waiting(it).isEmpty()) }
    }

    @Test
    fun eachTierWaitsForItsOwnNetworkAndFollowsTheChangesLevel() {
        setting = NetworkLevel.WIFI_MOBILE
        assertTrue(host.startBackgroundUpdate(UpdateRun(UpdateTier.CHARGE, internet = false)))
        assertTrue(host.startBackgroundUpdate(UpdateRun(UpdateTier.BATTERY, anyNetwork = true)))
        assertTrue(host.startBackgroundUpdate(UpdateRun(UpdateTier.URGENT)))
        val charge = waiting(UPDATES_CHARGE).single()
        assertTrue(charge.constraints.requiresCharging())
        assertNull(charge.constraints.requiredNetworkRequest)
        val battery = waiting(UPDATES).single()
        assertFalse(battery.constraints.requiresCharging() || battery.needs(NET_CAPABILITY_NOT_ROAMING))
        val urgent = waiting(UPDATES_URGENT).single()
        assertTrue(urgent.needs(NET_CAPABILITY_NOT_ROAMING) && !urgent.constraints.requiresBatteryNotLow())
        // Asked again, also by the app, all stay.
        host.enqueueUpdate()
        assertEquals(battery.id, waiting(UPDATES).single().id)

        // Only runs on the Changes level's network follow a change of it.
        setting = NetworkLevel.WIFI
        host.refreshUpdateNetwork()
        assertEquals(charge.id to battery.id, waiting(UPDATES_CHARGE).single().id to waiting(UPDATES).single().id)
        val moved = waiting(UPDATES_URGENT).single()
        assertTrue(moved.id != urgent.id && moved.needs(NET_CAPABILITY_NOT_METERED))
        // Local only: automatic runs on any network, the run's probe decides.
        setting = NetworkLevel.LOCAL
        host.refreshUpdateNetwork()
        assertFalse(waiting(UPDATES_URGENT).single().needs(NET_CAPABILITY_NOT_METERED))

        // A run waiting for the Changes level's network gives way to a check's run, which tries the
        // current network first; that one stays when asked again.
        setting = NetworkLevel.WIFI_MOBILE
        assertTrue(host.replace(waiting(UPDATES).single().id, UpdateRun(UpdateTier.BATTERY)))
        val waits = waiting(UPDATES).single()
        assertTrue(waits.needs(NET_CAPABILITY_NOT_ROAMING))
        assertTrue(host.startBackgroundUpdate(UpdateRun(UpdateTier.BATTERY, anyNetwork = true)))
        val tries = waiting(UPDATES).single()
        assertTrue(tries.id != waits.id && !tries.needs(NET_CAPABILITY_NOT_ROAMING))
        assertTrue(host.startBackgroundUpdate(UpdateRun(UpdateTier.BATTERY, anyNetwork = true)))
        assertEquals(tries.id, waiting(UPDATES).single().id)

        // A local-only charging run that waits out an outage stays for another local-only run and
        // gives way to one that may use the internet, which then stays.
        assertTrue(host.replace(charge.id, UpdateRun(UpdateTier.CHARGE, internet = false, needsNetwork = true)))
        val outage = waiting(UPDATES_CHARGE).single()
        assertNotNull(outage.constraints.requiredNetworkRequest)
        assertTrue(host.startBackgroundUpdate(UpdateRun(UpdateTier.CHARGE, internet = false)))
        assertEquals(outage.id, waiting(UPDATES_CHARGE).single().id)
        assertTrue(host.startBackgroundUpdate(UpdateRun(UpdateTier.CHARGE, anyNetwork = true)))
        val internet = waiting(UPDATES_CHARGE).single()
        assertTrue(internet.id != outage.id && UpdateRun.of(internet.tags).internet)
        assertTrue(host.startBackgroundUpdate(UpdateRun(UpdateTier.CHARGE, anyNetwork = true)))
        assertEquals(internet.id, waiting(UPDATES_CHARGE).single().id)
    }

    /** The deletion that frees the storage must not wait for it. */
    @Test
    fun aRunWithADeletionToSendDoesNotWaitForStorage() {
        var deletion = false
        val host = AndroidTransferHost(context, updateNetwork = { setting }, deletionWaits = { deletion })
        host.enqueueUpdate()
        val before = waiting(UPDATES).single()
        assertTrue(before.constraints.requiresStorageNotLow())
        host.refreshStorage()
        assertEquals(before.id, waiting(UPDATES).single().id)

        deletion = true
        host.refreshStorage()
        val run = waiting(UPDATES).single()
        assertFalse(run.constraints.requiresStorageNotLow())
        assertEquals(before.constraints.requiredNetworkRequest, run.constraints.requiredNetworkRequest)
        // Asked again, it stays.
        host.refreshStorage()
        host.enqueueUpdate()
        assertEquals(run.id, waiting(UPDATES).single().id)
        assertTrue(host.adopt(run.id, run.tags))

        // Once no deletion waits, the run waits for storage as before, also when it starts first.
        deletion = false
        assertFalse(host.adopt(run.id, run.tags))
        val started = waiting(UPDATES).single()
        assertTrue(started.id != run.id && started.constraints.requiresStorageNotLow())
        assertTrue(host.adopt(started.id, started.tags))
        deletion = true
        host.refreshStorage()
        assertFalse(waiting(UPDATES).single().constraints.requiresStorageNotLow())
        deletion = false
        host.refreshStorage()
        assertTrue(waiting(UPDATES).single().constraints.requiresStorageNotLow())
    }

    /** Runs without the storage condition ask Android themselves. */
    @Test
    fun lowStorageIsSeenWhileItLasts() {
        waitUntil("storage is not low", 30_000) { !context.isStorageLow() }
        try {
            shell("cmd devicestoragemonitor force-low -f")
            waitUntil("storage is low", 30_000) { context.isStorageLow() }
        } finally {
            shell("cmd devicestoragemonitor reset -f")
        }
        waitUntil("storage is not low again", 30_000) { !context.isStorageLow() }
    }

    @Test
    fun aContinuationReplacesItsRunAndTurningBackgroundSyncOffCancelsBothButNotTheAppsOwn() {
        // Every check due later: a tick due now has no constraints and would run at once, making the
        // app's own container, whose schedule then replaces or cancels the runs here.
        val now = System.currentTimeMillis()
        host.scheduleBackground(enabled = true, backgroundPlan(now, now, BackgroundChecks(now, now, now)))
        host.startBackgroundUpdate(UpdateRun(UpdateTier.CHARGE))
        val first = infos(UPDATES_CHARGE).single()
        assertTrue(host.adopt(first.id, first.tags))
        val left = List(300) { "%036d".format(it) }.toSet()
        assertTrue(host.replace(first.id, UpdateRun(UpdateTier.CHARGE, left)))
        // No record of the first run stays, whose missing job would make WorkManager install all work again.
        assertNull(work.getWorkInfoById(first.id).get(10, TimeUnit.SECONDS))
        val second = infos(UPDATES_CHARGE).single()
        assertEquals(left, UpdateRun.of(second.tags).setAside)
        assertEquals(first.constraints, second.constraints)

        // The process ends and the run starts the next one, which first installs it again, once.
        val next = AndroidTransferHost(context, updateNetwork = { setting })
        assertFalse(next.adopt(second.id, second.tags))
        assertFalse(next.adopt(second.id, second.tags))
        val third = infos(UPDATES_CHARGE).single()
        assertNotEquals(second.id, third.id)
        assertEquals(UpdateRun.of(second.tags), UpdateRun.of(third.tags))
        assertEquals(second.constraints, third.constraints)
        assertTrue(next.adopt(third.id, third.tags))

        // Its second try waits outside the chain, and the run it replaced cannot drop or move it.
        next.runAgain(third.id, UpdateRun(UpdateTier.CHARGE, left))
        val again = waiting(UpdateTier.CHARGE.again).single()
        assertEquals(TimeUnit.MINUTES.toMillis(15), again.initialDelayMillis)
        assertEquals(UpdateRun(UpdateTier.CHARGE, again = true), UpdateRun.of(again.tags))
        next.forgetAgain(second.id, UpdateTier.CHARGE)
        next.runAgain(second.id, UpdateRun(UpdateTier.CHARGE))
        assertEquals(again.id, waiting(UpdateTier.CHARGE.again).single().id)
        next.forgetAgain(third.id, UpdateTier.CHARGE)
        assertTrue(waiting(UpdateTier.CHARGE.again).isEmpty())
        next.runAgain(third.id, UpdateRun(UpdateTier.CHARGE))

        host.scheduleBackground(enabled = false, backgroundPlan(System.currentTimeMillis(), null, BackgroundChecks()))
        for (name in listOf(CHECK_CHARGE, CHECK_BATTERY, CHECK_TICK, UPDATES_CHARGE, UpdateTier.CHARGE.again)) {
            assertTrue(name, waiting(name).isEmpty())
        }
        // A run that was cancelled meanwhile starts no continuation.
        assertFalse(host.replace(third.id, UpdateRun(UpdateTier.CHARGE)))
        assertTrue(waiting(UPDATES_CHARGE).isEmpty())

        // The app's first own download is when its progress and Stop in the notification start to matter.
        assertEquals(0, permissionRequests)
        host.enqueueUpdate()
        assertEquals(1, permissionRequests)
        val own = waiting(UPDATES).single()
        assertTrue(UpdateTier.AUTOMATIC.tag in own.tags)
        host.scheduleBackground(enabled = false, backgroundPlan(System.currentTimeMillis(), null, BackgroundChecks()))
        assertEquals(own.id, waiting(UPDATES).single().id)

        // A second try is logged once: not when it finds a run in its chain, nor for its continuation.
        fun logged() = runBlocking { DiagnosticLog.events() }.count { it.message == "Automatic sync queued its second try" }
        val before = logged()
        val retry = UpdateRun(UpdateTier.CHARGE, again = true)
        repeat(2) { assertTrue(host.startBackgroundUpdate(retry)) }
        assertTrue(host.replace(waiting(UPDATES_CHARGE).single().id, retry.copy(setAside = left)))
        assertEquals(before + 1, logged())
    }
}
