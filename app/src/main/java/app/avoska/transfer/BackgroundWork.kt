package app.avoska.transfer

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkerParameters
import app.avoska.AvoskaApp
import app.avoska.Preferences
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.engine.NetworkLevel
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferClass
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferRequest
import app.avoska.engine.TransferResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

internal const val UPDATES = "updates"
internal const val UPDATES_CHARGE = "updates-charge"
internal const val UPDATES_URGENT = "updates-urgent"

/** Unique works of earlier versions, cancelled at every start. */
internal val OLD_WORKS = listOf("background-periodic", "background-fallback", "updates-charging", "updates-charging-again")

/**
 * Who asked for an automatic run. [AUTOMATIC] is offered by the app while a computer is connected;
 * [CHARGE], [BATTERY] and [URGENT] are started by the background checks. Every run in the unique
 * work [chain] has the same constraints, so a request that finds one there has nothing to add.
 */
internal enum class UpdateTier(val chain: String, val charging: Boolean) {
    /** On charge, at most hourly: a probe and a local pass; over the internet only 4 hours after the last sync. */
    CHARGE(UPDATES_CHARGE, charging = true),
    /** 12 hours after the last sync, on battery. */
    BATTERY(UPDATES, charging = false),
    /** From 24 hours after the last sync, expedited and for the Changes class only. */
    URGENT(UPDATES_URGENT, charging = false),
    /** The app's own offer while a computer is connected; it outlives the background sync switch. */
    AUTOMATIC(UPDATES, charging = false);

    val tag: String get() = "tier:$name"

    /** The unique work that starts a run in [chain] once more. */
    val again: String get() = "$chain-again"
}

/**
 * An automatic run of [tier] as WorkManager keeps it, in tags: unlike input data, they hold any
 * number of folders. [setAside] names the folders that earlier runs of the same chain left for lack
 * of a source. A run that comes [again] ([comesAgain]) is the last to do so.
 * [internet]: a charging run may use the internet (4 hours since the last sync); [anyNetwork]: a
 * first try on the network it finds, for a local computer, before it waits for the Changes level's;
 * [needsNetwork]: a local-only charging run that found no network at all waits for any.
 */
internal data class UpdateRun(
    val tier: UpdateTier,
    val setAside: Set<String> = emptySet(),
    val again: Boolean = false,
    val internet: Boolean = true,
    val anyNetwork: Boolean = false,
    val needsNetwork: Boolean = false,
) {
    val tags: Set<String>
        get() = setAside.mapTo(mutableSetOf(tier.tag)) { ASIDE + it }.apply {
            if (again) add(AGAIN)
            if (!internet) add(LOCAL_ONLY)
            if (anyNetwork) add(ANY_NETWORK)
            if (needsNetwork) add(NEEDS_NETWORK)
        }

    /** The run's transfer: changes only for [UpdateTier.URGENT], local passes only without [internet]. */
    val request: TransferRequest
        get() = TransferRequest(
            SyncKind.UPDATE,
            classes = if (tier == UpdateTier.URGENT) setOf(TransferClass.CHANGES) else TransferClass.entries.toSet(),
            internet = internet,
        )

    /**
     * The network the run waits for: any for a first try or a run that [needsNetwork], none for
     * another charging run without the internet, else the Changes level's ([changes]).
     */
    fun network(changes: NetworkLevel): NetworkLevel? = when {
        anyNetwork || needsNetwork -> NetworkLevel.EVERYWHERE
        tier == UpdateTier.CHARGE && !internet -> null
        else -> changes
    }

    /** The run that continues after [AfterNetworkPause.WAIT]: on any network if it had no constraint, else the Changes level's. */
    fun waiting(changes: NetworkLevel): UpdateRun =
        if (network(changes) == null) copy(needsNetwork = true) else copy(anyNetwork = false)

    /**
     * Whether this unfinished, not working run gives way to [next], a run that tries the network it
     * finds: when it waits for the Changes level's network, or waits for any network without the
     * internet while [next] may use it.
     */
    fun givesWayTo(next: UpdateRun, changes: NetworkLevel): Boolean =
        !triesNow(changes) || (needsNetwork && next.internet)

    /** Whether the run starts on the current network, whatever it is, rather than waiting for one. */
    fun triesNow(changes: NetworkLevel): Boolean = network(changes).let { it == null || it == NetworkLevel.EVERYWHERE }

    /**
     * Whether the run, at its end, gets its one second try: it left files whose computer is
     * connected ([leftReachable]), or no computer sent its list ([noList]). A computer that holds
     * dead connections of this phone sends one only minutes later. For a missing list a charging run
     * has its hourly check. The app's own run shares [UpdateTier.again] with a battery run and must
     * not drop that one's second try; without [background] runs allowed there is none to keep.
     */
    fun comesAgain(leftReachable: Boolean, noList: Boolean, background: Boolean): Boolean =
        !again && (leftReachable || (noList && background && tier != UpdateTier.CHARGE))

    companion object {
        private const val ASIDE = "aside:"
        private const val AGAIN = "again"
        private const val LOCAL_ONLY = "local-only"
        private const val ANY_NETWORK = "any-network"
        private const val NEEDS_NETWORK = "needs-network"

        fun of(tags: Set<String>) = UpdateRun(
            tier = UpdateTier.entries.firstOrNull { it.tag in tags } ?: UpdateTier.AUTOMATIC,
            setAside = tags.filter { it.startsWith(ASIDE) }.mapTo(mutableSetOf()) { it.removePrefix(ASIDE) },
            again = AGAIN in tags,
            internet = LOCAL_ONLY !in tags,
            anyNetwork = ANY_NETWORK in tags,
            needsNetwork = NEEDS_NETWORK in tags,
        )
    }
}

