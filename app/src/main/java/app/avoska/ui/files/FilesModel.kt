package app.avoska.ui.files

import app.avoska.SortOrder
import app.avoska.engine.CopyProgress
import app.avoska.engine.Entry
import app.avoska.engine.EntryState
import app.avoska.engine.FileKind
import app.avoska.engine.FileRef
import app.avoska.engine.PhoneChange
import app.avoska.engine.PhoneChanges
import app.avoska.engine.isAtOrUnder
import app.avoska.open.MimeTypes

enum class FilesTab { ALL, ON_DEVICE }

enum class MenuAction { DOWNLOAD_NOW, OPEN, OPEN_WITH, SHARE, SAVE_TO_DOWNLOADS, RENAME, MOVE, DELETE, CANCEL_CHANGE, DETAILS }

/** What a change from the phone does, as the user sees it: a new name in another directory is a move. */
enum class ChangeKind { ADD, DELETE, RENAME, MOVE }

val PhoneChange.shownKind: ChangeKind
    get() = when (kind) {
        PhoneChange.Kind.NEW -> ChangeKind.ADD
        PhoneChange.Kind.DELETE -> ChangeKind.DELETE
        PhoneChange.Kind.RENAME ->
            if (from.orEmpty().substringBeforeLast('/', "") == to.orEmpty().substringBeforeLast('/', "")) ChangeKind.RENAME
            else ChangeKind.MOVE
    }

/** Its last attempt failed and no computer has it. */
internal val PhoneChange.notSent: Boolean get() = state == PhoneChange.State.QUEUED && failures > 0

/** A change from the phone not yet confirmed; [copy] while an added file is copied in, or after its copy failed. */
data class PendingChangeRow(val change: PhoneChange, val copy: CopyProgress?) {
    val failed: Boolean get() = copy?.failed == true

    /** Its last attempt failed: the next Sync tries again. */
    val notSent: Boolean get() = copy == null && change.notSent

    /** Cancel, or Dismiss for a failed copy; nothing once a computer has the change. */
    val cancellable: Boolean get() = failed || change.state != PhoneChange.State.CONFIRMED
}

/**
 * Every change no computer has confirmed, with its copy: failed copies first, which have left
 * the queue and stay until dismissed, then changes that were not sent, then the queue in the order
 * it is sent.
 */
fun pendingChangeRows(queue: List<PhoneChange>, copies: Map<String, CopyProgress>): List<PendingChangeRow> {
    val queued = queue.mapTo(mutableSetOf()) { it.id }
    val failed = copies.filter { (id, copy) -> copy.failed && id !in queued }
        .map { (id, copy) -> PendingChangeRow(PhoneChange(id, copy.folderId, PhoneChange.Kind.NEW, to = copy.path), copy) }
    return failed + queue.map { PendingChangeRow(it, copies[it.id]) }.sortedByDescending { it.notSent }
}

/** How many changes are in each state, for the one line of the strip of changes. */
data class ChangesSummary(val failedCopies: Int = 0, val copying: Int = 0, val sent: Int = 0, val waiting: Int = 0, val notSent: Int = 0) {
    val count: Int get() = failedCopies + notSent + copying + sent + waiting
}

internal fun changesSummary(rows: List<PendingChangeRow>): ChangesSummary = ChangesSummary(
    failedCopies = rows.count { it.failed },
    copying = rows.count { !it.failed && (it.copy != null || it.change.state == PhoneChange.State.COPYING) },
    sent = rows.count { it.copy == null && it.change.state == PhoneChange.State.CONFIRMED },
    waiting = rows.count { it.copy == null && it.change.state == PhoneChange.State.QUEUED && !it.notSent },
    notSent = rows.count { it.notSent },
)

/**
 * The change a row carries: one of its own, or of a folder above it ([inside]), whose cancel
 * cancels the folder's change.
 */
data class RowChange(val pending: PendingChangeRow, val inside: Boolean = false) {
    val kind: ChangeKind get() = pending.change.shownKind
}

/**
 * The change of [ref] itself or of a folder above it, among one folder's queued [changes]; a new
 * file that the index already lists, as after a computer received it, keeps its change in that row,
 * also under a name that differs only in case, as [addedRows] leaves it out then.
 */
internal fun rowChange(ref: FileRef, changes: List<PendingChangeRow>): RowChange? =
    changes.firstOrNull { row -> row.change.from?.let { ref.path.isAtOrUnder(it) && it.isNotEmpty() } == true }
        ?.let { RowChange(it, inside = it.change.from != ref.path) }
        ?: changes.firstOrNull { it.change.kind == PhoneChange.Kind.NEW && it.change.to?.lowercase() == ref.path.lowercase() }
            ?.let { RowChange(it) }

/**
 * Rows for files added on the phone that no index has yet, from their changes: each at
 * [dir] itself, or anywhere under it with [under]. On the phone and selected, as they will be.
 * A path the shown [listed] rows already have, ignoring case, keeps its own row.
 */
internal fun addedRows(
    folderId: String,
    dir: String,
    under: Boolean,
    changes: List<PendingChangeRow>,
    listed: Collection<FileRef>,
): List<FileRow> {
    val taken = listed.filter { it.folderId == folderId }.mapTo(mutableSetOf()) { it.path.lowercase() }
    return changes.mapNotNull { row ->
        val path = row.change.to?.takeIf { row.change.kind == PhoneChange.Kind.NEW && row.change.folderId == folderId } ?: return@mapNotNull null
        val ref = FileRef(folderId, path)
        if (if (under) dir.isNotEmpty() && !path.startsWith("$dir/") else ref.parent != dir) return@mapNotNull null
        if (path.lowercase() in taken) return@mapNotNull null
        val entry = Entry(
            ref = ref,
            kind = if (MimeTypes.isVideo(path)) FileKind.VIDEO else FileKind.DOCUMENT,
            sizeBytes = row.copy?.totalBytes ?: row.change.size,
            // The newest file of its directory.
            modifiedMillis = Long.MAX_VALUE,
            keep = true,
            state = EntryState.OnDevice,
            localBytes = 0,
            hasLocalCopy = false,
        )
        FileRow(entry, onDeviceTab = under, changes = true, pending = true, change = RowChange(row), added = true)
    }
}

