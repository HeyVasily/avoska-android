package app.avoska.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * An explicit deselect of [name] that wins over the pending move of its content: no selection is
 * carried into [name] with the content ([blocksHash], [size]), and the selection of its move
 * sources ([sources], or every tombstoned copy of the content when null) is not carried into a
 * later name of it either. A destination kept by its own rule still gets the copy. Without
 * [blocksHash] the phone did not list [name] as a file yet; a folder read resolves it.
 */
data class Cancellation(
    val name: String,
    val blocksHash: String? = null,
    val size: Long = 0,
    val sources: Set<String>? = null,
) {
    val resolved: Boolean get() = blocksHash != null

    /** Whether the move of the copy at [from] to [to] would carry a selection this deselect cancelled. */
    fun covers(from: String, to: FileIdentity): Boolean =
        blocksHash == to.blocksHash && size == to.size && (to.name == name || sources == null || from in sources)

    companion object {
        /**
         * The cancellation for a deselect of [name], whose index entry is [entry]: bound to the
         * held copies of its content that the index lists as deleted ([indexed] holds their
         * entries). Unresolved while the index does not list [name]; none for a directory or a
         * file without blocks, which no move can reach.
         */
        fun resolve(
            name: String,
            entry: IndexedFile?,
            held: Map<String, FileIdentity>,
            indexed: Map<String, IndexedFile>,
        ): Cancellation? = when (entry?.state) {
            IndexState.FILE -> entry.identity?.takeIf { it.blocksHash.isNotEmpty() }?.let { content ->
                val sources = held.filter { (path, copy) ->
                    path != name && copy.sameContent(content) && indexed[path]?.state == IndexState.DELETED
                }.keys
                Cancellation(name, content.blocksHash, content.size, sources.ifEmpty { null })
            }
            IndexState.OTHER -> null
            else -> Cancellation(name)
        }
    }
}

/**
 * What the user chose to keep on the device, per folder. A path gets the choice of its
 * nearest rule, itself or an ancestor.
 * Deselected roots whose local data is still being removed are journalled in the same file.
 *
 * A file that cannot be read means the selection is [lost]. The first change sets it aside, as
 * `selection.json.unreadable`, and the new file stays marked as incomplete until the user has chosen
 * again ([confirm]), so neither a restart nor a backup takes it for the whole selection.
 *
 * The file is read at the first use, whichever that is, so nothing is written before; the main thread
 * only collects [rulesOnceRead] and [lostOnceRead].
 */
