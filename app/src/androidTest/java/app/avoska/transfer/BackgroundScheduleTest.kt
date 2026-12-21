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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * The background periods and the automatic runs they start, on WorkManager's test implementation.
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
        context, syncNetwork = { setting }, updateNetwork = { updateConstraint(levels(setting)) },
    ) { permissionRequests++ }

    /** Background runs follow the Changes level. */
    private fun levels(changes: NetworkLevel) = SyncLevels(changes, NetworkLevel.LOCAL)
    private var permissionRequests = 0

    private fun WorkInfo.needs(capability: Int) = checkNotNull(constraints.requiredNetworkRequest).hasCapability(capability)

    @Test
    fun repeatedSchedulingKeepsThePeriodsAndOnlyASyncMovesTheFallback() {
        val hour = TimeUnit.HOURS.toMillis(1)
        val now = System.currentTimeMillis()
        host.scheduleBackground(enabled = true, levels(NetworkLevel.WIFI_MOBILE), lastSync = null, now)
        val periodic = waiting(BACKGROUND_PERIODIC).single()
        assertTrue(periodic.constraints.requiresCharging() && periodic.needs(NET_CAPABILITY_NOT_ROAMING))
        assertFalse(periodic.needs(NET_CAPABILITY_NOT_METERED))
        assertTrue(periodic.constraints.requiresBatteryNotLow() && periodic.constraints.requiresStorageNotLow())
        assertEquals(6 * hour, periodic.periodicityInfo!!.repeatIntervalMillis)
        val fallback = waiting(BACKGROUND_FALLBACK).single()
        assertTrue(!fallback.constraints.requiresCharging() && fallback.needs(NET_CAPABILITY_NOT_ROAMING))
        assertFalse(fallback.needs(NET_CAPABILITY_NOT_METERED))
        assertTrue(fallback.constraints.requiresBatteryNotLow() && fallback.constraints.requiresStorageNotLow())
        assertEquals(12 * hour, fallback.periodicityInfo!!.repeatIntervalMillis)
        assertTrue(fallback.nextScheduleTimeMillis >= now + 12 * hour)

        // A later start, and another network before any sync, keep both periods and their first run.
        host.scheduleBackground(enabled = true, levels(NetworkLevel.WIFI_MOBILE), lastSync = null, now + 5 * hour)
        host.scheduleBackground(enabled = true, levels(NetworkLevel.EVERYWHERE), lastSync = null, now + 11 * hour)
        with(waiting(BACKGROUND_FALLBACK).single()) {
            assertEquals(fallback.id to fallback.nextScheduleTimeMillis, id to nextScheduleTimeMillis)
            assertFalse(needs(NET_CAPABILITY_NOT_ROAMING))
        }
        with(waiting(BACKGROUND_PERIODIC).single()) {
            assertEquals(periodic.id to periodic.nextScheduleTimeMillis, id to nextScheduleTimeMillis)
        }

        // A sync saved just before the process ended counts; once its 12 hours are over, starts move nothing.
        val synced = now - 2 * hour
        host.scheduleBackground(enabled = true, levels(NetworkLevel.EVERYWHERE), lastSync = synced, now)
        assertEquals(synced + 12 * hour, waiting(BACKGROUND_FALLBACK).single().nextScheduleTimeMillis)
        host.scheduleBackground(enabled = true, levels(NetworkLevel.EVERYWHERE), lastSync = synced, now + 20 * hour)
        assertEquals(synced + 12 * hour, waiting(BACKGROUND_FALLBACK).single().nextScheduleTimeMillis)

        host.scheduleBackground(enabled = true, levels(NetworkLevel.LOCAL), lastSync = synced, now)
        assertTrue(waiting(BACKGROUND_PERIODIC).isEmpty() && waiting(BACKGROUND_FALLBACK).isEmpty())
    }

    @Test
    fun bothPeriodsDueAtOnceLeaveOneRunEachWithItsOwnConstraints() {
        for (order in listOf(listOf(UpdateTier.PERIODIC, UpdateTier.FALLBACK), listOf(UpdateTier.FALLBACK, UpdateTier.PERIODIC))) {
            setting = NetworkLevel.WIFI_MOBILE
            order.forEach { assertTrue(host.startBackgroundUpdate(UpdateRun(it))) }
            val charging = waiting(UPDATES_CHARGING).single()
            val fallback = waiting(UPDATES).single()
            // Both on the Changes level; only the charging run needs charging.
            assertTrue(charging.constraints.requiresCharging() && charging.needs(NET_CAPABILITY_NOT_ROAMING))
            assertFalse(fallback.constraints.requiresCharging() || fallback.needs(NET_CAPABILITY_NOT_METERED))
            // Asked again, also by the app, both stay.
            order.forEach { host.startBackgroundUpdate(UpdateRun(it)) }
            host.enqueueUpdate()
            assertEquals(charging.id to fallback.id, waiting(UPDATES_CHARGING).single().id to waiting(UPDATES).single().id)

            // Only the run in the fallback's chain follows a change of the level.
            setting = NetworkLevel.EVERYWHERE
            host.refreshUpdateNetwork()
            val changed = waiting(UPDATES).single()
            assertTrue(UpdateTier.FALLBACK.tag in changed.tags && !changed.needs(NET_CAPABILITY_NOT_ROAMING))
            host.refreshUpdateNetwork()
            assertEquals(charging.id to changed.id, waiting(UPDATES_CHARGING).single().id to waiting(UPDATES).single().id)
            setting = NetworkLevel.LOCAL
            host.refreshUpdateNetwork()
            assertTrue(waiting(UPDATES_CHARGING).isEmpty() && waiting(UPDATES).isEmpty())
        }
    }

    @Test
    fun aContinuationReplacesItsRunAndTurningBackgroundSyncOffCancelsBothButNotTheAppsOwn() {
        host.scheduleBackground(enabled = true, levels(setting), lastSync = null)
        host.startBackgroundUpdate(UpdateRun(UpdateTier.PERIODIC))
        val first = infos(UPDATES_CHARGING).single()
        assertTrue(host.adopt(first.id, first.tags))
        val left = List(300) { "%036d".format(it) }.toSet()
        assertTrue(host.replace(first.id, UpdateRun(UpdateTier.PERIODIC, left)))
        // No record of the first run stays, whose missing job would make WorkManager install all work again.
        assertNull(work.getWorkInfoById(first.id).get(10, TimeUnit.SECONDS))
        val second = infos(UPDATES_CHARGING).single()
        assertEquals(left, UpdateRun.of(second.tags).setAside)
        assertEquals(first.constraints, second.constraints)

        // The process ends and the run starts the next one, which first installs it again, once.
        val next = AndroidTransferHost(context, syncNetwork = { setting }, updateNetwork = { setting })
        assertFalse(next.adopt(second.id, second.tags))
        assertFalse(next.adopt(second.id, second.tags))
        val third = infos(UPDATES_CHARGING).single()
        assertNotEquals(second.id, third.id)
        assertEquals(UpdateRun.of(second.tags), UpdateRun.of(third.tags))
        assertEquals(second.constraints, third.constraints)
        assertTrue(next.adopt(third.id, third.tags))

        // Its second try waits outside the chain, and the run it replaced cannot drop or move it.
        next.runAgain(third.id, UpdateRun(UpdateTier.PERIODIC, left))
        val again = waiting(UpdateTier.PERIODIC.again).single()
        assertEquals(TimeUnit.MINUTES.toMillis(15), again.initialDelayMillis)
        assertEquals(UpdateRun(UpdateTier.PERIODIC, again = true), UpdateRun.of(again.tags))
        next.forgetAgain(second.id, UpdateTier.PERIODIC)
        next.runAgain(second.id, UpdateRun(UpdateTier.PERIODIC))
        assertEquals(again.id, waiting(UpdateTier.PERIODIC.again).single().id)
        next.forgetAgain(third.id, UpdateTier.PERIODIC)
        assertTrue(waiting(UpdateTier.PERIODIC.again).isEmpty())
        next.runAgain(third.id, UpdateRun(UpdateTier.PERIODIC))

        host.scheduleBackground(enabled = false, levels(setting), lastSync = null)
        for (name in listOf(BACKGROUND_PERIODIC, BACKGROUND_FALLBACK, UPDATES_CHARGING, UpdateTier.PERIODIC.again)) {
            assertTrue(name, waiting(name).isEmpty())
        }
        // A run that was cancelled meanwhile starts no continuation.
        assertFalse(host.replace(third.id, UpdateRun(UpdateTier.PERIODIC)))
        assertTrue(waiting(UPDATES_CHARGING).isEmpty())

        // The app's first own download is when its progress and Stop in the notification start to matter.
        assertEquals(0, permissionRequests)
        host.enqueueUpdate()
        assertEquals(1, permissionRequests)
        val own = waiting(UPDATES).single()
        assertTrue(UpdateTier.AUTOMATIC.tag in own.tags)
        host.scheduleBackground(enabled = false, levels(setting), lastSync = null)
        assertEquals(own.id, waiting(UPDATES).single().id)

        // A second try is logged once: not when it finds a run in its chain, nor for its continuation.
        fun logged() = runBlocking { DiagnosticLog.events() }.count { it.message == "Automatic sync queued its second try" }
        val before = logged()
        val retry = UpdateRun(UpdateTier.PERIODIC, again = true)
        repeat(2) { assertTrue(host.startBackgroundUpdate(retry)) }
        assertTrue(host.replace(waiting(UPDATES_CHARGING).single().id, retry.copy(setAside = left)))
        assertEquals(before + 1, logged())
    }
}
