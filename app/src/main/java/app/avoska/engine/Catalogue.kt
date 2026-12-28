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
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.channels.FileChannel
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.FileVisitResult
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.util.UUID

/**
 * The copies published in the app's library, with a durable journal for local renames. The file is
 * read at the first use of a row, whichever that is, so nothing is written before; it stats every
 * copy, so that use must not be on the main thread.
 */
class Catalogue(
    private val file: File,
    libraryRoot: File,
    private val onReadError: (Exception) -> Unit = {},
    /** A write that can wait failed, such as on full storage: the next one has its rows too. */
    private val onWriteError: (Exception) -> Unit = {},
    /** So many bytes were written, by a write that began at this System.nanoTime. */
    private val onWritten: (Long, Long) -> Unit = { _, _ -> },
    /** Runs before the file is read: what brings files back into the library, whose rows a missing file would drop. */
    private val beforeRead: () -> Unit = {},
    /** Writes the file atomically; tests pass one that counts or fails. */
    private val write: (File, JsonObject) -> Unit = ::writeAtomicJson,
) {
    /**
     * [from]: a journalled move; [carry]: it takes the old name's selection, as planned (null in rows of release 0.2.0);
     * [stamp]: the time of the file that moves, which with its size tells it from a later one of either name
     * (null in rows up to release 0.8.0).
     */
    private data class Record(val identity: FileIdentity, val from: String? = null, val carry: Boolean? = null, val stamp: Long? = null) {
        /** Whether [file] is the one that moves. */
        fun moves(file: File) = file.isFile && (stamp == null || (file.lastModified() == stamp && file.length() == identity.size))
    }

    private val lock = Any()
    private val root = libraryRoot.absoluteFile
    private val folders by lazy(lock) {
        beforeRead()
        load()
    }
    private var dirty = false

    /** Names the state of [file], so [addedFile] can say which one its rows follow; "" when no write gave one. */
    private var id = ""

    /** Downloads that finished since the last whole write of [file], one row a line. */
    private val addedFile = File(file.path.removeSuffix(".json") + "-added.jsonl")

    /** Rows put since the last write of either file. */
    private val added = mutableListOf<Pair<String, Record>>()

    /**
     * What [addedFile] is: without rows of this [file], open for more of them, or with rows of an
     * earlier process, which [recoverMoves] takes over once. BROKEN: a write of either file failed, so
     * what they hold now is not known and only a [flush] can write; nothing but a write waits for that.
     */
    private enum class Added { NONE, OPEN, LEFT, BROKEN }

    private var addedState = Added.NONE

    fun targetDirectory(folderId: String): File = File(root, folderDirName(folderId))

    /**
     * Resolve an indexed name inside its own library directory. The components below the trusted
     * app storage path must never be symlinks. A directory can be missing before a download.
     */
    fun localPath(ref: FileRef): File? {
        if (!isLibraryName(ref.path)) return null
        val parts = ref.path.split('/')
        val directory = targetDirectory(ref.folderId)
        if (!directoryCandidate(root) || !directoryCandidate(directory)) return null
        var path = directory
        for (part in parts.dropLast(1)) {
            path = File(path, part)
            if (!directoryCandidate(path)) return null
        }
        val destination = File(path, parts.last())
        return destination.takeUnless { Files.isSymbolicLink(it.toPath()) }
    }

    private fun isLibraryName(path: String) =
        '\u0000' !in path && path.splitToSequence('/').none { it.isEmpty() || it == "." || it == ".." }

    /**
     * Which of many names of [folderId] can be in the library, for one read of its list or its rows:
     * the text of the name and its directory, which is looked at once. It says nothing about the
     * file itself; whatever reads or changes one asks [localPath] then.
     */
    internal fun libraryNames(folderId: String): (String) -> Boolean = LibraryNames(folderId)::accepts

    private inner class LibraryNames(folderId: String) {
        val folder = targetDirectory(folderId)

        /** Directories by path: true when it exists, false when it does not, null when it can hold nothing. */
        private val directories = HashMap<String, Boolean?>().apply {
            put("", if (directoryCandidate(root) && directoryCandidate(folder)) folder.exists() else null)
        }

        fun accepts(path: String) = isLibraryName(path) && directory(path.parentPath()) != null

        /** Whether [path] is a regular file reached without a symlink. */
        fun isFile(path: String) = isLibraryName(path) && directory(path.parentPath()) == true &&
            Files.isRegularFile(File(folder, path).toPath(), NOFOLLOW_LINKS)

        private fun directory(path: String): Boolean? {
            if (path in directories) return directories[path]
            val state = when (directory(path.parentPath())) {
                null -> null
                false -> false
                true -> File(folder, path).let { if (directoryCandidate(it)) it.exists() else null }
            }
            directories[path] = state
            return state
        }
    }

    private fun directoryCandidate(file: File): Boolean {
        val path = file.toPath()
        return !Files.isSymbolicLink(path) &&
            (!Files.exists(path, NOFOLLOW_LINKS) || Files.isDirectory(path, NOFOLLOW_LINKS))
    }

    /** Counts every published file, including copies that have no catalogue row yet. */
    internal fun libraryBytes(folderId: String): Long {
        if (!directoryCandidate(root)) throw IOException("Could not read the library directory")
        val target = targetDirectory(folderId).toPath()
        if (Files.notExists(target, NOFOLLOW_LINKS)) return 0L
        var bytes = 0L
        Files.walkFileTree(target, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                if (attributes.isRegularFile) bytes += attributes.size()
                return FileVisitResult.CONTINUE
            }
        })
        return bytes
    }

    /** The names of [entries] in every folder. */
    fun held(): Map<String, Set<String>> = synchronized(lock) { folders.keys.associateWith { entries(it).keys } }

    fun entries(folderId: String): Map<String, FileIdentity> = synchronized(lock) {
        val names = LibraryNames(folderId)
        folders[folderId].orEmpty().values.filter { it.from == null && names.isFile(it.identity.name) }
            .associate { it.identity.name to it.identity }
    }

    /**
     * The local copy of [ref] and those of its catalogued siblings whose names [sibling] accepts,
     * for opening. Only the rows are read under the lock; the disk is checked after it.
     */
    fun copyWithSiblings(ref: FileRef, sibling: (String) -> Boolean): Pair<File, List<File>>? {
        val siblings = synchronized(lock) {
            val copies = folders[ref.folderId] ?: return null
            if (copies[ref.path]?.from != null || ref.path !in copies) return null
            copies.values.filter { it.from == null && it.identity.name != ref.path && sibling(it.identity.name) }
                .map { it.identity.name }.sorted()
        }
        val file = localPath(ref)?.takeIf { it.isFile } ?: return null
        return file to siblings.mapNotNull { name -> localPath(FileRef(ref.folderId, name))?.takeIf { it.isFile } }
    }

    /** Record a completed publication. Transfer progress controls when to [saveAdded] and [flush]. */
    fun put(folderId: String, file: FileIdentity) = synchronized(lock) {
        if (localPath(FileRef(folderId, file.name))?.isFile == true) {
            val record = Record(file)
            if (store(folders.getOrPut(folderId) { mutableMapOf() }, record)) added += folderId to record
        }
    }

    /**
     * Complete a move left in the saved journal and remove rows whose file is missing. Downloads
     * that a killed process added get into the whole file here. The engine calls this before reading its catalogue for the first time.
     * What cannot be done or written now, such as on full storage, stays journalled for the next call.
     */
    fun recoverMoves(selection: SelectionStore) = synchronized(lock) {
        val moves = folders.values.any { copies -> copies.values.any { it.from != null } }
        if (moves) {
            for ((folderId, copies) in folders) {
                finishWhatCan(folderId, copies, selection)
                dropMissing(folderId, copies)
            }
        }
        if (moves || addedState == Added.LEFT) flushIfPossible()
    }

    private fun finishWhatCan(folderId: String, copies: MutableMap<String, Record>, selection: SelectionStore) = try {
        finishMoves(folderId, copies, selection)
    } catch (e: IOException) {
        onWriteError(e)
    }

    /**
     * [flush] where the files on the phone say enough without it: a row whose file is gone is dropped
     * at the next start. So full storage does not stop what frees it; the next write has it all.
     */
    private fun flushIfPossible() {
        try {
            flush()
        } catch (e: IOException) {
            onWriteError(e)
        }
    }

    /** [flush] at the end of a run. It fails only when the row of a finished download is not on the storage. */
    fun save() = synchronized(lock) {
        if (added.none { (folderId, record) -> folders[folderId]?.get(record.identity.name) == record }) flushIfPossible() else flush()
    }

    /**
     * [saveAdded] before [names] of [folderId] leave the library for a while, so a kill meanwhile does
     * not make the app forget their files. Without a new row among them nothing is written.
     */
    fun saveRows(folderId: String, names: Collection<String>) = synchronized(lock) {
        if (added.any { (id, record) -> id == folderId && record.identity.name in names }) saveAdded()
    }

    /** Copies the cleanups of [apply] deleted since the last [takeRemoved]. */
    private var removed = 0

    fun takeRemoved(): Int = synchronized(lock) { removed.also { removed = 0 } }

    /**
     * Apply one reconcile result while the caller serializes it with index reads and transfers.
     * Returns the moves that wait: each needs its journal on the storage first, and without room for
     * that its copy stays under the old name, whatever the [cleanup] deletes.
     */
    fun apply(folderId: String, result: Reconciliation, selection: SelectionStore, cleanup: Boolean = false): List<LocalMove> = synchronized(lock) {
        recoverMoves(selection)
        val copies = folders.getOrPut(folderId) { mutableMapOf() }
        result.metadata.forEach { identity ->
            if (copies[identity.name]?.identity?.sameContent(identity) == true) store(copies, Record(identity))
        }

        val moves = result.moves.filter { move ->
            val from = localPath(FileRef(folderId, move.from))
            val to = localPath(FileRef(folderId, move.to.name))
            from?.isFile == true && to != null && (!to.exists() || to.isFile) &&
                copies[move.from]?.identity?.sameContent(move.to) == true
        }
        var waiting = emptyList<LocalMove>()
        if (moves.isNotEmpty()) {
            try {
                journal(folderId, copies, moves.map { Record(it.to, from = it.from, carry = it.carry) })
                finishWhatCan(folderId, copies, selection)
                flushIfPossible()
                waiting = moves.filter { copies[it.to.name]?.from != null }
            } catch (e: IOException) {
                onWriteError(e)
                waiting = moves
            }
        }
        val waitingSources = copies.values.mapNotNullTo(hashSetOf()) { it.from } + waiting.map { it.from }

        if (cleanup) {
            for (name in result.tombstones) {
                if (name !in copies || name in waitingSources) continue
                val path = localPath(FileRef(folderId, name))
                if (path?.isFile == true) {
                    Files.delete(path.toPath())
                    removed++
                    syncDirectory(checkNotNull(path.parentFile))
                    pruneDirectories(path.parentFile, targetDirectory(folderId))
                }
                copies.remove(name)
                dirty = true
            }
            flushIfPossible()
            // The tombstoned copies are gone, so nothing is left to move: the session ends its cancellations.
            if (waitingSources.isEmpty()) selection.endCancellations(folderId, result.cancellations, result.selects)
        }
        waiting
    }

    /** Writes the planned [moves] before any file moves. When that fails, the rows are as before. */
    private fun journal(folderId: String, copies: MutableMap<String, Record>, moves: List<Record>) {
        val before = moves.associate { it.identity.name to copies[it.identity.name] }
        for (move in moves) store(copies, move.copy(stamp = localPath(FileRef(folderId, checkNotNull(move.from)))?.lastModified()))
        try {
            flush()
        } catch (e: IOException) {
            for ((name, record) in before) if (record == null) copies.remove(name) else copies[name] = record
            throw e
        }
    }

    /**
     * Removes local data at or under [root] (a file, a directory, or "" for the whole folder)
     * that [isKept] does not keep at the moment of deletion: catalogued copies first, then
     * untracked regular files. Symlinks are never followed. Each file goes before its row, so a
     * crash leaves at most a row whose file is missing, which loading drops. Flushes once, and does
     * without on full storage, for the same reason.
     * Returns false if any deletion failed; what could be removed is removed.
     */
    fun remove(folderId: String, root: String, selection: SelectionStore, isKept: (String) -> Boolean): Boolean =
        root in remove(folderId, listOf(root), selection, isKept)

    /**
     * [remove] for all [roots] together, with one flush. Returns the roots whose removal is
     * complete: every deletion at or under them succeeded.
     */
    fun remove(folderId: String, roots: Collection<String>, selection: SelectionStore, isKept: (String) -> Boolean): Set<String> = synchronized(lock) {
        recoverMoves(selection)
        val folder = targetDirectory(folderId)
        val copies = folders[folderId]
        val requested = roots.toSet()
        val failed = mutableListOf<String>()
        fun delete(path: File): Boolean = try {
            Files.deleteIfExists(path.toPath())
            syncDirectory(checkNotNull(path.parentFile))
            pruneDirectories(checkNotNull(path.parentFile), folder)
            true
        } catch (_: IOException) {
            false
        }
        if (copies != null) {
            for (name in copies.keys.filter { it.isAtOrUnderAny(requested) }) {
                if (isKept(name)) continue
                val path = localPath(FileRef(folderId, name))
                if (path != null && !delete(path)) {
                    failed += name
                    continue
                }
                copies.remove(name)
                dirty = true
            }
        }
        val incomplete = requested.filterTo(mutableSetOf()) { root -> !removeUntracked(folderId, root, isKept, ::delete) }
        flushIfPossible()
        requested.filterTo(mutableSetOf()) { root -> root !in incomplete && failed.none { it.isAtOrUnder(root) } }
    }

    /**
     * Deletes regular files under [folderId]'s library directory that no row tracks and
     * [isKept] does not keep: a copy published by a transfer that the process did not live to
     * record after its file was deselected. The engine runs it at start, only with an intact
     * selection, before any transfer. False if a deletion failed.
     */
    fun removeUntracked(folderId: String, isKept: (String) -> Boolean): Boolean = synchronized(lock) {
        val folder = targetDirectory(folderId)
        removeUntracked(folderId, "", isKept) { path ->
            try {
                Files.deleteIfExists(path.toPath())
                syncDirectory(checkNotNull(path.parentFile))
                pruneDirectories(checkNotNull(path.parentFile), folder)
                true
            } catch (_: IOException) {
                false
            }
        }
    }

    private fun removeUntracked(folderId: String, root: String, isKept: (String) -> Boolean, delete: (File) -> Boolean): Boolean {
        val folder = targetDirectory(folderId)
        val start = if (root.isEmpty()) folder else localPath(FileRef(folderId, root))
        if (start == null || !directoryCandidate(folder) || !Files.exists(start.toPath(), NOFOLLOW_LINKS)) return true
        val tracked = folders[folderId]?.keys.orEmpty()
        val untracked = mutableListOf<Pair<String, File>>()
        var complete = true
        try {
            Files.walk(start.toPath()).use { paths ->
                paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.forEach { path ->
                    val name = folder.toPath().relativize(path).joinToString("/")
                    if (name !in tracked) untracked += name to path.toFile()
                }
            }
        } catch (_: IOException) {
            complete = false
        } catch (_: UncheckedIOException) {
            complete = false
        }
        for ((name, path) in untracked) {
            if (!isKept(name) && !delete(path)) complete = false
        }
        return complete
    }

    /**
     * Publishes an added file that a computer confirmed: [outbox] moves to the library under
     * [identity]'s name, then the row is recorded. Repeating it after a crash finds the file
     * already moved and records the row. False when neither file exists.
     */
    fun publishNew(folderId: String, outbox: File, identity: FileIdentity): Boolean = synchronized(lock) {
        val destination = localPath(FileRef(folderId, identity.name)) ?: throw IOException("Invalid library name")
        if (outbox.isFile) {
            val parent = checkNotNull(destination.parentFile)
            Files.createDirectories(parent.toPath())
            Files.move(outbox.toPath(), destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            syncParents(destination)
            syncDirectory(checkNotNull(outbox.parentFile))
        }
        if (!destination.isFile) return@synchronized false
        store(folders.getOrPut(folderId) { mutableMapOf() }, Record(identity))
        flush()
        true
    }

    /**
     * Moves the copy at [from] to [to]'s name for a rename made on the phone, through the move
     * journal; the selection follows it, which the caller made keep [to]. Repeating it after a
     * crash finds the copy at [to] and records its row.
     */
    fun moveLocal(folderId: String, from: String, to: FileIdentity, selection: SelectionStore) =
        moveLocal(folderId, listOf(from to to), selection)

    /** [moveLocal] for the files of a folder, with one journal for all. */
    fun moveLocal(folderId: String, moves: List<Pair<String, FileIdentity>>, selection: SelectionStore) = synchronized(lock) {
        recoverMoves(selection)
        val copies = folders.getOrPut(folderId) { mutableMapOf() }
        val (waiting, moved) = moves.partition { (from) -> localPath(FileRef(folderId, from))?.isFile == true }
        for ((from, to) in moved) {
            val destination = localPath(FileRef(folderId, to.name)) ?: throw IOException("Invalid library name")
            if (!destination.isFile) continue
            store(copies, Record(to))
            if (copies.remove(from) != null) dirty = true
        }
        if (waiting.isNotEmpty()) {
            journal(folderId, copies, waiting.map { (from, to) -> Record(to, from = from, carry = true) })
            finishMoves(folderId, copies, selection)
        }
        flush()
    }

    /**
     * Deletes the copy at [path] and its row, for a delete made on the phone, whatever the
     * selection keeps. Repeating it finds nothing left. A row without a file means nothing to a
     * start, so the next write is soon enough.
     */
    fun forget(folderId: String, path: String) = synchronized(lock) {
        val file = localPath(FileRef(folderId, path))
        if (file != null && Files.deleteIfExists(file.toPath())) {
            syncDirectory(checkNotNull(file.parentFile))
            pruneDirectories(checkNotNull(file.parentFile), targetDirectory(folderId))
        }
        if (folders[folderId]?.remove(path) != null) dirty = true
    }

    private fun syncParents(file: File) {
        var parent = file.parentFile
        while (parent != null && parent != root.parentFile) {
            syncDirectory(parent)
            parent = parent.parentFile
        }
    }

    fun dropFolder(folderId: String) = synchronized(lock) {
        deleteFolderDirectory(targetDirectory(folderId))
        if (folders.remove(folderId) != null) dirty = true
        flushIfPossible()
    }

    /**
     * Writes the rows of downloads that finished since the last write behind those already in
     * [addedFile], so a running download does not write the whole file each time. The next [flush]
     * takes them over.
     */
    fun saveAdded() = synchronized(lock) {
        if (added.isEmpty()) return@synchronized
        // Behind rows of an earlier process, or a line that a kill or a failure cut off, nothing is added.
        if (addedState == Added.LEFT || addedState == Added.BROKEN) return@synchronized flush()
        val start = System.nanoTime()
        val rows = added.joinToString("") { (folderId, record) -> JsonObject(record.toJson() + ("folder" to JsonPrimitive(folderId))).toString() + "\n" }
        val first = addedState == Added.NONE
        val bytes = (if (first) buildJsonObject { put("id", id) }.toString() + "\n" + rows else rows).toByteArray()
        addedState = Added.BROKEN
        FileOutputStream(addedFile, !first).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        if (first) syncDirectory(checkNotNull(addedFile.absoluteFile.parentFile))
        addedState = Added.OPEN
        added.clear()
        onWritten(bytes.size.toLong(), start)
    }

    /** Writes every row. The file gets a new [id], so a kill before [addedFile] is gone leaves rows that no longer count. */
    fun flush() = synchronized(lock) {
        if (!dirty) return@synchronized
        val start = System.nanoTime()
        val next = UUID.randomUUID().toString()
        val json = buildJsonObject {
            put("version", 1)
            put("id", next)
            put("folders", JsonObject(folders.filterValues { it.isNotEmpty() }.mapValues { (_, copies) ->
                JsonArray(copies.values.sortedBy { it.identity.name }.map { it.toJson() })
            }))
        }
        // A write that fails may still have replaced the file: until one succeeds nothing is added to it.
        addedState = Added.BROKEN
        write(file, json)
        id = next
        dirty = false
        added.clear()
        addedState = Added.NONE
        addedFile.delete()
        onWritten(file.length(), start)
    }

    private fun Record.toJson() = buildJsonObject {
        put("name", identity.name)
        put("size", identity.size)
        put("modTime", identity.modTime)
        put("version", identity.version)
        put("blocksHash", identity.blocksHash)
        from?.let { put("from", it) }
        carry?.let { put("carry", it) }
        stamp?.let { put("stamp", it) }
    }

    private fun finishMoves(folderId: String, copies: MutableMap<String, Record>, selection: SelectionStore) {
        for (record in copies.values.filter { it.from != null }) {
            val name = record.identity.name
            val fromName = checkNotNull(record.from)
            val from = localPath(FileRef(folderId, fromName))
            val to = localPath(FileRef(folderId, name))
            val here = from != null && record.moves(from)
            // A later file of the old name can have a row of its own.
            val sourceRow = here || copies[fromName]?.identity?.sameContent(record.identity) == true
            if (from == null || to == null || from == to || (!here && !record.moves(to))) {
                copies.remove(name)
                if (sourceRow && !here) copies.remove(fromName)
                dirty = true
                continue
            }
            // The plan's decision again, on the selection as it is now: a deselect since then wins and
            // the copy stays at its old name, which the cleanup removes. A copy already renamed got its
            // rule durably first, so the decision there stays yes unless the selection file was lost;
            // then the copy stays where it is.
            if (!selection.followMove(folderId, record.identity, fromName, record.carry) && here) {
                copies.remove(name)
                dirty = true
                continue
            }
            if (here) {
                val parent = checkNotNull(to.parentFile)
                Files.createDirectories(parent.toPath())
                Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            }
            // Both directory entries must survive a crash before the journal is cleared.
            syncParents(to)
            val oldParent = checkNotNull(from.parentFile)
            if (oldParent.isDirectory) syncDirectory(oldParent)
            store(copies, Record(record.identity))
            if (sourceRow) copies.remove(fromName)
            pruneDirectories(oldParent, targetDirectory(folderId))
            dirty = true
        }
    }

    /** False when the row was there already. */
    private fun store(copies: MutableMap<String, Record>, record: Record): Boolean =
        (copies.put(record.identity.name, record) != record).also { if (it) dirty = true }

    private fun dropMissing(folderId: String, copies: MutableMap<String, Record>) {
        val names = LibraryNames(folderId)
        if (copies.entries.removeAll { (name, record) -> record.from == null && !names.isFile(name) }) dirty = true
    }

    private fun pruneDirectories(start: File, folder: File) {
        var path = start
        while (path != folder) {
            val parent = checkNotNull(path.parentFile)
            try {
                if (Files.deleteIfExists(path.toPath())) syncDirectory(parent)
            } catch (_: DirectoryNotEmptyException) {
                return
            }
            path = parent
        }
    }

    private fun load(): MutableMap<String, MutableMap<String, Record>> = try {
        val rows = mutableMapOf<String, MutableMap<String, Record>>()
        if (file.exists()) {
            val json = Json.parseToJsonElement(file.readText()).jsonObject
            require((json["version"] as? JsonPrimitive)?.intOrNull == 1)
            json.getValue("folders").jsonObject.forEach { (folderId, list) ->
                rows[folderId] = (list as JsonArray).map { record(it.jsonObject) }.associateBy { it.identity.name }.toMutableMap()
            }
            id = (json["id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        }
        loadAdded(rows)
        for ((folderId, records) in rows) {
            val moveSources = records.values.mapNotNull { it.from }.toSet()
            val names = LibraryNames(folderId)
            records.entries.removeAll { (name, record) ->
                record.from == null && name !in moveSources && !names.isFile(name)
            }
        }
        rows
    } catch (e: Exception) {
        // The rows added to a file that cannot be read are not known to be its own.
        addedState = Added.LEFT
        onReadError(e)
        mutableMapOf()
    }

    /** Puts the rows of [addedFile] into [rows] when they follow the file as read; the first cut off line ends them. */
    private fun loadAdded(rows: MutableMap<String, MutableMap<String, Record>>) {
        if (!addedFile.isFile) return
        try {
            val lines = addedFile.readText().split('\n').dropLast(1)
            val head = Json.parseToJsonElement(lines.firstOrNull() ?: return).jsonObject
            if ((head["id"] as? JsonPrimitive)?.contentOrNull != id) return
            addedState = Added.LEFT
            for (line in lines.drop(1)) {
                val row = Json.parseToJsonElement(line).jsonObject
                val folderId = requireNotNull((row["folder"] as? JsonPrimitive)?.contentOrNull)
                val record = record(row)
                rows.getOrPut(folderId) { mutableMapOf() }[record.identity.name] = record
                dirty = true
            }
        } catch (_: IllegalArgumentException) {
            // What came before the line counts.
        } catch (e: IOException) {
            addedState = Added.LEFT
            onReadError(e)
        }
    }

    private fun record(row: JsonObject): Record {
        fun field(key: String) = (row[key] as? JsonPrimitive)?.contentOrNull
        val identity = FileIdentity(
            name = requireNotNull(field("name")),
            size = requireNotNull((row["size"] as? JsonPrimitive)?.longOrNull).also { require(it >= 0L) },
            modTime = requireNotNull(field("modTime")),
            version = requireNotNull(field("version")),
            blocksHash = requireNotNull(field("blocksHash")),
        )
        return Record(identity, field("from"), (row["carry"] as? JsonPrimitive)?.booleanOrNull, (row["stamp"] as? JsonPrimitive)?.longOrNull)
    }
}

/** Replace the snapshot only after its bytes reach disk, then sync the new directory entry. */
internal fun writeAtomicJson(file: File, json: JsonObject) {
    val parent = checkNotNull(file.absoluteFile.parentFile)
    Files.createDirectories(parent.toPath())
    val tmp = File(parent, file.name + ".tmp")
    FileOutputStream(tmp).use { output ->
        output.write(json.toString().toByteArray(Charsets.UTF_8))
        output.fd.sync()
    }
    Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    syncDirectory(parent)
}

private fun syncDirectory(file: File) {
    FileChannel.open(file.toPath(), READ).use { it.force(true) }
}
