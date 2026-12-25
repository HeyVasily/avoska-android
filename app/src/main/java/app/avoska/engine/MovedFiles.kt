package app.avoska.engine

import android.util.Log
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.LogNotice
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * Brings back to the library the files that a deletion cut short left in Syncthing's folders. A
 * deletion moves its files there for Syncthing's scan. This runs before the [Catalogue] is read,
 * which drops the row of a missing file. With a file that cannot go back the app starts all the
 * same, and the next start tries again; until then the bridge starts no Syncthing. It also runs
 * after each session, for a change whose end failed.
 */
internal fun bringMovedFilesBack(process: SyncthingProcess, home: File, changes: List<PhoneChange>) {
    // Without a journal nothing was moved, and the native library need not load yet.
    if (!File(home, CHANGE_JOURNAL).exists()) return
    try {
        process.restoreMoved(home, movesOf(changes).toString())
    } catch (e: Exception) {
        // The bridge's message can hold a path: it stays out of the event log.
        runCatching { Log.e("AvoskaEngine", "Could not bring back the files of a deletion", e) }
        DiagnosticLog.error("bringing back the files of a deletion", e, LogNotice(LogNotice.Kind.NOT_PUT_BACK))
    }
}

/** What the queue says about the files of a deletion that began, for a journal that cannot be read. */
private fun movesOf(changes: List<PhoneChange>) = JsonArray(
    changes.filter { it.kind == PhoneChange.Kind.DELETE && it.attempted }.map { change ->
        val dir = folderDirName(change.folderId)
        JsonObject(
            mapOf(
                "dir" to JsonPrimitive("$FOLDERS_DIR/$dir"),
                "moved" to JsonArray(
                    change.moves.map { (path) ->
                        JsonObject(mapOf("path" to JsonPrimitive(path), "source" to JsonPrimitive("$LIBRARY_DIR/$dir/$path")))
                    },
                ),
            ),
        )
    },
)

/** The bridge's record of a running change, in Syncthing's home. */
private const val CHANGE_JOURNAL = "phone-change.json"

/** Syncthing's folders and the library, beside Syncthing's home: a deletion renames between them. */
internal const val FOLDERS_DIR = "folders"
internal const val LIBRARY_DIR = "library"
