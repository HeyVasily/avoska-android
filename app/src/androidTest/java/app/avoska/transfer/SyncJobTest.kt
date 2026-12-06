package app.avoska.transfer

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.Intent
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import app.avoska.AvoskaApp
import app.avoska.MainActivity
import app.avoska.R
import app.avoska.SyncNetwork
import app.avoska.engine.FileRef
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncNetworkBlock
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferRequest
import app.avoska.probe.EngineProbe
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import app.avoska.engine.deliverPendingBroadcasts
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class SyncJobTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Before
    fun noJobCancelInFlight() = deliverPendingBroadcasts()

    @Test
    fun workManagerUsesSeparateJobIdsAndNotificationPausesUserJob() {
        val activity = compose.activity
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.grantRuntimePermission(activity.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val scheduler = activity.getSystemService(JobScheduler::class.java)
        val notifications = activity.getSystemService(NotificationManager::class.java)
        val app = activity.application as AvoskaApp
        val container = app.container()
        val transfers = requireNotNull(container.transfers)
        val workManager = WorkManager.getInstance(app)
        val probe = OneTimeWorkRequestBuilder<UpdateWorker>()
            .setInitialDelay(1, TimeUnit.HOURS)
            .build()
        val workIds = 1000..100_000
        assertEquals(workIds.first, app.workManagerConfiguration.minJobSchedulerId)
        assertEquals(workIds.last, app.workManagerConfiguration.maxJobSchedulerId)
        assertFalse(SyncJobService.JOB_ID in workIds)
        val previous = container.settings.preferences.value.syncNetwork
        container.settings.setSyncNetwork(SyncNetwork.ANY)
        try {
            compose.waitUntil(30_000) { container.engine.status.value.syncNetworkAllowed }
            compose.activityRule.scenario.onActivity { resumed ->
                val request = TransferRequest(SyncKind.SYNC)
                val job = buildTransferJob(resumed, request, 1_024)
                assertTrue(job.isUserInitiated)
                assertEquals(1_024L, job.estimatedNetworkDownloadBytes)
                assertEquals(request, TransferIntents.decode(job.extras))
                val network = requireNotNull(job.requiredNetwork)
                assertFalse(network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
                assertFalse(network.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                assertEquals(JobScheduler.RESULT_SUCCESS, scheduler.schedule(job))
            }
            compose.waitUntil(30_000) {
                transfers.state.value.phase == TransferPhase.RUNNING &&
                    notifications.activeNotifications.any {
                        it.id == TransferNotifications.JOB_RUNNING_ID &&
                            it.notification.actions.any { action -> action.title == activity.getString(R.string.pause) }
                    }
            }
            workManager.enqueueUniqueWork("uidt-id-test", ExistingWorkPolicy.REPLACE, probe)
                .result.get(30, TimeUnit.SECONDS)
            compose.waitUntil(30_000) {
                scheduler.pendingJobsInAllNamespaces.values.flatten().any {
                    it.service.className == "androidx.work.impl.background.systemjob.SystemJobService" &&
                        it.id in workIds
                }
            }
            assertTrue(scheduler.getPendingJob(SyncJobService.JOB_ID)?.isUserInitiated == true)
            val running = notifications.activeNotifications.single { it.id == TransferNotifications.JOB_RUNNING_ID }
            running.notification.actions.single { it.title == activity.getString(R.string.pause) }
                .actionIntent.send()
            compose.waitUntil(30_000) {
                transfers.state.value.status?.pauseReason == TransferPause.USER &&
                    notifications.activeNotifications.any { it.id == TransferNotifications.RESULT_ID } &&
                    notifications.activeNotifications.none { it.id == TransferNotifications.JOB_RUNNING_ID }
            }
            val paused = notifications.activeNotifications.single { it.id == TransferNotifications.RESULT_ID }
            assertTrue(paused.notification.actions.any { it.title == activity.getString(R.string.resume) })
        } finally {
            workManager.cancelWorkById(probe.id)
            scheduler.cancel(SyncJobService.JOB_ID)
            notifications.cancel(TransferNotifications.RESULT_ID)
            transfers.stop()
            container.settings.setSyncNetwork(previous)
        }
    }

    @Test
    fun downloadNowReplacesNetworkPausedSyncUsingTheSameJobId() {
        val activity = compose.activity
        val pkg = activity.packageName
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.grantRuntimePermission(pkg, Manifest.permission.POST_NOTIFICATIONS)
        val scheduler = activity.getSystemService(JobScheduler::class.java)
        val notifications = activity.getSystemService(NotificationManager::class.java)
        val container = (activity.application as AvoskaApp).container()
        val transfers = requireNotNull(container.transfers)
        val previous = container.settings.preferences.value.syncNetwork
        val sync = TransferRequest(SyncKind.SYNC)
        val file = FileRef("uidt-handoff", "file.txt")
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(file))
        val jobId = SyncJobService.JOB_ID
        val jobEvent = Regex("(START|STOP): #\\S+/$jobId $pkg/\\.transfer\\.SyncJobService[^\\n]*")
        fun jobHistory() = jobEvent.findAll(shell("dumpsys jobscheduler $pkg")).toList()
        container.settings.setSyncNetwork(SyncNetwork.ANY)
        try {
            compose.waitUntil(30_000) { container.networkBlock.value == null }
            compose.activityRule.scenario.onActivity { assertTrue(container.engine.startSync()) }
            compose.waitUntil(30_000) {
                transfers.state.value.let { it.phase == TransferPhase.RUNNING && it.request == sync } &&
                    notifications.activeNotifications.any { it.id == TransferNotifications.JOB_RUNNING_ID }
            }
            assertEquals(sync, TransferIntents.decode(requireNotNull(scheduler.getPendingJob(jobId)).extras))
            assertEquals("START", jobHistory().last().groupValues[1])
            val starts = probe("job", "starts")
            val stops = probe("job", "stops")
            val resultPostsBefore = notificationPosts(pkg, TransferNotifications.RESULT_ID)
            assertTrue(notificationPosts(pkg, TransferNotifications.JOB_RUNNING_ID) > 0)

            compose.activityRule.scenario.onActivity {
                container.settings.setSyncNetwork(SyncNetwork.OFF)
                // The network rule updates on a background dispatcher. Keep the main looper
                // busy until scheduling so Sync cannot finish its pause before replacement.
                runBlocking { withTimeout(3_000) { container.networkBlock.first { it == SyncNetworkBlock.OFF } } }
                assertEquals(TransferPhase.RUNNING, transfers.state.value.phase)
                assertEquals(sync, transfers.state.value.request)
                assertNotNull(container.engine.downloadNow(file))
            }

            compose.waitUntil(30_000) {
                transfers.state.value.let { it.phase == TransferPhase.RUNNING && it.request == download } &&
                    notifications.activeNotifications.any { it.id == TransferNotifications.JOB_RUNNING_ID }
            }
            // The service counts its own starts and stops in the state probe; JobScheduler's history is
            // a ring buffer shared by all apps, so its entries cannot be counted.
            compose.waitUntil(30_000) { probe("job", "starts") > starts && probe("job", "stops") > stops }
            val job = EngineProbe.process.snapshot().getValue("job").jsonObject
            assertEquals(job.toString(), starts + 1, job.getValue("starts").jsonPrimitive.long)
            assertEquals(job.toString(), stops + 1, job.getValue("stops").jsonPrimitive.long)
            assertEquals(job.toString(), JobParameters.STOP_REASON_CANCELLED_BY_APP, job.getValue("stopReason").jsonPrimitive.int)
            assertEquals(download, TransferIntents.decode(requireNotNull(scheduler.getPendingJob(jobId)).extras))
            val replacement = transfers.state.value
            assertEquals(download, replacement.request)
            assertEquals(TransferPhase.RUNNING, replacement.phase)
            assertTrue(notifications.activeNotifications.none { it.id == TransferNotifications.RESULT_ID })
            // Count enqueues to catch a pause notification even if the new job immediately clears it.
            assertEquals(resultPostsBefore, notificationPosts(pkg, TransferNotifications.RESULT_ID))
        } finally {
            transfers.stop()
            scheduler.cancel(jobId)
            notifications.cancel(TransferNotifications.RESULT_ID)
            container.engine.setKeep(file, false)
            container.settings.setSyncNetwork(previous)
        }
        compose.waitUntil(30_000) { transfers.state.value.phase == TransferPhase.IDLE }
    }

    /** A counter of this process's state probe (app.avoska.probe.EngineProbe). */
    private fun probe(group: String, name: String): Long =
        EngineProbe.process.snapshot().getValue(group).jsonObject.getValue(name).jsonPrimitive.long

    private fun notificationPosts(pkg: String, id: Int): Int =
        shell("logcat -b events -d -s notification_enqueue:I").lineSequence().count { ",$pkg,$id," in it }

    private fun shell(command: String): String {
        val output = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use { it.readText() }
    }

    @Test
    fun resumeIntentCanOnlyBeConsumedFromAFreshLaunch() {
        val activity = compose.activity
        val request = TransferRequest(SyncKind.SYNC)
        val fresh = TransferIntents.activityIntent(activity, request)
        assertEquals(request, TransferIntents.takeResume(activity, fresh))
        assertNull(TransferIntents.takeResume(activity, fresh))

        val history = TransferIntents.activityIntent(activity, request)
            .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertNull(TransferIntents.takeResume(activity, history))
        history.removeFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertNull(TransferIntents.takeResume(activity, history))

        val restored = TransferIntents.activityIntent(activity, request)
        TransferIntents.discardResume(restored)
        assertNull(TransferIntents.takeResume(activity, restored))
    }

    @Test
    fun workerProgressNotificationIsDismissible() {
        val notifications = TransferNotifications(compose.activity)
        val worker = notifications.running(TransferRequest(SyncKind.UPDATE))
        val uidt = notifications.running(TransferRequest(SyncKind.SYNC))
        assertEquals(0, worker.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue(uidt.flags and Notification.FLAG_ONGOING_EVENT != 0)
    }
}
