package app.avoska.diagnostics

import app.avoska.engine.DeviceIds
import app.avoska.open.MimeTypes
import java.io.BufferedReader
import java.time.Instant
import java.util.ArrayDeque

internal const val LOG_LIMIT = 128 * 1024
internal const val CRASH_LIMIT = 64 * 1024
internal const val REPORT_LIMIT = 256 * 1024
internal const val TRUNCATED = "[truncated]"

/** Free text is only accepted for labels and platform version metadata. */
internal object DiagnosticText {
    private val endpoint = Regex(
        """(?i)(?:[a-z][a-z0-9+.-]*://|stuns?:)[^\s\p{Z}\p{C}<>"']+|(?:[a-z0-9-]+(?:\.[a-z0-9-]+)+|\[[0-9a-f:.]+]):\d{1,5}\b""",
    )
    private val credential = Regex(
        """(?i)(?:api[ _-]?key|x-api-key|(?:private|access|secret)[ _-]?key|(?:folder[ _-]?|encryption[ _-]?)?password|authorization|token)["']?\s*[:=]""",
    )
    private val privateKey = Regex("""(?i)-----BEGIN [^-]*PRIVATE KEY-----""")
    private val controls = Regex("""[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]""")

    fun field(value: String): String {
        val text = stripEndpoints(value)
        if (credential.containsMatchIn(text) || privateKey.containsMatchIn(text)) return "[redacted]"
        val label = DeviceIds.shortenIn(text).replace(controls, " ")
        val length = label.codePointCount(0, label.length).coerceAtMost(256)
        return label.substring(0, label.offsetByCodePoints(0, length))
    }

    private fun stripEndpoints(text: String): String = endpoint.replace(text) { match ->
        val suffix = match.value.takeLastWhile { it in ".,;!?)]}" }
        "[endpoint omitted]$suffix"
    }

    fun shortId(id: String): String = id.take(7).ifEmpty { "unknown" }

    fun file(path: String, size: Long): String =
        "${if (MimeTypes.isVideo(path)) "video" else "document"}, $size bytes"

    // logcat threadtime with the epoch modifier. Wrapped messages lack a new entry header.
    private val logLine = Regex("""\s*(\d{1,12})\.\d+\s+\d+\s+\d+\s+[VDIWEF]\s+(AvoskaUi|AvoskaDiag)\s*:\s+(.*)""")

    fun logs(reader: BufferedReader, since: Instant, limit: Int = LOG_LIMIT): String {
        val lines = ArrayDeque<Pair<String, Int>>()
        val capacity = limit - TRUNCATED.length - 1
        var bytes = 0
        var truncated = false
        reader.lineSequence().forEach { raw ->
            val entry = logLine.matchEntire(raw) ?: return@forEach
            val second = entry.groupValues[1].toLong()
            if (second < since.epochSecond) return@forEach
            val message = stripEndpoints(entry.groupValues[3])
            if (credential.containsMatchIn(message) || privateKey.containsMatchIn(message)) return@forEach
            val line = "${Instant.ofEpochSecond(second)} ${entry.groupValues[2]}: ${DeviceIds.shortenIn(message)}\n"
            val size = line.toByteArray().size
            if (size > capacity) {
                truncated = true
                return@forEach
            }
            while (bytes + size > capacity) {
                bytes -= lines.removeFirst().second
                truncated = true
            }
            lines.addLast(line to size)
            bytes += size
        }
        return buildString {
            if (truncated) appendLine(TRUNCATED)
            lines.forEach { append(it.first) }
        }
    }

    private val goroutine = Regex(
        """goroutine (\d+)(?: gp=0x[0-9a-f]+ m=(?:nil|-?\d+ mp=0x[0-9a-f]+))? \[([a-zA-Z ,0-9()]+)]:""",
    )
    private val frame = Regex(
        """((?:created by )?[\w./*()\[\]·-]+?)(?:\([^()]*\)| in goroutine \d+)?""",
    )
    private val source = Regex(
        """\s+[^\s]+/([\w.-]+\.go):(\d+)(?: \+0x[0-9a-f]+)?(?: (?:fp|sp|pc)=0x[0-9a-f]+)*""",
    )

    /** Keep Go frame symbols and line numbers. Panic strings and argument values are arbitrary. */
    fun crash(raw: String): String = buildString {
        var inStack = false
        var pendingSymbol: String? = null
        raw.lineSequence().forEach { line ->
            val thread = goroutine.matchEntire(line)
            val location = source.matchEntire(line)
            when {
                line.startsWith("panic:") -> appendLine("panic: [message omitted]")
                line.startsWith("fatal error:") -> appendLine("fatal error: [message omitted]")
                line == "runtime stack:" -> {
                    inStack = true
                    pendingSymbol = null
                    appendLine(line)
                }
                thread != null -> {
                    inStack = true
                    pendingSymbol = null
                    appendLine("goroutine ${thread.groupValues[1]} [${thread.groupValues[2]}]:")
                }
                inStack && location != null && pendingSymbol != null -> {
                    appendLine(DeviceIds.shortenIn(checkNotNull(pendingSymbol)))
                    appendLine("  ${DeviceIds.shortenIn(location.groupValues[1])}:${location.groupValues[2]}")
                    pendingSymbol = null
                }
                inStack -> pendingSymbol = frame.matchEntire(line)?.groupValues?.get(1)
            }
        }
    }

    /** Keep whole UTF-8 lines and leave room for the omission marker. */
    fun bounded(lines: Sequence<String>, limit: Int): String = buildString {
        var remaining = limit - TRUNCATED.length - 1
        for (line in lines) {
            remaining -= line.toByteArray().size + 1
            if (remaining < 0) {
                appendLine(TRUNCATED)
                break
            }
            appendLine(line)
        }
    }
}
