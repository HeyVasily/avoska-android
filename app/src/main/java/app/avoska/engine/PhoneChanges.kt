package app.avoska.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID

/** A change the user made on the phone, sent to the computers by the bridge's switch. */
data class PhoneChange(
    val id: String,
    val folderId: String,
    val kind: Kind,
    /** The source: deleted or renamed. Null for a new file. */
    val from: String? = null,
    /** The destination: a new file or the new name. Null for a delete. */
    val to: String? = null,
    val size: Long = 0,
    val state: State = State.QUEUED,
    /** Attempts in a row that ended without a result; reset by none, cleared with the entry. */
    val failures: Int = 0,
    /** The destination's index entry once a computer confirmed the change. */
    val result: FileIdentity? = null,
    /**
     * Set before the first attempt: from then on computers may have the change, also when the
     * attempt ended without a result, so a cancel first checks the index.
     */
    val attempted: Boolean = false,
) {
    enum class Kind { NEW, DELETE, RENAME }

    /** [COPYING]: an added file is still being copied into the outbox; [CONFIRMED]: a computer has it, the library is being updated. */
    enum class State { COPYING, QUEUED, CONFIRMED }

    val paths: List<String> get() = listOfNotNull(from, to)
}

/** Why a change cannot be queued. */
enum class ChangeRefusal {
    /** Empty, a path, or a name a computer cannot create. */
    INVALID_NAME,
    /** A file of that name exists, ignoring case, or another change uses it. */
    NAME_TAKEN,
    /** The file or its name has an unconfirmed change. */
    PENDING_CHANGE,
    /** The folder has no trusted computer, or is not available. */
    UNAVAILABLE,
    /** The queue could not be read or written. */
    STORAGE,
    /** The phone has no room for the copy of an added file. */
    NO_SPACE,
}

/**
 * The durable queue of changes from the phone, `changes.json`, and the outbox that holds the
 * content of added files until a computer has them. Entries are deleted only by a finished
 * change or an explicit cancel; an outbox file without an entry is kept. A queue that cannot be
 * read is not [intact]: nothing is added, nothing runs, and the paths it guards are unknown.
 */
