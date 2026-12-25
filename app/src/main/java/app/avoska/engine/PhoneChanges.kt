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
import java.text.Normalizer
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
    /** Why the last of the [failures] ended so; null without one, or when release 0.8.0 recorded them. */
    val problem: ChangeProblem? = null,
    /** The destination's index entry once a computer confirmed the change. */
    val result: FileIdentity? = null,
    /**
     * Set before the first attempt: from then on computers may have the change, also when the
     * attempt ended without a result, so a cancel first checks the index.
     */
    val attempted: Boolean = false,
    /**
     * The phone's device IDs in the attempts, recorded with [attempted]: a restored backup can
     * replace the ID between two attempts, and the next one still finds its own result.
     */
    val phoneIds: List<String> = emptyList(),
    /**
     * A delete or rename of the directory [from] with its content when queued: [files] and
     * [dirs] (its subdirectories), both relative to [from].
     */
    val directory: Boolean = false,
    val files: List<String> = emptyList(),
    val dirs: List<String> = emptyList(),
    /** Of a confirmed directory rename: each new file's index entry, by its new path. */
    val results: List<FileIdentity> = emptyList(),
) {
    enum class Kind { NEW, DELETE, RENAME }

    /** [COPYING]: an added file is still being copied into the outbox; [CONFIRMED]: a computer has it, the library is being updated. */
    enum class State { COPYING, QUEUED, CONFIRMED }

    /** Every path the change guards: its files, and for a directory the directories at both ends. */
    val paths: List<String>
        get() = if (!directory) listOfNotNull(from, to)
        else roots.flatMap { root -> listOf(root) + (dirs + files).map { "$root/$it" } }

    /** A directory change's directories, old and new; nothing at or under them can take another change. */
    val roots: List<String> get() = if (directory) listOfNotNull(from, to) else emptyList()

    /** Each file's old path and its new one, or null for a delete. */
    val moves: List<Pair<String, String?>>
        get() = if (!directory) listOfNotNull(from?.let { it to to })
        else files.map { "$from/$it" to to?.let { t -> "$t/$it" } }
}

/** Why a computer does not have a change from the phone. */
data class ChangeProblem(
    val reason: Reason,
    /** For [Reason.NO_SPACE]: what the change's copy needs and what was free, or 0 when not known. */
    val neededBytes: Long = 0,
    val freeBytes: Long = 0,
) {
    enum class Reason { NO_SPACE, NOT_CONFIRMED, STORAGE, OTHER }

    companion object {
        /** From the bridge's reason; one it does not name is [Reason.OTHER]. */
        fun of(progress: ChangeProgress) = ChangeProblem(
            when (progress.reason) {
                "no-space" -> Reason.NO_SPACE
                "no-confirmation" -> Reason.NOT_CONFIRMED
                "storage-error" -> Reason.STORAGE
                else -> Reason.OTHER
            },
            progress.spaceNeeded,
            progress.spaceFree,
        )
    }
}

