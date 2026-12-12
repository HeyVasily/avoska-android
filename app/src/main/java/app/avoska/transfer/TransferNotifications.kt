package app.avoska.transfer

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import app.avoska.AvoskaApp
import app.avoska.R
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncStatus
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferRequest
import app.avoska.engine.TransferResult
import app.avoska.ui.common.formatProgress
import app.avoska.ui.common.percent

private const val PAUSE = "app.avoska.transfer.PAUSE"
private const val STOP = "app.avoska.transfer.STOP"
private const val STOP_RESULT = "app.avoska.transfer.STOP_RESULT"
private const val KIND = "kind"
private const val ID = "id"
private const val TICKET = "ticket"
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

    fun clearPause(kind: SyncKind, id: Long?) {
        if (manager.activeNotifications.any {
                it.id == RESULT_ID && it.notification.extras.getString(KIND) == kind.name &&
                    it.notification.extras.getLong(ID) == (id ?: 0L)
            }
        ) clear(RESULT_ID)
    }

    fun running(request: TransferRequest, status: SyncStatus? = null, ticket: String? = null): Notification {
        val waiting = status?.waitingForDevice == true
        val starting = !waiting && (status == null || status.starting)
        val title = when {
            starting -> context.getString(R.string.sync_starting)
            request.kind == SyncKind.UPDATE -> context.getString(R.string.updating_percent, status.progressPercent())
            else -> context.getString(R.string.syncing_percent, status.progressPercent())
        }
        return builder(title).apply {
            setOngoing(request.kind != SyncKind.UPDATE)
            setOnlyAlertOnce(true)
            setProgress(100, status.progressPercent(), starting)
            if (!starting) {
                setContentText(if (waiting) context.getString(R.string.sync_waiting_for_device) else status.sizeText())
                addAction(action(R.string.pause, broadcast(PAUSE, request.kind, status.id, ticket)))
            }
            addAction(action(R.string.stop, broadcast(STOP, request.kind, status?.id, ticket)))
        }.build()
    }

    fun waitingForNetwork(status: SyncStatus?, ticket: String?) {
        if (status == null) {
            clear(WAITING_SYNC_ID)
            return
        }
        show(WAITING_SYNC_ID, builder(R.string.update_waiting_network).apply {
            setOnlyAlertOnce(true)
            if (status.totalBytes > 0) setProgress(100, status.progressPercent(), false)
            addAction(action(R.string.stop, broadcast(STOP, SyncKind.SYNC, status.id, ticket)))
        }.build())
    }

    fun result(
        request: TransferRequest,
        result: TransferResult,
        status: SyncStatus?,
    ) {
        var id = RESULT_ID
        val notification = when (result) {
            is TransferResult.Paused -> paused(request, result.reason, status)

            is TransferResult.Finished -> {
                if (result.files == 0) return
                val title = if (request.kind == SyncKind.UPDATE) R.string.update_finished else R.string.sync_finished
                val background = request.kind != SyncKind.UPDATE &&
                    (context.applicationContext as AvoskaApp).container().visibleActivities == 0
                if (background) id = BACKGROUND_FINISHED_ID
                builder(title).apply {
                    setContentText(context.resources.getQuantityString(R.plurals.files_downloaded, result.files, result.files))
                    setTimeoutAfter(if (background) 30_000 else 3_000)
                    setAutoCancel(true)
                }
            }

            is TransferResult.Failed -> {
                if (request.kind == SyncKind.UPDATE && result.reason == SyncFailure.CONNECTION_LOST) return
                val (title, body) = when (result.reason) {
                    SyncFailure.CONNECTION_LOST -> R.string.sync_stopped to R.string.notification_connection_lost_text
                    SyncFailure.OUT_OF_SPACE -> R.string.sync_stopped to R.string.notification_out_of_space_text
                    SyncFailure.OTHER -> R.string.failure_other to R.string.notification_failed_text
                }
                builder(title).apply {
                    text(context.getString(body))
                    setAutoCancel(true)
                }
            }

            TransferResult.Busy, TransferResult.Stopped -> return
        }
        show(id, notification.build())
    }

    private fun paused(
        request: TransferRequest,
        reason: TransferPause,
        status: SyncStatus?,
    ): Notification.Builder {
        val automatic = request.kind == SyncKind.UPDATE
        val resumesAutomatically = automatic && reason == TransferPause.NETWORK
        val title = if (automatic && reason != TransferPause.OFFLINE) R.string.update_paused else R.string.sync_paused
        val body = when (reason) {
            TransferPause.USER -> status?.sizeText()
            TransferPause.OFFLINE -> context.getString(R.string.block_offline_mode)
            TransferPause.NETWORK -> context.getString(R.string.update_waiting_network)
        }
        return builder(title).apply {
            addExtras(Bundle().apply {
                putString(KIND, request.kind.name)
                status?.let { putLong(ID, it.id) }
            })
            if (status != null && status.totalBytes > 0) setProgress(100, status.progressPercent(), false)
            if (body != null) {
                if (!resumesAutomatically && reason != TransferPause.USER) {
                    text(body, context.getString(R.string.notification_resume_hint))
                } else {
                    setContentText(body)
                }
            }
            if (!resumesAutomatically) addAction(action(R.string.resume, TransferIntents.open(context, request)))
            addAction(action(R.string.stop, broadcast(STOP_RESULT, request.kind, status?.id)))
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

    private fun broadcast(action: String, kind: SyncKind, id: Long?, ticket: String? = null): PendingIntent {
        val intent = Intent(context, TransferActionReceiver::class.java).setAction(action).apply {
            data = Uri.fromParts("avoska-transfer", "${kind.name}/${ticket ?: id}", null)
            putExtra(KIND, kind.name)
            if (ticket != null) putExtra(TICKET, ticket)
            else if (id != null) putExtra(ID, id)
        }
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun SyncStatus?.progressPercent() = if (this == null) 0 else percent(doneBytes, totalBytes)

    private fun SyncStatus.sizeText(): String {
        val (done, total) = formatProgress(doneBytes, totalBytes, context.resources.configuration.locales[0])
        return context.getString(R.string.progress_sizes, done, total)
    }

    companion object {
        const val JOB_RUNNING_ID = 710
        const val WORKER_RUNNING_ID = 711
        const val RESULT_ID = 712
        const val BACKGROUND_FINISHED_ID = 713
        const val WAITING_SYNC_ID = 714
        const val DOWNLOAD_RUNNING_ID = 715
    }
}

class TransferActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != PAUSE && action != STOP && action != STOP_RESULT) return
        val kind = SyncKind.entries.firstOrNull { it.name == intent.getStringExtra(KIND) } ?: return
        val id = intent.getLongExtra(ID, 0).takeIf { it != 0L }
        val ticket = intent.getStringExtra(TICKET)
        val transfers = (context.applicationContext as AvoskaApp).container().transfers ?: return
        if (action == PAUSE) transfers.pause(kind, id, ticket) else transfers.stop(kind, id, ticket)
        if (action == STOP_RESULT) TransferNotifications(context).clearPause(kind, id)
    }
}
