package app.avoska.transfer

import android.Manifest
import android.app.job.JobScheduler
import android.net.ConnectivityManager
import android.os.Looper
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AvoskaApp
import app.avoska.MainActivity
import app.avoska.engine.NetworkLevel
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferRequest
import app.avoska.engine.deliverPendingBroadcasts
import app.avoska.engine.goHome
import app.avoska.engine.shell
import app.avoska.engine.waitUntil
import app.avoska.probe.EngineProbe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Test
import org.junit.runner.RunWith

/** Sync, then Home at once: the Sync job keeps running while its transfer checks for devices (state probe counters). */
@RunWith(AndroidJUnit4::class)
class SyncThenHomeTest {
    @Test
    fun syncJobKeepsRunningAfterHomeAtOnce() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as AvoskaApp
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val container = app.container()
        val transfers = requireNotNull(container.transfers)
        val scheduler = app.getSystemService(JobScheduler::class.java)
        val previous = container.settings.preferences.value.levels
        container.settings.setChangesLevel(NetworkLevel.EVERYWHERE)
        container.settings.setLargeLevel(NetworkLevel.EVERYWHERE)
        deliverPendingBroadcasts()
        try {
            repeat(ROUNDS) { round ->
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    waitUntil("sync network allowed", 30_000) { container.engine.status.value.changesWait == null }
                    val stops = probe("job", "stops")
                    scenario.onActivity { resumed ->
                        val job = buildTransferJob(resumed, TransferRequest(SyncKind.SYNC), 1_024, NetworkLevel.EVERYWHERE)
                        check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS)
                    }
                    // Home at once, then the app is in the background.
                    scenario.goHome()
                    val checks = probe("transfer", "checks")
                    // In the background, the Sync transfer checks for devices three more times, or the system stops the job.
                    waitUntil("three checks of the Sync transfer or a stop", 30_000) {
                        val sync = transfers.state.value.let { it.phase == TransferPhase.RUNNING && it.request?.kind == SyncKind.SYNC }
                        (sync && probe("transfer", "checks") >= checks + 3) || probe("job", "stops") > stops
                    }
                    check(probe("job", "stops") == stops && transfers.state.value.phase == TransferPhase.RUNNING) {
                        "round ${round + 1}: the Sync job stopped after Home: ${transfers.state.value}, probe ${EngineProbe.process.snapshot()}"
                    }
                    check(scheduler.getPendingJob(SyncJobService.JOB_ID)?.isUserInitiated == true) {
                        "round ${round + 1}: the Sync job is gone"
                    }
                    scheduler.cancel(SyncJobService.JOB_ID)
                    waitUntil("the transfer ends", 30_000) { transfers.state.value.phase != TransferPhase.RUNNING }
                }
            }
        } finally {
            scheduler.cancel(SyncJobService.JOB_ID)
            container.settings.setChangesLevel(previous.changes)
            container.settings.setLargeLevel(previous.large)
        }
    }

    /**
     * The app and JobScheduler see the network go at the same moment, and either may end the job.
     * When the app is first, the system's stop can already wait in the main thread's queue: this
     * holds that thread while the pause is published, so the stop is there.
     */
    @Test
    fun aSyncThatEndsAsAndroidStopsItStillWaitsForTheNetwork() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as AvoskaApp
        val container = app.container()
        val transfers = requireNotNull(container.transfers)
        val scheduler = app.getSystemService(JobScheduler::class.java)
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        val previous = container.settings.preferences.value.levels
        container.settings.setChangesLevel(NetworkLevel.EVERYWHERE)
        container.settings.setLargeLevel(NetworkLevel.EVERYWHERE)
        deliverPendingBroadcasts()
        val holdMain = CoroutineScope(Dispatchers.Unconfined).launch {
            transfers.state.collect {
                if (it.phase == TransferPhase.PAUSED && Looper.myLooper() == Looper.getMainLooper()) Thread.sleep(1_500)
            }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                repeat(NETWORK_ROUNDS) { round ->
                    waitUntil("the network is on", 60_000) { connectivity.activeNetwork != null && !container.noNetwork }
                    waitUntil("sync network allowed", 30_000) { container.engine.status.value.changesWait == null }
                    val checks = probe("transfer", "checks")
                    scenario.onActivity { resumed ->
                        val job = buildTransferJob(resumed, TransferRequest(SyncKind.SYNC), 1_024, NetworkLevel.EVERYWHERE)
                        check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS)
                    }
                    waitUntil("the Sync waits for a computer", 30_000) {
                        transfers.state.value.phase == TransferPhase.RUNNING && probe("transfer", "checks") >= checks + 3
                    }
                    shell("cmd connectivity airplane-mode enable")
                    waitUntil("the Sync pauses", 30_000) { transfers.state.value.phase != TransferPhase.RUNNING }
                    // The job's end and the system's stop are handled within this time.
                    Thread.sleep(3_000)
                    check(scheduler.getPendingJob(SyncJobService.JOB_ID) != null && transfers.syncWaitingForNetwork.value != null) {
                        "round ${round + 1}: the Sync no longer waits for the network: job ${scheduler.getPendingJob(SyncJobService.JOB_ID) != null}, ${transfers.state.value}"
                    }
                    scheduler.cancel(SyncJobService.JOB_ID)
                    transfers.wake()
                    waitUntil("the Sync ends", 30_000) { transfers.state.value.phase == TransferPhase.IDLE }
                    shell("cmd connectivity airplane-mode disable")
                }
            }
        } finally {
            holdMain.cancel()
            scheduler.cancel(SyncJobService.JOB_ID)
            shell("cmd connectivity airplane-mode disable")
            container.settings.setChangesLevel(previous.changes)
            container.settings.setLargeLevel(previous.large)
            waitUntil("the network is back", 60_000) { connectivity.activeNetwork != null }
        }
    }

    /** A counter of this process's state probe (app.avoska.probe.EngineProbe). */
    private fun probe(group: String, name: String): Long =
        EngineProbe.process.snapshot().getValue(group).jsonObject.getValue(name).jsonPrimitive.long

    private companion object {
        const val ROUNDS = 5
        const val NETWORK_ROUNDS = 5
    }
}