/** What an automatic run does after a network pause. */
internal enum class AfterNetworkPause {
    /**
     * Continues as [UpdateRun.waiting]: a first try on any network found no computer here, or a run
     * without a network constraint found no network at all.
     */
    WAIT,
    /** Tries again once its network allows: it lost the network it was working on. */
    RETRY,
    /** Ends until the next check: it found nothing to do on a network that meets its constraints. */
    DONE,
}

/**
 * What [run] does after a network pause, with [changes] the Changes level's network. [noPass]: the
 * run ended before any pass began; [meets]: whether the current default network meets the network
 * a level requires (true without one). A run that lost its network mid-pass tries again, so it goes
 * on when the network returns; one that never started a pass on a network its constraints accept
 * would only probe again. A run without a constraint needs some network: with none it waits for one.
 */
internal fun afterNetworkPause(
    run: UpdateRun,
    changes: NetworkLevel,
    noPass: Boolean,
    meets: (NetworkLevel?) -> Boolean,
): AfterNetworkPause = when {
    run.anyNetwork && !run.copy(anyNetwork = false).triesNow(changes) -> AfterNetworkPause.WAIT
    noPass && run.network(changes) == null && !meets(NetworkLevel.EVERYWHERE) -> AfterNetworkPause.WAIT
    noPass && meets(run.network(changes) ?: NetworkLevel.EVERYWHERE) -> AfterNetworkPause.DONE
    else -> AfterNetworkPause.RETRY
}

/** Runs are tagged with the network they were installed with. */
internal val NetworkLevel?.tag: String get() = "network:${this?.name ?: "NONE"}"

/**
 * Whether an automatic run of [tier] may start, work or continue. This is the only rule, read from
 * the saved preferences in any process: the settings allow it and the user neither stopped
 * automatic runs nor paused a sync.
 */
internal fun updateAllowed(prefs: Preferences, tier: UpdateTier): Boolean =
    !prefs.offlineMode && (prefs.backgroundSync || tier == UpdateTier.AUTOMATIC) && prefs.userHold == null

/** Whether [period] has passed since [last]; never seen, or a time ahead of the clock, counts as passed. */
internal fun elapsed(last: Long?, period: Long, now: Long): Boolean = last == null || now - last !in 0 until period

/** When the background checks are due; each re-enqueues itself, and a finished sync moves them. */
internal data class BackgroundPlan(val charge: Long, val battery: Long, val tick: Long)

/**
 * The due times: the charging check an hour after the last probe on charge, the battery check 12
 * hours and the tick 24 hours after the last finished sync or their own last run, whichever is
 * later. Times ahead of the clock count as passed.
 */
internal fun backgroundPlan(now: Long, lastSync: Long?, checks: BackgroundChecks): BackgroundPlan {
    fun due(period: Long, vararg last: Long?): Long {
        val latest = last.filterNotNull().filter { it <= now }.maxOrNull()
        return if (elapsed(latest, period, now)) now else checkNotNull(latest) + period
    }
    return BackgroundPlan(
        charge = due(PROBE_MILLIS, checks.probe),
        battery = due(BATTERY_MILLIS, lastSync, checks.battery),
        tick = due(TICK_MILLIS, lastSync, checks.tick),
    )
}

/** When each background check last ran. */
internal data class BackgroundChecks(val probe: Long? = null, val battery: Long? = null, val tick: Long? = null)

/** What the daily tick does after the last sync: an urgent run from 24 hours, and the notice from 72 to 96. */
internal data class TickAction(val urgent: Boolean, val notify: Boolean)

internal fun tickAction(lastSync: Long?, now: Long): TickAction {
    val since = if (lastSync == null || lastSync > now) null else now - lastSync
    return TickAction(
        urgent = since == null || since >= TICK_MILLIS,
        notify = since != null && since in NOTICE_FROM_MILLIS until NOTICE_UNTIL_MILLIS,
    )
}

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

private const val HOUR = 3_600_000L
internal const val PROBE_MILLIS = HOUR
/** A charging run uses the internet only this long after the last sync. */
internal const val CHARGE_INTERNET_MILLIS = 4 * HOUR
internal const val BATTERY_MILLIS = 12 * HOUR
internal const val TICK_MILLIS = 24 * HOUR
private const val NOTICE_FROM_MILLIS = 72 * HOUR
private const val NOTICE_UNTIL_MILLIS = 96 * HOUR

