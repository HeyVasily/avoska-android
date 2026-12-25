package app.avoska.diagnostics

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Duration

/** [message] goes into the report; [notice] is for View log only. */
internal data class DiagnosticEvent(val millis: Long, val tag: String, val message: String, val notice: LogNotice? = null)

/**
 * Diagnostic events, oldest first, one per line, in [file] and the older file it last replaced.
 * [read] returns the last 7 days and at least the newest 1000 events, as far as two files of
 * [fileBytes] hold them. Messages are single lines. Not thread-safe: [DiagnosticLog] calls it
 * from one thread.
 */
internal class EventStore(
    private val file: File,
    private val fileBytes: Int = 1024 * 1024,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private class Contents(val bytes: Int, val events: Int, val firstMillis: Long)

    private val older = File(file.path + ".1")

    /** What [file] holds, or null when it has to be read: at first, and after a failed write. */
    private var contents: Contents? = null

    fun append(event: DiagnosticEvent) {
        val head = "${event.millis}\t${event.tag}\t"
        // A message holds no tab, and releases before the notice wrote none after it.
        val notice = event.notice?.let { "\t" + it.encode() }.orEmpty()
        val line = (head + event.message.takeBytes(MAX_EVENT_BYTES - head.length - notice.toByteArray().size - 1) + notice + "\n").toByteArray()
        var now = contents ?: open()
        val full = now.bytes + line.size > fileBytes
        if (full || (now.events >= MIN_EVENTS && now.firstMillis <= nowMillis() - MAX_AGE.toMillis())) {
            // A rename needs no free space, and what stays still covers the promised events.
            Files.move(file.toPath(), older.toPath(), REPLACE_EXISTING)
            now = EMPTY
        }
        contents = null
        FileOutputStream(file, true).use { it.write(line) }
        contents = Contents(now.bytes + line.size, now.events + 1, if (now.events == 0) event.millis else now.firstMillis)
    }

    fun read(): List<DiagnosticEvent> {
        contents = contents ?: open()
        val events = listOf(older, file).filter(File::exists).flatMap { it.useLines { lines -> lines.mapNotNull(::event).toList() } }
        val cutoff = nowMillis() - MAX_AGE.toMillis()
        return events.filterIndexed { index, event -> index >= events.size - MIN_EVENTS || event.millis >= cutoff }
    }

    private fun event(line: String): DiagnosticEvent? {
        val parts = line.split('\t', limit = 4).takeIf { it.size >= 3 } ?: return null
        val (millis, tag, message) = parts
        return millis.toLongOrNull()?.let { DiagnosticEvent(it, tag, message, parts.getOrNull(3)?.let(LogNotice::decode)) }
    }

    /** Reads what [file] holds and cuts off a last line that was not written completely. */
    private fun open(): Contents {
        if (!file.exists()) return EMPTY
        val bytes = file.readBytes()
        val end = bytes.lastIndexOf(NEW_LINE) + 1
        if (end < bytes.size) RandomAccessFile(file, "rw").use { it.setLength(end.toLong()) }
        if (end == 0) return EMPTY
        val first = String(bytes, 0, bytes.indexOf(NEW_LINE)).substringBefore('\t').toLongOrNull()
        return Contents(end, bytes.count { it == NEW_LINE }, first ?: 0L)
    }

    /** The longest start of this text that fits in [limit] bytes of UTF-8. */
    private fun String.takeBytes(limit: Int): String {
        val chars = CharBuffer.wrap(this)
        Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPLACE).encode(chars, ByteBuffer.allocate(limit), true)
        return substring(0, chars.position())
    }

    private companion object {
        val EMPTY = Contents(0, 0, 0L)
        val MAX_AGE: Duration = Duration.ofDays(7)
        const val MIN_EVENTS = 1_000
        /** A full default file holds more than [MIN_EVENTS] of these. */
        const val MAX_EVENT_BYTES = 1_000
        const val NEW_LINE = '\n'.code.toByte()
    }
}