class SelectionStore(
    private val file: File,
    /** Writes the file atomically; tests pass one that fails. */
    private val write: (File, JsonObject) -> Unit = ::writeAtomicJson,
) {
    private data class Selection(
        val rules: Map<String, Map<String, Boolean>> = emptyMap(),
        /** Journalled roots per folder, each with the generation of the request that journalled it. */
        val removing: Map<String, Map<String, Long>> = emptyMap(),
        val removingFolders: Set<String> = emptySet(),
        val removedFolders: Set<String> = emptySet(),
        /** Cancelled moves per folder, by the deselected name. */
        val cancelled: Map<String, Map<String, Cancellation>> = emptyMap(),
        /**
         * Selected names per folder whose content was unknown at the select, each with the names of
         * the cancellations recorded before it, which it may end once a folder read resolves it.
         */
        val selects: Map<String, Map<String, Set<String>>> = emptyMap(),
        /** An earlier selection could not be read, and the user has not confirmed this one yet. */
        val lost: Boolean = false,
        /**
         * While [lost]: the paths the user turned on or off since, per folder. [rules] decide about
         * everything under them, also where a deselect left no rule.
         */
        val chosen: Map<String, Set<String>> = emptyMap(),
    )

    private val lock = Any()

    /**
     * Whether the selection was read from an intact file. Without one, "not kept" says nothing
     * about the user's choice, so nothing may be deleted for that reason alone.
     */
    val intact: Boolean get() = synchronized(lock) { current.let { whole } }
    private var whole = false

    /** The file on disk is the one that could not be read. */
    private var unread = false
    private val mutableRules = MutableStateFlow<Map<String, Map<String, Boolean>>>(emptyMap())
    private val mutableLost = MutableStateFlow(false)
    private var read: Selection? = null

    /** Under [lock]. */
    private var current: Selection
        get() = read ?: load().also { current = it }
        set(next) {
            read = next
            mutableRules.value = next.rules
            mutableLost.value = next.lost
        }

    /** The selection could not be read, now or earlier, and the user has not confirmed a new one. */
    val lost: StateFlow<Boolean> get() = synchronized(lock) { current.let { lostOnceRead } }

    val rules: StateFlow<Map<String, Map<String, Boolean>>> get() = synchronized(lock) { current.let { rulesOnceRead } }

    /** [lost] and [rules] that do not read the file: false and empty until something else did. */
    val lostOnceRead: StateFlow<Boolean> = mutableLost.asStateFlow()
    val rulesOnceRead: StateFlow<Map<String, Map<String, Boolean>>> = mutableRules.asStateFlow()

    fun snapshot(folderId: String): Map<String, Boolean> = synchronized(lock) { current.rules[folderId].orEmpty() }

    /** [cancellation]: of a deselect whose removal journal could not be written; kept in memory with the rule. */
    fun set(folderId: String, path: String, keep: Boolean, cancellation: Cancellation? = null) = synchronized(lock) {
        if (folderId in current.removingFolders) return@synchronized
        val next = withCancellations(withChoice(current, folderId, path, keep), folderId, listOfNotNull(cancellation))
        if (next != current) update(next)
    }

    /**
     * An explicit select of [path]: keeps it and, in the same write, ends the cancellations of
     * that name, of its [content], and for a [directory] those at or under it. A file whose
     * content is unknown (no session, not listed yet) is recorded for a folder read to resolve.
     */
    fun select(folderId: String, path: String, content: FileIdentity?, directory: Boolean = false) = synchronized(lock) {
        if (folderId in current.removingFolders) return@synchronized
        var next = withoutCancellations(withChoice(current, folderId, path, true), folderId, ended(current, folderId, path, content, directory))
        val older = next.cancelled[folderId].orEmpty().keys
        if (content == null && !directory && older.isNotEmpty()) {
            next = next.copy(selects = withFolder(next.selects, folderId, next.selects[folderId].orEmpty() + (path to older)))
        }
        if (next != current) update(next)
    }

    private fun ended(base: Selection, folderId: String, path: String, content: FileIdentity?, directory: Boolean) =
        base.cancelled[folderId].orEmpty().values.filter { c ->
            c.name == path || (directory && c.name.isAtOrUnder(path)) ||
                (content != null && c.blocksHash == content.blocksHash && c.size == content.size)
        }

    /** Selects recorded without their content, for [resolveSelects]. */
    fun pendingSelects(folderId: String): Set<String> = synchronized(lock) { current.selects[folderId].orEmpty().keys }

    /**
     * Resolves the recorded selects of [folderId] by their index entries in [indexed]: a listed
     * file ends the cancellations of its content, a directory those at or under it, of those
     * recorded before the select; a name still not listed stays recorded.
     */
    fun resolveSelects(folderId: String, indexed: Map<String, IndexedFile>) = synchronized(lock) {
        val pending = current.selects[folderId].orEmpty()
        if (pending.isEmpty()) return@synchronized
        var next = current
        val resolved = mutableSetOf<String>()
        for ((name, older) in pending) {
            val entry = indexed[name] ?: continue
            val content = entry.identity?.takeIf { entry.state == IndexState.FILE }
            val directory = entry.state == IndexState.OTHER
            if (content == null && !directory) continue
            next = withoutCancellations(next, folderId, ended(next, folderId, name, content, directory).filter { it.name in older })
            resolved += name
        }
        if (resolved.isNotEmpty()) update(next.copy(selects = withFolder(next.selects, folderId, pending - resolved)))
    }

    fun cancellations(folderId: String): List<Cancellation> = synchronized(lock) {
        current.cancelled[folderId].orEmpty().values.toList()
    }

    /**
     * Resolves each unresolved cancellation of [folderId] by [resolve], which returns it
     * resolved, unchanged, or null to drop it. One that a newer deselect replaced meanwhile stays.
     */
    fun resolveCancellations(folderId: String, resolve: (Cancellation) -> Cancellation?) {
        val pending = synchronized(lock) { current.cancelled[folderId].orEmpty().values.filter { !it.resolved } }
        if (pending.isEmpty()) return
        val results = pending.associateWith(resolve)
        synchronized(lock) {
            val folder = current.cancelled[folderId].orEmpty()
            val next = folder.toMutableMap()
            for ((before, after) in results) {
                if (folder[before.name] != before) continue
                if (after == null) next.remove(before.name) else next[before.name] = after
            }
            if (next != folder) update(current.copy(cancelled = withFolder(current.cancelled, folderId, next)))
        }
    }

    /** Ends exactly [seen] and [selects]: the cancellations and recorded selects a session's cleanup planned with. */
    fun endCancellations(folderId: String, seen: Collection<Cancellation>, selects: Set<String> = emptySet()) = synchronized(lock) {
        val rest = current.selects[folderId].orEmpty() - selects
        val next = withoutCancellations(current, folderId, seen).let { it.copy(selects = withFolder(it.selects, folderId, rest)) }
        if (next != current) update(next)
    }

    /**
     * Deselects [path] and journals the removal of its local data, in one durable write. Returns
     * false, with nothing changed, when the write fails.
     */
    fun beginRemoval(folderId: String, path: String, cancellation: Cancellation? = null): Boolean =
        beginRemovals(folderId, listOf(path), listOfNotNull(cancellation))

    /**
     * [beginRemoval] for every path in [paths] together, in one durable write with
     * [cancellations]. Built in one pass, so a large album holds the lock only briefly.
     */
    fun beginRemovals(
        folderId: String,
        paths: Collection<String>,
        cancellations: Collection<Cancellation> = emptyList(),
    ): Boolean = synchronized(lock) {
        if (folderId in current.removingFolders) return@synchronized false
        if (paths.isEmpty()) return@synchronized true
        val requested = paths.toSet()
        // A path inside another requested path is covered by it.
        val roots = requested.filter { it.isEmpty() || !it.parentPath().isAtOrUnderAny(requested) }
        val folder = current.rules[folderId].orEmpty()
        val outside = folder.filterKeys { !it.isAtOrUnderAny(requested) }
        // An exact rule only where the inherited choice keeps the path; the root always gets one.
        val rules = outside + roots.filter { it.isEmpty() || isKept(outside, it.parentPath()) }.associateWith { false }
        // A new generation, so a cleanup that began earlier cannot end this request.
        val generation = ++lastGeneration
        val removing = current.removing[folderId].orEmpty().filterKeys { !it.isAtOrUnderAny(requested) } +
            roots.associateWith { generation }
        val next = withCancellations(withChosen(current, folderId, roots).copy(
            rules = if (rules.isEmpty()) current.rules - folderId else current.rules + (folderId to rules),
            removing = current.removing + (folderId to removing),
        ), folderId, cancellations)
        runCatching { update(next, strict = true) }.isSuccess
    }

    /** Clears a finished removal, whichever request journalled it. If the write fails, the next start repeats it. */
    fun endRemoval(folderId: String, path: String) = synchronized(lock) {
        current.removing[folderId]?.get(path)?.let { endRemovals(folderId, mapOf(path to it)) }
    }

    /**
     * Clears finished removals in one write: each root only while it still has the generation the
     * cleanup started from, so a newer request for the same root stays journalled. If the write
     * fails, the next start repeats them.
     */
    fun endRemovals(folderId: String, finished: Map<String, Long>) = synchronized(lock) {
        val roots = current.removing[folderId].orEmpty()
        val rest = roots.filter { (root, generation) -> finished[root] != generation }
        if (rest.size < roots.size) {
            update(current.copy(removing = if (rest.isEmpty()) current.removing - folderId else current.removing + (folderId to rest)))
        }
    }

    /** Journalled removals that have not finished, per folder. */
    fun removals(): Map<String, Set<String>> = synchronized(lock) { current.removing.mapValues { it.value.keys } }

    /** The journalled roots of [folderId] with their generations, for a cleanup to end later. */
    fun removalGenerations(folderId: String): Map<String, Long> = synchronized(lock) { current.removing[folderId].orEmpty() }

    /** Whether the last change reached disk. */
    val saved: Boolean get() = synchronized(lock) { !needsSave }

    /**
     * Drops the rule of exactly [path], if it has one: a name the phone deleted or renamed. A rule
     * on a parent directory stays, and so does every rule under [path].
     */
    fun forget(folderId: String, path: String) = synchronized(lock) {
        val folder = current.rules[folderId] ?: return@synchronized
        if (path !in folder) return@synchronized
        val next = folder - path
        update(current.copy(rules = if (next.isEmpty()) current.rules - folderId else current.rules + (folderId to next)))
    }

    /** Drops every rule at or under [dir]: a folder the phone deleted. A rule on a parent directory stays. */
    fun forgetTree(folderId: String, dir: String) = synchronized(lock) {
        val folder = current.rules[folderId] ?: return@synchronized
        val next = folder.filterKeys { !it.isAtOrUnder(dir) }
        if (next.size == folder.size) return@synchronized
        update(current.copy(rules = if (next.isEmpty()) current.rules - folderId else current.rules + (folderId to next)))
    }

    /**
     * Moves every rule at or under [from] to the same place under [to]: a folder the phone
     * renamed, whose files were all kept. Without such rules, [to] gets one that keeps it, unless
     * it is kept already; so repeating it after a crash changes nothing.
     */
    fun moveTree(folderId: String, from: String, to: String) = synchronized(lock) {
        val folder = current.rules[folderId].orEmpty()
        val moved = folder.filterKeys { it.isAtOrUnder(from) }
        if (moved.isEmpty() && isKept(folder, to)) return@synchronized
        val placed = folder.filterKeys { !it.isAtOrUnder(from) && (moved.isEmpty() || !it.isAtOrUnder(to)) } +
            moved.mapKeys { (path, _) -> to + path.removePrefix(from) }
        val next = if (isKept(placed, to)) placed else placed + (to to true)
        update(current.copy(rules = current.rules + (folderId to next)))
    }

    private fun withChoice(base: Selection, folderId: String, path: String, keep: Boolean) =
        withRule(withChosen(base, folderId, listOf(path)), folderId, path, keep)

    /** Records that the user decided about [paths] after the selection was lost. */
    private fun withChosen(base: Selection, folderId: String, paths: Collection<String>): Selection {
        if (!base.lost) return base
        val before = base.chosen[folderId].orEmpty()
        val added = paths.filterTo(hashSetOf()) { !it.isAtOrUnderAny(before) }
        if (added.isEmpty()) return base
        return base.copy(chosen = base.chosen + (folderId to before.filterTo(hashSetOf()) { !it.isAtOrUnderAny(added) } + added))
    }

    private fun withRule(base: Selection, folderId: String, path: String, keep: Boolean): Selection {
        val folder = base.rules[folderId].orEmpty()
        val outside = folder.filterKeys { !it.isAtOrUnder(path) }
        val next = if (path.isNotEmpty() && isKept(outside, path.parentPath()) == keep) outside else outside + (path to keep)
        if (next == folder) return base
        return base.copy(rules = if (next.isEmpty()) base.rules - folderId else base.rules + (folderId to next))
    }

    private fun withCancellations(base: Selection, folderId: String, added: Collection<Cancellation>): Selection {
        if (added.isEmpty()) return base
        val folder = base.cancelled[folderId].orEmpty() + added.associateBy { it.name }
        // A newer cancellation of a name is not one that an earlier select may end.
        val names = added.map { it.name }.toSet()
        val selects = base.selects[folderId].orEmpty().mapValues { it.value - names }.filterValues { it.isNotEmpty() }
        return base.copy(cancelled = withFolder(base.cancelled, folderId, folder), selects = withFolder(base.selects, folderId, selects))
    }

    private fun withoutCancellations(base: Selection, folderId: String, ended: Collection<Cancellation>): Selection {
        val folder = base.cancelled[folderId] ?: return base
        val next = folder.filterValues { it !in ended }
        return if (next.size == folder.size) base else base.copy(cancelled = withFolder(base.cancelled, folderId, next))
    }

    private fun <T> withFolder(all: Map<String, Map<String, T>>, folderId: String, folder: Map<String, T>) =
        if (folder.isEmpty()) all - folderId else all + (folderId to folder)

    /**
     * Decides a journalled move of the copy at [fromPath] to [to] again, as [Reconciler.plan]
     * did, on the selection as it is now; [carry]: the plan carried the source's selection. The
     * source's current rule is not read, since its name may hold other content by now; only a
     * journal row of a release that did not record [carry] (null) is judged by it, as that
     * release did. A carried rule is durable before this returns true; false: the move must not happen.
     */
    fun followMove(folderId: String, to: FileIdentity, fromPath: String, carry: Boolean?): Boolean = synchronized(lock) {
        if (folderId in current.removingFolders) return@synchronized true
        val folder = current.rules[folderId].orEmpty()
        if (isKept(folder, to.name)) {
            // A prior UI write may have updated only memory.
            if (needsSave) update(current, strict = true)
            return@synchronized true
        }
        val carried = carry ?: isKept(folder, fromPath)
        if (!mayMove(folder, current.cancelled[folderId].orEmpty().values, fromPath, to, carried)) return@synchronized false
        update(current.copy(rules = current.rules + (folderId to (folder + (to.name to true)))), strict = true)
        true
    }

    /**
     * While the selection is [lost]: selects the copies on the phone, [held] by folder, so they stay
     * with it through a rename and an update. Not those the user turned off since, also when a
     * change from the phone keeps such a copy.
     */
    fun keepHeld(held: Map<String, Set<String>>) = synchronized(lock) {
        if (!current.lost) return@synchronized
        var rules = current.rules
        for ((folderId, names) in held - current.removingFolders) {
            val folder = rules[folderId].orEmpty()
            val chosen = current.chosen[folderId].orEmpty()
            val added = names.filter { !isKept(folder, it) && !it.isAtOrUnderAny(chosen) }
            if (added.isNotEmpty()) rules = rules + (folderId to folder + added.associateWith { true })
        }
        if (rules != current.rules) update(current.copy(rules = rules))
    }

    /** The user has chosen again after the selection was [lost]: from now on it is the whole one. False if not saved. */
    fun confirm(): Boolean = synchronized(lock) {
        if (!current.lost) return@synchronized true
        runCatching { update(current.copy(lost = false, chosen = emptyMap()), strict = true) }.onSuccess { whole = true }.isSuccess
    }

    /**
     * Restores the [rules] of a folder that has none, durably; a folder with rules of its own, or
     * one being removed, keeps them. While the selection is [lost], a folder gets those outside what
     * the user has chosen since. Returns whether the rules were written.
     */
    fun restore(folderId: String, rules: Map<String, Boolean>): Boolean = synchronized(lock) {
        val own = current.rules[folderId].orEmpty()
        if (folderId in current.removingFolders || (own.isNotEmpty() && !current.lost) || rules.isEmpty()) {
            return@synchronized false
        }
        val chosen = current.chosen[folderId].orEmpty()
        // A deselect left no rule where nothing above kept the path; one from the backup may keep it now.
        val merged = rules.filterKeys { !it.isAtOrUnderAny(chosen) } + chosen.associateWith { isKept(own, it) } + own
        runCatching { update(current.copy(rules = current.rules + (folderId to merged)), strict = true) }.isSuccess
    }

    fun beginFolderRemoval(folderId: String): Boolean = synchronized(lock) {
        if (folderId in current.removingFolders) return@synchronized true
        runCatching {
            update(current.copy(
                rules = current.rules - folderId,
                removing = current.removing - folderId,
                cancelled = current.cancelled - folderId,
                selects = current.selects - folderId,
                chosen = current.chosen - folderId,
                removingFolders = current.removingFolders + folderId,
                removedFolders = current.removedFolders + folderId,
            ), strict = true)
        }.isSuccess
    }

    fun endFolderRemoval(folderId: String) = synchronized(lock) {
        update(current.copy(removingFolders = current.removingFolders - folderId), strict = true)
    }

    fun folderRemovals(): Set<String> = synchronized(lock) { current.removingFolders }

    /** Folders the user chose to remove require explicit acceptance when offered again. */
    fun removedFolders(): Set<String> = synchronized(lock) { current.removedFolders }

    private fun load(): Selection = runCatching {
        if (!file.exists()) return Selection()
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        val version = (root["version"] as? JsonPrimitive)?.intOrNull
        // Only the current format: nothing older was ever released.
        require(version == 3)
        val rules = root["folders"]?.jsonObject.orEmpty().mapValues { (_, rules) ->
            rules.jsonObject.mapNotNull { (path, keep) -> (keep as? JsonPrimitive)?.booleanOrNull?.let { path to it } }.toMap()
        }
        // Generations order requests within a process; whatever a start finds journalled is one generation.
        val removing = root["removing"]?.jsonObject.orEmpty().mapValues { (_, paths) ->
            (paths as JsonArray).associate { (it as JsonPrimitive).content to 0L }
        }
        val removingFolders = (root["removingFolders"] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content }.toSet()
        val removedFolders = (root["removedFolders"] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content }.toSet()
        val cancelled = root["cancelled"]?.jsonObject.orEmpty().mapValues { (_, list) ->
            (list as JsonArray).map { item ->
                val row = item.jsonObject
                Cancellation(
                    name = requireNotNull((row["name"] as? JsonPrimitive)?.contentOrNull),
                    blocksHash = (row["blocksHash"] as? JsonPrimitive)?.contentOrNull,
                    size = (row["size"] as? JsonPrimitive)?.longOrNull ?: 0L,
                    sources = (row["sources"] as? JsonArray)?.map { (it as JsonPrimitive).content }?.toSet(),
                )
            }.associateBy { it.name }
        }
        val selects = root["selects"]?.jsonObject.orEmpty().mapValues { (_, names) ->
            names.jsonObject.mapValues { (_, older) -> (older as JsonArray).map { (it as JsonPrimitive).content }.toSet() }
        }
        val lost = (root["lost"] as? JsonPrimitive)?.booleanOrNull == true
        val chosen = root["chosen"]?.jsonObject.orEmpty().mapValues { (_, paths) ->
            (paths as JsonArray).map { (it as JsonPrimitive).content }.toSet()
        }
        Selection(
            rules - removingFolders, removing.filterValues { it.isNotEmpty() } - removingFolders, removingFolders, removedFolders,
            cancelled.filterValues { it.isNotEmpty() } - removingFolders, selects.filterValues { it.isNotEmpty() } - removingFolders,
            lost, chosen - removingFolders,
        ).also { whole = !lost }
    }.getOrElse {
        unread = true
        Selection(lost = true)
    }

    private var needsSave = false

    /** The generation of the last journalled request; 0 is what the file held at start. */
    private var lastGeneration = 0L

    /** UI choices survive in memory if a write fails. A journaled move has to persist its rule. */
    private fun update(next: Selection, strict: Boolean = false) {
        val json = buildJsonObject {
            put("version", 3)
            if (next.lost) put("lost", true)
            if (next.chosen.isNotEmpty()) put("chosen", JsonObject(next.chosen.mapValues { (_, paths) -> JsonArray(paths.sorted().map(::JsonPrimitive)) }))
            if (next.removingFolders.isNotEmpty()) put("removingFolders", JsonArray(next.removingFolders.sorted().map(::JsonPrimitive)))
            if (next.removedFolders.isNotEmpty()) put("removedFolders", JsonArray(next.removedFolders.sorted().map(::JsonPrimitive)))
            put("folders", JsonObject(next.rules.mapValues { (_, rules) -> JsonObject(rules.mapValues { JsonPrimitive(it.value) }) }))
            put("removing", JsonObject(next.removing.mapValues { (_, roots) -> JsonArray(roots.keys.sorted().map(::JsonPrimitive)) }))
            if (next.selects.isNotEmpty()) put("selects", JsonObject(next.selects.mapValues { (_, names) ->
                JsonObject(names.mapValues { (_, older) -> JsonArray(older.sorted().map(::JsonPrimitive)) })
            }))
            if (next.cancelled.isNotEmpty()) put("cancelled", JsonObject(next.cancelled.mapValues { (_, folder) ->
                JsonArray(folder.values.sortedBy { it.name }.map { c ->
                    buildJsonObject {
                        put("name", c.name)
                        c.blocksHash?.let { put("blocksHash", it); put("size", c.size) }
                        c.sources?.let { put("sources", JsonArray(it.sorted().map(::JsonPrimitive))) }
                    }
                })
            }))
        }
        val result = runCatching {
            // Copied, so the unreadable file stays in place until the new one is written whole.
            if (unread && file.exists()) Files.copy(file.toPath(), File(file.path + ".unreadable").toPath(), REPLACE_EXISTING)
            write(file, json)
            unread = false
        }
        if (strict) result.getOrThrow()
        needsSave = result.isFailure
        current = next
    }

    companion object {
        /**
         * Whether the copy at [from] may move to [to]: [to] is kept by its own rule, or the move
         * carries the source's selection ([carry]) and no cancellation covers it. The plan and
         * the journal replay both decide by this.
         */
        fun mayMove(rules: Map<String, Boolean>, cancellations: Collection<Cancellation>, from: String, to: FileIdentity, carry: Boolean): Boolean =
            isKept(rules, to.name) || (carry && cancellations.none { it.covers(from, to) })

        /** Whether [path] is kept under [rules]: the nearest rule at or above it decides. */
        fun isKept(rules: Map<String, Boolean>, path: String): Boolean {
            var p = path
            while (true) {
                rules[p]?.let { return it }
                if (p.isEmpty()) return false
                p = p.parentPath()
            }
        }

        /**
         * [isKept] for the many paths of one folder: a list has the files of a directory next to
         * each other, so only the first of them looks at the rules above. For one thread.
         */
        fun keeper(rules: Map<String, Boolean>): (String) -> Boolean {
            if (rules.isEmpty()) return { false }
            var directory = ""
            var kept = isKept(rules, directory)
            return { path ->
                val length = path.lastIndexOf('/').coerceAtLeast(0)
                if (length != directory.length || !path.startsWith(directory)) {
                    directory = path.substring(0, length)
                    kept = isKept(rules, directory)
                }
                rules[path] ?: kept
            }
        }
    }
}

/** The parent directory of a folder-relative path; "" for top-level entries and for "" itself. */
internal fun String.parentPath(): String = substringBeforeLast('/', missingDelimiterValue = "")

/** Whether this path is [dir] itself or inside it. "" is the folder root, which contains everything. */
internal fun String.isAtOrUnder(dir: String): Boolean = dir.isEmpty() || this == dir || startsWith("$dir/")

/** [isAtOrUnder] for any of [dirs], one lookup per ancestor. */
internal fun String.isAtOrUnderAny(dirs: Set<String>): Boolean {
    var path = this
    while (true) {
        if (path in dirs) return true
        if (path.isEmpty()) return false
        path = path.parentPath()
    }
}
