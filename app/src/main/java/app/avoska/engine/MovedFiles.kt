package app.avoska.engine

import android.util.Log
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.LogNotice
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Brings back to the library the files that a deletion cut short left in Syncthing's folders. A
 * deletion moves its files there for Syncthing's scan. This runs before the [Catalogue] is read,
 * which drops the row of a missing file. With a file that cannot go back the app starts all the
 * same, and the next start tries again; until then the bridge starts no Syncthing. It also runs
 * after each session, for a change whose end failed. A file that computers deleted or replaced
 * meanwhile does not come back. [catalogue] is the saved catalogue.
 */
internal fun bringMovedFilesBack(process: SyncthingProcess, home: File, changes: List<PhoneChange>, catalogue: File) {
    // Without a journal nothing was moved, and the native library need not load yet.
    if (!File(home, CHANGE_JOURNAL).exists()) return
    try {
        process.restoreMoved(home, movesOf(changes, catalogue).toString())
    } catch (e: Exception) {
        // The bridge's message can hold a path: it stays out of the event log.
        runCatching { Log.e("AvoskaEngine", "Could not bring back the files of a deletion", e) }
        DiagnosticLog.error("bringing back the files of a deletion", e, LogNotice(LogNotice.Kind.NOT_PUT_BACK))
    }
}

/**
 * What the queue and the [catalogue] say about the files of a deletion that began, for a journal
 * that cannot be read. The bridge moves no file whose content it cannot check.
 */
private fun movesOf(changes: List<PhoneChange>, catalogue: File): JsonArray {
    val deletions = changes.filter { it.kind == PhoneChange.Kind.DELETE && it.attempted }
    val saved = if (deletions.isEmpty()) emptyMap() else runCatching { Catalogue.saved(catalogue) }.getOrDefault(emptyMap())
    return JsonArray(deletions.map { change ->
        val dir = folderDirName(change.folderId)
        val rows = saved[change.folderId].orEmpty().associateBy { it.name }
        JsonObject(
            mapOf(
                "dir" to JsonPrimitive("$FOLDERS_DIR/$dir"),
                "moved" to JsonArray(
                    change.moves.map { (path) ->
                        JsonObject(
                            mapOf("path" to JsonPrimitive(path), "source" to JsonPrimitive("$LIBRARY_DIR/$dir/$path")) +
                                rows[path]?.let(::contentOf).orEmpty(),
                        )
                    },
                ),
            ),
        )
    })
}

private fun contentOf(row: FileIdentity): Map<String, JsonPrimitive> {
    val time = runCatching { ChronoUnit.NANOS.between(Instant.EPOCH, Instant.parse(row.modTime)) }.getOrDefault(0)
    return mapOf("size" to JsonPrimitive(row.size), "time" to JsonPrimitive(time), "blocksHash" to JsonPrimitive(row.blocksHash))
}

/** The bridge's record of a running change, in Syncthing's home. */
private const val CHANGE_JOURNAL = "phone-change.json"

/** Syncthing's folders and the library, beside Syncthing's home: a deletion renames between them. */
internal const val FOLDERS_DIR = "folders"
internal const val LIBRARY_DIR = "library"
