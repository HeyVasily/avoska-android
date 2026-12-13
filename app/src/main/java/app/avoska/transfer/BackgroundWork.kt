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

/**
 * Who asked for an automatic run, which decides its constraints. [AUTOMATIC] is offered by the app
 * while a computer is connected; [PERIODIC] and [FALLBACK] are the background periods.
 */
internal enum class UpdateTier {
    AUTOMATIC,
    /** Every 6 hours while charging on an unmetered network. */
    PERIODIC,
    /** After 12 hours without a finished sync, on the sync network setting without charging. */
    FALLBACK;

    val charging: Boolean get() = this == PERIODIC

    /** The network the run requires under [setting]; null when the setting allows no download. */
    fun network(setting: SyncNetwork): SyncNetwork? = when {
        setting == SyncNetwork.OFF -> null
        this == PERIODIC -> SyncNetwork.WIFI
        else -> setting
    }

    val tag: String get() = "tier:$name"

    fun data(): Data = Data.Builder().putString(KEY, name).build()

    companion object {
        private const val KEY = "tier"

        fun of(data: Data): UpdateTier = entries.firstOrNull { it.name == data.getString(KEY) } ?: AUTOMATIC

        fun ofTags(tags: Set<String>): UpdateTier = entries.firstOrNull { it.tag in tags } ?: AUTOMATIC
    }
}

/** Why the background periods are scheduled again. */
internal enum class BackgroundChange { START, SETTING, SYNCED }

/** Whether background periods are scheduled: the switch is on and the setting allows downloads. */
internal fun backgroundScheduled(enabled: Boolean, setting: SyncNetwork): Boolean = enabled && setting != SyncNetwork.OFF

/**
 * Whether leaving the app posts the notice that an update waits: Android restricts the app's
 * background use, so no period runs, while background sync is on, downloads are allowed, selected
 * files wait, and no transfer already runs or waits.
 */
internal fun updateWaitingNotice(
    restricted: Boolean,
    enabled: Boolean,
    setting: SyncNetwork,
    offline: Boolean,
    pendingFiles: Boolean,
    transferShown: Boolean,
): Boolean = restricted && backgroundScheduled(enabled, setting) && !offline && pendingFiles && !transferShown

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
        container.backgroundRunDue(UpdateTier.of(inputData))
        return Result.success()
    }
}
