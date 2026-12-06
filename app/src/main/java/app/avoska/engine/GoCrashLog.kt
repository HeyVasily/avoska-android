package app.avoska.engine

import android.util.Log
import app.avoska.syncthing.bridge.Bridge
import java.io.File

/**
 * Keeps the trace of a fatal Go error. gomobile copies Go's stderr to logcat through a pipe that
 * a goroutine drains, so a panic can end the process before its trace reaches logcat. The Go
 * runtime also writes the trace to [file]; the next start writes it to logcat and deletes it.
 */
internal object GoCrashLog {
    const val TAG = "AvoskaGoCrash"

    /** Once per process, before Syncthing starts. */
    fun install(file: File) {
        try {
            report(file)
            Bridge.setCrashOutput(file.absolutePath)
        } catch (e: Exception) {
            Log.w(TAG, "could not set up the Go crash output", e)
        }
    }

    private fun report(file: File) {
        val trace = if (file.length() > 0) file.readText() else ""
        if (trace.isNotEmpty()) {
            Log.e(TAG, "The previous run ended with a Go crash:")
            // Logcat truncates long entries; one entry per line keeps the whole trace.
            trace.lineSequence().filter { it.isNotEmpty() }.forEach { Log.e(TAG, it) }
        }
        file.delete()
    }
}
