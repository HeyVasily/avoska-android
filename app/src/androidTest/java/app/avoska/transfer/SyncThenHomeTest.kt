package app.avoska.transfer

import android.Manifest
import android.app.job.JobScheduler
import android.os.ParcelFileDescriptor
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AvoskaApp
import app.avoska.MainActivity
import app.avoska.SyncNetwork
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferRequest
import app.avoska.engine.deliverPendingBroadcasts
import app.avoska.engine.waitUntil
import app.avoska.probe.EngineProbe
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
        val previous = container.settings.preferences.value.syncNetwork
        container.settings.setSyncNetwork(SyncNetwork.ANY)
        deliverPendingBroadcasts()
        try {
            repeat(ROUNDS) { round ->
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    waitUntil("sync network allowed", 30_000) { container.engine.status.value.syncNetworkAllowed }
                    val stops = probe("job", "stops")
                    scenario.onActivity { resumed ->
                        val job = buildTransferJob(resumed, TransferRequest(SyncKind.SYNC), 1_024, SyncNetwork.ANY)
                        check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS)
                    }
                    // Home at once, then the app is in the background.
                    ParcelFileDescriptor.AutoCloseInputStream(
                        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME"),
                    ).use { it.readBytes() }
                    waitUntil("the activity stops", 30_000) { scenario.state == Lifecycle.State.CREATED }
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
            container.settings.setSyncNetwork(previous)
        }
    }

    /** A counter of this process's state probe (app.avoska.probe.EngineProbe). */
    private fun probe(group: String, name: String): Long =
        EngineProbe.process.snapshot().getValue(group).jsonObject.getValue(name).jsonPrimitive.long

    private companion object {
        const val ROUNDS = 5
    }
}
