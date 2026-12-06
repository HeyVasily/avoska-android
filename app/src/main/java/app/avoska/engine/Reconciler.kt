package app.avoska.engine

import java.time.Instant

/** The identity Syncthing reported for a global file or a completed download. */
data class FileIdentity(
    val name: String,
    val size: Long,
    val modTime: String,
    val version: String,
    val blocksHash: String,
) {
    val modifiedMillis: Long get() = runCatching { Instant.parse(modTime).toEpochMilli() }.getOrDefault(0L)

    internal fun sameContent(other: FileIdentity) =
        blocksHash.isNotEmpty() && blocksHash == other.blocksHash && size == other.size

    /** The content as a declined selection names it; empty without a blocks hash. */
    val contentKey: String get() = if (blocksHash.isEmpty()) "" else "$size:$blocksHash"
}

enum class IndexState { FILE, DELETED, ABSENT, OTHER }

data class IndexedFile(val name: String, val state: IndexState, val identity: FileIdentity? = null)

data class LocalMove(val from: String, val to: FileIdentity)

data class Reconciliation(
    val local: Map<String, LocalCopy>,
    val tombstones: Set<String>,
    val manual: List<RemoteEntry>,
    val auto: List<RemoteEntry>,
    val moves: List<LocalMove>,
    val metadata: List<FileIdentity>,
)

/** Plans catalogue updates using only the currently available index. */
object Reconciler {
    fun matchCandidates(
        tree: List<RemoteEntry>,
        held: Map<String, FileIdentity>,
        indexed: Map<String, IndexedFile>,
        active: Set<String>,
    ): List<String> {
        val tombstoneSizes = held.values.asSequence().filter {
            indexed[it.name]?.state == IndexState.DELETED && it.blocksHash.isNotEmpty()
        }.map { it.size }.toSet()
        if (tombstoneSizes.isEmpty()) return emptyList()
        return tree.filter { entry ->
            !entry.isDirectory && entry.sizeBytes in tombstoneSizes && entry.path !in active &&
                entry.path !in indexed && entry.path !in held
        }.map { it.path }
    }

    fun plan(
        tree: List<RemoteEntry>,
        held: Map<String, FileIdentity>,
        indexed: Map<String, IndexedFile>,
        rules: Map<String, Boolean>,
        manualRoots: Set<String>,
        active: Set<String> = emptySet(),
        declined: Set<String> = emptySet(),
    ): Reconciliation {
        val local = mutableMapOf<String, LocalCopy>()
        val tombstones = mutableSetOf<String>()
        val metadata = mutableListOf<FileIdentity>()
        for ((path, copy) in held) {
            val entry = indexed[path]
            when (entry?.state) {
                IndexState.DELETED -> tombstones += path
                IndexState.FILE -> {
                    val remote = entry.identity
                    if (remote != null && copy.sameContent(remote)) {
                        local[path] = LocalCopy.CURRENT
                        if (copy != remote) metadata += remote
                    } else {
                        local[path] = LocalCopy.OUTDATED
                    }
                }
                else -> local[path] = LocalCopy.CURRENT
            }
        }

        val sources = tombstones.sorted().map(held::getValue).filter { it.blocksHash.isNotEmpty() }
            .groupBy { it.blocksHash to it.size }.mapValues { (_, files) -> files.toMutableSet() }
        val moves = mutableListOf<LocalMove>()
        val manual = mutableListOf<RemoteEntry>()
        val auto = mutableListOf<RemoteEntry>()
        for (entry in tree.filterNot { it.isDirectory }.sortedBy { it.path }) {
            val path = entry.path
            if (path in tombstones || local[path] == LocalCopy.CURRENT) continue
            val remote = indexed[path]
            if (remote != null && remote.state != IndexState.FILE) continue

            val kept = SelectionStore.isKept(rules, path)
            val identity = remote?.identity
            if (identity != null && path !in active) {
                val matching = sources[identity.blocksHash to identity.size]
                // A move follows the old name's rule only for a content the user has not declined.
                val source = matching?.firstOrNull {
                    kept || (SelectionStore.isKept(rules, it.name) && it.contentKey !in declined)
                }
                if (source != null) {
                    matching.remove(source)
                    moves += LocalMove(source.name, identity)
                    local[path] = LocalCopy.CURRENT
                    continue
                }
            }

            if (kept) {
                if (manualRoots.any { path.isAtOrUnder(it) }) manual += entry else auto += entry
            }
        }
        return Reconciliation(local, tombstones, manual, auto, moves, metadata)
    }
}
