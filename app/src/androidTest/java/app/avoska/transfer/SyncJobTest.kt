package app.avoska.transfer

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Intent
import android.net.NetworkCapabilities
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import app.avoska.AvoskaApp
import app.avoska.MainActivity
import app.avoska.R
import app.avoska.engine.FileRef
import app.avoska.engine.NetworkLevel
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import app.avoska.engine.deliverPendingBroadcasts
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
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
        val syncResultId = TransferNotifications.resultId(SyncKind.SYNC)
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
        assertFalse(SyncJobService.DOWNLOAD_JOB_ID in workIds)
        val previous = container.settings.preferences.value.levels
        container.settings.setChangesLevel(NetworkLevel.EVERYWHERE)
        container.settings.setLargeLevel(NetworkLevel.EVERYWHERE)
        try {
            compose.waitUntil(30_000) { container.engine.status.value.changesWait == null }
            compose.activityRule.scenario.onActivity { resumed ->
                val request = TransferRequest(SyncKind.SYNC)
                val job = buildTransferJob(resumed, request, 1_024, NetworkLevel.EVERYWHERE)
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
                    scheduler.getPendingJob(SyncJobService.JOB_ID) == null &&
                    notifications.activeNotifications.any { it.id == syncResultId } &&
                    notifications.activeNotifications.none { it.id == TransferNotifications.JOB_RUNNING_ID }
            }
            val paused = notifications.activeNotifications.single { it.id == syncResultId }
            assertTrue(paused.notification.actions.any { it.title == activity.getString(R.string.resume) })
        } finally {
            workManager.cancelWorkById(probe.id)
            scheduler.cancel(SyncJobService.JOB_ID)
            notifications.cancel(syncResultId)
            transfers.stop()
            container.settings.setChangesLevel(previous.changes)
            container.settings.setLargeLevel(previous.large)
        }
    }

    @Test
    fun workManagerAnswersWhileRunsThatWaitForItHoldEveryDefaultThread() {
        val threads = maxOf(2, Runtime.getRuntime().availableProcessors())
        val waiting = CountDownLatch(threads)
        val answered = CountDownLatch(1)
        try {
            repeat(threads) {
                CoroutineScope(Dispatchers.Default).launch {
                    waiting.countDown()
                    answered.await()
                }
            }
            assertTrue(waiting.await(30, TimeUnit.SECONDS))
            WorkManager.getInstance(compose.activity).getWorkInfosForUniqueWork(UPDATES).get(30, TimeUnit.SECONDS)
        } finally {
            answered.countDown()
        }
    }

    @Test
    fun syncCarriesTheChosenNetworkAndDownloadNowHasItsOwnJob() {
        val activity = compose.activity
        val sync = TransferRequest(SyncKind.SYNC)
        val wifi = buildTransferJob(activity, sync, 0, NetworkLevel.WIFI)
        val mobile = buildTransferJob(activity, sync, 0, NetworkLevel.WIFI_MOBILE)
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(FileRef("media", "file.txt")))
        val any = buildTransferJob(activity, download, 0, NetworkLevel.EVERYWHERE, "attempt")

        assertEquals(SyncJobService.JOB_ID, wifi.id)
        assertEquals(wifi.id, mobile.id)
        assertEquals(SyncJobService.DOWNLOAD_JOB_ID, any.id)
        assertTrue(wifi.id != any.id)
        assertEquals(download, TransferIntents.decode(any.extras))
        assertEquals("attempt", any.extras.getString(DOWNLOAD_ATTEMPT))
        assertTrue(requireNotNull(wifi.requiredNetwork).hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        assertTrue(requireNotNull(mobile.requiredNetwork).hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING))
        assertFalse(requireNotNull(any.requiredNetwork).hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        assertFalse(requireNotNull(any.requiredNetwork).hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING))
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
