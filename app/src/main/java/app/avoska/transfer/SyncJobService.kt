package app.avoska.transfer

import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.util.Log
import app.avoska.AvoskaApp
import app.avoska.DebugHooks
import app.avoska.SyncNetwork
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferRequest
import app.avoska.engine.TransferResult
import app.avoska.engine.Transfers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Hosts transfers explicitly requested from a visible activity. */
class SyncJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val active = mutableMapOf<Int, RunningJob>()

    override fun onStartJob(params: JobParameters): Boolean {
        val request = TransferIntents.decode(params.extras) ?: return false
        if (request.kind == SyncKind.UPDATE) return false
        val ticket = params.extras.getString(JOB_TICKET) ?: return false
        val pending = getSystemService(JobScheduler::class.java).getPendingJob(params.jobId)
        if (pending?.extras?.getString(JOB_TICKET) != ticket) return false
        val container = (application as AvoskaApp).container()
        val transfers = container.transfers ?: return false
        if (!transfers.attach(request, ticket)) return false
        DebugHooks.engineTrace.jobStarted()
        val job = RunningJob(request, transfers, ticket, params.extras.getString(SYNC_CONSTRAINT))
        active[params.jobId] = job
        val notificationId = if (request.kind == SyncKind.SYNC) TransferNotifications.JOB_RUNNING_ID
            else TransferNotifications.DOWNLOAD_RUNNING_ID
        val notifications = TransferNotifications(this)
        notifications.createChannel()
        notifications.clear(TransferNotifications.RESULT_ID)
        setNotification(
            params, notificationId, notifications.running(request, ticket = ticket),
            JOB_END_NOTIFICATION_POLICY_REMOVE,
        )
        Log.i(TRANSFER_LOG_TAG, "UIDT notification attached")
        scope.launch {
            val reporter = launch {
                var running = false
                transfers.state.collect { state ->
                    if (active[params.jobId] === job && !job.stopped.isCompleted &&
                        state.phase == TransferPhase.RUNNING && state.request == request
                    ) {
                        if (!running) {
                            running = true
                            Log.i(TRANSFER_LOG_TAG, "$RUNNING_LINE ${request.kind}")
                        }
                        // Through the job like the first post, so updates reach the system in order.
                        setNotification(
                            params, notificationId, notifications.running(request, state.status, ticket),
                            JOB_END_NOTIFICATION_POLICY_REMOVE,
                        )
                    }
                }
            }
            var retry = false
            try {
                val result = transfers.run(request, ticket, job.stopped)
                DebugHooks.engineTrace.jobEnded(result)
                if (active[params.jobId] === job) {
                    val status = transfers.status(request.kind, ticket)
                    if (request.kind == SyncKind.SYNC && result == TransferResult.Paused(TransferPause.NETWORK)) {
                        retry = container.settings.preferences.value.syncNetwork != SyncNetwork.OFF
                    } else if (result !is TransferResult.Paused || status != null) {
                        notifications.result(request, result, status)
                    }
                }
            } finally {
                reporter.cancel()
                if (active[params.jobId] === job) {
                    active.remove(params.jobId)
                    if (!job.stopped.isCompleted) jobFinished(params, retry)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        DebugHooks.engineTrace.jobStopped(params.stopReason)
        val job = active[params.jobId] ?: return false
        if (params.extras.getString(JOB_TICKET) != job.ticket ||
            params.extras.getString(SYNC_CONSTRAINT) != job.constraint) return false
        job.stopped.complete(Unit)
        Log.i(TRANSFER_LOG_TAG, "$STOPPED_LINE ${params.stopReason}")
        val cancelled = params.stopReason == JobParameters.STOP_REASON_CANCELLED_BY_APP
        val connectivity = params.stopReason == JobParameters.STOP_REASON_CONSTRAINT_CONNECTIVITY
        val replacement = if (cancelled && job.request.kind == SyncKind.SYNC) {
            getSystemService(JobScheduler::class.java).getPendingJob(params.jobId)?.extras
        } else null
        val replaced = replacement?.getString(JOB_TICKET) == job.ticket &&
            replacement.getString(SYNC_CONSTRAINT) != job.constraint
        val retry = job.transfers.systemStopped(
            job.request,
            connectivity = connectivity || replaced,
            cancelledByApp = cancelled && !replaced,
            ticket = job.ticket,
        )
        // The coroutine still owns part flushing and releases the engine hold when it exits.
        return connectivity && retry
    }

    private class RunningJob(
        val request: TransferRequest,
        val transfers: Transfers,
        val ticket: String,
        val constraint: String?,
    ) {
        val stopped = CompletableDeferred<Unit>()
    }

    companion object {
        const val JOB_ID = 71
        const val DOWNLOAD_JOB_ID = 72
        const val RUNNING_LINE = "Sync job transfer running:"
        const val STOPPED_LINE = "Sync job stopped by the system, reason"
    }
}
