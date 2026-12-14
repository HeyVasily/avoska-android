package app.avoska.transfer

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.WorkerParameters
import app.avoska.AvoskaApp
import app.avoska.SyncNetwork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Who asked for an automatic run, which decides its constraints. [AUTOMATIC] is offered by the app
 * while a computer is connected; [PERIODIC] and [FALLBACK] are the background periods. A waiting
 * run yields to a tier declared after its own ([tierInsteadOf]).
 */
internal enum class UpdateTier {
    /** Every 6 hours while charging on an unmetered network. */
    PERIODIC,
    /** After 12 hours without a finished sync, on the network a Sync may use, without charging. */
    FALLBACK,
    /** As [FALLBACK], but it outlives the background sync switch. */
    AUTOMATIC;

    val charging: Boolean get() = this == PERIODIC

    /** The network the run requires while a Sync requires [sync]; null when no download is allowed. */
    fun network(sync: SyncNetwork): SyncNetwork? = when {
        sync == SyncNetwork.OFF -> null
        this == PERIODIC -> SyncNetwork.WIFI
        else -> sync
    }

    val tag: String get() = "tier:$name"

    fun data(): Data = Data.Builder().putString(KEY, name).build()

    companion object {
        private const val KEY = "tier"

        fun of(data: Data): UpdateTier = entries.firstOrNull { it.name == data.getString(KEY) } ?: AUTOMATIC

        fun ofTags(tags: Set<String>): UpdateTier = entries.firstOrNull { it.tag in tags } ?: AUTOMATIC
    }
}

/** Work is tagged with the network it requires, so a changed requirement shows. */
internal val SyncNetwork.tag: String get() = "network:$name"

/**
 * The one rule for an automatic run that waits (its [tags]) when [asked] wants a run and a Sync
 * requires [sync]: the tier to install in its place, or null to keep it. The run with fewer
 * demands wins, so one waiting for a charger never holds back one that needs none; a run whose
 * network requirement changed is installed again; and one that waits for a [retrying] delay
 * gives way to a run that could start now.
 */
internal fun tierInsteadOf(tags: Set<String>, retrying: Boolean, asked: UpdateTier?, sync: SyncNetwork): UpdateTier? {
    val waiting = UpdateTier.ofTags(tags)
    val tier = maxOf(waiting, asked ?: waiting)
    return tier.takeIf { retrying || it != waiting || it.network(sync)?.tag !in tags }
}

/** What became of a due background period. */
internal enum class PeriodStart {
    STARTED,
    /** Nothing to do: not allowed, nothing selected, or a sync finished since it was scheduled. */
    NOT_DUE,
    /** A run that needs a charger works now; the period looks again, as unplugging would stop it. */
    LATER,
}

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

/** When the fallback period is due: [FALLBACK_HOURS] after the last finished sync, or from now without one. */
internal fun fallbackDelayMillis(lastSync: Long?, now: Long): Long {
    val period = TimeUnit.HOURS.toMillis(FALLBACK_HOURS)
    return if (lastSync == null) period else (lastSync + period - now).coerceIn(0, period)
}

/** Names the sync the fallback period counts from. */
internal fun syncedTag(lastSync: Long?): String = "synced:$lastSync"

internal const val PERIOD_HOURS = 6L
internal const val FALLBACK_HOURS = 12L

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
 * A background period: it starts an automatic run of its tier in the unique `updates` work, so a
 * period never runs next to another automatic run or its continuation.
 */
class BackgroundWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val container = withContext(Dispatchers.Main.immediate) { (applicationContext as AvoskaApp).container() }
        val tier = UpdateTier.of(inputData)
        // A sync finished since this period was scheduled, and the process ended before it was moved.
        if (tier == UpdateTier.FALLBACK && syncedTag(container.lastSync()) !in tags) return Result.success()
        return if (container.backgroundRunDue(tier) == PeriodStart.LATER) Result.retry() else Result.success()
    }
}
