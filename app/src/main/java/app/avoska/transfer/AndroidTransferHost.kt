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
    private val syncNetwork: () -> SyncNetwork,
    private val requestNotificationPermission: () -> Unit = {},
) : TransferHost {
    private val context = context.applicationContext
    private val jobs = context.getSystemService(JobScheduler::class.java)
    private val work by lazy { WorkManager.getInstance(this.context) }
    private var setting: SyncNetwork? = null
    private var checkingRetry = false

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

    @Synchronized
    fun updateConstraints(setting: SyncNetwork) {
        val previous = this.setting
        if (previous == setting) return
        this.setting = setting
        if (setting == SyncNetwork.OFF) {
            work.cancelUniqueWork(UPDATES)
        } else if (previous != null) {
            val pending = work.getWorkInfosForUniqueWork(UPDATES)
            pending.addListener({
                synchronized(this) {
                    if (this.setting != setting) return@synchronized
                    val waiting = runCatching { pending.get().firstOrNull { !it.state.isFinished } }.getOrNull()
                    if (waiting != null) enqueue(setting, ExistingWorkPolicy.REPLACE, UpdateTier.ofTags(waiting.tags))
                }
            }, context.mainExecutor)
        }
    }

    @Synchronized
    override fun enqueueUpdate(expediteRetry: Boolean) {
        val network = setting ?: return
        if (network == SyncNetwork.OFF) return
        if (!expediteRetry) {
            enqueue(network, ExistingWorkPolicy.KEEP)
        } else if (!checkingRetry) {
            val pending = work.getWorkInfosForUniqueWork(UPDATES)
            checkingRetry = true
            pending.addListener({
                synchronized(this) {
                    checkingRetry = false
                    if (setting != network) return@synchronized
                    val retrying = runCatching {
                        pending.get().any { updatePolicy(it.state, it.runAttemptCount) == ExistingWorkPolicy.REPLACE }
                    }.getOrDefault(false)
                    enqueue(network, if (retrying) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP)
                }
            }, context.mainExecutor)
        }
    }

    /**
     * Starts an automatic run of [tier] for a background period. A run that waits for its
     * constraints is kept; one that waits for a retry gives way, as the visible app's offer does.
     */
    fun startBackgroundUpdate(tier: UpdateTier): Boolean {
        val network = synchronized(this) { setting } ?: return false
        if (tier.network(network) == null) return false
        val retrying = runCatching {
            work.getWorkInfosForUniqueWork(UPDATES).get()
                .any { updatePolicy(it.state, it.runAttemptCount) == ExistingWorkPolicy.REPLACE }
        }.getOrDefault(false)
        synchronized(this) {
            if (setting != network) return false
            enqueue(network, if (retrying) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, tier)
        }
        return true
    }

    /**
     * Appends a continuation of [tier] after the running automatic run, with the same constraints:
     * it starts once that run succeeds, and the unique work never holds two of them.
     */
    @Synchronized
    fun continueUpdate(tier: UpdateTier): Boolean {
        val network = setting ?: return false
        if (tier.network(network) == null) return false
        work.enqueueUniqueWork(UPDATES, ExistingWorkPolicy.APPEND_OR_REPLACE, updateRequest(network, tier))
        return true
    }

    /**
     * Schedules the background periods, or cancels them when [enabled] is off or [setting] allows
     * no download. A start keeps scheduled periods as they are, also the one whose worker started
     * the process; a new [setting] gives the fallback its constraint and keeps its time; a finished
     * sync starts the fallback's 12 hours again.
     */
    fun scheduleBackground(enabled: Boolean, setting: SyncNetwork, change: BackgroundChange) {
        if (!backgroundScheduled(enabled, setting)) {
            work.cancelUniqueWork(BACKGROUND_PERIODIC)
            work.cancelUniqueWork(BACKGROUND_FALLBACK)
            return
        }
        work.enqueueUniquePeriodicWork(
            BACKGROUND_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, backgroundRequest(UpdateTier.PERIODIC, setting),
        )
        val policy = when (change) {
            BackgroundChange.START -> ExistingPeriodicWorkPolicy.KEEP
            BackgroundChange.SETTING -> ExistingPeriodicWorkPolicy.UPDATE
            BackgroundChange.SYNCED -> ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE
        }
        work.enqueueUniquePeriodicWork(BACKGROUND_FALLBACK, policy, backgroundRequest(UpdateTier.FALLBACK, setting))
    }

    @Synchronized
    override fun resumeUpdate(): Boolean {
        val network = setting ?: return false
        if (network == SyncNetwork.OFF) return false
        enqueue(network, ExistingWorkPolicy.REPLACE)
        return true
    }

    override fun clearResult(kind: SyncKind) {
        TransferNotifications(context).clear(TransferNotifications.resultId(kind))
    }

    private fun enqueue(setting: SyncNetwork, policy: ExistingWorkPolicy, tier: UpdateTier = UpdateTier.AUTOMATIC) {
        work.enqueueUniqueWork(UPDATES, policy, updateRequest(setting, tier))
    }
}

/** An automatic run of [tier] under [setting], which must allow downloads. */
internal fun updateRequest(setting: SyncNetwork, tier: UpdateTier): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<UpdateWorker>()
        .setConstraints(updateConstraints(checkNotNull(tier.network(setting)), tier.charging))
        .setInputData(tier.data())
        .addTag(tier.tag)
        .build()

/** The background period of [tier]: its first run comes one period after it is scheduled. */
internal fun backgroundRequest(tier: UpdateTier, setting: SyncNetwork): PeriodicWorkRequest {
    val hours = if (tier == UpdateTier.PERIODIC) PERIOD_HOURS else FALLBACK_HOURS
    return PeriodicWorkRequestBuilder<BackgroundWorker>(hours, TimeUnit.HOURS)
        .setInitialDelay(hours, TimeUnit.HOURS)
        .setConstraints(updateConstraints(checkNotNull(tier.network(setting)), tier.charging))
        .setInputData(tier.data())
        .addTag(tier.tag)
        .build()
}

internal fun updatePolicy(state: WorkInfo.State, attempts: Int): ExistingWorkPolicy =
    if (state == WorkInfo.State.ENQUEUED && attempts > 0) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP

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
