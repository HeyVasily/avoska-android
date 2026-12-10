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

private const val UPDATES = "updates"
internal const val TRANSFER_LOG_TAG = "AvoskaTransfers"

internal class AndroidTransferHost(
    context: Context,
    private val requestNotificationPermission: () -> Unit = {},
) : TransferHost {
    private val context = context.applicationContext
    private val work by lazy { WorkManager.getInstance(this.context) }
    private var setting: SyncNetwork? = null
    private var checkingRetry = false

    override fun schedule(request: TransferRequest, estimatedBytes: Long): Boolean {
        require(request.kind != SyncKind.UPDATE)
        val scheduled = try {
            val jobs = context.getSystemService(JobScheduler::class.java)
            jobs.schedule(buildTransferJob(context, request, estimatedBytes)) == JobScheduler.RESULT_SUCCESS
        } catch (e: RuntimeException) {
            Log.w(TRANSFER_LOG_TAG, "Could not schedule the transfer (${e.javaClass.simpleName})")
            false
        }
        if (scheduled) requestNotificationPermission()
        return scheduled
    }

    override fun cancelScheduledDownload() {
        context.getSystemService(JobScheduler::class.java).cancel(SyncJobService.JOB_ID)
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

    fun clearResult() {
        TransferNotifications(context).clear(TransferNotifications.RESULT_ID)
        work.cancelUniqueWork(UPDATES)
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

internal fun buildTransferJob(context: Context, request: TransferRequest, estimatedBytes: Long): JobInfo =
    JobInfo.Builder(SyncJobService.JOB_ID, ComponentName(context, SyncJobService::class.java))
        .setUserInitiated(true)
        .setEstimatedNetworkBytes(estimatedBytes.coerceAtLeast(0), 0)
        .setRequiredNetwork(transferNetworkRequest(SyncNetwork.ANY))
        .setExtras(TransferIntents.encode(request))
        .build()

internal fun cancelBackgroundTransfers(context: Context) {
    context.getSystemService(JobScheduler::class.java).cancel(SyncJobService.JOB_ID)
    WorkManager.getInstance(context).cancelUniqueWork(UPDATES)
}
