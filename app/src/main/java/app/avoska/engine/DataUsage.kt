package app.avoska.engine

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Bytes received and sent, over a local network and over the internet. */
data class DataUsed(val local: Long = 0, val internet: Long = 0) {
    val total: Long get() = local + internet

    operator fun plus(other: DataUsed) = DataUsed(local + other.local, internet + other.internet)
}

/**
 * Turns readings of Syncthing's per-connection byte counters into the data used between them.
 * A connection not in the previous reading, or whose counter went down, counts from zero.
 * Connections that closed between readings lose what they moved since the last one: the
 * numbers are approximate.
 *
 * Syncthing gives connections no ID, and two connections to one device can share a key (same
 * transport, address and start second). Each counter of a key is matched to at most one
 * counter of the previous reading: the largest one not above it, so a repeated reading adds
 * nothing.
 */
class DataUsageCounter {
    private val lock = Mutex()
    private var last = emptyMap<String, List<Long>>()

    /**
     * Reads the counters with [read] and passes the growth to [add], one reading at a time, so
     * a reading taken earlier is never accounted after a later one.
     */
    suspend fun count(read: suspend () -> List<PeerConnection>, add: (DataUsed) -> Unit) = lock.withLock {
        val used = growth(read())
        if (used.total > 0) add(used)
    }

    private fun growth(connections: List<PeerConnection>): DataUsed {
        var used = DataUsed()
        val groups = connections.groupBy { it.key }
        for ((key, group) in groups) {
            val previous = last[key].orEmpty().sortedDescending().toMutableList()
            for (c in group.sortedByDescending { it.bytes }) {
                val match = previous.indexOfFirst { it <= c.bytes }
                val grown = if (match < 0) c.bytes else c.bytes - previous.removeAt(match)
                used += when (c.network) {
                    ConnectionNetwork.LOCAL -> DataUsed(local = grown)
                    ConnectionNetwork.INTERNET -> DataUsed(internet = grown)
                }
            }
        }
        last = groups.mapValues { (_, group) -> group.map { it.bytes } }
        return used
    }
}
