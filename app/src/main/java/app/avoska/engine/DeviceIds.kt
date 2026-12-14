package app.avoska.engine

/**
 * Syncthing device IDs: 52 base32 characters plus a Luhn mod 32 check character after each
 * 13, written as 8 groups of 7 separated by dashes.
 */
object DeviceIds {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private const val CHUNK = 13
    private const val BASE32_CHAR = "[A-Za-z2-7]"
    private const val GROUP_PATTERN = "$BASE32_CHAR{7}"
    private const val COMPACT_PATTERN = "$BASE32_CHAR{56}"
    private const val DASHED_PATTERN = "$GROUP_PATTERN(?:-$GROUP_PATTERN){7}"
    private const val HORIZONTAL_SPACE = """[\t\p{Zs}]+"""
    private val lineBreak = Regex("""[\r\n\u000B\u000C\u0085\u2028\u2029]""")
    private val horizontalWhitespace = Regex(HORIZONTAL_SPACE)
    private val edgePunctuation = Regex("""^\p{P}+|\p{P}+$""")
    private val idToken = Regex("$COMPACT_PATTERN|$DASHED_PATTERN")
    private val spacedId = Regex("$GROUP_PATTERN(?: $GROUP_PATTERN){7}")
    private val groupToken = Regex(GROUP_PATTERN)
    // A lookahead visits overlapping candidates, so an invalid prefix cannot mask a valid span.
    private val embeddedId = Regex("(?=($DASHED_PATTERN|$GROUP_PATTERN(?:$HORIZONTAL_SPACE$GROUP_PATTERN){7}|$COMPACT_PATTERN))")

    /** Returns the ID in canonical form, or null if [input] is not a valid device ID. */
    fun normalize(input: String): String? {
        val spelling = input.trim()
        if (!idToken.matches(spelling) && !spacedId.matches(spelling)) return null
        val raw = spelling.filterNot { it == '-' || it == ' ' }
        val upper = buildString(raw.length) {
            for (c in raw) append(if (c in 'a'..'z') 'A' + (c - 'a') else c)
        }
        for (i in 0 until 4) {
            val start = i * (CHUNK + 1)
            if (luhnBase32(upper.substring(start, start + CHUNK)) != upper[start + CHUNK]) return null
        }
        return upper.chunked(7).joinToString("-")
    }

    fun isValid(input: String): Boolean = normalize(input) != null

    /** Replace checksum-valid IDs in diagnostic text, including IDs joined to a label. */
    internal fun shortenIn(text: String): String = buildString {
        var end = 0
        for (match in embeddedId.findAll(text)) {
            val span = checkNotNull(match.groups[1])
            val start = span.range.first
            if (start < end) continue
            val id = normalize(horizontalWhitespace.replace(span.value, " ")) ?: continue
            append(text, end, start)
            append(id, 0, 7)
            end = span.range.last + 1
        }
        append(text, end, text.length)
    }

    /** Finds distinct valid IDs in clipboard text, each entirely on one line. */
    fun extract(input: String): Set<String> = buildSet {
        val groups = mutableListOf<String>()
        fun finishGroupRun() {
            if (groups.size == 8) normalize(groups.joinToString(""))?.let { add(it) }
            groups.clear()
        }

        for (line in lineBreak.splitToSequence(input)) {
            for (word in horizontalWhitespace.splitToSequence(line)) {
                val token = edgePunctuation.replace(word, "")
                if (groupToken.matches(token)) {
                    groups.add(token)
                } else {
                    finishGroupRun()
                    if (idToken.matches(token)) normalize(token)?.let { add(it) }
                }
            }
            finishGroupRun()
        }
    }

    private fun luhnBase32(s: String): Char {
        var factor = 1
        var sum = 0
        for (c in s) {
            val addend = factor * ALPHABET.indexOf(c)
            factor = if (factor == 2) 1 else 2
            sum += addend / ALPHABET.length + addend % ALPHABET.length
        }
        return ALPHABET[(ALPHABET.length - sum % ALPHABET.length) % ALPHABET.length]
    }
}
