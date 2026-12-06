package app.avoska.transfer

import android.Manifest
import android.app.job.JobScheduler
import android.os.ParcelFileDescriptor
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
import org.junit.Test
import org.junit.runner.RunWith

/** Sync, then Home at once: the Sync job keeps running while its transfer checks for devices. */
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
                    scenario.onActivity { resumed ->
                        val job = buildTransferJob(resumed, TransferRequest(SyncKind.SYNC), 1_024)
                        check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS)
                    }
                    waitUntil("the transfer runs", 30_000) { transfers.state.value.phase == TransferPhase.RUNNING }
                    ParcelFileDescriptor.AutoCloseInputStream(
                        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME"),
                    ).use { it.readBytes() }
                    val checks = transfers.checks.value
                    waitUntil("three more transfer checks or a stop", 30_000) {
                        transfers.checks.value >= checks + 3 || transfers.state.value.phase != TransferPhase.RUNNING
                    }
                    check(transfers.state.value.phase == TransferPhase.RUNNING) {
                        "round ${round + 1}: the Sync job stopped after Home: ${transfers.state.value}"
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

    private companion object {
        const val ROUNDS = 5
    }
}