class PhoneChanges(
    private val file: File,
    val outbox: File,
    /** Writes the file atomically; tests pass one that fails. */
    private val write: (File, JsonObject) -> Unit = ::writeAtomicJson,
) {
    private val lock = Any()

    var intact: Boolean = false
        private set
    private val mutable = MutableStateFlow(load())

    val changes: StateFlow<List<PhoneChange>> = mutable.asStateFlow()

    private val intactFlow = MutableStateFlow(intact)

    /** [intact] as a flow: a reset can leave the queue as it was, empty, and change only this. */
    val readable: StateFlow<Boolean> = intactFlow.asStateFlow()

    fun outboxFile(id: String): File = File(outbox, id)

    /** Where an added file is copied before it moves to [outboxFile]; never an orphan. */
    fun partFile(id: String): File = File(outbox, "$id.tmp")

    /**
     * The paths the queue guards in each folder: the source and destination of every entry.
     * Null when the queue could not be read, so no guarded path is known.
     */
    fun guarded(): Map<String, Set<String>>? = synchronized(lock) {
        if (!intact) return null
        mutable.value.groupBy { it.folderId }.mapValues { (_, entries) -> entries.flatMapTo(mutableSetOf()) { it.paths } }
    }

    /** [guarded] for one folder. */
    fun guarded(folderId: String): Set<String>? = guarded()?.let { it[folderId].orEmpty() }

    /**
     * Queues [change] with a new ID, after the checks that need only the queue: valid names and
     * no entry on the same paths, ignoring case. Returns the entry, or the refusal.
     */
    fun add(change: PhoneChange): Result<PhoneChange> = synchronized(lock) {
        if (!intact) return Result.failure(RefusedChange(ChangeRefusal.STORAGE))
        for (path in listOfNotNull(change.to)) {
            nameProblem(path)?.let { return Result.failure(RefusedChange(it)) }
        }
        // A computer's name may have characters Windows refuses, but never these.
        if (change.paths.any { !ignoreSafe(it) }) return Result.failure(RefusedChange(ChangeRefusal.INVALID_NAME))
        val taken = mutable.value.filter { it.folderId == change.folderId }.flatMap { it.paths }.map(::foldCase)
        if (change.paths.any { foldCase(it) in taken }) return Result.failure(RefusedChange(ChangeRefusal.PENDING_CHANGE))
        val entry = change.copy(id = UUID.randomUUID().toString(), failures = 0, result = null, attempted = false)
        save(mutable.value + entry)?.let { return Result.failure(it) }
        Result.success(entry)
    }

    /** Replaces the entry [id] through [update]; false when it is gone or the write failed. */
    fun update(id: String, update: (PhoneChange) -> PhoneChange): Boolean = synchronized(lock) {
        val current = mutable.value
        val index = current.indexOfFirst { it.id == id }
        if (index < 0) return false
        val next = current.toMutableList().also { it[index] = update(it[index]) }
        save(next) == null
    }

    /** Deletes the entry [id]; its outbox file goes after the entry, so a crash leaves at most an orphan. */
    fun remove(id: String): Boolean = synchronized(lock) {
        val current = mutable.value
        if (current.none { it.id == id }) return true
        if (save(current.filterNot { it.id == id }) != null) return false
        outboxFile(id).delete()
        true
    }

    fun get(id: String): PhoneChange? = mutable.value.firstOrNull { it.id == id }

    /**
     * Sets an unreadable queue aside, as `changes.json.unreadable`, and starts an empty one. The
     * outbox files stay. False when the queue was readable or the file could not be moved.
     */
    fun reset(): Boolean = synchronized(lock) {
        if (intact) return false
        val aside = File(file.parentFile, file.name + ".unreadable")
        try {
            java.nio.file.Files.move(file.toPath(), aside.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            return false
        }
        intact = true
        mutable.value = emptyList()
        intactFlow.value = true
        true
    }

    /** Outbox files without an entry: kept, so a lost queue never loses an added file. */
    fun orphans(): List<File> = synchronized(lock) {
        if (!intact) return emptyList()
        val ids = mutable.value.mapTo(mutableSetOf()) { it.id }
        outbox.listFiles().orEmpty().filter { it.isFile && it.name !in ids && !it.name.endsWith(".tmp") }
    }

    private fun save(next: List<PhoneChange>): Exception? {
        if (!intact) return RefusedChange(ChangeRefusal.STORAGE)
        return try {
            write(file, toJson(next))
            mutable.value = next
            null
        } catch (e: IOException) {
            e
        }
    }

    private fun toJson(entries: List<PhoneChange>) = buildJsonObject {
        put("version", 1)
        put("changes", JsonArray(entries.map { c ->
            buildJsonObject {
                put("id", c.id)
                put("folder", c.folderId)
                put("kind", c.kind.name.lowercase(Locale.ROOT))
                c.from?.let { put("from", it) }
                c.to?.let { put("to", it) }
                put("size", c.size)
                put("state", c.state.name.lowercase(Locale.ROOT))
                if (c.failures > 0) put("failures", c.failures)
                if (c.attempted) put("attempted", true)
                c.result?.let { r ->
                    put("result", buildJsonObject {
                        put("name", r.name)
                        put("size", r.size)
                        put("modTime", r.modTime)
                        put("version", r.version)
                        put("blocksHash", r.blocksHash)
                    })
                }
            }
        }))
    }

    private fun load(): List<PhoneChange> = runCatching {
        if (!file.exists()) return@runCatching emptyList<PhoneChange>().also { intact = true }
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        require((root["version"] as? JsonPrimitive)?.intOrNull == 1)
        (root.getValue("changes") as JsonArray).map { item ->
            val row = item.jsonObject
            fun text(key: String) = (row[key] as? JsonPrimitive)?.contentOrNull
            val result = (row["result"] as? JsonObject)?.let { r ->
                fun field(key: String) = requireNotNull((r[key] as? JsonPrimitive)?.contentOrNull)
                FileIdentity(field("name"), requireNotNull((r["size"] as? JsonPrimitive)?.longOrNull), field("modTime"), field("version"), field("blocksHash"))
            }
            PhoneChange(
                id = requireNotNull(text("id")),
                folderId = requireNotNull(text("folder")),
                kind = PhoneChange.Kind.valueOf(requireNotNull(text("kind")).uppercase(Locale.ROOT)),
                from = text("from"),
                to = text("to"),
                size = (row["size"] as? JsonPrimitive)?.longOrNull ?: 0L,
                state = PhoneChange.State.valueOf(requireNotNull(text("state")).uppercase(Locale.ROOT)),
                failures = (row["failures"] as? JsonPrimitive)?.intOrNull ?: 0,
                result = result,
                attempted = (row["attempted"] as? JsonPrimitive)?.booleanOrNull == true,
            ).also { require(validShape(it)) }
        }.also { intact = true }
    }.getOrDefault(emptyList())

    class RefusedChange(val refusal: ChangeRefusal) : Exception(refusal.name)

    companion object {
        private val reserved = setOf("CON", "PRN", "AUX", "NUL") +
            (1..9).flatMap { listOf("COM$it", "LPT$it") }

        private fun validShape(c: PhoneChange) = when (c.kind) {
            PhoneChange.Kind.NEW -> c.from == null && c.to != null
            PhoneChange.Kind.DELETE -> c.from != null && c.to == null
            PhoneChange.Kind.RENAME -> c.from != null && c.to != null && c.from != c.to
        }

        /**
         * Whether an ignore line can name [path] exactly: Syncthing splits `.stignore` at line
         * ends and trims the spaces around each line. Checked for every path, old names too.
         */
        fun ignoreSafe(path: String): Boolean =
            path.trim() == path && path.none { it.code < 0x20 || it.code == 0x7f }

        /** Why [path] cannot be the destination of a change, by its name alone, or null. */
        fun destinationProblem(path: String): ChangeRefusal? =
            nameProblem(path) ?: ChangeRefusal.INVALID_NAME.takeUnless { ignoreSafe(path) }

        /** Case-insensitive comparison, as on a computer with a case-insensitive filesystem. */
        fun foldCase(path: String): String = path.lowercase(Locale.ROOT)

        /**
         * Why a computer could not create the folder-relative [path], or null. Each component
         * must be a name a Windows computer accepts: no control characters, none of
         * `< > : " \ | ? *`, no trailing dot or space, not a reserved device name, and not one
         * of Syncthing's own names.
         */
        fun nameProblem(path: String): ChangeRefusal? {
            if (path.isEmpty() || path.startsWith("/") || path.endsWith("/")) return ChangeRefusal.INVALID_NAME
            val parts = path.split('/')
            if (parts.first().startsWith(".st") || parts.last().startsWith(".syncthing.")) return ChangeRefusal.INVALID_NAME
            for (part in parts) {
                if (part.isEmpty() || part == "." || part == "..") return ChangeRefusal.INVALID_NAME
                if (part.any { it.code < 0x20 || it.code == 0x7f || it in "<>:\"\\|?*" }) return ChangeRefusal.INVALID_NAME
                if (part.endsWith('.') || part.endsWith(' ')) return ChangeRefusal.INVALID_NAME
                if (part.substringBefore('.').trimEnd().uppercase(Locale.ROOT) in reserved) return ChangeRefusal.INVALID_NAME
            }
            return null
        }

        /**
         * The name a computer gives its conflict copy, for an added file whose name a newer
         * file on a computer took: `name.sync-conflict-<yyyyMMdd>-<HHmmss>-<short ID>.ext`.
         */
        fun conflictName(path: String, millis: Long, shortDeviceId: String): String {
            val dir = path.substringBeforeLast('/', "")
            val base = path.substringAfterLast('/')
            val dot = base.lastIndexOf('.').takeIf { it > 0 } ?: base.length
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(java.util.Date(millis))
            val name = base.substring(0, dot) + ".sync-conflict-$stamp-$shortDeviceId" + base.substring(dot)
            return if (dir.isEmpty()) name else "$dir/$name"
        }
    }
}
