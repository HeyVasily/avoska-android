package app.avoska.transfer

import android.app.job.JobParameters
import android.app.job.JobService
import android.util.Log
import app.avoska.AvoskaApp
import app.avoska.BuildConfig
import app.avoska.DebugHooks
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferRequest
import app.avoska.engine.TransferResult
import app.avoska.engine.Transfers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Hosts transfers explicitly requested from a visible activity. */
class SyncJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var active: RunningJob? = null

    override fun onStartJob(params: JobParameters): Boolean {
        DebugHooks.engineTrace.jobStarted()
        val request = TransferIntents.decode(params.extras) ?: return false
        if (request.kind == SyncKind.UPDATE) return false
        val container = (application as AvoskaApp).container()
        val transfers = container.transfers ?: return false
        val job = RunningJob(request, transfers)
        active = job
        val notifications = TransferNotifications(this)
        notifications.createChannel()
        notifications.clear(TransferNotifications.RESULT_ID)
        setNotification(
            params, TransferNotifications.JOB_RUNNING_ID, notifications.running(request),
            JOB_END_NOTIFICATION_POLICY_REMOVE,
        )
        Log.i(TRANSFER_LOG_TAG, "UIDT notification attached")
        scope.launch {
            val reporter = launch {
                var running = false
                transfers.state.collect { state ->
                    if (active === job && !job.stopped &&
                        state.phase == TransferPhase.RUNNING && state.request == request
                    ) {
                        if (!running) {
                            running = true
                            Log.i(TRANSFER_LOG_TAG, "$RUNNING_LINE ${request.kind}")
                        }
                        // Through the job like the first post, so updates reach the system in order.
                        setNotification(
                            params, TransferNotifications.JOB_RUNNING_ID, notifications.running(request, state.status),
                            JOB_END_NOTIFICATION_POLICY_REMOVE,
                        )
                    }
                }
            }
            // Debug builds log the transfer's checks so tests can see it keep working (dev/instrumented-tests.sh).
            val checks = if (BuildConfig.DEBUG) {
                launch {
                    transfers.checks.map { it / CHECKS_LOGGED }.distinctUntilChanged().collect {
                        Log.d(TRANSFER_LOG_TAG, "$CHECKS_LINE ${it * CHECKS_LOGGED}")
                    }
                }
            } else {
                null
            }
            try {
                val result = transfers.run(request)
                DebugHooks.engineTrace.jobEnded(result)
                if (active === job) {
                    val status = transfers.state.value.takeIf { it.request == request }?.status
                    if (result !is TransferResult.Paused || status != null) {
                        notifications.result(request, result, status, container.networkBlock.value)
                    }
                }
            } finally {
                reporter.cancel()
                checks?.cancel()
                if (active === job) {
                    active = null
                    if (!job.stopped) jobFinished(params, false)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        DebugHooks.engineTrace.jobStopped(params.stopReason)
        val job = active ?: return false
        if (TransferIntents.decode(params.extras) != job.request) return false
        job.stopped = true
        Log.i(TRANSFER_LOG_TAG, "$STOPPED_LINE ${params.stopReason}")
        job.transfers.systemStopped(
            job.request,
            connectivity = params.stopReason == JobParameters.STOP_REASON_CONSTRAINT_CONNECTIVITY,
            cancelledByApp = params.stopReason == JobParameters.STOP_REASON_CANCELLED_BY_APP,
        )
        // The coroutine still owns part flushing and releases the engine hold when it exits.
        return false
    }

    private class RunningJob(val request: TransferRequest, val transfers: Transfers) {
        var stopped = false
    }

    companion object {
        const val JOB_ID = 71
        const val RUNNING_LINE = "Sync job transfer running:"
        const val STOPPED_LINE = "Sync job stopped by the system, reason"
        const val CHECKS_LINE = "Sync job transfer checks:"
        private const val CHECKS_LOGGED = 5L
    }
}
