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
import androidx.work.WorkManager
import app.avoska.SyncNetwork
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncStatus
import app.avoska.engine.TransferHost
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferRequest
import app.avoska.engine.TransferResult
import app.avoska.engine.Transfers
import java.util.UUID
import java.util.concurrent.TimeUnit

internal const val BACKGROUND_PERIODIC = "background-periodic"
internal const val BACKGROUND_FALLBACK = "background-fallback"
internal const val TRANSFER_LOG_TAG = "AvoskaTransfers"

internal class AndroidTransferHost(
    context: Context,
    /** The network a Sync requires now. */
    private val syncNetwork: () -> SyncNetwork,
    /** The network an automatic run in [UPDATES] requires now. */
    private val updateNetwork: () -> SyncNetwork,
    private val requestNotificationPermission: () -> Unit = {},
) : TransferHost {
    private val context = context.applicationContext
    private val jobs = context.getSystemService(JobScheduler::class.java)
    private val work by lazy { WorkManager.getInstance(this.context) }

    /** Tags the runs this process installs. */
    private val process = "process:${UUID.randomUUID()}"

    override fun schedule(request: TransferRequest, estimatedBytes: Long, attempt: String?): Boolean {
        require(request.kind != SyncKind.UPDATE)
        val network = if (request.kind == SyncKind.SYNC) syncNetwork() else SyncNetwork.ANY
        if (network == SyncNetwork.OFF) return false
        val scheduled = scheduleJob(request, estimatedBytes, network, attempt)
        if (scheduled) requestNotificationPermission()
        return scheduled
    }

    private fun scheduleJob(request: TransferRequest, bytes: Long, network: SyncNetwork, attempt: String? = null): Boolean =
        try {
            jobs.schedule(buildTransferJob(context, request, bytes, network, attempt)) == JobScheduler.RESULT_SUCCESS
        } catch (e: RuntimeException) {
            DiagnosticLog.error("scheduling a transfer", e)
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
        cancelUpdates()
        val notifications = TransferNotifications(context)
        notifications.clear(TransferNotifications.WORKER_RUNNING_ID)
        notifications.clear(TransferNotifications.RESULT_ID)
    }

    override fun hasScheduledSync(): Boolean = jobs.getPendingJob(SyncJobService.JOB_ID) != null

    override fun hasScheduledDownload(): Boolean = jobs.getPendingJob(SyncJobService.DOWNLOAD_JOB_ID) != null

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

    /** The app's offer comes after each list refresh: a run that is there stays, also one that waits to retry. */
    override fun enqueueUpdate() {
        requestNotificationPermission()
        enqueue(UpdateRun(UpdateTier.AUTOMATIC), ExistingWorkPolicy.KEEP)
    }

    /**
     * Starts [run] for a background period, unless its chain already has one. That one may wait for
     * an unmetered network while the phone now shares its connection. Call it off the main thread.
     */
    fun startBackgroundUpdate(run: UpdateRun): Boolean = synchronized(this) {
        refreshUpdateNetwork()
        val free = work.getWorkInfosForUniqueWork(run.tier.chain).get().all { it.state.isFinished }
        val accepted = enqueue(run, ExistingWorkPolicy.KEEP)
        // Logged here, once: the run's continuations and reinstalled copies are second tries too.
        if (run.again && free && accepted) DiagnosticLog.info("Automatic sync queued its second try")
        accepted
    }

    override fun resumeUpdate(): Boolean = enqueue(UpdateRun(UpdateTier.AUTOMATIC), ExistingWorkPolicy.REPLACE)

    /**
     * Whether this process installed the working run [id] for the network it needs now. Otherwise it
     * installs the run again, which [installed] reports, and the caller ends without a transfer. So
     * a run meant for the phone's hotspot waits for an unmetered network once the hotspot is off. At
     * its start, WorkManager 2.12.0 can install all work of an earlier process again, because it misses the job of an ended run or finds one that was at
     * work when the process died. The run that started the process then works on without a job:
     * Android neither stops it when its constraints end nor keeps the process from being frozen.
     * WorkManager does that before anything this process asks for, so a run installed here keeps its job.
     */
    fun adopt(id: UUID, tags: Set<String>, installed: () -> Unit = {}): Boolean {
        val run = UpdateRun.of(tags)
        if (process in tags && (run.tier.chain != UPDATES || updateNetwork().tag in tags)) return true
        if (replace(id, run)) installed()
        return false
    }

    /**
     * Puts [next] in the place of the working run [id], which WorkManager cancels and forgets in the
     * same step. A run that Stop, the switch, a changed setting or Resume replaced meanwhile starts
     * nothing. Call it off the main thread.
     */
    fun replace(id: UUID, next: UpdateRun): Boolean = synchronized(this) {
        isCurrent(id, next.tier) && enqueue(next, ExistingWorkPolicy.REPLACE)
    }

    /** Whether the run [id] still holds its chain. Once another run takes its place, the second try is that one's. */
    private fun isCurrent(id: UUID, tier: UpdateTier): Boolean =
        work.getWorkInfosForUniqueWork(tier.chain).get().any { it.id == id && !it.state.isFinished }

    /**
     * Starts [run], at work as [id], once more: [Transfers.FRUITLESS_MILLIS] from now at the earliest,
     * unless [forgetAgain] comes first. It waits outside the chain, where it would keep the app's own
     * offers out, and is saved when this returns true. Call it off the main thread.
     */
    fun runAgain(id: UUID, run: UpdateRun): Boolean = synchronized(this) {
        if (!isCurrent(id, run.tier)) return false
        val again = OneTimeWorkRequestBuilder<BackgroundWorker>()
            .setInitialDelay(Transfers.FRUITLESS_MILLIS, TimeUnit.MILLISECONDS)
            .apply { UpdateRun(run.tier, again = true).tags.forEach(::addTag) }
        work.enqueueUniqueWork(run.tier.again, ExistingWorkPolicy.REPLACE, again.build()).result.get()
        true
    }

    /** The run [id] ended and needs no second try. */
    fun forgetAgain(id: UUID, tier: UpdateTier): Unit = synchronized(this) {
        if (isCurrent(id, tier)) work.cancelUniqueWork(tier.again)
    }

    /** WorkManager works in call order, so under one lock nothing comes between a look and the change it decides. */
    private fun enqueue(run: UpdateRun, policy: ExistingWorkPolicy): Boolean = synchronized(this) {
        val network = updateNetwork()
        if (network == SyncNetwork.OFF) return false
        work.enqueueUniqueWork(run.tier.chain, policy, updateRequest(run, network, process))
        true
    }

    private fun cancelUpdates() = synchronized(this) {
        UpdateTier.entries.flatMap { listOf(it.chain, it.again) }.distinct().forEach(work::cancelUniqueWork)
    }

    /**
     * The network that automatic runs require can have changed, with the setting or tethering: a run
     * in [UPDATES] that was installed with another one starts again with it, also when it works, and
     * Off cancels every run. Call it off the main thread.
     */
    fun refreshUpdateNetwork(): Unit = synchronized(this) {
        val network = updateNetwork()
        if (network == SyncNetwork.OFF) {
            cancelUpdates()
            return
        }
        val runs = work.getWorkInfosForUniqueWork(UPDATES).get()
        val outdated = runs.firstOrNull { !it.state.isFinished && network.tag !in it.tags } ?: return
        enqueue(UpdateRun.of(outdated.tags), ExistingWorkPolicy.REPLACE)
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
            synchronized(this) {
                work.cancelAllWorkByTag(UpdateTier.PERIODIC.tag)
                work.cancelAllWorkByTag(UpdateTier.FALLBACK.tag)
            }
            return
        }
        val periodic = backgroundRequest(UpdateTier.PERIODIC, setting, PERIOD_HOURS)
        work.enqueueUniquePeriodicWork(BACKGROUND_PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, periodic.build())
        // With Wi-Fi selected it looks on any network whether the phone shares its connection.
        val anywhere = if (setting == SyncNetwork.WIFI) SyncNetwork.ANY else setting
        val fallback = backgroundRequest(UpdateTier.FALLBACK, anywhere, FALLBACK_HOURS)
        if (lastSync != null) {
            // Without a delay only a fallback that never ran starts at once.
            if (fallbackDue(lastSync, now)) fallback.setInitialDelay(0, TimeUnit.HOURS)
            else fallback.setNextScheduleTimeOverride(lastSync + TimeUnit.HOURS.toMillis(FALLBACK_HOURS))
        }
        work.enqueueUniquePeriodicWork(BACKGROUND_FALLBACK, ExistingPeriodicWorkPolicy.UPDATE, fallback.build())
    }

    override fun clearResult(kind: SyncKind) {
        TransferNotifications(context).clear(TransferNotifications.resultId(kind))
    }
}

