package app.avoska.engine

import android.util.AtomicFile
import android.util.Log
import app.avoska.diagnostics.CRASH_LIMIT
import app.avoska.diagnostics.DiagnosticText
import app.avoska.diagnostics.TRUNCATED
import app.avoska.syncthing.bridge.Bridge
import java.io.File
import java.io.IOException

/**
 * Keeps the trace of a fatal Go error. gomobile copies Go's stderr to logcat through a pipe that
 * a goroutine drains, so a panic can end the process before its trace reaches logcat. The Go
 * runtime also writes the trace to a file. The next start retains a sanitized copy for diagnostics
 * before the runtime opens its output file for the new process.
 */
internal object GoCrashLog {
    const val TAG = "AvoskaGoCrash"
    private const val LAST_TRACE = "last-go-crash.txt"

    /** Once per process, before Syncthing starts. */
    fun install(file: File) {
        try {
            archive(file)
            Bridge.setCrashOutput(file.absolutePath)
        } catch (e: Exception) {
            Log.w(TAG, "could not set up the Go crash output", e)
        }
    }

    fun lastTrace(directory: File): String = try {
        AtomicFile(File(directory, LAST_TRACE)).openRead().use {
            it.readNBytes(CRASH_LIMIT).toString(Charsets.UTF_8)
        }
    } catch (_: IOException) {
        ""
    }

    private fun archive(file: File) {
        if (file.length() == 0L) return
        val raw = file.inputStream().use { it.readNBytes(CRASH_LIMIT + 1) }
        val prefix = if (raw.size > CRASH_LIMIT) {
            raw.copyOf(CRASH_LIMIT).toString(Charsets.UTF_8).substringBeforeLast('\n', "")
        } else {
            raw.toString(Charsets.UTF_8)
        }
        val trace = DiagnosticText.crash(prefix).ifEmpty { "Go crash recorded; stack unavailable.\n" }
        val lines = trace.trimEnd().lineSequence().let {
            if (raw.size > CRASH_LIMIT) it + sequenceOf(TRUNCATED) else it
        }
        val bounded = DiagnosticText.bounded(lines, CRASH_LIMIT)
        val archive = AtomicFile(File(file.parentFile, LAST_TRACE))
        val output = archive.startWrite()
        try {
            output.write(bounded.toByteArray())
            archive.finishWrite(output)
        } catch (e: IOException) {
            archive.failWrite(output)
            throw e
        }
        Log.e(TAG, "The previous run ended with a Go crash:")
        bounded.lineSequence().filter { it.isNotEmpty() }.forEach { Log.e(TAG, it) }
    }
}
