package app.avoska.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * What the user chose to keep on the device, per folder. A path gets the choice of its
 * nearest rule, itself or an ancestor. Newly selected roots wait for a user-started transfer.
 * Deselected roots whose local data is still being removed are journalled in the same file.
 */
class SelectionStore(
    private val file: File,
    /** Writes the file atomically; tests pass one that fails. */
    private val write: (File, JsonObject) -> Unit = ::writeAtomicJson,
) {
    data class FolderSelection(val rules: Map<String, Boolean>, val manualRoots: Set<String>)

    private data class Selection(
        val rules: Map<String, Map<String, Boolean>> = emptyMap(),
        val manual: Map<String, Set<String>> = emptyMap(),
        /** Journalled roots per folder, each with the generation of the request that journalled it. */
        val removing: Map<String, Map<String, Long>> = emptyMap(),
        val removingFolders: Set<String> = emptySet(),
        val removedFolders: Set<String> = emptySet(),
    )

    private val lock = Any()

    /**
     * Whether the selection was read from an intact file. Without one, "not kept" says nothing
     * about the user's choice, so nothing may be deleted for that reason alone.
     */
    var intact: Boolean = false
        private set
    private var current = load()
    private val mutableRules = MutableStateFlow(current.rules)
    private val mutableManual = MutableStateFlow(current.manual)

    val rules: StateFlow<Map<String, Map<String, Boolean>>> = mutableRules.asStateFlow()
    val manualRoots: StateFlow<Map<String, Set<String>>> = mutableManual.asStateFlow()

    fun snapshot(folderId: String): FolderSelection = synchronized(lock) {
        FolderSelection(current.rules[folderId].orEmpty(), current.manual[folderId].orEmpty())
    }

    fun set(folderId: String, path: String, keep: Boolean) = synchronized(lock) {
        if (folderId in current.removingFolders) return@synchronized
        val next = withRule(current, folderId, path, keep)
        if (next != current) update(next)
    }

    /**
     * Deselects [path] and journals the removal of its local data, in one durable write. Returns
     * false, with nothing changed, when the write fails.
     */
    fun beginRemoval(folderId: String, path: String): Boolean = beginRemovals(folderId, listOf(path))

    /**
     * [beginRemoval] for every path in [paths] together, in one durable write. Built in one pass,
     * so a large album holds the lock only briefly.
     */
    fun beginRemovals(folderId: String, paths: Collection<String>): Boolean = synchronized(lock) {
        if (folderId in current.removingFolders) return@synchronized false
        if (paths.isEmpty()) return@synchronized true
        val requested = paths.toSet()
        // A path inside another requested path is covered by it.
        val roots = requested.filter { it.isEmpty() || !it.parentPath().isAtOrUnderAny(requested) }
        val folder = current.rules[folderId].orEmpty()
        val outside = folder.filterKeys { !it.isAtOrUnderAny(requested) }
        // An exact rule only where the inherited choice keeps the path; the root always gets one.
        val rules = outside + roots.filter { it.isEmpty() || isKept(outside, it.parentPath()) }.associateWith { false }
        val manual = current.manual[folderId].orEmpty().filterNot { it.isAtOrUnderAny(requested) }.toSet()
        // A new generation, so a cleanup that began earlier cannot end this request.
        val generation = ++lastGeneration
        val removing = current.removing[folderId].orEmpty().filterKeys { !it.isAtOrUnderAny(requested) } +
            roots.associateWith { generation }
        val next = current.copy(
            rules = if (rules.isEmpty()) current.rules - folderId else current.rules + (folderId to rules),
            manual = replaceRoots(current, folderId, manual),
            removing = current.removing + (folderId to removing),
        )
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

    private fun withRule(base: Selection, folderId: String, path: String, keep: Boolean): Selection {
        val folder = base.rules[folderId].orEmpty()
        val outside = folder.filterKeys { !it.isAtOrUnder(path) }
        val next = if (path.isNotEmpty() && isKept(outside, path.parentPath()) == keep) outside else outside + (path to keep)
        if (next == folder) return base
        val roots = base.manual[folderId].orEmpty().filterNot { it.isAtOrUnder(path) }.toSet()
        return base.copy(
            rules = if (next.isEmpty()) base.rules - folderId else base.rules + (folderId to next),
            manual = replaceRoots(base, folderId, if (keep) roots + path else roots),
        )
    }

    fun markSynced(folderId: String, roots: Set<String>) = synchronized(lock) {
        val existing = current.manual[folderId].orEmpty()
        if (roots.any { it in existing }) update(current.copy(manual = replaceRoots(current, folderId, existing - roots)))
    }

    /** Persist the new keep rule before the move journal can be removed. */
    fun followMove(folderId: String, newPath: String, fromPath: String? = null) = synchronized(lock) {
        val folder = current.rules[folderId].orEmpty()
        if (folderId in current.removingFolders) return@synchronized
        if (fromPath != null && !isKept(folder, fromPath)) return@synchronized
        if (!isKept(folder, newPath)) {
            update(current.copy(rules = current.rules + (folderId to (folder + (newPath to true)))), strict = true)
        } else if (needsSave) {
            // A prior UI write may have updated only memory.
            update(current, strict = true)
        }
    }

    fun beginFolderRemoval(folderId: String): Boolean = synchronized(lock) {
        if (folderId in current.removingFolders) return@synchronized true
        runCatching {
            update(current.copy(
                rules = current.rules - folderId,
                manual = current.manual - folderId,
                removing = current.removing - folderId,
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

    private fun replaceRoots(base: Selection, folderId: String, roots: Set<String>): Map<String, Set<String>> =
        if (roots.isEmpty()) base.manual - folderId else base.manual + (folderId to roots)

    private fun load(): Selection = runCatching {
        if (!file.exists()) return Selection()
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        val version = (root["version"] as? JsonPrimitive)?.intOrNull
        // Only the current format: nothing older was ever released.
        require(version == 3)
        val rules = root["folders"]?.jsonObject.orEmpty().mapValues { (_, rules) ->
            rules.jsonObject.mapNotNull { (path, keep) -> (keep as? JsonPrimitive)?.booleanOrNull?.let { path to it } }.toMap()
        }
        val manual = root["manual"]?.jsonObject.orEmpty().mapValues { (_, paths) ->
            (paths as JsonArray).map { (it as JsonPrimitive).content }.toSet()
        }
        // Generations order requests within a process; whatever a start finds journalled is one generation.
        val removing = root["removing"]?.jsonObject.orEmpty().mapValues { (_, paths) ->
            (paths as JsonArray).associate { (it as JsonPrimitive).content to 0L }
        }
        val removingFolders = (root["removingFolders"] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content }.toSet()
        val removedFolders = (root["removedFolders"] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content }.toSet()
        Selection(rules - removingFolders, manual.filterValues { it.isNotEmpty() } - removingFolders,
            removing.filterValues { it.isNotEmpty() } - removingFolders, removingFolders, removedFolders)
            .also { intact = true }
    }.getOrDefault(Selection())

    private var needsSave = false

    /** The generation of the last journalled request; 0 is what the file held at start. */
    private var lastGeneration = 0L

    /** UI choices survive in memory if a write fails. A journaled move has to persist its rule. */
    private fun update(next: Selection, strict: Boolean = false) {
        val json = buildJsonObject {
            put("version", 3)
            if (next.removingFolders.isNotEmpty()) put("removingFolders", JsonArray(next.removingFolders.sorted().map(::JsonPrimitive)))
            if (next.removedFolders.isNotEmpty()) put("removedFolders", JsonArray(next.removedFolders.sorted().map(::JsonPrimitive)))
            put("folders", JsonObject(next.rules.mapValues { (_, rules) -> JsonObject(rules.mapValues { JsonPrimitive(it.value) }) }))
            put("manual", JsonObject(next.manual.mapValues { (_, roots) -> JsonArray(roots.sorted().map(::JsonPrimitive)) }))
            put("removing", JsonObject(next.removing.mapValues { (_, roots) -> JsonArray(roots.keys.sorted().map(::JsonPrimitive)) }))
        }
        val result = runCatching { write(file, json) }
        if (strict) result.getOrThrow()
        needsSave = result.isFailure
        current = next
        mutableManual.value = next.manual
        mutableRules.value = next.rules
    }

    companion object {
        /** Whether [path] is kept under [rules]: the nearest rule at or above it decides. */
        fun isKept(rules: Map<String, Boolean>, path: String): Boolean {
            var p = path
            while (true) {
                rules[p]?.let { return it }
                if (p.isEmpty()) return false
                p = p.parentPath()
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
