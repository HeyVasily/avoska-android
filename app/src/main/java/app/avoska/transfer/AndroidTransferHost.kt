package app.avoska.transfer

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.avoska.SyncNetwork
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferHost
import app.avoska.engine.TransferRequest
import app.avoska.engine.SyncStatus
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferResult
import java.util.UUID

private const val UPDATES = "updates"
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

    override fun schedule(request: TransferRequest, estimatedBytes: Long, ticket: String): Boolean {
        require(request.kind != SyncKind.UPDATE)
        val network = if (request.kind == SyncKind.SYNC) syncNetwork() else SyncNetwork.ANY
        if (network == SyncNetwork.OFF) return false
        val scheduled = scheduleJob(request, estimatedBytes, network, ticket)
        if (scheduled) requestNotificationPermission()
        return scheduled
    }

    private fun scheduleJob(request: TransferRequest, bytes: Long, network: SyncNetwork, ticket: String): Boolean =
        try {
            jobs.schedule(buildTransferJob(context, request, bytes, network, ticket)) == JobScheduler.RESULT_SUCCESS
        } catch (e: RuntimeException) {
            Log.w(TRANSFER_LOG_TAG, "Could not schedule the transfer (${e.javaClass.simpleName})")
            false
        }

    override fun cancelScheduled(kind: SyncKind) {
        when (kind) {
            SyncKind.SYNC -> jobs.cancel(SyncJobService.JOB_ID)
            SyncKind.SINGLE_DOWNLOAD -> jobs.cancel(SyncJobService.DOWNLOAD_JOB_ID)
            SyncKind.UPDATE -> work.cancelUniqueWork(UPDATES)
        }
    }

    override fun showPause(request: TransferRequest, status: SyncStatus) {
        TransferNotifications(context).result(request, TransferResult.Paused(TransferPause.USER), status)
    }

    override fun clearPause(kind: SyncKind, id: Long) {
        TransferNotifications(context).clearPause(kind, id)
    }

    fun scheduledSyncTicket(): String? = jobs.getPendingJob(SyncJobService.JOB_ID)?.extras?.getString(JOB_TICKET)

    fun refreshSyncConstraint(network: SyncNetwork, ticket: String) {
        val pending = jobs.getPendingJob(SyncJobService.JOB_ID) ?: return
        if (pending.extras.getString(JOB_TICKET) != ticket || pending.extras.getString(SYNC_CONSTRAINT) == network.name) return
        val request = TransferIntents.decode(pending.extras) ?: return
        scheduleJob(request, pending.estimatedNetworkDownloadBytes, network, ticket)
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
                    if (runCatching { pending.get().any { !it.state.isFinished } }.getOrDefault(false)) {
                        enqueue(setting, ExistingWorkPolicy.REPLACE)
                    }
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

    @Synchronized
    override fun resumeUpdate(): Boolean {
        val network = setting ?: return false
        if (network == SyncNetwork.OFF) return false
        enqueue(network, ExistingWorkPolicy.REPLACE)
        return true
    }

    private fun enqueue(setting: SyncNetwork, policy: ExistingWorkPolicy) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkRequest(transferNetworkRequest(setting), NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .build()
        val request = OneTimeWorkRequestBuilder<UpdateWorker>().setConstraints(constraints).build()
        work.enqueueUniqueWork(UPDATES, policy, request)
    }
}

internal fun updatePolicy(state: WorkInfo.State, attempts: Int): ExistingWorkPolicy =
    if (state == WorkInfo.State.ENQUEUED && attempts > 0) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP

internal const val SYNC_CONSTRAINT = "syncConstraint"
internal const val JOB_TICKET = "jobTicket"

internal fun buildTransferJob(
    context: Context,
    request: TransferRequest,
    estimatedBytes: Long,
    network: SyncNetwork,
    ticket: String = UUID.randomUUID().toString(),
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
            putString(JOB_TICKET, ticket)
        })
        .build()
