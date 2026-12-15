package app.avoska.diagnostics

import app.avoska.engine.DeviceIds
import app.avoska.engine.EngineStatus
import app.avoska.engine.NetworkServers

/** Check for credentials before replacing overlapping spans in normalized diagnostic text. */
internal class DiagnosticRedactor(
    deviceIds: Iterable<String> = emptyList(),
    serverValues: Iterable<String> = emptyList(),
) {
    private val ids = deviceIds.flatMap(DeviceIds::spellings).map(::normalize).filter(String::isNotEmpty).toSet()
    private val servers = serverValues.map(::normalize).filter(String::isNotEmpty).toSet()

    fun label(value: String): String = line(value)?.takeCodePoints(256) ?: "[redacted]"

    /**
     * A log message. Each [DiagnosticText.field] is redacted on its own and the app's text around it
     * stays; without fields the whole message is redacted. Null means it contains credentials.
     */
    fun event(message: String): String? {
        val parts = message.split(DiagnosticText.FIELD)
        if (parts.size == 1) return line(message)
        return parts.mapIndexed { index, part -> if (index % 2 == 0) whitespace.replace(part, " ") else label(part) }
            .joinToString(DiagnosticText.FIELD.toString())
            .takeUnless { credential.containsMatchIn(DiagnosticText.plain(it)) }
    }

    /** A null result means the whole field or log message contains credentials. */
    fun line(value: String, endpointTokens: Boolean = true): String? {
        val text = normalize(value)
        if (credential.containsMatchIn(text) || privateKey.containsMatchIn(text)) return null

        val spans = mutableListOf<Span>()
        if (endpointTokens) {
            for (token in words.findAll(text)) {
                if ("://" in token.value || '@' in token.value || hostPort.containsMatchIn(token.value)) {
                    spans += Span(token.range.first, token.range.last + 1, endpoint = true)
                }
            }
        }
        for (server in servers) spans.addMatches(text, server, endpoint = true)
        for (run in base32Runs.findAll(text)) {
            val valueWithoutTrailingSeparators = run.value.trimEnd(' ', '-')
            if (valueWithoutTrailingSeparators.count { it != ' ' && it != '-' } >= 52) {
                val start = run.range.first
                spans += Span(start, start + valueWithoutTrailingSeparators.length)
            }
        }
        for (id in ids) spans.addMatches(text, id, endpoint = false, whole = compactLength(id) <= 7)
        if (spans.isEmpty()) return text

        // Leave a marker for removed endpoints so neighboring groups cannot join into an ID.
        spans.sortBy { it.start }
        return buildString {
            var end = 0
            var current = spans.first()
            for (next in spans.drop(1)) {
                if (next.start < current.end) {
                    current = Span(
                        current.start, maxOf(current.end, next.end), current.endpoint || next.endpoint, current.whole || next.whole,
                    )
                } else {
                    append(text, end, current.start)
                    append(current.replacement(text))
                    end = current.end
                    current = next
                }
            }
            append(text, end, current.start)
            append(current.replacement(text))
            append(text, current.end, text.length)
        }
    }

    /** [whole]: it covers a known ID too short to keep a prefix of, also after a merge. */
    private data class Span(val start: Int, val end: Int, val endpoint: Boolean = false, val whole: Boolean = false) {
        fun replacement(text: String): String {
            if (endpoint) return "[endpoint omitted]"
            val id = text.substring(start, end)
            return if (whole || compactLength(id) <= 7) "[device ID omitted]" else compact(id).takeCodePoints(7) + "…"
        }
    }

    private fun MutableList<Span>.addMatches(text: String, value: String, endpoint: Boolean, whole: Boolean = false) {
        var start = text.indexOf(value, ignoreCase = true)
        while (start >= 0) {
            add(Span(start, start + value.length, endpoint, whole))
            start = text.indexOf(value, start + 1, ignoreCase = true)
        }
    }

    companion object {
        private val whitespace = Regex("""[\p{Cc}\p{Cf}\p{Z}]+""")
        private val words = Regex("[^ ]+")
        private val hostPort = Regex("""[^:]:[0-9]""")
        private val base32Runs = Regex("[A-Za-z2-7][A-Za-z2-7 -]*")
        private val credential = Regex(
            """(?i)(?:api[ _-]?key|x-api-key|(?:private|access|secret)[ _-]?key|(?:folder[ _-]?|encryption[ _-]?)?password|authorization|token)["']?\s*[:=]""",
        )
        private val privateKey = Regex("""(?i)-----BEGIN [^-]*PRIVATE KEY-----""")
        val generic = DiagnosticRedactor()

        private fun compact(id: String): String = id.filterNot { it == ' ' || it == '-' }

        private fun compactLength(id: String): Int = compact(id).let { it.codePointCount(0, it.length) }

        private fun normalize(text: String): String = whitespace.replace(text, " ").trim()

        private fun String.takeCodePoints(limit: Int): String =
            substring(0, offsetByCodePoints(0, codePointCount(0, length).coerceAtMost(limit)))

        fun forState(servers: NetworkServers, vararg states: EngineStatus): DiagnosticRedactor {
            val ids = buildSet {
                for (state in states) {
                    add(state.thisDeviceId)
                    for (device in state.devices) {
                        add(device.id)
                        device.introducedBy?.let(::add)
                    }
                    state.pendingDevices.forEach { add(it.id) }
                    state.pendingOffers.forEach { add(it.deviceId) }
                    for (folder in state.folders) {
                        addAll(folder.deviceIds)
                        addAll(folder.passwordDeviceIds)
                    }
                }
            }
            return DiagnosticRedactor(ids, servers.discovery + servers.relays + servers.stun)
        }
    }
}
