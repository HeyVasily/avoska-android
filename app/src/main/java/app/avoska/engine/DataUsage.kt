package app.avoska.engine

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
 */
class DataUsageCounter {
    private var last = emptyMap<String, Long>()

    @Synchronized
    fun read(connections: List<PeerConnection>): DataUsed {
        var used = DataUsed()
        for (c in connections) {
            val before = last[c.key]
            val grown = if (before == null || c.bytes < before) c.bytes else c.bytes - before
            used += when (c.network) {
                ConnectionNetwork.LOCAL -> DataUsed(local = grown)
                ConnectionNetwork.INTERNET -> DataUsed(internet = grown)
            }
        }
        last = connections.associate { it.key to it.bytes }
        return used
    }
}
