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
}

enum class IndexState { FILE, DELETED, ABSENT, OTHER }

data class IndexedFile(val name: String, val state: IndexState, val identity: FileIdentity? = null)

/** [carry]: the new name is not kept by its own rule and takes the old name's selection. */
data class LocalMove(val from: String, val to: FileIdentity, val carry: Boolean = false)

data class Reconciliation(
    val local: Map<String, LocalCopy>,
    val tombstones: Set<String>,
    /** Selected files to download: not on the device, or with an outdated copy. */
    val pending: List<RemoteEntry>,
    val moves: List<LocalMove>,
    val metadata: List<FileIdentity>,
    /** The cancellations the plan saw, for the session's cleanup to end. */
    val cancellations: List<Cancellation> = emptyList(),
    /** The selects recorded without their content that stayed unresolved, for the cleanup to end. */
    val selects: Set<String> = emptySet(),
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
        active: Set<String> = emptySet(),
        cancellations: List<Cancellation> = emptyList(),
        /**
         * Paths of unfinished changes from the phone: their copies are neither tombstones nor
         * move sources, and nothing is downloaded or moved into them; the change finishes them.
         */
        guarded: Set<String> = emptySet(),
    ): Reconciliation {
        val local = mutableMapOf<String, LocalCopy>()
        val tombstones = mutableSetOf<String>()
        val metadata = mutableListOf<FileIdentity>()
        for ((path, copy) in held) {
            if (path in guarded) {
                local[path] = LocalCopy.CURRENT
                continue
            }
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
        val pending = mutableListOf<RemoteEntry>()
        val isKept = SelectionStore.keeper(rules)
        for (entry in tree.filterNot { it.isDirectory }.sortedBy { it.path }) {
            val path = entry.path
            if (path in tombstones || local[path] == LocalCopy.CURRENT || path in guarded) continue
            val remote = indexed[path]
            if (remote != null && remote.state != IndexState.FILE) continue

            val kept = isKept(path)
            val identity = remote?.identity
            if (identity != null && path !in active) {
                val matching = sources[identity.blocksHash to identity.size]
                val source = matching?.firstOrNull {
                    SelectionStore.mayMove(rules, cancellations, it.name, identity, SelectionStore.isKept(rules, it.name))
                }
                if (source != null) {
                    matching.remove(source)
                    moves += LocalMove(source.name, identity, carry = !kept)
                    local[path] = LocalCopy.CURRENT
                    continue
                }
            }

            if (kept) pending += entry
        }
        return Reconciliation(local, tombstones, pending, moves, metadata, cancellations)
    }
}

/**
 * One read of [folderId]: resolves the cancellations the index lists now, plans with the
 * selection and applies the plan. [lookup] reads index entries by name. The caller serializes it
 * with index reads, transfers and other catalogue changes.
 */
internal fun reconcileFolder(
    folderId: String,
    tree: List<RemoteEntry>,
    active: Set<String>,
    catalogue: Catalogue,
    selection: SelectionStore,
    cleanup: Boolean,
    /** Paths of unfinished changes from the phone; null when they are unknown, which turns the cleanup off. */
    guarded: Set<String>? = emptySet(),
    /**
     * The whole list at the present state of the index. Asked before a cleanup deletes a copy, since
     * the file may be under another name there; [tree] can be older then. It throws rather than
     * return part of the list.
     */
    current: () -> List<RemoteEntry> = { tree },
    lookup: (List<String>) -> List<IndexedFile>,
): Reconciliation {
    val held = catalogue.entries(folderId)
    // Deselects and selects whose name the index did not list yet are resolved before the plan.
    val unresolved = selection.cancellations(folderId).filter { !it.resolved }.map { it.name }
    val indexed = lookup((held.keys + unresolved + selection.pendingSelects(folderId)).distinct()).associateBy { it.name }
    selection.resolveCancellations(folderId) { Cancellation.resolve(it.name, indexed[it.name], held, indexed) }
    selection.resolveSelects(folderId, indexed)
    val removes = cleanup && guarded != null && held.keys.any { it !in guarded && indexed[it]?.state == IndexState.DELETED }
    val listed = if (removes) current() else tree
    val candidates = Reconciler.matchCandidates(listed, held.filterKeys { it !in guarded.orEmpty() }, indexed, active + guarded.orEmpty())
    val matches = if (candidates.isEmpty()) emptyMap() else lookup(candidates).associateBy { it.name }
    val result = Reconciler.plan(
        listed, held, indexed + matches, selection.snapshot(folderId), active, selection.cancellations(folderId), guarded.orEmpty(),
    ).copy(selects = selection.pendingSelects(folderId))
    val waiting = catalogue.apply(folderId, result, selection, cleanup && guarded != null).map { it.to.name }.toSet()
    if (waiting.isEmpty()) return result
    // Not on the phone under their new names yet; those kept by their own rule are still to come.
    val carried = result.moves.filter { it.carry }.map { it.to.name }.toSet()
    return result.copy(
        local = result.local - waiting + waiting.filter { it in held }.associateWith { LocalCopy.OUTDATED },
        pending = result.pending + listed.filter { it.path in waiting && it.path !in carried },
    )
}
