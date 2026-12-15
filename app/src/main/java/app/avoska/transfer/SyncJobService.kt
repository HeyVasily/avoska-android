package app.avoska.transfer

import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.util.Log
import app.avoska.AvoskaApp
import app.avoska.DebugHooks
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferRequest
import app.avoska.engine.TransferResult
import app.avoska.engine.Transfers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Hosts transfers explicitly requested from a visible activity. */
class SyncJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val active = mutableMapOf<Int, RunningJob>()
    private var finishingSync: RunningJob? = null

    override fun onStartJob(params: JobParameters): Boolean {
        DebugHooks.engineTrace.jobStarted()
        val request = TransferIntents.decode(params.extras) ?: return false
        if (request.kind == SyncKind.UPDATE) return false
        val container = (application as AvoskaApp).container()
        val transfers = container.transfers ?: return false
        // Dispatched before Android refused the Sync's job: the refusal's Resume notification stays.
        if (request.kind == SyncKind.SYNC && transfers.syncStartRefused()) return false
        // Dispatched before the job of an earlier Download now was cancelled or replaced.
        val attempt = if (request.kind == SyncKind.SINGLE_DOWNLOAD) params.downloadAttempt() else null
        if (attempt != null && transfers.downloadStartStale(attempt)) return false
        val job = RunningJob(
            request, transfers, params.extras.getString(SYNC_CONSTRAINT), applicationContext.localDiscoveryLock(), attempt,
        )
        if (params.jobId == JOB_ID) finishingSync = null
        active[params.jobId] = job
        val notificationId = if (request.kind == SyncKind.SYNC) TransferNotifications.JOB_RUNNING_ID
            else TransferNotifications.DOWNLOAD_RUNNING_ID
        val notifications = TransferNotifications(this)
        notifications.createChannel()
        notifications.clear(TransferNotifications.resultId(request.kind))
        setNotification(
            params, notificationId, notifications.running(request),
            JOB_END_NOTIFICATION_POLICY_REMOVE,
        )
        Log.i(TRANSFER_LOG_TAG, "UIDT notification attached")
        scope.launch {
            val reporter = launch {
                var running = false
                transfers.state.collect { state ->
                    if (active[params.jobId] === job && !job.stopped &&
                        state.phase == TransferPhase.RUNNING && state.request == request
                    ) {
                        if (!running) {
                            running = true
                            Log.i(TRANSFER_LOG_TAG, "$RUNNING_LINE ${request.kind}")
                        }
                        // Through the job like the first post, so updates reach the system in order.
                        setNotification(
                            params, notificationId, notifications.running(request, state.status),
                            JOB_END_NOTIFICATION_POLICY_REMOVE,
                        )
                    }
                }
            }
            var end = SyncJobEnd.QUIET
            try {
                val result = transfers.run(request, isStopped = { job.stopped }, attempt = attempt)
                DebugHooks.engineTrace.jobEnded(result)
                if (active[params.jobId] === job) {
                    val status = transfers.state.value.takeIf { it.request == request }?.status
                    end = syncJobEnd(request.kind, result, status != null, transfers.syncStartRefused())
                    if (end == SyncJobEnd.REPORT) notifications.result(request, result, status)
                }
            } finally {
                reporter.cancel()
                job.discovery?.release()
                if (active[params.jobId] === job) {
                    active.remove(params.jobId)
                    val retry = end == SyncJobEnd.RETRY
                    if (!job.stopped && end == SyncJobEnd.REFUSED) {
                        // The refusal cancelled this job and shows the pause: finish without a retry.
                        jobFinished(params, false)
                    } else if (!job.stopped) {
                        // Wait for the network the setting needs now: Android stops this job for its replacement.
                        val needed = container.syncConstraint()
                        val refresh = if (retry && job.constraint != needed.name) {
                            container.refreshSyncJob()
                        } else SyncJobRefresh.KEPT
                        if (refusalCancelsSyncJob(refresh)) {
                            transfers.syncNotRescheduled()
                            jobFinished(params, false)
                        } else if (refresh != SyncJobRefresh.REPLACED) {
                            // Kept, or a refused loosening: this job retries on its own network.
                            // Android can deliver a stop that was queued before this finish reply.
                            if (retry) finishingSync = job
                            jobFinished(params, retry)
                        }
                    }
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        DebugHooks.engineTrace.jobStopped(params.stopReason)
        val connectivity = params.stopReason == JobParameters.STOP_REASON_CONSTRAINT_CONNECTIVITY
        val request = TransferIntents.decode(params.extras)
        val constraint = params.extras.getString(SYNC_CONSTRAINT)
        val job = active[params.jobId] ?: return connectivity && params.jobId == JOB_ID &&
            finishingSync?.connectivityStoppedAfterFinish(request, constraint) == true
        if (!job.matches(request, constraint) || (job.attempt != null && job.attempt != params.downloadAttempt())) return false
        job.stopped = true
        // The coroutine may still flush parts; the job no longer runs.
        job.discovery?.release()
        Log.i(TRANSFER_LOG_TAG, "$STOPPED_LINE ${params.stopReason}")
        val cancelled = params.stopReason == JobParameters.STOP_REASON_CANCELLED_BY_APP
        val pendingConstraint = if (cancelled && job.request.kind == SyncKind.SYNC) {
            getSystemService(JobScheduler::class.java).getPendingJob(params.jobId)?.extras?.getString(SYNC_CONSTRAINT)
        } else null
        val replaced = pendingConstraint != null && pendingConstraint != job.constraint
        // The coroutine still owns part flushing and releases the engine hold when it exits.
        return job.transfers.systemStopped(
            job.request,
            connectivity = connectivity,
            cancelledByApp = cancelled && !replaced,
            replaced = replaced,
            attempt = job.attempt,
        )
    }

    /** Empty for a job that a version without attempts installed. */
    private fun JobParameters.downloadAttempt(): String = extras.getString(DOWNLOAD_ATTEMPT).orEmpty()

    internal class RunningJob(
        val request: TransferRequest,
        val transfers: Transfers,
        val constraint: String?,
        val discovery: HeldLock?,
        val attempt: String? = null,
    ) {
        var stopped = false

        fun matches(request: TransferRequest?, constraint: String?): Boolean =
            this.request == request && this.constraint == constraint

        fun connectivityStoppedAfterFinish(request: TransferRequest?, constraint: String?): Boolean =
            matches(request, constraint) && transfers.waitingSyncConnectivityStopped()
    }

    companion object {
        const val JOB_ID = 71
        const val DOWNLOAD_JOB_ID = 72
        const val RUNNING_LINE = "Sync job transfer running:"
        const val STOPPED_LINE = "Sync job stopped by the system, reason"
    }
}

/** How a transfer job ends after its run. */
internal enum class SyncJobEnd { QUIET, REPORT, RETRY, REFUSED }

/**
 * A Sync whose job Android refused ([refused]) ends without a retry or a notification of its own;
 * a Sync paused for its network retries; other results are reported unless a pause is not shown.
 */
internal fun syncJobEnd(kind: SyncKind, result: TransferResult, shown: Boolean, refused: Boolean): SyncJobEnd = when {
    kind == SyncKind.SYNC && refused -> SyncJobEnd.REFUSED
    kind == SyncKind.SYNC && result == TransferResult.Paused(TransferPause.NETWORK) -> SyncJobEnd.RETRY
    result !is TransferResult.Paused || shown -> SyncJobEnd.REPORT
    else -> SyncJobEnd.QUIET
}
