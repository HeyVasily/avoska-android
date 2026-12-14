package app.avoska.transfer

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.avoska.SyncNetwork
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncStatus
import app.avoska.engine.TransferHost
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferRequest
import app.avoska.engine.TransferResult
import java.util.concurrent.TimeUnit

internal const val UPDATES = "updates"
internal const val BACKGROUND_PERIODIC = "background-periodic"
internal const val BACKGROUND_FALLBACK = "background-fallback"
internal const val TRANSFER_LOG_TAG = "AvoskaTransfers"

internal class AndroidTransferHost(
    context: Context,
    /** The network a Sync requires now; an automatic run requires the same one. */
    private val syncNetwork: () -> SyncNetwork,
    private val requestNotificationPermission: () -> Unit = {},
) : TransferHost {
    private val context = context.applicationContext
    private val jobs = context.getSystemService(JobScheduler::class.java)
    private val work by lazy { WorkManager.getInstance(this.context) }
    private var offering = false

    override fun schedule(request: TransferRequest, estimatedBytes: Long): Boolean {
        require(request.kind != SyncKind.UPDATE)
        val network = if (request.kind == SyncKind.SYNC) syncNetwork() else SyncNetwork.ANY
        if (network == SyncNetwork.OFF) return false
        val scheduled = scheduleJob(request, estimatedBytes, network)
        if (scheduled) requestNotificationPermission()
        return scheduled
    }

    private fun scheduleJob(request: TransferRequest, bytes: Long, network: SyncNetwork): Boolean =
        try {
            jobs.schedule(buildTransferJob(context, request, bytes, network)) == JobScheduler.RESULT_SUCCESS
        } catch (e: RuntimeException) {
            Log.w(TRANSFER_LOG_TAG, "Could not schedule the transfer (${e.javaClass.simpleName})")
            false
        }

    override fun cancelScheduledDownload() {
        jobs.cancel(SyncJobService.DOWNLOAD_JOB_ID)
        clearResult(SyncKind.SINGLE_DOWNLOAD)
    }

    override fun cancelScheduledSync() {
        jobs.cancel(SyncJobService.JOB_ID)
        clearResult(SyncKind.SYNC)
    }

    override fun cancelScheduledUpdate() {
        work.cancelUniqueWork(UPDATES)
        val notifications = TransferNotifications(context)
        notifications.clear(TransferNotifications.WORKER_RUNNING_ID)
        notifications.clear(TransferNotifications.RESULT_ID)
    }

    override fun hasScheduledSync(): Boolean = jobs.getPendingJob(SyncJobService.JOB_ID) != null

    override fun showSyncPause(status: SyncStatus) {
        val notifications = TransferNotifications(context)
        notifications.createChannel()
        notifications.result(
            TransferRequest(SyncKind.SYNC), TransferResult.Paused(checkNotNull(status.pauseReason)), status,
        )
    }

    /**
     * Gives the installed Sync job [network] while a Sync waits for it ([waiting]). The installed
     * job's own constraint is what Android accepted.
     */
    fun refreshSyncConstraint(network: SyncNetwork, waiting: Boolean): SyncJobRefresh {
        val pending = jobs.getPendingJob(SyncJobService.JOB_ID) ?: return SyncJobRefresh.KEPT
        val replacement = syncJobReplacement(pending.extras.getString(SYNC_CONSTRAINT), network, waiting)
            ?: return SyncJobRefresh.KEPT
        val request = TransferIntents.decode(pending.extras) ?: return SyncJobRefresh.KEPT
        if (scheduleJob(request, pending.estimatedNetworkDownloadBytes, replacement)) return SyncJobRefresh.REPLACED
        Log.i(TRANSFER_LOG_TAG, "Sync job keeps its network constraint: Android refused $replacement")
        return syncJobRefusal(replacement)
    }

    /** The app's offer comes after each list refresh, so one is checked at a time. */
    override fun enqueueUpdate(expediteRetry: Boolean) {
        requestNotificationPermission()
        synchronized(this) {
            if (offering) return
            offering = true
        }
        val waiting = work.getWorkInfosForUniqueWork(UPDATES)
        waiting.addListener({
            synchronized(this) { offering = false }
            runCatching { waiting.get() }.onSuccess { install(it, UpdateTier.AUTOMATIC, expediteRetry) }
        }, context.mainExecutor)
    }

    /**
     * Starts an automatic run of [tier] for a background period, with the waiting run if there is
     * one ([tierInsteadOf]). Call it off the main thread.
     */
    fun startBackgroundUpdate(tier: UpdateTier): PeriodStart {
        val runs = work.getWorkInfosForUniqueWork(UPDATES).get()
        val running = runs.firstOrNull { it.state == WorkInfo.State.RUNNING }
        if (running != null && UpdateTier.ofTags(running.tags) < tier) return PeriodStart.LATER
        return if (install(runs, tier, expedite = true)) PeriodStart.STARTED else PeriodStart.NOT_DUE
    }

    /**
     * The network a Sync requires changed: a waiting run gets it, and without one that is allowed
     * every run is cancelled. A changed setting ([restart]) also starts a running run again, so
     * Android stops it by the new constraint.
     */
    fun refreshUpdateConstraint(restart: Boolean) {
        if (syncNetwork() == SyncNetwork.OFF) {
            work.cancelUniqueWork(UPDATES)
            return
        }
        val runs = work.getWorkInfosForUniqueWork(UPDATES)
        runs.addListener({
            runCatching { runs.get() }.onSuccess { install(it, asked = null, expedite = false, restart = restart) }
        }, context.mainExecutor)
    }

    /** Installs the run that [asked], or the waiting one itself when null, needs now; false when none is allowed. */
    private fun install(runs: List<WorkInfo>, asked: UpdateTier?, expedite: Boolean, restart: Boolean = false): Boolean {
        val sync = syncNetwork()
        val current = runs.firstOrNull { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
        if (current == null) return asked != null && enqueue(asked, sync, ExistingWorkPolicy.KEEP)
        if (current.state == WorkInfo.State.RUNNING && !restart) return true
        val retrying = expedite && current.runAttemptCount > 0
        val tier = tierInsteadOf(current.tags, retrying, asked, sync) ?: return true
        return enqueue(tier, sync, ExistingWorkPolicy.REPLACE)
    }

    private fun enqueue(tier: UpdateTier, sync: SyncNetwork, policy: ExistingWorkPolicy): Boolean {
        val network = tier.network(sync) ?: return false
        work.enqueueUniqueWork(UPDATES, policy, updateRequest(tier, network))
        return true
    }

    /**
     * Appends a continuation of [tier] after the running automatic run: it starts once that run
     * succeeds. It belongs to that run: when Stop or the switch cancelled the run, WorkManager
     * cancels the continuation with it.
     */
    fun continueUpdate(tier: UpdateTier): Boolean = enqueue(tier, syncNetwork(), ExistingWorkPolicy.APPEND)

    /**
     * Schedules the background periods under [setting]; without [enabled] cancels them with every
     * run they started, waiting, working or continued. The fallback is due [FALLBACK_HOURS] after
     * [lastSync]: both are part of its tags, so whatever moved one of them while the app was not
     * running is made up for at the next start, and a start that moved neither keeps it as it is.
     * Call it off the main thread.
     */
    fun scheduleBackground(enabled: Boolean, setting: SyncNetwork, lastSync: Long?, now: Long = System.currentTimeMillis()) {
        if (!backgroundScheduled(enabled, setting)) {
            work.cancelAllWorkByTag(UpdateTier.PERIODIC.tag)
            work.cancelAllWorkByTag(UpdateTier.FALLBACK.tag)
            return
        }
        val periodic = backgroundRequest(UpdateTier.PERIODIC, SyncNetwork.WIFI, PERIOD_HOURS)
        work.enqueueUniquePeriodicWork(BACKGROUND_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, periodic.build())
        val tags = setOf(setting.tag, syncedTag(lastSync))
        val installed = work.getWorkInfosForUniqueWork(BACKGROUND_FALLBACK).get()
        if (installed.any { !it.state.isFinished && it.tags.containsAll(tags) }) return
        val fallback = backgroundRequest(UpdateTier.FALLBACK, setting, FALLBACK_HOURS)
            .setInitialDelay(fallbackDelayMillis(lastSync, now), TimeUnit.MILLISECONDS)
            .addTag(syncedTag(lastSync))
        work.enqueueUniquePeriodicWork(
            BACKGROUND_FALLBACK, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, fallback.build(),
        )
    }

    override fun resumeUpdate(): Boolean = enqueue(UpdateTier.AUTOMATIC, syncNetwork(), ExistingWorkPolicy.REPLACE)

    override fun clearResult(kind: SyncKind) {
        TransferNotifications(context).clear(TransferNotifications.resultId(kind))
    }
}

/** An automatic run of [tier] on [network]. */
internal fun updateRequest(tier: UpdateTier, network: SyncNetwork): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<UpdateWorker>()
        .setConstraints(updateConstraints(network, tier.charging))
        .setInputData(tier.data())
        .addTag(tier.tag)
        .addTag(network.tag)
        .build()

/** The background period of [tier]: its first run comes one period after it is scheduled. */
private fun backgroundRequest(tier: UpdateTier, network: SyncNetwork, hours: Long): PeriodicWorkRequest.Builder =
    PeriodicWorkRequestBuilder<BackgroundWorker>(hours, TimeUnit.HOURS)
        .setInitialDelay(hours, TimeUnit.HOURS)
        .setConstraints(updateConstraints(network, tier.charging))
        .setInputData(tier.data())
        .addTag(tier.tag)
        .addTag(network.tag)

internal const val SYNC_CONSTRAINT = "syncConstraint"

/** What became of the installed Sync job; a refusal names the constraint Android refused. */
internal enum class SyncJobRefresh { KEPT, REPLACED, REFUSED_ANY, REFUSED_RESTRICTED }

/** The refusal of the [attempted] constraint, classified by that constraint alone. */
internal fun syncJobRefusal(attempted: SyncNetwork): SyncJobRefresh =
    if (attempted == SyncNetwork.ANY) SyncJobRefresh.REFUSED_ANY else SyncJobRefresh.REFUSED_RESTRICTED

/**
 * Whether Android's refusal cancels the Sync's job. A refused restriction leaves no job that could
 * run on a network the setting does not allow; a refused loosening (to any network) keeps the
 * stricter job, which still runs on its network. The constraint the refresh attempted decides,
 * not the one the setting asks for when the caller looks again.
 */
internal fun refusalCancelsSyncJob(refresh: SyncJobRefresh): Boolean =
    refresh == SyncJobRefresh.REFUSED_RESTRICTED

/**
 * The constraint to install on the Sync job, or null to keep the [installed] one: only a Sync
 * that waits for its network gets another, so a finished Sync is never scheduled again.
 */
internal fun syncJobReplacement(installed: String?, intended: SyncNetwork, waiting: Boolean): SyncNetwork? =
    intended.takeIf { installed != null && waiting && intended != SyncNetwork.OFF && installed != intended.name }

internal fun buildTransferJob(
    context: Context,
    request: TransferRequest,
    estimatedBytes: Long,
    network: SyncNetwork,
): JobInfo =
    JobInfo.Builder(
        if (request.kind == SyncKind.SYNC) SyncJobService.JOB_ID else SyncJobService.DOWNLOAD_JOB_ID,
        ComponentName(context, SyncJobService::class.java),
    )
        .setUserInitiated(true)
        .setEstimatedNetworkBytes(estimatedBytes.coerceAtLeast(0), 0)
        .setRequiredNetwork(transferNetworkRequest(network))
        .setExtras(TransferIntents.encode(request).apply { putString(SYNC_CONSTRAINT, network.name) })
        .build()
