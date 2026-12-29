package app.avoska.transfer

import android.app.job.JobParameters
import android.app.job.JobService
import android.util.Log
import app.avoska.AppContainer
import app.avoska.AvoskaApp
import app.avoska.DebugHooks
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferResult
import app.avoska.engine.Transfers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The automatic run that the open app offered, as a user-initiated job: it goes on after the app
 * leaves the screen. As WorkManager work it would use up Android's background time from then on
 * (20 minutes an hour from Android 16) and be stopped. Runs that start with the app closed stay
 * in [UpdateWorker].
 */
class UpdateJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var active: Job? = null
    private var stopReason = JobParameters.STOP_REASON_UNDEFINED

    /**
     * How the last run ended the job, null while one is at work. The system's stop can already wait
     * in the main thread's queue then, and gets the same answer.
     */
    private var ended: Boolean? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val container = (application as AvoskaApp).container()
        val transfers = container.transfers ?: return false
        val notifications = TransferNotifications(this)
        notifications.createChannel()
        notifications.clear(TransferNotifications.RESULT_ID)
        ended = null
        gaveWay = false
        val post = {
            val status = transfers.state.value.takeIf { it.phase == TransferPhase.RUNNING && it.request == RUN.request }?.status
            setNotification(
                params, TransferNotifications.WORKER_RUNNING_ID, notifications.running(RUN.request, status),
                JOB_END_NOTIFICATION_POLICY_REMOVE,
            )
        }
        post()
        // A job installed again for another network starts while the stopped one still releases Syncthing.
        val previous = active
        val discovery = applicationContext.localDiscoveryLock()
        active = scope.launch {
            val reporter = launch {
                while (true) {
                    delay(NOTIFICATION_MILLIS)
                    post()
                }
            }
            var again = false
            try {
                previous?.join()
                stopReason = JobParameters.STOP_REASON_UNDEFINED
                again = DiagnosticLog.worker("automatic sync", { updateInterruption(stopReason, replaced = false) }) {
                    // A stop releases the lock at once, while the run still flushes and releases Syncthing.
                    holdingUntilStopped(discovery) { update(container, transfers, notifications) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Logged by the wrapper above.
                again = true
            } finally {
                reporter.cancel()
            }
            ended = again
            jobFinished(params, again)
        }.also { job -> job.invokeOnCompletion { discovery?.release() } }
        return true
    }

    /** Android's own stop runs the job again when it can, still as a user-initiated one. */
    override fun onStopJob(params: JobParameters): Boolean {
        val cancelled = params.stopReason == JobParameters.STOP_REASON_CANCELLED_BY_APP
        ended?.let { return it && !cancelled }
        stopReason = params.stopReason
        DebugHooks.engineTrace.workerStopped(stopReason)
        Log.i(TRANSFER_LOG_TAG, "Automatic sync job stopped by the system, reason $stopReason")
        active?.cancel()
        return !cancelled
    }

    /** Runs the transfer without a time budget; true when the job must start again. */
    private suspend fun update(container: AppContainer, transfers: Transfers, notifications: TransferNotifications): Boolean {
        val trace = DebugHooks.engineTrace
        trace.workerStarted(RUN.tier.name)
        var leftReachable = false
        var noPass = false
        var noList = false
        val result = withContext(Dispatchers.Default) {
            transfers.run(
                RUN.request, { stopReason == JobParameters.STOP_REASON_CONSTRAINT_CONNECTIVITY },
                admitted = { container.updateAllowed(RUN.tier) },
                leftReachable = { leftReachable = true },
                noPass = { noPass = true },
                noList = { noList = true },
            )
        }
        trace.workerEnded(result)
        val state = transfers.state.value
        notifications.result(RUN.request, result, state.takeIf { it.request == RUN.request }?.status)
        val afterPause = if (result == TransferResult.Paused(TransferPause.NETWORK)) {
            afterNetworkPause(RUN, container.updateNetwork(), noPass, container::networkMeets)
        } else null
        val comesAgain = RUN.comesAgain(leftReachable, noList, background = container.updateAllowed(UpdateTier.BATTERY))
        withContext(Dispatchers.IO) { container.secondTry(RUN.takeIf { comesAgain }) }
        val downloadNow = state.request?.kind == SyncKind.SINGLE_DOWNLOAD
        return updateJobAgain(result, afterPause, downloadNow).also {
            gaveWay = it && (result == TransferResult.Busy || result == TransferResult.Stopped)
        }
    }

    companion object {
        const val JOB_ID = 73

        /** The job waits to start again after a Download now: the app's next offer need not wait for it. */
        @Volatile var gaveWay = false
            private set
        private const val NOTIFICATION_MILLIS = 2_000L
        private val RUN = UpdateRun(UpdateTier.AUTOMATIC)
    }
}

/**
 * Whether the job of an automatic run starts again after [result], as [workResult] does for
 * WorkManager. Giving way to a Download now ([downloadNow]) counts: that one leaves the rest of the
 * selected files. A Sync takes all of them.
 */
internal fun updateJobAgain(result: TransferResult, afterPause: AfterNetworkPause?, downloadNow: Boolean): Boolean = when (result) {
    is TransferResult.Paused -> afterPause == AfterNetworkPause.RETRY
    is TransferResult.Failed -> result.reason != SyncFailure.OUT_OF_SPACE
    TransferResult.Busy, TransferResult.Stopped -> downloadNow
    is TransferResult.Finished, is TransferResult.Continued, TransferResult.Unreachable -> false
}
