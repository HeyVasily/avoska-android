package app.avoska.transfer

import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import app.avoska.SyncNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun awaitUpdate(what: String, condition: (WorkInfo) -> Boolean): WorkInfo {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (true) {
            waiting(UPDATES).singleOrNull()?.takeIf(condition)?.let { return it }
            check(SystemClock.elapsedRealtime() < deadline) { "$what: ${infos(UPDATES)}" }
            SystemClock.sleep(50)
        }
    }

    @Test
    fun backgroundPeriodsFollowTheSwitchTheSyncNetworkAndTheLastSync() {
        val host = AndroidTransferHost(context, { SyncNetwork.WIFI_AND_MOBILE })
        val hour = TimeUnit.HOURS.toMillis(1)
        val now = 1_000 * hour
        host.scheduleBackground(enabled = true, SyncNetwork.WIFI_AND_MOBILE, lastSync = null, now)
        val periodic = waiting(BACKGROUND_PERIODIC).single()
        with(periodic.constraints) {
            assertTrue(requiresCharging())
            assertTrue(requiredNetworkRequest!!.hasCapability(NET_CAPABILITY_NOT_METERED))
            assertTrue(requiresBatteryNotLow() && requiresStorageNotLow())
        }
        assertEquals(6 * hour, periodic.periodicityInfo!!.repeatIntervalMillis)
        assertEquals(6 * hour, periodic.initialDelayMillis)
        val fallback = waiting(BACKGROUND_FALLBACK).single()
        with(fallback.constraints) {
            assertFalse(requiresCharging())
            assertTrue(requiredNetworkRequest!!.hasCapability(NET_CAPABILITY_NOT_ROAMING))
            assertFalse(requiredNetworkRequest!!.hasCapability(NET_CAPABILITY_NOT_METERED))
            assertTrue(requiresBatteryNotLow() && requiresStorageNotLow())
        }
        assertEquals(12 * hour, fallback.periodicityInfo!!.repeatIntervalMillis)
        assertEquals(12 * hour, fallback.initialDelayMillis)

        // A start that finds nothing new keeps both. One that finds a sync saved just before the
        // process ended counts the fallback's 12 hours from it.
        host.scheduleBackground(enabled = true, SyncNetwork.WIFI_AND_MOBILE, lastSync = null, now + hour)
        assertEquals(fallback.id, waiting(BACKGROUND_FALLBACK).single().id)
        host.scheduleBackground(enabled = true, SyncNetwork.WIFI_AND_MOBILE, lastSync = now, now + 2 * hour)
        assertEquals(10 * hour, waiting(BACKGROUND_FALLBACK).single().initialDelayMillis)
        host.scheduleBackground(enabled = true, SyncNetwork.ANY, lastSync = now, now + 3 * hour)
        with(waiting(BACKGROUND_FALLBACK).single()) {
            assertFalse(constraints.requiredNetworkRequest!!.hasCapability(NET_CAPABILITY_NOT_ROAMING))
            assertEquals(9 * hour, initialDelayMillis)
        }
        assertEquals(periodic.id, waiting(BACKGROUND_PERIODIC).single().id)

        host.scheduleBackground(enabled = true, SyncNetwork.OFF, lastSync = now, now)
        assertTrue(waiting(BACKGROUND_PERIODIC).isEmpty() && waiting(BACKGROUND_FALLBACK).isEmpty())
    }

    @Test
    fun aFallbackOnBatteryReplacesARunThatWaitsForTheChargerAndFollowsTheSyncNetwork() {
        var sync = SyncNetwork.WIFI
        val host = AndroidTransferHost(context, { sync })
        assertEquals(PeriodStart.STARTED, host.startBackgroundUpdate(UpdateTier.PERIODIC))
        assertTrue(waiting(UPDATES).single().constraints.requiresCharging())

        assertEquals(PeriodStart.STARTED, host.startBackgroundUpdate(UpdateTier.FALLBACK))
        val fallback = waiting(UPDATES).single()
        assertFalse(fallback.constraints.requiresCharging())
        assertTrue(fallback.constraints.requiredNetworkRequest!!.hasCapability(NET_CAPABILITY_NOT_METERED))
        // A later charging period adds nothing to it.
        host.startBackgroundUpdate(UpdateTier.PERIODIC)
        assertEquals(fallback.id, waiting(UPDATES).single().id)

        // A local computer lets a Sync use this metered network, so the waiting run may use it too.
        sync = SyncNetwork.ANY
        host.refreshUpdateConstraint(restart = false)
        awaitUpdate("the run takes the network a Sync requires") {
            !it.constraints.requiredNetworkRequest!!.hasCapability(NET_CAPABILITY_NOT_METERED)
        }
        sync = SyncNetwork.OFF
        host.refreshUpdateConstraint(restart = true)
        assertTrue(waiting(UPDATES).isEmpty())
        assertEquals(PeriodStart.NOT_DUE, host.startBackgroundUpdate(UpdateTier.FALLBACK))
    }

    @Test
    fun turningBackgroundSyncOffCancelsItsQueuedDownloadWithTheContinuationButNotTheAppsOwn() {
        var permissionRequests = 0
        val host = AndroidTransferHost(context, { SyncNetwork.WIFI }) { permissionRequests++ }
        host.scheduleBackground(enabled = true, SyncNetwork.WIFI, lastSync = null)
        host.startBackgroundUpdate(UpdateTier.PERIODIC)
        assertTrue(host.continueUpdate(UpdateTier.PERIODIC))
        assertEquals(2, waiting(UPDATES).size)

        host.scheduleBackground(enabled = false, SyncNetwork.WIFI, lastSync = null)
        for (name in listOf(BACKGROUND_PERIODIC, BACKGROUND_FALLBACK, UPDATES)) assertTrue(name, waiting(name).isEmpty())
        // A continuation that the cancelled run still appends is cancelled with it.
        host.continueUpdate(UpdateTier.PERIODIC)
        assertTrue(waiting(UPDATES).isEmpty())

        // The app's first own download is when its progress and Stop in the notification start to matter.
        assertEquals(0, permissionRequests)
        host.enqueueUpdate(expediteRetry = false)
        assertEquals(1, permissionRequests)
        val own = awaitUpdate("the app's own run") { UpdateTier.AUTOMATIC.tag in it.tags }
        host.scheduleBackground(enabled = false, SyncNetwork.WIFI, lastSync = null)
        assertEquals(own.id, waiting(UPDATES).single().id)
    }
}
