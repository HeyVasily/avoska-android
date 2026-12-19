package app.avoska.engine

import kotlin.time.TimeMark

/** Preserve the clock while any peer of a folder stays connected. */
internal fun connectedFolderTimes(
    folderPeers: Map<String, List<String>>,
    connected: Set<String>,
    previous: Map<String, TimeMark>,
    now: TimeMark,
): Map<String, TimeMark> = folderPeers.filterValues { peers -> peers.any(connected::contains) }
    .mapValues { (id, _) -> previous[id] ?: now }

internal fun folderTimesAfterEvents(
    folderPeers: Map<String, List<String>>,
    initial: Set<String>,
    previous: Map<String, TimeMark>,
    events: List<SyncthingEvent>,
    now: TimeMark,
): Map<String, TimeMark> {
    var connected = initial
    var times = previous
    for (event in events) {
        val peer = event.device ?: continue
        connected = when (event.type) {
            "DeviceConnected" -> connected + peer
            "DeviceDisconnected" -> connected - peer
            else -> continue
        }
        times = connectedFolderTimes(folderPeers, connected, times, now)
    }
    return times
}

/** How long a computer's index exchange stays quiet before an automatic run plans from it. */
internal const val INDEX_QUIET_MILLIS = 5_000L

/**
 * When each connected computer last sent its cluster configuration or an index on its current
 * connection. A disconnect forgets the computer, and an index counts only after the new
 * connection's cluster configuration, so an earlier connection never makes it ready.
 */
internal fun indexActivityAfterEvents(
    previous: Map<String, Long>,
    events: List<SyncthingEvent>,
    now: Long,
): Map<String, Long> = events.fold(previous) { activity, event ->
    val device = event.device
    when {
        device == null -> activity
        event.type == "DeviceDisconnected" -> activity - device
        event.type == "ClusterConfigReceived" || (event.type == "RemoteIndexUpdated" && device in activity) ->
            activity + (device to now)
        else -> activity
    }
}

/**
 * Whether some computer's index exchange ([activity]) has been quiet for [INDEX_QUIET_MILLIS].
 * Syncthing sends a computer's changes right after its cluster configuration and sends nothing
 * when there are none, so a quiet exchange means that computer's index is current; another
 * computer that keeps sending does not hold it up.
 */
internal fun indexesQuiet(activity: Map<String, Long>, now: Long): Boolean =
    activity.values.any { now - it >= INDEX_QUIET_MILLIS }

/**
 * When a computer last confirmed each folder's index, by wall-clock time: [now] for every folder
 * shared with one of [confirming], the computers whose index exchange on their current connection
 * had begun ([indexActivityAfterEvents]) before or after the latest events.
 */
internal fun listConfirmations(
    previous: Map<String, Long>,
    folderPeers: Map<String, List<String>>,
    confirming: Set<String>,
    now: Long,
): Map<String, Long> = previous + folderPeers.filterValues { peers -> peers.any(confirming::contains) }.mapValues { now }

/**
 * Whether a refresh of [folderPeers]' list has its answer: a computer of the folder confirmed the
 * index on its current connection ([activity]) and has sent nothing for [quietMillis].
 */
internal fun listSettled(activity: Map<String, Long>, folderPeers: Collection<String>, now: Long, quietMillis: Long): Boolean =
    activity.any { (device, last) -> device in folderPeers && now - last >= quietMillis }
