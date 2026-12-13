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
import org.junit.Assert.assertNotEquals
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

    @Test
    fun backgroundPeriodsFollowTheSwitchTheSyncNetworkAndFinishedSyncs() {
        val host = AndroidTransferHost(context, { SyncNetwork.WIFI_AND_MOBILE })
        host.scheduleBackground(enabled = true, SyncNetwork.WIFI_AND_MOBILE, BackgroundChange.START)
        val periodic = waiting(BACKGROUND_PERIODIC).single()
        with(periodic.constraints) {
            assertTrue(requiresCharging())
            assertTrue(requiredNetworkRequest!!.hasCapability(NET_CAPABILITY_NOT_METERED))
            assertTrue(requiresBatteryNotLow() && requiresStorageNotLow())
        }
        assertEquals(TimeUnit.HOURS.toMillis(6), periodic.periodicityInfo!!.repeatIntervalMillis)
        assertEquals(TimeUnit.HOURS.toMillis(6), periodic.initialDelayMillis)
        val fallback = waiting(BACKGROUND_FALLBACK).single()
        with(fallback.constraints) {
            assertFalse(requiresCharging())
            assertTrue(requiredNetworkRequest!!.hasCapability(NET_CAPABILITY_NOT_ROAMING))
            assertFalse(requiredNetworkRequest!!.hasCapability(NET_CAPABILITY_NOT_METERED))
            assertTrue(requiresBatteryNotLow() && requiresStorageNotLow())
        }
        assertEquals(TimeUnit.HOURS.toMillis(12), fallback.periodicityInfo!!.repeatIntervalMillis)

        // A start keeps both; a new setting keeps their times and gives the fallback its network.
        host.scheduleBackground(enabled = true, SyncNetwork.ANY, BackgroundChange.START)
        assertTrue(waiting(BACKGROUND_FALLBACK).single().constraints.requiredNetworkRequest!!.hasCapability(NET_CAPABILITY_NOT_ROAMING))
        host.scheduleBackground(enabled = true, SyncNetwork.ANY, BackgroundChange.SETTING)
        assertEquals(periodic.id, waiting(BACKGROUND_PERIODIC).single().id)
        val moved = waiting(BACKGROUND_FALLBACK).single()
        assertEquals(fallback.id, moved.id)
        assertFalse(moved.constraints.requiredNetworkRequest!!.hasCapability(NET_CAPABILITY_NOT_ROAMING))

        // A finished sync starts the fallback's 12 hours again; the periodic work keeps its time.
        host.scheduleBackground(enabled = true, SyncNetwork.ANY, BackgroundChange.SYNCED)
        assertEquals(periodic.id, waiting(BACKGROUND_PERIODIC).single().id)
        assertNotEquals(fallback.id, waiting(BACKGROUND_FALLBACK).single().id)

        host.scheduleBackground(enabled = false, SyncNetwork.ANY, BackgroundChange.SETTING)
        assertTrue(waiting(BACKGROUND_PERIODIC).isEmpty() && waiting(BACKGROUND_FALLBACK).isEmpty())
        host.scheduleBackground(enabled = true, SyncNetwork.ANY, BackgroundChange.SETTING)
        assertEquals(1, waiting(BACKGROUND_PERIODIC).size)
        host.scheduleBackground(enabled = true, SyncNetwork.OFF, BackgroundChange.SETTING)
        assertTrue(waiting(BACKGROUND_PERIODIC).isEmpty() && waiting(BACKGROUND_FALLBACK).isEmpty())
    }

    @Test
    fun automaticRunsShareOneUniqueWorkAndAContinuationKeepsItsTier() {
        val host = AndroidTransferHost(context, { SyncNetwork.WIFI })
        host.updateConstraints(SyncNetwork.WIFI_AND_MOBILE)
        host.startBackgroundUpdate(UpdateTier.PERIODIC)
        val run = waiting(UPDATES).single()
        assertTrue(UpdateTier.PERIODIC.tag in run.tags)
        assertTrue(run.constraints.requiresCharging())
        assertTrue(run.constraints.requiredNetworkRequest!!.hasCapability(NET_CAPABILITY_NOT_METERED))

        // Another period or the app's own offer meets the waiting run and adds none.
        host.startBackgroundUpdate(UpdateTier.FALLBACK)
        host.enqueueUpdate(expediteRetry = false)
        assertEquals(listOf(run.id), waiting(UPDATES).map { it.id })

        assertTrue(host.continueUpdate(UpdateTier.PERIODIC))
        val chain = waiting(UPDATES)
        assertEquals(listOf(run.id), chain.filter { it.state == WorkInfo.State.ENQUEUED }.map { it.id })
        val continuation = chain.single { it.state == WorkInfo.State.BLOCKED }
        assertTrue(UpdateTier.PERIODIC.tag in continuation.tags)
        assertTrue(continuation.constraints.requiresCharging())

        // A new sync network setting replaces the waiting chain with one run of the same tier.
        host.updateConstraints(SyncNetwork.ANY)
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (waiting(UPDATES).any { it.id == run.id } && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(50)
        }
        val replaced = waiting(UPDATES).single()
        assertTrue(UpdateTier.PERIODIC.tag in replaced.tags)
        assertTrue(replaced.constraints.requiresCharging())

        host.updateConstraints(SyncNetwork.OFF)
        assertTrue(waiting(UPDATES).isEmpty())
        assertFalse(host.continueUpdate(UpdateTier.PERIODIC))
    }
}
