package app.avoska.transfer

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import app.avoska.AvoskaApp
import app.avoska.R
import app.avoska.engine.RunStage
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncStatus
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferRequest
import app.avoska.engine.TransferResult
import app.avoska.ui.common.formatProgress
import app.avoska.ui.common.formatSize
import app.avoska.ui.common.percent
import app.avoska.ui.common.timeLeftText
import app.avoska.ui.files.failureTitle

private const val PAUSE = "app.avoska.transfer.PAUSE"
private const val STOP = "app.avoska.transfer.STOP"
private const val STOP_SYNC = "app.avoska.transfer.STOP_SYNC"
private const val KIND = "kind"
private const val CHANNEL = "transfers"

internal class TransferNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL, context.getString(R.string.notification_channel_transfers), NotificationManager.IMPORTANCE_LOW,
        )
        channel.description = context.getString(R.string.notification_channel_transfers_description)
        manager.createNotificationChannel(channel)
    }

    @SuppressLint("MissingPermission")
    fun show(id: Int, notification: Notification) {
        // The framework suppresses these posts when permission or the channel is disabled.
        manager.notify(id, notification)
    }

    fun clear(id: Int) = manager.cancel(id)

    /** Notices meant for a user away from Avoska: background completions, a waiting update, days without a sync. */
    fun clearBackgroundCompletions() {
        SyncKind.entries.forEach { clear(backgroundCompletionId(it)) }
        clear(UPDATE_WAITING_ID)
        clear(NOT_SYNCED_ID)
    }

    fun running(request: TransferRequest, status: SyncStatus? = null): Notification {
        val waiting = status?.waitingForDevice == true
        val starting = !waiting && (status == null || status.starting)
        // Changes from the phone go first; before them and before a plan there are no files to count.
        val stage = status?.stage
        val sending = status?.changesLeft?.takeIf { !starting && stage == RunStage.SENDING_CHANGES }
        val preparing = !starting && stage == RunStage.PREPARING
        val title = when {
            starting || preparing -> context.getString(R.string.sync_starting)
            sending != null -> context.getString(R.string.sending_changes)
            else -> context.getString(R.string.syncing_percent, status.progressPercent())
        }
        val automatic = request.kind == SyncKind.UPDATE
        return builder(title).apply {
            setOngoing(!automatic)
            setOnlyAlertOnce(true)
            setProgress(100, status.progressPercent(), starting || preparing || sending != null)
            if (!starting) {
                when {
                    waiting -> context.getString(R.string.sync_waiting_for_device)
                    sending != null -> context.resources.getQuantityString(R.plurals.changes_left, sending, sending)
                    preparing -> null
                    automatic -> status.filesText()
                    else -> status.progressText()
                }?.let(::setContentText)
                // An automatic run only stops: it runs again with the next period.
                if (!automatic) addAction(action(R.string.pause, broadcast(PAUSE, request.kind)))
            }
            addAction(action(R.string.stop, broadcast(STOP, request.kind)))
        }.build()
    }

    /**
     * Android restricts Avoska's background use, so no background period runs: one notice says an
     * update waits, and Sync now opens Avoska and starts a Sync.
     */
    fun updateWaiting() {
        val sync = TransferIntents.open(context, TransferRequest(SyncKind.SYNC))
        show(UPDATE_WAITING_ID, builder(R.string.update_waiting).apply {
            text(context.getString(R.string.update_waiting_text))
            setContentIntent(sync)
            setAutoCancel(true)
            addAction(action(R.string.sync_now, sync))
        }.build())
    }

    /** Three days without a sync: Sync now opens Avoska and starts one. */
    fun notSynced() {
        val sync = TransferIntents.open(context, TransferRequest(SyncKind.SYNC))
        show(NOT_SYNCED_ID, builder(R.string.not_synced).apply {
            text(context.getString(R.string.not_synced_text))
            setContentIntent(sync)
            setAutoCancel(true)
            addAction(action(R.string.sync_now, sync))
        }.build())
    }

    fun waitingForNetwork(status: SyncStatus?) {
        if (status == null) {
            clear(WAITING_SYNC_ID)
            return
        }
        show(WAITING_SYNC_ID, builder(R.string.update_waiting_network).apply {
            setOnlyAlertOnce(true)
            if (status.totalBytes > 0) setProgress(100, status.progressPercent(), false)
            addAction(action(R.string.stop, broadcast(STOP_SYNC, SyncKind.SYNC)))
        }.build())
    }

    fun result(request: TransferRequest, result: TransferResult, status: SyncStatus?) {
        var id = resultId(request.kind)
        val notification = when (result) {
            is TransferResult.Paused -> {
                // An automatic run goes on by itself when an allowed network returns.
                if (request.kind == SyncKind.UPDATE && result.reason == TransferPause.NETWORK) return
                paused(request, result.reason, status)
            }

            is TransferResult.Finished -> {
                if (result.files == 0) return
                val background = (context.applicationContext as AvoskaApp).container().visibleActivities == 0
                if (background) id = backgroundCompletionId(request.kind)
                builder(R.string.sync_finished).apply {
                    setContentText(context.resources.getQuantityString(R.plurals.files_downloaded, result.files, result.files))
                    setTimeoutAfter(if (background) 30_000 else 3_000)
                    setAutoCancel(true)
                }
            }

            is TransferResult.Failed -> {
                // WorkManager tries an automatic run again; only a lack of space needs the user.
                if (request.kind == SyncKind.UPDATE && result.reason != SyncFailure.OUT_OF_SPACE) return
                val (title, body) = when (result.reason) {
                    SyncFailure.CONNECTION_LOST -> R.string.sync_stopped to context.getString(R.string.sheet_connection_lost_text)
                    SyncFailure.OUT_OF_SPACE -> R.string.sync_stopped to outOfSpaceText()
                    SyncFailure.OTHER -> R.string.failure_other to context.getString(R.string.notification_failed_text)
                    else -> R.string.failure_other to context.getString(failureTitle(result.reason))
                }
                builder(title).apply {
                    text(body)
                    setAutoCancel(true)
                }
            }

            TransferResult.Busy, TransferResult.Stopped, is TransferResult.Continued, TransferResult.Unreachable -> return
        }
        show(id, notification.build())
    }

    /** The missing amount as the status sheet names it, unless space was freed meanwhile. */
    private fun outOfSpaceText(): String {
        val status = (context.applicationContext as AvoskaApp).container().engine.status.value
        val missing = status.spaceRequired - status.freeBytes
        return if (missing > 0) context.getString(R.string.notification_out_of_space_text, formatSize(missing))
            else context.getString(R.string.status_no_space)
    }

    private fun paused(request: TransferRequest, reason: TransferPause, status: SyncStatus?): Notification.Builder {
        val body = when (reason) {
            TransferPause.USER -> status?.sizeText()
            TransferPause.OFFLINE -> context.getString(R.string.block_offline_mode)
            TransferPause.NETWORK -> context.getString(R.string.pause_reason_network_lost)
        }
        return builder(R.string.sync_paused).apply {
            if (status != null && status.totalBytes > 0) setProgress(100, status.progressPercent(), false)
            if (body != null) text(body, context.getString(R.string.notification_resume_hint).takeIf { reason != TransferPause.USER })
            addAction(action(R.string.resume, TransferIntents.open(context, request)))
            addAction(action(R.string.stop, broadcast(STOP, request.kind)))
        }
    }

    private fun Notification.Builder.text(body: String, secondLine: String? = null) {
        val expanded = listOfNotNull(body, secondLine).joinToString("\n")
        setContentText(body)
        setStyle(Notification.BigTextStyle().bigText(expanded))
    }

    private fun builder(title: Int) = builder(context.getString(title))

    private fun builder(title: String) = Notification.Builder(context, CHANNEL)
        .setContentTitle(title)
        .setContentIntent(TransferIntents.open(context))
        .setSmallIcon(R.drawable.ic_down)

    private fun action(label: Int, intent: PendingIntent): Notification.Action =
        Notification.Action.Builder(null, context.getString(label), intent).build()

    private fun broadcast(action: String, kind: SyncKind): PendingIntent = PendingIntent.getBroadcast(
        context, kind.ordinal, Intent(context, TransferActionReceiver::class.java)
            .setAction(action).putExtra(KIND, kind.name),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun SyncStatus?.progressPercent() = if (this == null) 0 else percent(doneBytes, totalBytes)

    /** "2.3 of 6.8 GB · about 12 min left" while the rate is known. */
    private fun SyncStatus.progressText(): String {
        val left = secondsLeft?.let { context.getString(R.string.separator) + timeLeftText(context.resources, it) }
        return sizeText() + left.orEmpty()
    }

    /** "3 of 12 files · 120 of 800 MB". */
    private fun SyncStatus.filesText(): String =
        context.resources.getQuantityString(R.plurals.files_done, fileCount, filesDone, fileCount) +
            context.getString(R.string.separator) + sizeText()

    private fun SyncStatus.sizeText(): String {
        val (done, total) = formatProgress(doneBytes, totalBytes, context.resources.configuration.locales[0])
        return context.getString(R.string.progress_sizes, done, total)
    }

    companion object {
        const val JOB_RUNNING_ID = 710
        const val WORKER_RUNNING_ID = 711
        private const val SYNC_RESULT_ID = 712
        private const val SYNC_BACKGROUND_FINISHED_ID = 713
        const val WAITING_SYNC_ID = 714
        const val DOWNLOAD_RUNNING_ID = 715
        const val RESULT_ID = 716
        private const val DOWNLOAD_RESULT_ID = 717
        private const val DOWNLOAD_BACKGROUND_FINISHED_ID = 718
        const val UPDATE_WAITING_ID = 719
        private const val UPDATE_BACKGROUND_FINISHED_ID = 720
        private const val NOT_SYNCED_ID = 721

        fun resultId(kind: SyncKind): Int = when (kind) {
            SyncKind.SYNC -> SYNC_RESULT_ID
            SyncKind.SINGLE_DOWNLOAD -> DOWNLOAD_RESULT_ID
            SyncKind.UPDATE -> RESULT_ID
        }

        fun backgroundCompletionId(kind: SyncKind): Int = when (kind) {
            SyncKind.SYNC -> SYNC_BACKGROUND_FINISHED_ID
            SyncKind.SINGLE_DOWNLOAD -> DOWNLOAD_BACKGROUND_FINISHED_ID
            SyncKind.UPDATE -> UPDATE_BACKGROUND_FINISHED_ID
        }
    }
}

class TransferActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != PAUSE && action != STOP && action != STOP_SYNC) return
        val transfers = (context.applicationContext as AvoskaApp).container().transfers ?: return
        val kind = SyncKind.entries.firstOrNull { it.name == intent.getStringExtra(KIND) } ?: return
        val saved = if (action == PAUSE) transfers.pause(kind) else transfers.stop(kind)
        if (!saved) Toast.makeText(context, R.string.message_sync_not_changed, Toast.LENGTH_LONG).show()
    }
}
