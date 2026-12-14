package app.avoska.transfer

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.MainActivity
import app.avoska.R
import app.avoska.engine.FileRef
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferRequest
import app.avoska.engine.TransferResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TransferCompletionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val notifications = TransferNotifications(context)

    @get:Rule
    val notices = object : ExternalResource() {
        override fun before() {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
            notifications.createChannel()
            after()
        }

        override fun after() {
            for (request in requests) notifications.clear(TransferNotifications.resultId(request.kind))
            notifications.clear(TransferNotifications.RESULT_ID)
            notifications.clearBackgroundCompletions()
        }
    }

    @Test
    fun foregroundSyncAndDownloadNowExpire() {
        ActivityScenario.launch(MainActivity::class.java).use {
            for (request in requests) {
                finish(request)
                val id = TransferNotifications.resultId(request.kind)
                val result = awaitNotification(id)
                assertEquals(3000L, result.timeoutAfter)
                await { notification(id) == null }
            }
        }
    }

    @Test
    fun backgroundCompletionsHaveAThirtySecondTimeoutAndClearOnOpen() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for (request in requests + TransferRequest(SyncKind.UPDATE)) {
                scenario.moveToState(Lifecycle.State.CREATED)
                finish(request)
                val id = TransferNotifications.backgroundCompletionId(request.kind)
                assertEquals(30_000L, awaitNotification(id).timeoutAfter)
                scenario.moveToState(Lifecycle.State.RESUMED)
                await { notification(id) == null }
            }
        }
    }

    @Test
    fun eachTransferKeepsItsOwnResumeActionThroughSyncCompletion() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val (sync, download) = requests
            val update = TransferRequest(SyncKind.UPDATE)
            instrumentation.runOnMainSync {
                notifications.result(update, TransferResult.Paused(TransferPause.USER), status = null)
                notifications.result(download, TransferResult.Paused(TransferPause.USER), status = null)
            }
            val downloadId = TransferNotifications.resultId(download.kind)
            val updateId = TransferNotifications.resultId(update.kind)
            await { notification(downloadId) != null && notification(updateId) != null }
            assertNotEquals(resumeIntent(downloadId), resumeIntent(updateId))
            finish(sync)
            awaitNotification(TransferNotifications.resultId(sync.kind))
            assertNotNull(resumeIntent(downloadId))
            assertNotNull(resumeIntent(updateId))
        }
    }

    private fun resumeIntent(id: Int) = requireNotNull(notification(id)).actions
        .single { it.title == context.getString(R.string.resume) }.actionIntent

    private fun finish(request: TransferRequest) = instrumentation.runOnMainSync {
        notifications.result(request, TransferResult.Finished(1), status = null)
    }

    private fun notification(id: Int) = manager.activeNotifications.firstOrNull { it.id == id }?.notification

    private fun awaitNotification(id: Int): Notification {
        await { notification(id) != null }
        return requireNotNull(notification(id)).also {
            assertEquals(context.getString(R.string.sync_finished), it.extras.getCharSequence(Notification.EXTRA_TITLE))
            assertNotNull(it.contentIntent)
            assertEquals(Notification.FLAG_AUTO_CANCEL, it.flags and Notification.FLAG_AUTO_CANCEL)
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for the completion notification to change" }
            SystemClock.sleep(50)
        }
    }

    private companion object {
        val requests = listOf(
            TransferRequest(SyncKind.SYNC),
            TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(FileRef("test", "file.txt"))),
        )
    }
}
