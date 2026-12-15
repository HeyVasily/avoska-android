package app.avoska.diagnostics

import app.avoska.engine.RestHttpError
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferResult
import app.avoska.open.MimeTypes
import java.time.Instant
import java.util.ArrayDeque

internal const val LOG_LIMIT = 128 * 1024
internal const val CRASH_LIMIT = 64 * 1024
internal const val REPORT_LIMIT = 256 * 1024
internal const val TRUNCATED = "[truncated]"

/** Free text is only accepted for labels and platform version metadata. */
internal object DiagnosticText {
    /** Delimits a [field]: a private-use character, removed wherever a message is shown. */
    const val FIELD = '\uE000'

    /** [value] inside a log message, so that redacting it leaves the words around it. */
    fun field(value: String): String = "$FIELD${plain(value)}$FIELD"

    /** [message] as people read it. */
    fun plain(message: String): String = message.replace(FIELD.toString(), "")

    fun shortId(id: String): String = when {
        id.isEmpty() -> "unknown"
        id.length <= 7 -> "[device ID omitted]"
        else -> id.take(7)
    }

    fun file(path: String, size: Long): String =
        "${if (MimeTypes.isVideo(path)) "video" else "document"}, $size bytes"

    /** The type of [error]; its message can hold paths and addresses. */
    fun reason(error: Exception): String =
        error.javaClass.simpleName + (error as? RestHttpError)?.let { " HTTP ${it.status}" }.orEmpty()

    fun transfer(kind: SyncKind?): String = when (kind) {
        SyncKind.SYNC -> "Sync"
        SyncKind.SINGLE_DOWNLOAD -> "Download now"
        SyncKind.UPDATE -> "Automatic sync"
        null -> "Transfer"
    }

    fun pause(reason: TransferPause): String = when (reason) {
        TransferPause.USER -> "by the user"
        TransferPause.NETWORK -> "no allowed network"
        TransferPause.OFFLINE -> "Offline mode is on"
    }

    /** How a transfer ended. [problem] is the cause of a failure that [result] does not name. */
    fun outcome(kind: SyncKind?, result: TransferResult, problem: String? = null): String {
        val end = when (result) {
            is TransferResult.Finished -> "finished, files downloaded: ${result.files}"
            is TransferResult.Paused -> "paused: ${pause(result.reason)}"
            is TransferResult.Failed -> when (result.reason) {
                SyncFailure.CONNECTION_LOST -> "failed: no connection to a computer"
                SyncFailure.OUT_OF_SPACE -> "failed: not enough free space"
                SyncFailure.OTHER -> "failed: ${problem ?: "unexpected error"}"
            }
            TransferResult.Stopped -> "stopped"
            is TransferResult.Continued -> "used its time, the rest continues in a new run"
            TransferResult.Unreachable -> "ended: no computer with files to download connected in time"
            TransferResult.Busy -> "not started: another transfer is running or waiting"
        }
        return "${transfer(kind)} $end"
    }

    fun logs(
        events: List<DiagnosticEvent>,
        since: Instant,
        limit: Int = LOG_LIMIT,
        redactor: DiagnosticRedactor = DiagnosticRedactor.generic,
    ): String {
        val lines = ArrayDeque<Pair<String, Int>>()
        val capacity = limit - TRUNCATED.length - 1
        var bytes = 0
        var truncated = false
        events.forEach { event ->
            if (event.millis < since.toEpochMilli()) return@forEach
            val message = redactor.event(event.message)?.let(::plain) ?: return@forEach
            val line = "${Instant.ofEpochSecond(event.millis / 1000)} ${event.tag}: $message\n"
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
                    val symbol = DiagnosticRedactor.generic.line(checkNotNull(pendingSymbol))
                    val file = DiagnosticRedactor.generic.line(location.groupValues[1])
                    appendLine(symbol ?: "[redacted]")
                    appendLine("  ${file ?: "[redacted]"}:${location.groupValues[2]}")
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
