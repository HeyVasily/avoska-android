package app.avoska.engine

import java.io.File
import java.nio.file.Files

/** A staged part that its bitmap names. [busy] while the running bridge job writes it. */
internal data class StagedFile(val folderId: String, val name: String, val bytes: Long, val busy: Boolean)

/** The bridge's staging calls; they work while Syncthing is stopped. */
internal interface Staging {
    fun stagedFiles(target: File): List<StagedFile>

    /** Removes the named parts, or with [orphans] also unnamed ones. Returns the busy names it skipped. */
    fun discardStaged(target: File, folderId: String, names: List<String>, orphans: Boolean): List<String>
}

/**
 * Removes local data of deselected roots: published copies, catalogue rows and staged parts.
 * [SelectionStore.beginRemoval] journals a root first; [finish] does the rest and clears it, and
 * [recover] repeats unfinished removals at start. Callers serialize these calls with every other
 * catalogue change. Deletion happens only under a journalled or explicitly given root, never
 * because something is merely not selected: a lost selection file must not empty the library.
 * A path of an unfinished change from the phone is always kept; while those paths are unknown
 * (an unreadable queue), no copy is deleted.
 */
internal class Removals(
    private val selection: SelectionStore,
    private val catalogue: Catalogue,
    private val staging: Staging,
    private val report: (String, Exception?) -> Unit = { _, _ -> },
    /** The paths of unfinished changes in a folder, or null when the queue could not be read. */
    private val guarded: (String) -> Set<String>? = { emptySet() },
) {
    /** Whether [path] is kept by the selection as it is now, not as it was when removal began, or by a change. */
    fun isKept(folderId: String, path: String): Boolean = keptNow(folderId)(path)

    /** [isKept] for many paths of one folder, from one reading; everything while the queue is unreadable. */
    fun keptNow(folderId: String): (String) -> Boolean = keeper(folderId) ?: { true }

    /**
     * One reading of the selection and the queue for a whole operation: whether a path is kept.
     * Null when the queue could not be read, so nothing may be deleted.
     */
    private fun keeper(folderId: String): ((String) -> Boolean)? {
        val changes = guarded(folderId) ?: return null
        val rules = selection.snapshot(folderId)
        return { path -> path in changes || SelectionStore.isKept(rules, path) }
    }

    /** Removes what is not kept at or under [root] and clears its journal entry. False if a deletion failed. */
    fun finish(folderId: String, root: String): Boolean = root in finishAll(folderId, listOf(root))

    /**
     * [finish] for all [roots] together: deletes their copies, then saves the catalogue once and
     * clears the finished roots from the journal in one write. Until that write the journal lists
     * every root, so a start after a crash repeats the rest; files already gone are skipped.
     * A root deselected again during the cleanup keeps its newer journal entry. Returns the
     * finished roots.
     */
    fun finishAll(folderId: String, roots: Collection<String>): Set<String> {
        val requested = roots.toSet()
        // The requests this cleanup serves; one journalled again meanwhile stays for its own cleanup.
        val serving = selection.removalGenerations(folderId).filterKeys { it in requested }
        val kept = keeper(folderId) ?: run {
            report("the queue of changes from the phone could not be read; nothing is removed", null)
            return emptySet()
        }
        val done = try {
            catalogue.remove(folderId, requested, selection, kept)
        } catch (e: Exception) {
            report("remove local copies under a deselected root", e)
            emptySet()
        }
        discard(folderId) { it.isAtOrUnderAny(requested) && !kept(it) }
        if (done.size < requested.size) report("a deselected copy could not be deleted", null)
        selection.endRemovals(folderId, serving.filterKeys { it in done })
        return done
    }

    /**
     * At start, before any transfer: repeats every journalled removal, then deletes untracked
     * copies of [folderIds] that are not kept (a deselected file published just before the
     * process died). The second step needs an intact selection. False if a deletion failed.
     */
    fun recover(folderIds: Collection<String> = emptyList()): Boolean {
        val journalled = selection.removals().entries.fold(true) { ok, (folderId, roots) ->
            finishAll(folderId, roots).size == roots.size && ok
        }
        if (!selection.intact) return journalled
        return folderIds.fold(journalled) { ok, folderId ->
            val kept = keeper(folderId) ?: return@fold false
            val swept = try {
                catalogue.removeUntracked(folderId, kept)
            } catch (e: Exception) {
                report("remove untracked copies at start", e)
                false
            }
            swept && ok
        }
    }

    fun removeFolderData(folderId: String): Boolean = try {
        val target = catalogue.targetDirectory(folderId)
        if (Files.isSymbolicLink(target.toPath())) Files.delete(target.toPath())
        if (!catalogue.remove(folderId, "", selection) { false }) {
            false
        } else {
            val names = staging.stagedFiles(target).filter { it.folderId == folderId }.map { it.name }
            if (staging.discardStaged(target, folderId, names, orphans = true).isNotEmpty()) {
                false
            } else {
                catalogue.dropFolder(folderId)
                true
            }
        }
    } catch (e: Exception) {
        report("remove folder data", e)
        false
    }

    /**
     * Discards the folder's staged parts that are no longer selected, after their batch stopped. While
     * the selection is lost, only what the user turns off goes ([finish]).
     */
    fun discardUnkept(folderId: String) {
        if (selection.lost.value) return
        val kept = keeper(folderId) ?: return
        discard(folderId) { !kept(it) }
    }

    /**
     * At the end of a session: discards staged parts that are not selected or whose file is
     * explicitly deleted in the index, and parts no bitmap names. A file missing from the
     * index keeps its part, since the index may be incomplete. While the selection is lost, no
     * part goes for not being selected.
     */
    fun sweep(folderId: String, tombstoned: (List<String>) -> Set<String>) {
        val selected = keeper(folderId) ?: return
        val kept = if (selection.lost.value) { _ -> true } else selected
        val staged = list(folderId) ?: return
        val names = staged.map { it.name }
        val deleted = if (names.isEmpty()) emptySet() else tombstoned(names)
        val discard = sweepNames(staged, kept, deleted)
        try {
            staging.discardStaged(catalogue.targetDirectory(folderId), folderId, discard, orphans = true)
        } catch (e: Exception) {
            report("discard staged parts at the end of a session", e)
        }
    }

    private fun list(folderId: String): List<StagedFile>? = try {
        staging.stagedFiles(catalogue.targetDirectory(folderId)).filter { it.folderId == folderId }
    } catch (e: Exception) {
        report("list staged parts", e)
        null
    }

    private fun discard(folderId: String, matches: (String) -> Boolean) {
        val names = list(folderId)?.map { it.name }?.filter(matches) ?: return
        if (names.isEmpty()) return
        try {
            staging.discardStaged(catalogue.targetDirectory(folderId), folderId, names, orphans = false)
        } catch (e: Exception) {
            report("discard staged parts", e)
        }
    }

    companion object {
        /** The session-end policy: unselected or explicitly deleted names go; busy ones stay. */
        fun sweepNames(staged: List<StagedFile>, isKept: (String) -> Boolean, tombstoned: Set<String>): List<String> =
            staged.filter { !it.busy && (!isKept(it.name) || it.name in tombstoned) }.map { it.name }
    }
}