/**
 * An engine entry as a row. [onDeviceTab] rows sit under an [OnDeviceGroup] that names their folder.
 * [changes]: its folder takes changes from the phone. [pending]: a change of it or inside it that no
 * computer has confirmed, which keeps it on the phone. [change]: the change the row shows.
 */
data class FileRow(
    val entry: Entry,
    val onDeviceTab: Boolean = false,
    val changes: Boolean = false,
    val pending: Boolean = false,
    val change: RowChange? = null,
    /** A file added on the phone that no index has yet: only its change applies. */
    val added: Boolean = false,
) {
    /** Only the actions that apply to the entry's state (ui.md, flow 3). */
    val menuActions: List<MenuAction>
        get() = buildList {
            if (added) {
                if (change!!.pending.cancellable) add(MenuAction.CANCEL_CHANGE)
                return@buildList
            }
            val onDevice = entry.hasLocalCopy
            if (onDevice && !entry.isFolder) {
                add(MenuAction.OPEN)
                add(MenuAction.OPEN_WITH)
                add(MenuAction.SHARE)
                add(MenuAction.SAVE_TO_DOWNLOADS)
            }
            if (entry.state != EntryState.OnDevice && entry.state !is EntryState.Downloading) add(MenuAction.DOWNLOAD_NOW)
            // An ignore line cannot hold a name with control characters or spaces at its ends. The
            // copy must be the current version: an outdated one is refused by the computers. A
            // folder is On device when every file in it is, so it holds nothing only a computer has;
            // every name inside must fit an ignore line too.
            if (entry.state == EntryState.OnDevice && changes && !pending && PhoneChanges.ignoreSafe(entry.ref.path) && entry.namesSafe) {
                add(MenuAction.RENAME)
                add(MenuAction.MOVE)
                add(MenuAction.DELETE)
            }
            if (change?.pending?.cancellable == true) add(MenuAction.CANCEL_CHANGE)
            add(MenuAction.DETAILS)
        }
}

/** Folders first, then by the chosen order: name A to Z, size largest first, date newest first. */
fun sortRows(rows: List<FileRow>, order: SortOrder): List<FileRow> {
    val byName = compareBy<FileRow, String>(String.CASE_INSENSITIVE_ORDER) { it.entry.name }
    val byOrder: Comparator<FileRow> = when (order) {
        SortOrder.NAME -> byName
        SortOrder.SIZE -> compareByDescending<FileRow> { it.entry.sizeBytes }.then(byName)
        SortOrder.DATE -> compareByDescending<FileRow> { it.entry.modifiedMillis }.then(byName)
    }
    return rows.sortedWith(compareByDescending<FileRow> { it.entry.isFolder }.then(byOrder))
}

/** A row's full size, with a selected subtotal for partly selected folders. */
sealed interface SizeLabel {
    data class Size(val bytes: Long) : SizeLabel
    data class Selected(val bytes: Long, val totalBytes: Long) : SizeLabel
}

fun sizeLabel(entry: Entry): SizeLabel = if (entry.state == EntryState.SomeSelected) {
    SizeLabel.Selected(entry.selectedBytes, entry.sizeBytes)
} else {
    SizeLabel.Size(entry.sizeBytes)
}

/** On device files with one parent folder: [path] inside the shared folder, "" for its root. */
data class OnDeviceGroup(val path: String, val rows: List<FileRow>) {
    val localBytes: Long get() = rows.sumOf { it.entry.localBytes }

    /** Only files added on the phone, which no Remove can take: the heading offers none. */
    val removable: Boolean get() = rows.any { !it.added }
}

/**
 * Sorted On device rows grouped by parent folder, rows keeping their order. Groups follow the same
 * order: path A to Z with the root first, the most bytes on the device first, or the newest file first.
 */
fun groupOnDevice(rows: List<FileRow>, order: SortOrder): List<OnDeviceGroup> {
    val groups = rows.groupBy { it.entry.ref.parent }.map { (path, inGroup) -> OnDeviceGroup(path, inGroup) }
    val byPath = compareBy<OnDeviceGroup, String>(String.CASE_INSENSITIVE_ORDER) { it.path }
    return groups.sortedWith(
        when (order) {
            SortOrder.NAME -> byPath
            SortOrder.SIZE -> compareByDescending<OnDeviceGroup> { it.localBytes }.then(byPath)
            SortOrder.DATE -> compareByDescending<OnDeviceGroup> { g -> g.rows.maxOf { it.entry.modifiedMillis } }.then(byPath)
        },
    )
}

/** A group's heading: "Series / Season 1" inside the shared folder, its [folderLabel] for the root. */
fun groupTitle(path: String, folderLabel: String): String =
    if (path.isEmpty()) folderLabel else path.split('/').joinToString(" / ")

/** A search result's place, greyed under its name: its shared folder, then the path inside it. */
fun searchPath(parent: String, folderLabel: String, separator: String): String =
    if (parent.isEmpty()) folderLabel else folderLabel + separator + groupTitle(parent, folderLabel)
