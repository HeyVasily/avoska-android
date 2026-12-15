package app.avoska.transfer

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import app.avoska.AvoskaApp
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferRequest
import app.avoska.engine.TransferResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class UpdateWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = try {
        update()
    } catch (e: CancellationException) {
        DiagnosticLog.info("Automatic sync interrupted: ${stopText(stopReason)}")
        throw e
    } catch (e: Exception) {
        DiagnosticLog.error("automatic sync", e)
        throw e
    } finally {
        // Android may end the process as soon as this returns.
        DiagnosticLog.flush()
    }

    private suspend fun update(): Result = coroutineScope {
        val container = withContext(Dispatchers.Main.immediate) { (applicationContext as AvoskaApp).container() }
        val transfers = container.transfers ?: return@coroutineScope Result.success()
        val request = TransferRequest(SyncKind.UPDATE)
        val notifications = TransferNotifications(applicationContext)
        notifications.createChannel()
        val reporter = launch {
            var shown = false
            transfers.state.collect { state ->
                if (state.phase == TransferPhase.RUNNING && state.request == request) {
                    if (!shown) notifications.clear(TransferNotifications.RESULT_ID)
                    shown = true
                    notifications.show(TransferNotifications.WORKER_RUNNING_ID, notifications.running(request, state.status))
                }
            }
        }
        val discovery = applicationContext.localDiscoveryLock()
        val result = try {
            // A stop releases the lock at once, while the run still flushes and releases Syncthing.
            holdingUntilStopped(discovery) { transfers.run(request, ::stoppedForConnectivity) }
        } catch (e: CancellationException) {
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
            notifications.clear(TransferNotifications.WORKER_RUNNING_ID)
        }
        val status = transfers.state.value.takeIf { it.request == request }?.status
        notifications.result(request, result, status, container.networkBlock.value)
        when (result) {
            TransferResult.Busy -> Result.retry()
            is TransferResult.Paused ->
                if (result.reason == TransferPause.USER) Result.success() else Result.retry()
            is TransferResult.Failed ->
                if (result.reason == SyncFailure.CONNECTION_LOST) Result.retry() else Result.failure()
            is TransferResult.Finished, TransferResult.Stopped -> Result.success()
        }
    }

    private fun stopText(reason: Int): String = when (reason) {
        WorkInfo.STOP_REASON_TIMEOUT -> "time limit"
        WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY -> "no allowed network"
        WorkInfo.STOP_REASON_CONSTRAINT_BATTERY_NOT_LOW -> "low battery"
        WorkInfo.STOP_REASON_CONSTRAINT_STORAGE_NOT_LOW -> "low storage"
        WorkInfo.STOP_REASON_CANCELLED_BY_APP -> "cancelled by Avoska"
        WorkInfo.STOP_REASON_BACKGROUND_RESTRICTION -> "background use restricted"
        else -> "Android stop reason $reason"
    }

    private fun stoppedForConnectivity() = stopReason == WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY
}
