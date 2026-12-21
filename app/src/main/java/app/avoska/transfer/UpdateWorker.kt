package app.avoska.transfer

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import app.avoska.AvoskaApp
import app.avoska.DebugHooks
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferResult
import app.avoska.engine.Transfers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One automatic run in its tier's chain; a run that uses its time installs a continuation in its place. */
class UpdateWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    /** This run installed itself again or its continuation in its own place, which cancels it. */
    @Volatile private var replaced = false

    override suspend fun doWork(): Result =
        DiagnosticLog.worker("automatic sync", { updateInterruption(stopReason, replaced) }) { update() }

    private suspend fun update(): Result = coroutineScope {
        val container = withContext(Dispatchers.Main.immediate) { (applicationContext as AvoskaApp).container() }
        val transfers = container.transfers ?: return@coroutineScope Result.success()
        if (!container.adoptUpdate(id, tags) { replaced = true }) return@coroutineScope Result.success()
        val run = UpdateRun.of(tags)
        val tier = run.tier
        val trace = DebugHooks.engineTrace
        trace.workerStarted(tier.name)
        val request = run.request
        val state = container.background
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
        // Android puts the job of a killed process back, but may look at it only hours later. This
        // starts the process, and WorkManager then the run.
        container.runAgain(id, run)
        val discovery = applicationContext.localDiscoveryLock()
        var result: TransferResult? = null
        var leftReachable = false
        try {
            // A stop releases the lock at once, while the run still flushes and releases Syncthing.
            result = holdingUntilStopped(discovery) {
                transfers.run(
                    request, ::stoppedForConnectivity, budgetMillis = updateBudget(tier, state?.chargeTimedOut == true),
                    setAside = run.setAside, admitted = { container.updateAllowed(tier) },
                    leftReachable = { leftReachable = true },
                    connectMillis = if (tier == UpdateTier.URGENT) URGENT_CONNECT_MILLIS else Transfers.CONNECT_WINDOW_MILLIS,
                )
            }
        } catch (e: CancellationException) {
            trace.workerStopped(stopReason)
            // This device does not give a charging run its longer time: the plain budget from now on.
            if (tier == UpdateTier.CHARGE && stopReason == WorkInfo.STOP_REASON_TIMEOUT) state?.chargeTimedOut = true
            throw e
        } finally {
            discovery?.release()
            reporter.cancel()
            // The run of the other chain may be the one at work and shown.
            if (result != TransferResult.Busy) notifications.clear(TransferNotifications.WORKER_RUNNING_ID)
        }
        trace.workerEnded(result)
        notifications.result(request, result, transfers.state.value.takeIf { it.request == request }?.status)
        val networkPause = result == TransferResult.Paused(TransferPause.NETWORK)
        when {
            // Cancels this work, whose result then no longer matters.
            result is TransferResult.Continued ->
                replaced = container.continueUpdate(id, run.copy(setAside = result.setAside))
            leftReachable && !run.again -> if (container.runAgain(id, run)) {
                DiagnosticLog.info("Automatic sync looks for the files it left again in 15 minutes")
            }
            // On battery a first try on any network found no computer to reach here: the run waits
            // for the Changes level's network instead.
            networkPause && run.anyNetwork -> replaced = container.continueUpdate(id, run.copy(anyNetwork = false))
            else -> container.forgetAgain(id, tier)
        }
        // A charging run without the internet that found no local computer is done; the next
        // check comes in an hour.
        if (networkPause && tier == UpdateTier.CHARGE && !run.internet) Result.success() else workResult(result)
    }

    private fun stoppedForConnectivity() = stopReason == WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY

    private companion object {
        const val NOTIFICATION_MILLIS = 2_000L
    }
}

/** What the log says when an automatic run is cancelled for [stopReason]; null when it [replaced] itself. */
internal fun updateInterruption(stopReason: Int, replaced: Boolean): String? {
    val reason = when (stopReason) {
        WorkInfo.STOP_REASON_TIMEOUT -> "time limit"
        WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY -> "no allowed network"
        WorkInfo.STOP_REASON_CONSTRAINT_CHARGING -> "the phone no longer charges"
        WorkInfo.STOP_REASON_CONSTRAINT_BATTERY_NOT_LOW -> "low battery"
        WorkInfo.STOP_REASON_CONSTRAINT_STORAGE_NOT_LOW -> "low storage"
        WorkInfo.STOP_REASON_QUOTA -> "Android's background time is used up"
        WorkInfo.STOP_REASON_CANCELLED_BY_APP -> if (replaced) return null else "cancelled by Avoska"
        WorkInfo.STOP_REASON_BACKGROUND_RESTRICTION -> "background use restricted"
        else -> "Android stop reason $stopReason"
    }
    return "Automatic sync interrupted: $reason"
}
