package app.avoska.transfer

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import app.avoska.AvoskaApp
import app.avoska.DebugHooks
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferRequest
import app.avoska.engine.TransferResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One automatic run in its tier's chain; a run that uses its time appends a continuation. */
class UpdateWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = coroutineScope {
        val container = withContext(Dispatchers.Main.immediate) { (applicationContext as AvoskaApp).container() }
        val transfers = container.transfers ?: return@coroutineScope Result.success()
        val tier = UpdateTier.of(inputData)
        val trace = DebugHooks.engineTrace
        trace.workerStarted(tier.name)
        val request = TransferRequest(SyncKind.UPDATE)
        val notifications = TransferNotifications(applicationContext)
        notifications.createChannel()
        // Shown once there is something to download, and refreshed every few seconds.
        val reporter = launch {
            var shown = false
            while (true) {
                val state = transfers.state.value
                val status = state.status
                if (state.phase == TransferPhase.RUNNING && state.request == request && status != null && status.fileCount > 0) {
                    if (!shown) notifications.clear(TransferNotifications.RESULT_ID)
                    shown = true
                    notifications.show(TransferNotifications.WORKER_RUNNING_ID, notifications.running(request, status))
                }
                delay(NOTIFICATION_MILLIS)
            }
        }
        val discovery = applicationContext.localDiscoveryLock()
        var result: TransferResult? = null
        try {
            // A stop releases the lock at once, while the run still flushes and releases Syncthing.
            result = holdingUntilStopped(discovery) {
                transfers.run(
                    request, ::stoppedForConnectivity, budgetMillis = UPDATE_BUDGET_MILLIS,
                    setAside = UpdateTier.setAside(inputData), admitted = { container.updateAllowed(tier) },
                )
            }
        } catch (e: CancellationException) {
            trace.workerStopped(stopReason)
            val state = transfers.state.value
            if (stoppedForConnectivity() && state.request == request &&
                state.status?.pauseReason == TransferPause.NETWORK
            ) {
                notifications.result(
                    request, TransferResult.Paused(TransferPause.NETWORK), state.status, container.networkBlock.value,
                )
            }
            throw e
        } finally {
            discovery?.release()
            reporter.cancel()
            // The run of the other chain may be the one at work and shown.
            if (result != TransferResult.Busy) notifications.clear(TransferNotifications.WORKER_RUNNING_ID)
        }
        trace.workerEnded(result)
        val status = transfers.state.value.takeIf { it.request == request }?.status
        notifications.result(request, result, status, container.networkBlock.value)
        // Appended before this work succeeds, so the continuation runs right after it.
        if (result is TransferResult.Continued) container.continueUpdate(tier, result.setAside)
        workResult(result)
    }

    private fun stoppedForConnectivity() = stopReason == WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY

    private companion object {
        const val NOTIFICATION_MILLIS = 2_000L
    }
}
