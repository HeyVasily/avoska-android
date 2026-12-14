package app.avoska.transfer

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkerParameters
import app.avoska.AvoskaApp
import app.avoska.Preferences
import app.avoska.SyncNetwork
import app.avoska.engine.SyncFailure
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

internal const val UPDATES = "updates"
internal const val UPDATES_CHARGING = "updates-charging"

/**
 * Who asked for an automatic run. [AUTOMATIC] is offered by the app while a computer is connected;
 * [PERIODIC] and [FALLBACK] are the background periods. Every run in the unique work [chain] has
 * the same constraints, so a request that finds one there has nothing to add.
 */
internal enum class UpdateTier(val chain: String, val charging: Boolean) {
    /** Every 6 hours while charging on an unmetered network. */
    PERIODIC(UPDATES_CHARGING, charging = true),
    /** After 12 hours without a finished sync, on the sync network setting, without charging. */
    FALLBACK(UPDATES, charging = false),
    /** As [FALLBACK], but it outlives the background sync switch. */
    AUTOMATIC(UPDATES, charging = false);

    fun network(setting: SyncNetwork): SyncNetwork = if (charging) SyncNetwork.WIFI else setting

    val tag: String get() = "tier:$name"

    /** [setAside] names the folders that earlier runs of the same chain left for lack of a source. */
    fun data(setAside: Set<String> = emptySet()): Data =
        Data.Builder().putString(TIER, name).putStringArray(SET_ASIDE, setAside.cappedForData()).build()

    companion object {
        private const val TIER = "tier"
        private const val SET_ASIDE = "setAside"

        /** WorkManager refuses input data over 10 KB. A folder left out costs its wait once more. */
        private const val MAX_SET_ASIDE_BYTES = 8_000

        fun of(data: Data): UpdateTier = entries.firstOrNull { it.name == data.getString(TIER) } ?: AUTOMATIC

        fun ofTags(tags: Set<String>): UpdateTier = entries.firstOrNull { it.tag in tags } ?: AUTOMATIC

        fun setAside(data: Data): Set<String> = data.getStringArray(SET_ASIDE).orEmpty().toSet()

        private fun Set<String>.cappedForData(): Array<String?> {
            var bytes = 0
            return takeWhile { id ->
                bytes += id.toByteArray().size + 4
                bytes <= MAX_SET_ASIDE_BYTES
            }.toTypedArray<String?>()
        }
    }
}

/** Runs in [UPDATES] are tagged with the sync network setting they were installed with. */
internal val SyncNetwork.tag: String get() = "network:$name"

/**
 * Whether an automatic run of [tier] may start, work or continue. This is the only rule, read from
 * the saved preferences in any process: the settings allow it and the user neither stopped
 * automatic runs nor paused a sync.
 */
internal fun updateAllowed(prefs: Preferences, tier: UpdateTier): Boolean =
    !prefs.offlineMode && backgroundScheduled(prefs.backgroundSync || tier == UpdateTier.AUTOMATIC, prefs.syncNetwork) &&
        !prefs.automaticStopped && prefs.pausedSync == null

/** Whether a fallback period has work: no sync finished for [FALLBACK_HOURS]. A time ahead of the clock does not count. */
internal fun fallbackDue(lastSync: Long?, now: Long): Boolean =
    lastSync == null || now - lastSync !in 0 until FALLBACK_MILLIS

/** Whether background periods are scheduled: the switch is on and the setting allows downloads. */
internal fun backgroundScheduled(enabled: Boolean, setting: SyncNetwork): Boolean = enabled && setting != SyncNetwork.OFF

/**
 * Whether leaving the app posts the notice that an update waits: Android restricts the app's
 * background use, so no period runs, while background sync is on, a Sync could start on this
 * network, selected files wait, and no transfer already runs or waits.
 */
internal fun updateWaitingNotice(
    restricted: Boolean,
    enabled: Boolean,
    syncAllowed: Boolean,
    pendingFiles: Boolean,
    transferShown: Boolean,
): Boolean = restricted && enabled && syncAllowed && pendingFiles && !transferShown

internal const val PERIOD_HOURS = 6L
internal const val FALLBACK_HOURS = 12L
private val FALLBACK_MILLIS = TimeUnit.HOURS.toMillis(FALLBACK_HOURS)

/**
 * Time an automatic run may work before it hands over to a continuation: Android stops plain
 * WorkManager work after 10 minutes, and the run still flushes and stops Syncthing.
 */
internal const val UPDATE_BUDGET_MILLIS = 9 * 60 * 1_000L

internal fun updateConstraints(network: SyncNetwork, charging: Boolean): Constraints =
    Constraints.Builder()
        .setRequiredNetworkRequest(
            transferNetworkRequest(network),
            if (network == SyncNetwork.WIFI) NetworkType.UNMETERED else NetworkType.CONNECTED,
        )
        .setRequiresCharging(charging)
        .setRequiresBatteryNotLow(true)
        .setRequiresStorageNotLow(true)
        .build()

/**
 * What WorkManager does after [result]. Every failure is tried again, except a lack of space:
 * that needs the user, and the next period or offer looks again.
 */
internal fun workResult(result: TransferResult): ListenableWorker.Result = when (result) {
    TransferResult.Busy -> ListenableWorker.Result.retry()
    is TransferResult.Paused ->
        if (result.reason == TransferPause.USER) ListenableWorker.Result.success() else ListenableWorker.Result.retry()
    is TransferResult.Failed ->
        if (result.reason == SyncFailure.OUT_OF_SPACE) ListenableWorker.Result.failure() else ListenableWorker.Result.retry()
    is TransferResult.Finished, is TransferResult.Continued, TransferResult.Stopped, TransferResult.Unreachable ->
        ListenableWorker.Result.success()
}

/** A background period: it asks for an automatic run of its tier when one is due. */
class BackgroundWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val container = withContext(Dispatchers.Main.immediate) { (applicationContext as AvoskaApp).container() }
        container.startPeriod(UpdateTier.of(inputData))
        return Result.success()
    }
}
