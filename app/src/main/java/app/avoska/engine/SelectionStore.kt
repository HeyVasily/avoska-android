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
 * A deselected file's content is declined until it is selected again or the session's cleanup
 * runs: a copy of that content then no longer moves by its old name's rule (see [followMove]).
 */
class SelectionStore(private val file: File) {
    data class FolderSelection(
        val rules: Map<String, Boolean>,
        val manualRoots: Set<String>,
        val declined: Set<String> = emptySet(),
    )

    private data class Selection(
        val rules: Map<String, Map<String, Boolean>> = emptyMap(),
        val manual: Map<String, Set<String>> = emptyMap(),
        val removing: Map<String, Set<String>> = emptyMap(),
        /** Per folder: deselected file names and their contents ([FileIdentity.contentKey]). */
        val declined: Map<String, Map<String, String>> = emptyMap(),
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
        FolderSelection(current.rules[folderId].orEmpty(), current.manual[folderId].orEmpty(),
            current.declined[folderId].orEmpty().values.toSet())
    }

    fun set(folderId: String, path: String, keep: Boolean) = synchronized(lock) {
        val next = withRule(current, folderId, path, keep)
        if (next != current) update(next)
    }

    /**
     * Deselects [path] and journals the removal of its local data, in one durable write. With
     * [content], the key of the file's indexed content, that content is declined too. Returns
     * false, with nothing changed, when the write fails.
     */
    fun beginRemoval(folderId: String, path: String, content: String? = null): Boolean = synchronized(lock) {
        val deselected = withRule(current, folderId, path, keep = false)
        val next = if (content == null) deselected else deselected.copy(
            declined = deselected.declined + (folderId to (deselected.declined[folderId].orEmpty() + (path to content))),
        )
        val roots = next.removing[folderId].orEmpty().filterNot { it.isAtOrUnder(path) }.toSet() + path
        runCatching { update(next.copy(removing = next.removing + (folderId to roots)), strict = true) }.isSuccess
    }

    /** Clears a finished removal. If the write fails, the next start repeats the removal. */
    fun endRemoval(folderId: String, path: String) = synchronized(lock) {
        val roots = current.removing[folderId].orEmpty()
        if (path in roots) {
            val rest = roots - path
            update(current.copy(removing = if (rest.isEmpty()) current.removing - folderId else current.removing + (folderId to rest)))
        }
    }

    /** Journalled removals that have not finished, per folder. */
    fun removals(): Map<String, Set<String>> = synchronized(lock) { current.removing }

    /** Whether the last change reached disk. */
    val saved: Boolean get() = synchronized(lock) { !needsSave }

    private fun withRule(base: Selection, folderId: String, path: String, keep: Boolean): Selection {
        val folder = base.rules[folderId].orEmpty()
        val outside = folder.filterKeys { !it.isAtOrUnder(path) }
        val next = if (path.isNotEmpty() && isKept(outside, path.parentPath()) == keep) outside else outside + (path to keep)
        if (next == folder) return base
        val roots = base.manual[folderId].orEmpty().filterNot { it.isAtOrUnder(path) }.toSet()
        val manual = if (keep) roots + path else roots
        val declined = if (keep) base.declined[folderId].orEmpty().filterKeys { !it.isAtOrUnder(path) } else base.declined[folderId].orEmpty()
        return base.copy(
            rules = if (next.isEmpty()) base.rules - folderId else base.rules + (folderId to next),
            manual = if (manual.isEmpty()) base.manual - folderId else base.manual + (folderId to manual),
            declined = if (declined.isEmpty()) base.declined - folderId else base.declined + (folderId to declined),
        )
    }

    fun markSynced(folderId: String, roots: Set<String>) = synchronized(lock) {
        val existing = current.manual[folderId].orEmpty()
        if (roots.any { it in existing }) update(current.copy(manual = replaceRoots(folderId, existing - roots)))
    }

    /**
     * Persist the new keep rule before the move journal can be removed. A name the user
     * deselected stays deselected: a deselect wins over a move planned before it.
     */
    fun followMove(folderId: String, newPath: String, fromPath: String? = null) = synchronized(lock) {
        val folder = current.rules[folderId].orEmpty()
        if (fromPath != null && !isKept(folder, fromPath)) return@synchronized
        if (current.declined[folderId].orEmpty().containsKey(newPath) && !isKept(folder, newPath)) return@synchronized
        if (!isKept(folder, newPath)) {
            update(current.copy(rules = current.rules + (folderId to (folder + (newPath to true)))), strict = true)
        } else if (needsSave) {
            // A prior UI write may have updated only memory.
            update(current, strict = true)
        }
    }

    /** After the session's cleanup no copy of a deleted file is left to move: declines end. */
    fun clearDeclined(folderId: String) = synchronized(lock) {
        if (folderId in current.declined) update(current.copy(declined = current.declined - folderId))
    }

    fun removeFolder(folderId: String) = synchronized(lock) {
        if (folderId in current.rules || folderId in current.manual || folderId in current.declined) {
            update(current.copy(rules = current.rules - folderId, manual = current.manual - folderId, declined = current.declined - folderId))
        }
    }

    private fun replaceRoots(folderId: String, roots: Set<String>): Map<String, Set<String>> =
        if (roots.isEmpty()) current.manual - folderId else current.manual + (folderId to roots)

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
        val removing = root["removing"]?.jsonObject.orEmpty().mapValues { (_, paths) ->
            (paths as JsonArray).map { (it as JsonPrimitive).content }.toSet()
        }
        val declined = root["declined"]?.jsonObject.orEmpty().mapValues { (_, names) ->
            names.jsonObject.mapValues { (_, content) -> (content as JsonPrimitive).content }
        }
        Selection(rules, manual.filterValues { it.isNotEmpty() }, removing.filterValues { it.isNotEmpty() }, declined.filterValues { it.isNotEmpty() })
            .also { intact = true }
    }.getOrDefault(Selection())

    private var needsSave = false

    /** UI choices survive in memory if a write fails. A journaled move has to persist its rule. */
    private fun update(next: Selection, strict: Boolean = false) {
        val json = buildJsonObject {
            put("version", 3)
            put("folders", JsonObject(next.rules.mapValues { (_, rules) -> JsonObject(rules.mapValues { JsonPrimitive(it.value) }) }))
            put("manual", JsonObject(next.manual.mapValues { (_, roots) -> JsonArray(roots.sorted().map(::JsonPrimitive)) }))
            put("removing", JsonObject(next.removing.mapValues { (_, roots) -> JsonArray(roots.sorted().map(::JsonPrimitive)) }))
            put("declined", JsonObject(next.declined.mapValues { (_, names) -> JsonObject(names.toSortedMap().mapValues { JsonPrimitive(it.value) }) }))
        }
        val result = runCatching { writeAtomicJson(file, json) }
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
