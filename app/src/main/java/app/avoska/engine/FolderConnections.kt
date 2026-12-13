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

/** How long the index exchange stays quiet before a background run plans from it. */
internal const val INDEX_QUIET_MILLIS = 5_000L

/**
 * Whether a connected computer's cluster configuration arrived ([configured]) and no cluster
 * configuration or remote index arrived for [INDEX_QUIET_MILLIS] since [lastActivity]. Syncthing
 * sends a computer's changes right after its cluster configuration and sends nothing when there
 * are none, so a quiet exchange means the index is current.
 */
internal fun indexesQuiet(connected: Set<String>, configured: Set<String>, lastActivity: Long?, now: Long): Boolean =
    connected.any(configured::contains) && lastActivity != null && now - lastActivity >= INDEX_QUIET_MILLIS
