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
 */
class SelectionStore(private val file: File) {
    data class FolderSelection(val rules: Map<String, Boolean>, val manualRoots: Set<String>)

    private data class Selection(
        val rules: Map<String, Map<String, Boolean>> = emptyMap(),
        val manual: Map<String, Set<String>> = emptyMap(),
    )

    private val lock = Any()
    private var current = load()
    private val mutableRules = MutableStateFlow(current.rules)
    private val mutableManual = MutableStateFlow(current.manual)

    val rules: StateFlow<Map<String, Map<String, Boolean>>> = mutableRules.asStateFlow()
    val manualRoots: StateFlow<Map<String, Set<String>>> = mutableManual.asStateFlow()

    fun snapshot(folderId: String): FolderSelection = synchronized(lock) {
        FolderSelection(current.rules[folderId].orEmpty(), current.manual[folderId].orEmpty())
    }

    fun set(folderId: String, path: String, keep: Boolean) = synchronized(lock) {
        val folder = current.rules[folderId].orEmpty()
        val outside = folder.filterKeys { !it.isAtOrUnder(path) }
        val next = if (path.isNotEmpty() && isKept(outside, path.parentPath()) == keep) outside else outside + (path to keep)
        if (next != folder) {
            val roots = current.manual[folderId].orEmpty().filterNot { it.isAtOrUnder(path) }.toSet()
            update(Selection(
                rules = if (next.isEmpty()) current.rules - folderId else current.rules + (folderId to next),
                manual = replaceRoots(folderId, if (keep) roots + path else roots),
            ))
        }
    }

    fun markSynced(folderId: String, roots: Set<String>) = synchronized(lock) {
        val existing = current.manual[folderId].orEmpty()
        if (roots.any { it in existing }) update(current.copy(manual = replaceRoots(folderId, existing - roots)))
    }

    /** Persist the new keep rule before the move journal can be removed. */
    fun followMove(folderId: String, newPath: String, fromPath: String? = null) = synchronized(lock) {
        val folder = current.rules[folderId].orEmpty()
        if (fromPath != null && !isKept(folder, fromPath)) return@synchronized
        if (!isKept(folder, newPath)) {
            update(current.copy(rules = current.rules + (folderId to (folder + (newPath to true)))), strict = true)
        } else if (needsSave) {
            // A prior UI write may have updated only memory.
            update(current, strict = true)
        }
    }

    fun removeFolder(folderId: String) = synchronized(lock) {
        if (folderId in current.rules || folderId in current.manual) {
            update(Selection(current.rules - folderId, current.manual - folderId))
        }
    }

    private fun replaceRoots(folderId: String, roots: Set<String>): Map<String, Set<String>> =
        if (roots.isEmpty()) current.manual - folderId else current.manual + (folderId to roots)

    private fun load(): Selection = runCatching {
        if (!file.exists()) return Selection()
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        val version = (root["version"] as? JsonPrimitive)?.intOrNull
        require(version == 1 || version == 2)
        val rules = root["folders"]?.jsonObject.orEmpty().mapValues { (_, rules) ->
            rules.jsonObject.mapNotNull { (path, keep) -> (keep as? JsonPrimitive)?.booleanOrNull?.let { path to it } }.toMap()
        }
        val manual = if (version == 1) {
            rules.mapValues { (_, folder) -> folder.filterValues { it }.keys }
        } else {
            root["manual"]?.jsonObject.orEmpty().mapValues { (_, paths) ->
                (paths as JsonArray).map { (it as JsonPrimitive).content }.toSet()
            }
        }
        Selection(rules, manual.filterValues { it.isNotEmpty() })
    }.getOrDefault(Selection())

    private var needsSave = false

    /** UI choices survive in memory if a write fails. A journaled move has to persist its rule. */
    private fun update(next: Selection, strict: Boolean = false) {
        val json = buildJsonObject {
            put("version", 2)
            put("folders", JsonObject(next.rules.mapValues { (_, rules) -> JsonObject(rules.mapValues { JsonPrimitive(it.value) }) }))
            put("manual", JsonObject(next.manual.mapValues { (_, roots) -> JsonArray(roots.sorted().map(::JsonPrimitive)) }))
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
