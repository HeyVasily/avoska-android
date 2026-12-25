package app.avoska.engine

import app.avoska.open.MimeTypes

/**
 * One folder as the screens see it: Syncthing's global tree, the user's selection rules and the
 * local copies, combined into rows. Pure, so it runs in JVM tests.
 */
internal class FolderView(
    private val folderId: String,
    tree: List<RemoteEntry>,
    rules: Map<String, Boolean>,
    private val local: Map<String, LocalCopy>,
    private val held: Map<String, FileIdentity> = emptyMap(),
    private val queued: Set<String> = emptySet(),
    private val progress: Map<String, TransferFileProgress> = emptyMap(),
) {
    private val files = tree.filter { !it.isDirectory }
    private val directories = tree.filter { it.isDirectory }
    private val isKept = SelectionStore.keeper(rules)

    fun entriesAt(dir: String): List<Entry> {
        val prefix = if (dir.isEmpty()) "" else "$dir/"
        val direct = { path: String -> path.startsWith(prefix) && path.indexOf('/', prefix.length) < 0 }
        return files.filter { direct(it.path) }.map(::fileEntry) +
            directories.filter { direct(it.path) }.map { folderEntry(it, filesIn(it)) }
    }

    /** Files and folders anywhere in the folder whose path is in [paths]. */
    fun entriesIn(paths: Set<String>): List<Entry> {
        val dirs = directories.filter { it.path in paths }
        // One pass over the files collects every listed folder's content.
        val content = HashMap<String, MutableList<RemoteEntry>>()
        if (dirs.isNotEmpty()) for (f in files) {
            var parent = f.path
            while ('/' in parent) {
                parent = parent.substringBeforeLast('/')
                if (parent in paths) content.getOrPut(parent, ::mutableListOf) += f
            }
        }
        return files.filter { it.path in paths }.map(::fileEntry) + dirs.map { folderEntry(it, content[it.path].orEmpty()) }
    }

    fun onDevice(): List<Entry> {
        val listed = files.filter { localOf(it) != LocalCopy.NONE }
        val paths = listed.mapTo(hashSetOf()) { it.path }
        val heldOnly = held.values.filter { it.name !in paths && local[it.name] in setOf(LocalCopy.CURRENT, LocalCopy.OUTDATED) }
            .map { RemoteEntry(it.name, false, it.size, it.modifiedMillis) }
        return (listed + heldOnly).map(::fileEntry)
    }

    /** Bytes of selected files without a current local copy. */
    val pendingBytes: Long get() = files.filter { isKept(it.path) && localOf(it) != LocalCopy.CURRENT }.sumOf { it.sizeBytes }

    val onDeviceBytes: Long get() = if (held.isEmpty()) files.sumOf(::localBytes)
        else held.values.filter { local[it.name] == LocalCopy.CURRENT || local[it.name] == LocalCopy.OUTDATED }.sumOf { it.size }


    private fun localOf(f: RemoteEntry) = local[f.path] ?: LocalCopy.NONE

    private fun fileState(f: RemoteEntry): EntryState {
        val download = progress[f.path]
        return when {
            download != null && !download.completed -> EntryState.Downloading(download.bytesDone, download.bytesTotal)
            localOf(f) == LocalCopy.CURRENT -> EntryState.OnDevice
            localOf(f) == LocalCopy.OUTDATED -> EntryState.Outdated
            !isKept(f.path) -> EntryState.NotSelected
            else -> EntryState.Waiting(queued = f.path in queued)
        }
    }

    private fun localBytes(f: RemoteEntry) =
        if (localOf(f) != LocalCopy.NONE) held[f.path]?.size ?: f.sizeBytes else 0L

    private fun fileEntry(f: RemoteEntry) = Entry(
        ref = FileRef(folderId, f.path),
        kind = kindOf(f.path),
        sizeBytes = f.sizeBytes,
        modifiedMillis = f.modifiedMillis,
        keep = isKept(f.path),
        state = fileState(f),
        localBytes = localBytes(f),
        hasLocalCopy = localOf(f) != LocalCopy.NONE,
    )

    private fun filesIn(d: RemoteEntry): List<RemoteEntry> {
        val prefix = "${d.path}/"
        return files.filter { it.path.startsWith(prefix) }
    }

    private fun folderEntry(d: RemoteEntry, content: List<RemoteEntry>): Entry {
        val prefix = "${d.path}/"
        val kept = content.filter { isKept(it.path) }
        val states = kept.map(::fileState)
        val state = when {
            content.isEmpty() -> if (isKept(d.path)) EntryState.Waiting(queued = false) else EntryState.NotSelected
            kept.isEmpty() -> EntryState.NotSelected
            kept.size < content.size -> EntryState.SomeSelected
            states.any { it is EntryState.Downloading } -> {
                val downloading = states.filterIsInstance<EntryState.Downloading>()
                EntryState.Downloading(downloading.sumOf { it.doneBytes }, downloading.sumOf { it.totalBytes })
            }
            states.any { it is EntryState.Waiting } -> EntryState.Waiting(queued = states.any { it == EntryState.Waiting(true) })
            states.any { it == EntryState.Outdated } -> EntryState.Outdated
            else -> EntryState.OnDevice
        }
        return Entry(
            ref = FileRef(folderId, d.path),
            kind = FileKind.FOLDER,
            sizeBytes = content.sumOf { it.sizeBytes },
            selectedBytes = kept.sumOf { it.sizeBytes },
            modifiedMillis = content.maxOfOrNull { it.modifiedMillis } ?: d.modifiedMillis,
            keep = if (content.isEmpty()) isKept(d.path) else kept.size == content.size,
            state = state,
            localBytes = content.sumOf(::localBytes),
            hasLocalCopy = content.any { localOf(it) != LocalCopy.NONE },
            namesSafe = content.all { PhoneChanges.ignoreSafe(it.path) } &&
                directories.none { it.path.startsWith(prefix) && !PhoneChanges.ignoreSafe(it.path) },
        )
    }

    private companion object {
        fun kindOf(path: String): FileKind = if (MimeTypes.isVideo(path)) FileKind.VIDEO else FileKind.DOCUMENT
    }
}
