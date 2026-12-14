package app.avoska.transfer

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import app.avoska.SyncNetwork
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncStatus
import app.avoska.engine.TransferHost
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferRequest
import app.avoska.engine.TransferResult
import kotlinx.coroutines.flow.filter
import java.util.concurrent.TimeUnit

internal const val BACKGROUND_PERIODIC = "background-periodic"
internal const val BACKGROUND_FALLBACK = "background-fallback"
internal const val TRANSFER_LOG_TAG = "AvoskaTransfers"

internal class AndroidTransferHost(
    context: Context,
    /** The network a Sync requires now. */
    private val syncNetwork: () -> SyncNetwork,
    /** The sync network setting, which alone decides where automatic runs work. */
    private val setting: () -> SyncNetwork,
    private val requestNotificationPermission: () -> Unit = {},
) : TransferHost {
    private val context = context.applicationContext
    private val jobs = context.getSystemService(JobScheduler::class.java)
    private val work by lazy { WorkManager.getInstance(this.context) }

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
        work.cancelUniqueWork(UPDATES_CHARGING)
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

    /**
     * The app's offer comes after each list refresh. A run that waits out a retry delay is started
     * again when [expediteRetry]; any other one stays.
     */
    override fun enqueueUpdate(expediteRetry: Boolean) {
        requestNotificationPermission()
        if (!expediteRetry) {
            enqueue(UpdateTier.AUTOMATIC, ExistingWorkPolicy.KEEP)
            return
        }
        val runs = work.getWorkInfosForUniqueWork(UPDATES)
        runs.addListener({
            runCatching { runs.get() }.onSuccess { infos ->
                val retrying = infos.firstOrNull { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0 }
                if (retrying == null) enqueue(UpdateTier.AUTOMATIC, ExistingWorkPolicy.KEEP)
                else enqueue(UpdateTier.ofTags(retrying.tags), ExistingWorkPolicy.REPLACE)
            }
        }, context.mainExecutor)
    }

    /** Starts an automatic run of [tier] for a background period, unless its chain already has one. */
    fun startBackgroundUpdate(tier: UpdateTier): Boolean = enqueue(tier, ExistingWorkPolicy.KEEP)

    /**
     * Appends a continuation of [tier] after the running automatic run: it starts once that run
     * succeeds. It belongs to that run: when Stop or the switch cancelled the run, WorkManager
     * cancels the continuation with it.
     */
    fun continueUpdate(tier: UpdateTier, setAside: Set<String>): Boolean =
        enqueue(tier, ExistingWorkPolicy.APPEND, setAside)

    override fun resumeUpdate(): Boolean = enqueue(UpdateTier.AUTOMATIC, ExistingWorkPolicy.REPLACE)

    /**
     * WorkManager works in call order, so a request that read the setting before it changed is
     * already there when [refreshUpdateNetwork] looks.
     */
    private fun enqueue(tier: UpdateTier, policy: ExistingWorkPolicy, setAside: Set<String> = emptySet()): Boolean =
        synchronized(this) {
            val setting = setting()
            if (setting == SyncNetwork.OFF) return false
            work.enqueueUniqueWork(tier.chain, policy, updateRequest(tier, setting, setAside))
            true
        }

    /**
     * The sync network setting changed: a run in [UPDATES] that was installed with another one
     * starts again with it, also when it works, and Off cancels every run. Call it off the main thread.
     */
    fun refreshUpdateNetwork() {
        val setting = setting()
        if (setting == SyncNetwork.OFF) {
            work.cancelUniqueWork(UPDATES)
            work.cancelUniqueWork(UPDATES_CHARGING)
            return
        }
        val runs = synchronized(this) { work.getWorkInfosForUniqueWork(UPDATES) }.get()
        val outdated = runs.firstOrNull { !it.state.isFinished && setting.tag !in it.tags } ?: return
        enqueue(UpdateTier.ofTags(outdated.tags), ExistingWorkPolicy.REPLACE)
    }

    /**
     * Schedules the background periods under [setting]; without [enabled] cancels them with every
     * run they started, waiting, working or continued. Repeating it changes nothing: WorkManager
     * keeps the time a period was first enqueued. The fallback's next run moves to [FALLBACK_HOURS]
     * after [lastSync] while that is ahead. Once it has passed the fallback keeps its own 12 hours:
     * moving it again at each process start would repeat a fruitless run every 15 minutes.
     */
    fun scheduleBackground(enabled: Boolean, setting: SyncNetwork, lastSync: Long?, now: Long = System.currentTimeMillis()) {
        if (!backgroundScheduled(enabled, setting)) {
            work.cancelAllWorkByTag(UpdateTier.PERIODIC.tag)
            work.cancelAllWorkByTag(UpdateTier.FALLBACK.tag)
            return
        }
        val periodic = backgroundRequest(UpdateTier.PERIODIC, setting, PERIOD_HOURS)
        work.enqueueUniquePeriodicWork(BACKGROUND_PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, periodic.build())
        val fallback = backgroundRequest(UpdateTier.FALLBACK, setting, FALLBACK_HOURS)
        if (lastSync != null) {
            // Without a delay only a fallback that never ran starts at once.
            if (fallbackDue(lastSync, now)) fallback.setInitialDelay(0, TimeUnit.HOURS)
            else fallback.setNextScheduleTimeOverride(lastSync + TimeUnit.HOURS.toMillis(FALLBACK_HOURS))
        }
        work.enqueueUniquePeriodicWork(BACKGROUND_FALLBACK, ExistingPeriodicWorkPolicy.UPDATE, fallback.build())
    }

    /**
     * Removes each run from WorkManager once it ended. WorkManager can keep the job record of an
     * ended run; at the next process start it misses that job and installs all work again. The run
     * that started the process then works on without a job: Android neither stops it when its
     * constraints end nor keeps the process from being frozen.
     */
    suspend fun forgetEndedRuns() {
        work.getWorkInfosFlow(WorkQuery.fromStates(WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED))
            .filter { it.isNotEmpty() }.collect { work.pruneWork() }
    }

    override fun clearResult(kind: SyncKind) {
        TransferNotifications(context).clear(TransferNotifications.resultId(kind))
    }
}

/**
 * An automatic run of [tier] under [setting]. A run that finds the other chain at work retries after
 * a short, slowly growing delay, so it takes over within minutes once that one ends.
 */
internal fun updateRequest(tier: UpdateTier, setting: SyncNetwork, setAside: Set<String> = emptySet()): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<UpdateWorker>()
        .setConstraints(updateConstraints(tier.network(setting), tier.charging))
        .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_SECONDS, TimeUnit.SECONDS)
        .setInputData(tier.data(setAside))
        .addTag(tier.tag)
        .apply { if (tier.chain == UPDATES) addTag(setting.tag) }
        .build()

private const val RETRY_SECONDS = 30L

/** The background period of [tier]: its first run comes one period after it is first scheduled. */
private fun backgroundRequest(tier: UpdateTier, setting: SyncNetwork, hours: Long): PeriodicWorkRequest.Builder =
    PeriodicWorkRequestBuilder<BackgroundWorker>(hours, TimeUnit.HOURS)
        .setInitialDelay(hours, TimeUnit.HOURS)
        .setConstraints(updateConstraints(tier.network(setting), tier.charging))
        .setInputData(tier.data())
        .addTag(tier.tag)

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
