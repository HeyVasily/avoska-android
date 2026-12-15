package app.avoska.engine

import android.util.Log
import app.avoska.diagnostics.CRASH_LIMIT
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.DiagnosticText
import app.avoska.diagnostics.TRUNCATED
import app.avoska.syncthing.bridge.Bridge
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ

/**
 * Keeps the trace of a fatal Go error. gomobile copies Go's stderr to logcat through a pipe that
 * a goroutine drains, so a panic can end the process before its trace reaches logcat. The Go
 * runtime also writes the trace to a file. Each start opens a separate output so a failure
 * to archive an older trace cannot affect the current process's crash capture.
 */
internal object GoCrashLog {
    const val TAG = "AvoskaGoCrash"
    private const val LAST_TRACE = "last-go-crash.txt"
    private val captureName = Regex("""go-crash-(\d+)\.txt""")

    /** Once per process, before Syncthing starts. */
    fun install(directory: File) {
        val captures = captures(directory)
        val pending = captures.firstOrNull { (_, file) -> file.length() > 0 }?.second
        val generation = (captures.firstOrNull()?.first ?: 0L) + 1
        try {
            Bridge.setCrashOutput(File(directory, "go-crash-$generation.txt").absolutePath)
        } catch (e: Exception) {
            Log.w(TAG, "could not set up the Go crash output", e)
        }

        val archived = try {
            if (pending != null) {
                archive(directory, sanitized(pending))
                DiagnosticLog.info("Error: Avoska closed earlier because Syncthing crashed")
            }
            true
        } catch (e: IOException) {
            Log.w(TAG, "could not archive the previous Go crash", e)
            false
        }
        captures.forEach { (_, file) ->
            if (archived || file != pending) file.delete()
        }
    }

    fun lastTrace(directory: File): String = try {
        val pending = captures(directory).firstOrNull { (_, file) -> file.length() > 0 }?.second
        pending?.let(::sanitized) ?: File(directory, LAST_TRACE).inputStream().use {
            it.readNBytes(CRASH_LIMIT).toString(Charsets.UTF_8)
        }
    } catch (_: IOException) {
        ""
    }

    // Generations order crashes even if the device's wall clock moved between starts.
    private fun captures(directory: File): List<Pair<Long, File>> = directory.listFiles().orEmpty()
        .mapNotNull { file ->
            val generation = captureName.matchEntire(file.name)?.groupValues?.get(1)?.toLongOrNull()
            generation?.let { it to file }
        }.sortedByDescending { it.first }

    private fun sanitized(file: File): String {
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
        return DiagnosticText.bounded(lines, CRASH_LIMIT)
    }

    private fun archive(directory: File, trace: String) {
        val temp = File(directory, "$LAST_TRACE.tmp")
        FileOutputStream(temp).use { output ->
            output.write(trace.toByteArray())
            output.fd.sync()
        }
        Files.move(temp.toPath(), File(directory, LAST_TRACE).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        FileChannel.open(directory.toPath(), READ).use { it.force(true) }
        Log.e(TAG, "The previous run ended with a Go crash:")
        trace.lineSequence().filter { it.isNotEmpty() }.forEach { Log.e(TAG, it) }
    }
}