/**
 * Time an automatic run may work before it hands over to a continuation: Android stops plain
 * WorkManager work after 10 minutes, and the run still flushes and stops Syncthing.
 */
internal const val UPDATE_BUDGET_MILLIS = 9 * 60 * 1_000L
/** On charge Android lets a job run longer (AOSP); after a timeout stop the plain budget applies again. */
internal const val CHARGE_BUDGET_MILLIS = 25 * 60 * 1_000L
/** An expedited run: Android guarantees it a few minutes. */
internal const val URGENT_BUDGET_MILLIS = 150 * 1_000L
/** An expedited run waits this long for a computer, not the usual window. */
internal const val URGENT_CONNECT_MILLIS = 60 * 1_000L

/** The budget of a run of [tier]; [chargeTimedOut]: Android stopped a charging run at its time limit before. */
internal fun updateBudget(tier: UpdateTier, chargeTimedOut: Boolean): Long = when (tier) {
    UpdateTier.CHARGE -> if (chargeTimedOut) UPDATE_BUDGET_MILLIS else CHARGE_BUDGET_MILLIS
    UpdateTier.URGENT -> URGENT_BUDGET_MILLIS
    else -> UPDATE_BUDGET_MILLIS
}

/** Tags a run that also starts on low storage: a deletion waits, which frees space. It then downloads nothing. */
internal const val LOW_STORAGE = "low-storage"

/** Whether Android says that the storage is low, from the same sticky broadcast as WorkManager's constraint. */
@Suppress("DEPRECATION") // Nothing else tells what the constraint goes by.
internal fun Context.isStorageLow(): Boolean =
    registerReceiver(null, IntentFilter(Intent.ACTION_DEVICE_STORAGE_LOW)) != null

/** A run's constraints: [network] null needs none. */
internal fun updateConstraints(
    network: NetworkLevel?,
    charging: Boolean,
    batteryNotLow: Boolean = true,
    storageNotLow: Boolean = true,
): Constraints =
    Constraints.Builder()
        .apply {
            if (network == null) setRequiredNetworkType(NetworkType.NOT_REQUIRED)
            else setRequiredNetworkRequest(
                transferNetworkRequest(network),
                if (network == NetworkLevel.WIFI) NetworkType.UNMETERED else NetworkType.CONNECTED,
            )
        }
        .setRequiresCharging(charging)
        .setRequiresBatteryNotLow(batteryNotLow)
        .setRequiresStorageNotLow(storageNotLow)
        .build()

/**
 * The times of the last probe on charge and whether Android stopped a charging run at its time
 * limit, kept across processes.
 */
internal class BackgroundState(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("background-state", Context.MODE_PRIVATE)
    /** Emits the checks whenever one ran, so the next ones are scheduled from it. */
    val changes = MutableStateFlow(checks())

    fun checks() = BackgroundChecks(time(LAST_PROBE), time(LAST_BATTERY), time(LAST_TICK))

    /** Records that the check of [tier] ([UpdateTier.CHARGE] or [UpdateTier.BATTERY]), or the tick, ran at [now]. */
    fun ran(tier: UpdateTier?, now: Long) {
        val key = when (tier) {
            UpdateTier.CHARGE -> LAST_PROBE
            UpdateTier.BATTERY -> LAST_BATTERY
            null -> LAST_TICK
            else -> return
        }
        prefs.edit { putLong(key, now) }
        changes.value = checks()
    }

    private fun time(key: String) = prefs.getLong(key, -1).takeIf { it >= 0 }

    var chargeTimedOut: Boolean
        get() = prefs.getBoolean(CHARGE_TIMED_OUT, false)
        set(value) { prefs.edit { putBoolean(CHARGE_TIMED_OUT, value) } }

    private companion object {
        const val LAST_PROBE = "lastProbe"
        const val LAST_BATTERY = "lastBattery"
        const val LAST_TICK = "lastTick"
        const val CHARGE_TIMED_OUT = "chargeTimedOut"
    }
}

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

/**
 * A background check (on charge, on battery, the daily tick), or the second try of a run
 * ([UpdateRun.comesAgain]): it asks for an automatic run when one is due, and schedules the next check.
 */
class BackgroundWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = DiagnosticLog.worker("a background sync check") {
        val run = UpdateRun.of(tags)
        // Saved before a cold start makes the container, whose first plan then schedules the next
        // check from now rather than at once after this one.
        if (TICK_TAG in tags) BackgroundState(applicationContext).ran(null, System.currentTimeMillis())
        else if (!run.again) BackgroundState(applicationContext).ran(run.tier, System.currentTimeMillis())
        val container = withContext(Dispatchers.Main.immediate) { (applicationContext as AvoskaApp).container() }
        if (TICK_TAG in tags) container.tick() else container.startPeriod(run)
        Result.success()
    }
}
