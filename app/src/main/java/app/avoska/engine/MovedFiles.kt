package app.avoska.engine

import android.util.Log
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.LogNotice
import java.io.File

/**
 * Brings back to the library the files that a deletion cut short left in Syncthing's folders. A
 * deletion moves its files there for Syncthing's scan. This runs right before the [Catalogue] is
 * read, which drops the row of a missing file, and off the main thread, since a file that a computer
 * changed meanwhile is read whole. With a file that cannot go back, or a journal that
 * cannot be read, the app starts all the same, and the next start tries again; until then the bridge
 * starts no Syncthing. It also runs after each session, for a change whose end failed. A file that
 * computers deleted or replaced meanwhile does not come back.
 */
internal fun bringMovedFilesBack(process: SyncthingProcess, home: File) {
    // Without a journal nothing was moved, and the native library need not load yet.
    if (!File(home, CHANGE_JOURNAL).exists()) return
    try {
        process.restoreMoved(home)
    } catch (e: Exception) {
        // The bridge's message can hold a path: it stays out of the event log.
        runCatching { Log.e("AvoskaEngine", "Could not bring back the files of a deletion", e) }
        DiagnosticLog.error("bringing back the files of a deletion", e, LogNotice(LogNotice.Kind.NOT_PUT_BACK))
    }
}

/** The bridge's record of a running change, in Syncthing's home. */
private const val CHANGE_JOURNAL = "phone-change.json"