/**
 * The work of [run] on [network], installed by [process]. A run that finds the other chain at
 * work retries after a short, slowly growing delay, so it takes over within minutes once that one ends.
 */
private fun updateRequest(run: UpdateRun, network: SyncNetwork, process: String): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<UpdateWorker>()
        .setConstraints(updateConstraints(run.tier.network(network), run.tier.charging))
        .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_SECONDS, TimeUnit.SECONDS)
        .apply {
            run.tags.forEach(::addTag)
            addTag(process)
            if (run.tier.chain == UPDATES) addTag(network.tag)
        }
        .build()

private const val RETRY_SECONDS = 30L

/** The background period of [tier]: its first run comes one period after it is first scheduled. */
private fun backgroundRequest(tier: UpdateTier, setting: SyncNetwork, hours: Long): PeriodicWorkRequest.Builder =
    PeriodicWorkRequestBuilder<BackgroundWorker>(hours, TimeUnit.HOURS)
        .setInitialDelay(hours, TimeUnit.HOURS)
        .setConstraints(updateConstraints(tier.network(setting), tier.charging))
        .addTag(tier.tag)

internal const val SYNC_CONSTRAINT = "syncConstraint"
internal const val DOWNLOAD_ATTEMPT = "downloadAttempt"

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
    attempt: String? = null,
): JobInfo =
    JobInfo.Builder(
        if (request.kind == SyncKind.SYNC) SyncJobService.JOB_ID else SyncJobService.DOWNLOAD_JOB_ID,
        ComponentName(context, SyncJobService::class.java),
    )
        .setUserInitiated(true)
        .setEstimatedNetworkBytes(estimatedBytes.coerceAtLeast(0), 0)
        .setRequiredNetwork(transferNetworkRequest(network))
        .setExtras(TransferIntents.encode(request).apply {
            putString(SYNC_CONSTRAINT, network.name)
            if (attempt != null) putString(DOWNLOAD_ATTEMPT, attempt)
        })
        .build()
