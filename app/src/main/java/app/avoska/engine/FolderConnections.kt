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
