package app.avoska.transfer

import android.Manifest
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.net.NetworkCapabilities
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AvoskaApp
import app.avoska.MainActivity
import app.avoska.R
import app.avoska.SyncNetwork
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncJobTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun notificationPausesScheduledUserJob() {
        val activity = compose.activity
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.grantRuntimePermission(activity.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val scheduler = activity.getSystemService(JobScheduler::class.java)
        val notifications = activity.getSystemService(NotificationManager::class.java)
        val container = (activity.application as AvoskaApp).container()
        val transfers = requireNotNull(container.transfers)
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
            scheduler.cancel(SyncJobService.JOB_ID)
            notifications.cancel(TransferNotifications.RESULT_ID)
            transfers.stop()
            container.settings.setSyncNetwork(previous)
        }
    }
}
