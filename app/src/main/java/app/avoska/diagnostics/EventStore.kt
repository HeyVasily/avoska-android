package app.avoska.diagnostics

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Duration

internal data class DiagnosticEvent(val millis: Long, val tag: String, val message: String)

/**
 * The app's diagnostic events in [file], oldest first, one per line. It keeps the last 7 days and
 * at least the newest 1000 events, up to 10,000. Not thread-safe: [DiagnosticLog] calls it from one thread.
 */
internal class EventStore(private val file: File, private val nowMillis: () -> Long = System::currentTimeMillis) {
    /** Lines in [file], or null before the first write of this process. */
    private var lines: Int? = null

    fun append(event: DiagnosticEvent) {
        // One line per event, and no credentials or full device IDs on disk.
        val message = DiagnosticRedactor.generic.line(event.message) ?: return
        val count = lines?.takeIf { it < MAX_EVENTS + COMPACT_EVERY } ?: compact()
        file.appendText("${event.millis}\t${event.tag}\t$message\n")
        lines = count + 1
    }

    fun read(): List<DiagnosticEvent> {
        val recent = stored().takeLast(MAX_EVENTS)
        val cutoff = nowMillis() - MAX_AGE.toMillis()
        return recent.filterIndexed { index, event -> index >= recent.size - MIN_EVENTS || event.millis >= cutoff }
    }

    private fun stored(): List<DiagnosticEvent> = if (!file.exists()) emptyList() else file.readLines().mapNotNull { line ->
        val (millis, tag, message) = line.split('\t', limit = 3).takeIf { it.size == 3 } ?: return@mapNotNull null
        millis.toLongOrNull()?.let { DiagnosticEvent(it, tag, message) }
    }

    /** Rewrites the file without expired events. Returns how many are left. */
    private fun compact(): Int {
        val kept = read()
        val temp = File(file.path + ".tmp")
        temp.bufferedWriter().use { out -> kept.forEach { out.write("${it.millis}\t${it.tag}\t${it.message}\n") } }
        Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        return kept.size
    }

    private companion object {
        val MAX_AGE: Duration = Duration.ofDays(7)
        const val MIN_EVENTS = 1_000
        const val MAX_EVENTS = 10_000
        const val COMPACT_EVERY = 1_000
    }
}
