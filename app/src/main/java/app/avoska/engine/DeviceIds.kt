package app.avoska.engine

/**
 * Syncthing device IDs: 52 base32 characters plus a Luhn mod 32 check character after each
 * 13, written as 8 groups of 7 separated by dashes.
 */
object DeviceIds {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private const val CHUNK = 13
    private val embeddedId = Regex(
        """(?<![\p{L}\p{N}-])(?:[A-Z2-7]{7}(?:[\s-]+[A-Z2-7]{7}){7}|[A-Z2-7]{56})(?![\p{L}\p{N}-])""",
        RegexOption.IGNORE_CASE,
    )

    /** Returns the ID in canonical form, or null if [input] is not a valid device ID. */
    fun normalize(input: String): String? {
        val raw = input.uppercase().filter { it != '-' && it != ' ' && !it.isWhitespace() }
        if (raw.length != 4 * (CHUNK + 1) || raw.any { it !in ALPHABET }) return null
        for (i in 0 until 4) {
            val start = i * (CHUNK + 1)
            if (luhnBase32(raw.substring(start, start + CHUNK)) != raw[start + CHUNK]) return null
        }
        return raw.chunked(7).joinToString("-")
    }

    fun isValid(input: String): Boolean = normalize(input) != null

    /** Returns the distinct checksum-valid IDs in copied text in canonical form. */
    fun extract(input: String): Set<String> {
        normalize(input)?.let { return setOf(it) }
        return buildSet {
            var match = embeddedId.find(input)
            while (match != null) {
                val id = normalize(match.value)
                match = if (id == null) {
                    // A failed candidate can start before a real ID, such as a seven-letter heading.
                    embeddedId.find(input, match.range.first + 1)
                } else {
                    add(id)
                    match.next()
                }
            }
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