/** A folder's content for a change from the phone: [files] and subdirectories [dirs], relative to it. */
internal data class FolderContent(val files: List<String>, val dirs: List<String>, val size: Long) {
    companion object {
        /**
         * The content of [dir] in [tree] when it has a file and every file under it is selected
         * by [rules] and on the phone in its current version ([local], [held]); null otherwise,
         * so nothing that exists only on a computer goes with the folder.
         */
        fun of(
            tree: List<RemoteEntry>,
            local: Map<String, LocalCopy>,
            held: Map<String, FileIdentity>,
            rules: Map<String, Boolean>,
            dir: String,
        ): FolderContent? {
            val inside = tree.filter { it.path.startsWith("$dir/") }
            val files = inside.filter { !it.isDirectory }
            if (files.isEmpty()) return null
            if (files.any { local[it.path] != LocalCopy.CURRENT || it.path !in held || !SelectionStore.isKept(rules, it.path) }) return null
            val relative = { e: RemoteEntry -> e.path.removePrefix("$dir/") }
            return FolderContent(files.map(relative), inside.filter { it.isDirectory }.map(relative), files.sumOf { held.getValue(it.path).size })
        }
    }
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
        if (overlaps(mutable.value.filter { it.folderId == change.folderId }, change)) {
            return Result.failure(RefusedChange(ChangeRefusal.PENDING_CHANGE))
        }
        val entry = change.copy(id = UUID.randomUUID().toString(), failures = 0, problem = null, result = null, attempted = false, phoneIds = emptyList())
        save(mutable.value + entry)?.let { return Result.failure(it) }
        Result.success(entry)
    }

    /**
     * Whether [path] of [folderId] is at or under a directory of a queued directory change; null
     * when the queue could not be read.
     */
    fun underRoot(folderId: String, path: String): Boolean? = synchronized(lock) {
        if (!intact) return null
        val folded = foldCase(path)
        mutable.value.any { it.folderId == folderId && it.roots.any { root -> folded.isAtOrUnder(foldCase(root)) } }
    }

    /**
     * Replaces the entry [id] with [next] in one write, each with a new ID: a directory change
     * that left some of its files to be sent again. False when it is gone or the write failed.
     */
    fun replace(id: String, next: List<PhoneChange>): Boolean = synchronized(lock) {
        val current = mutable.value
        val index = current.indexOfFirst { it.id == id }
        if (index < 0) return false
        val added = next.map { it.copy(id = UUID.randomUUID().toString()) }
        save(current.toMutableList().also { it.removeAt(index); it.addAll(index, added) }) == null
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
        // One entry that [load] refuses would make the whole queue unreadable.
        if (!next.all(::validShape)) return RefusedChange(ChangeRefusal.INVALID_NAME)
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
                c.problem?.let {
                    put("problem", buildJsonObject {
                        put("reason", it.reason.name.lowercase(Locale.ROOT))
                        if (it.neededBytes > 0) {
                            put("needed", it.neededBytes)
                            put("free", it.freeBytes)
                        }
                    })
                }
                if (c.attempted) put("attempted", true)
                if (c.phoneIds.isNotEmpty()) put("phones", JsonArray(c.phoneIds.map(::JsonPrimitive)))
                if (c.directory) {
                    put("directory", true)
                    put("files", JsonArray(c.files.map(::JsonPrimitive)))
                    put("dirs", JsonArray(c.dirs.map(::JsonPrimitive)))
                }
                c.result?.let { put("result", identityJson(it)) }
                if (c.results.isNotEmpty()) put("results", JsonArray(c.results.map(::identityJson)))
            }
        }))
    }

    private fun identityJson(r: FileIdentity) = buildJsonObject {
        put("name", r.name)
        put("size", r.size)
        put("modTime", r.modTime)
        put("version", r.version)
        put("blocksHash", r.blocksHash)
    }

    private fun load(): List<PhoneChange> = runCatching {
        if (!file.exists()) return@runCatching emptyList<PhoneChange>().also { intact = true }
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        require((root["version"] as? JsonPrimitive)?.intOrNull == 1)
        (root.getValue("changes") as JsonArray).map { item ->
            val row = item.jsonObject
            fun text(key: String) = (row[key] as? JsonPrimitive)?.contentOrNull
            fun identity(r: JsonObject): FileIdentity {
                fun field(key: String) = requireNotNull((r[key] as? JsonPrimitive)?.contentOrNull)
                return FileIdentity(field("name"), requireNotNull((r["size"] as? JsonPrimitive)?.longOrNull), field("modTime"), field("version"), field("blocksHash"))
            }
            // Only shown, so a reason this version does not know leaves the queue readable.
            fun problem(p: JsonObject) = ChangeProblem(
                ChangeProblem.Reason.entries.firstOrNull { it.name.equals((p["reason"] as? JsonPrimitive)?.contentOrNull, ignoreCase = true) }
                    ?: ChangeProblem.Reason.OTHER,
                (p["needed"] as? JsonPrimitive)?.longOrNull ?: 0,
                (p["free"] as? JsonPrimitive)?.longOrNull ?: 0,
            )
            fun texts(key: String) = (row[key] as? JsonArray)?.map { requireNotNull((it as? JsonPrimitive)?.contentOrNull) }.orEmpty()
            val result = (row["result"] as? JsonObject)?.let(::identity)
            PhoneChange(
                id = requireNotNull(text("id")),
                folderId = requireNotNull(text("folder")),
                kind = PhoneChange.Kind.valueOf(requireNotNull(text("kind")).uppercase(Locale.ROOT)),
                from = text("from"),
                // Release 0.8.0 queued the name as given. One that differs from the source only in its form stays.
                to = text("to")?.let { to -> composed(to).takeIf { it != text("from") } ?: to },
                size = (row["size"] as? JsonPrimitive)?.longOrNull ?: 0L,
                state = PhoneChange.State.valueOf(requireNotNull(text("state")).uppercase(Locale.ROOT)),
                failures = (row["failures"] as? JsonPrimitive)?.intOrNull ?: 0,
                problem = (row["problem"] as? JsonObject)?.let(::problem),
                result = result,
                attempted = (row["attempted"] as? JsonPrimitive)?.booleanOrNull == true,
                phoneIds = texts("phones"),
                directory = (row["directory"] as? JsonPrimitive)?.booleanOrNull == true,
                files = texts("files"),
                dirs = texts("dirs"),
                results = (row["results"] as? JsonArray)?.map { identity(it.jsonObject) }.orEmpty(),
            ).also { require(validShape(it)) }
        }.also { intact = true }
    }.getOrDefault(emptyList())

    class RefusedChange(val refusal: ChangeRefusal) : Exception(refusal.name)

    companion object {
        private val reserved = setOf("CON", "PRN", "AUX", "NUL") +
            (1..9).flatMap { listOf("COM$it", "LPT$it") }

        private fun validShape(c: PhoneChange) = when (c.kind) {
            PhoneChange.Kind.NEW -> c.from == null && c.to != null && !c.directory
            PhoneChange.Kind.DELETE -> c.from != null && c.to == null
            PhoneChange.Kind.RENAME -> c.from != null && c.to != null && c.from != c.to
        } && (c.directory == c.files.isNotEmpty()) && (c.directory || c.dirs.isEmpty())

        /**
         * Whether [change] touches a path of [queued], ignoring case: the same path, or one at or
         * under a directory change's directory, either way.
         */
        fun overlaps(queued: List<PhoneChange>, change: PhoneChange): Boolean {
            val taken = queued.flatMap { it.paths }.mapTo(hashSetOf(), ::foldCase)
            val paths = change.paths.map(::foldCase)
            if (paths.any { it in taken }) return true
            val roots = change.roots.map(::foldCase)
            if (taken.any { path -> roots.any { path.isAtOrUnder(it) } }) return true
            val queuedRoots = queued.flatMap { it.roots }.map(::foldCase)
            return paths.any { path -> queuedRoots.any { path.isAtOrUnder(it) } }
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

        /**
         * [path] in the Unicode form of every name in Syncthing's index. Files from a Mac can carry
         * decomposed names, which its ignore patterns never match.
         */
        fun composed(path: String): String = Normalizer.normalize(path, Normalizer.Form.NFC)

        /** Syncthing never announces a file or folder of such a name; it does announce what is in the folder. */
        private fun isTemporary(path: String): Boolean =
            path.substringAfterLast('/').let { it.startsWith(".syncthing.") || it.startsWith("~syncthing~") }

        /** Whether no attempt can send [change]: a queue of release 0.8.0 can hold such a destination. */
        fun unsendable(change: PhoneChange): Boolean = change.to?.let { isTemporary(it) || composed(it) != it } == true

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
            if (parts.first().startsWith(".st") || isTemporary(path)) return ChangeRefusal.INVALID_NAME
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
