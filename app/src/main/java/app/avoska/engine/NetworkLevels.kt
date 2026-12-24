package app.avoska.engine

import app.avoska.transfer.NetworkState

/** Where a class of transfers may use the internet, widest last. A local computer is always allowed. */
enum class NetworkLevel { LOCAL, WIFI, WIFI_MOBILE, EVERYWHERE }

/** Changes: file lists, changes from the phone and files up to the large file size. Large: files over it. */
enum class TransferClass { CHANGES, LARGE }

/** The network settings. [large] is never wider than [changes]; [clamped] makes it so. */
data class SyncLevels(
    val changes: NetworkLevel = NetworkLevel.WIFI_MOBILE,
    val large: NetworkLevel = NetworkLevel.WIFI,
    val largeBytes: Long = DEFAULT_LARGE_BYTES,
) {
    fun of(transferClass: TransferClass): NetworkLevel = when (transferClass) {
        TransferClass.CHANGES -> changes
        TransferClass.LARGE -> large
    }

    /** Large lowered to Changes, and a size that is not one of [LARGE_SIZES] replaced by the default. */
    fun clamped(): SyncLevels = copy(
        large = minOf(large, changes),
        largeBytes = largeBytes.takeIf { it in LARGE_SIZES } ?: DEFAULT_LARGE_BYTES,
    )

    companion object {
        private const val MB = 1_000_000L
        val LARGE_SIZES = listOf(1 * MB, 5 * MB, 20 * MB, 100 * MB)
        const val DEFAULT_LARGE_BYTES = 5 * MB
    }
}

/** A file's class by its full indexed size, never by the bytes it has left. */
fun classOf(size: Long, largeBytes: Long): TransferClass =
    if (size > largeBytes) TransferClass.LARGE else TransferClass.CHANGES

/** A new file from the phone by its size; deletes, renames and moves carry no content. */
fun classOf(change: PhoneChange, largeBytes: Long): TransferClass =
    if (change.kind == PhoneChange.Kind.NEW) classOf(change.size, largeBytes) else TransferClass.CHANGES

/** The level a default network needs: unmetered (also roaming, as Wi-Fi abroad), metered not roaming, metered roaming. */
fun NetworkState.level(): NetworkLevel = when {
    !metered -> NetworkLevel.WIFI
    !roaming -> NetworkLevel.WIFI_MOBILE
    else -> NetworkLevel.EVERYWHERE
}

/**
 * A probe heard a paired computer on the default network [networkKey], on the phone's [subnets].
 * Before Syncthing runs it says whether a computer is local; a local pass then admits only these
 * subnets, so the phone's own hotspot serves while mobile data stays unused.
 */
data class LocalFound(val networkKey: String, val subnets: List<String>)

/** A Syncthing session's reach: local networks only, or the internet too. */
enum class SessionMode { LOCAL, INTERNET }

/** One part of a run: a session of [mode] that carries [classes]. */
data class Pass(val mode: SessionMode, val classes: Set<TransferClass>)

/** A one-time permission for [classes] on the network [networkKey], for transfer [transferId]. Never saved. */
data class Override(val classes: Set<TransferClass>, val networkKey: String, val transferId: Long)

/** What a class waits for: any network, or the network its level allows. */
enum class NetworkWait { NO_NETWORK, LOCAL, WIFI, NOT_ROAMING }

/**
 * What may transfer now. [internet]: the classes the default network may carry (Large implies
 * Changes). [passes]: a local pass for everything when a local computer is known and the internet
 * cannot carry all, then an internet pass for [internet]. [session]: the session the visible app
 * runs without a transfer. [waits]: per class that cannot go, what it waits for. [networkKey]: the
 * default network decided for, null without one.
 */
data class Decision(
    val internet: Set<TransferClass>,
    val passes: List<Pass>,
    val session: SessionMode,
    val waits: Map<TransferClass, NetworkWait>,
    val networkKey: String?,
    val largeBytes: Long,
    /** The level the default network needs, null without one. */
    val network: NetworkLevel? = null,
    /** The default network is Wi-Fi, metered or not. */
    val onWifi: Boolean = false,
) {
    fun wait(transferClass: TransferClass): NetworkWait? = waits[transferClass]

    /** The classes some pass carries now. */
    val classes: Set<TransferClass> get() = passes.flatMapTo(mutableSetOf()) { it.classes }

    fun classOf(size: Long): TransferClass = classOf(size, largeBytes)

    companion object {
        /** Everything allowed over the internet: tests and the demo. */
        val ANYWHERE = decide(
            SyncLevels(NetworkLevel.EVERYWHERE, NetworkLevel.EVERYWHERE),
            NetworkState(metered = false, roaming = false), local = false,
        )
    }
}

/** The one rule that maps the settings and the network to what may transfer; nothing else reads the levels. */
fun decide(levels: SyncLevels, network: NetworkState?, local: Boolean, override: Override? = null): Decision {
    val level = network?.level()
    val overridden = override?.takeIf { network != null && it.networkKey == network.key }?.classes.orEmpty()
    val internet = TransferClass.entries.filterTo(mutableSetOf()) { c ->
        level != null && (c in overridden || level <= levels.of(c))
    }
    if (TransferClass.LARGE in internet) internet += TransferClass.CHANGES
    val all = TransferClass.entries.toSet()
    val passes = buildList {
        if (local && internet != all) add(Pass(SessionMode.LOCAL, all))
        if (TransferClass.CHANGES in internet) add(Pass(SessionMode.INTERNET, internet))
    }
    val waits = TransferClass.entries.filter { it !in internet && !local }.associateWith { c ->
        if (network == null) NetworkWait.NO_NETWORK else levels.of(c).waitFor()
    }
    return Decision(
        internet = internet,
        passes = passes,
        session = if (TransferClass.CHANGES in internet) SessionMode.INTERNET else SessionMode.LOCAL,
        waits = waits,
        networkKey = network?.key,
        largeBytes = levels.largeBytes,
        network = level,
        onWifi = network?.wifi == true,
    )
}

/** The decision's [passes] as [request] limits them: its classes, and without the internet local ones only. */
internal fun requestPasses(passes: List<Pass>, request: TransferRequest): List<Pass> = passes
    .filter { request.internet || it.mode == SessionMode.LOCAL }
    .map { it.copy(classes = it.classes intersect request.classes) }
    .filter { it.classes.isNotEmpty() }

private fun NetworkLevel.waitFor(): NetworkWait = when (this) {
    NetworkLevel.LOCAL -> NetworkWait.LOCAL
    NetworkLevel.WIFI -> NetworkWait.WIFI
    NetworkLevel.WIFI_MOBILE -> NetworkWait.NOT_ROAMING
    // Every network is allowed: only no network at all keeps it back.
    NetworkLevel.EVERYWHERE -> NetworkWait.NO_NETWORK
}
