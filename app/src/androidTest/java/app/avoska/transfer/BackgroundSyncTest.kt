package app.avoska.transfer

import android.Manifest
import android.app.job.JobScheduler
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AvoskaApp
import app.avoska.MainActivity
import app.avoska.SyncNetwork
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferRequest
import app.avoska.engine.waitUntil
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Starts a Sync job and leaves the app in the background. dev/instrumented-tests.sh runs this
 * class on its own and kills the process once the log says the job runs; JobScheduler then
 * runs the job again in a process without instrumentation, where the script checks it under
 * device conditions.
 */
@RunWith(AndroidJUnit4::class)
class BackgroundSyncTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun syncRunsUntilTheProcessIsKilled() {
        val activity = compose.activity
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.grantRuntimePermission(activity.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val scheduler = activity.getSystemService(JobScheduler::class.java)
        val container = (activity.application as AvoskaApp).container()
        val transfers = requireNotNull(container.transfers)
        container.settings.setSyncNetwork(SyncNetwork.ANY)
        compose.waitUntil(30_000) { container.engine.status.value.syncNetworkAllowed }
        compose.activityRule.scenario.onActivity { resumed ->
            val job = buildTransferJob(resumed, TransferRequest(SyncKind.SYNC), 1_024)
            check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS)
        }
        compose.waitUntil(30_000) { transfers.state.value.phase == TransferPhase.RUNNING }
        // The job's transfer has started checking for devices before the app leaves the screen.
        val checks = transfers.checks.value
        compose.waitUntil(30_000) { transfers.checks.value >= checks + 2 }
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("input keyevent KEYCODE_HOME")).close()
        // In the background: the activity has stopped, and the transfer still runs.
        waitUntil("the activity stops", 30_000) { compose.activityRule.scenario.state == Lifecycle.State.CREATED }
        check(transfers.state.value.phase == TransferPhase.RUNNING) { "the transfer ended: ${transfers.state.value}" }
        check(scheduler.getPendingJob(SyncJobService.JOB_ID)?.isUserInitiated == true) { "the Sync job is gone" }
        Log.i(TAG, "$RUNNING_LINE ${android.os.Process.myPid()}")
        waitUntil("the script kills the process", 180_000) { false }
    }

    companion object {
        const val TAG = "AvoskaBackgroundTest"
        const val RUNNING_LINE = "Sync job running in the background, pid"
    }
}
