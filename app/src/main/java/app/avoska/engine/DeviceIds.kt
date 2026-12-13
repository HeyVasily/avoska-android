package app.avoska.engine

/**
 * Syncthing device IDs: 52 base32 characters plus a Luhn mod 32 check character after each
 * 13, written as 8 groups of 7 separated by dashes.
 */
object DeviceIds {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private const val CHUNK = 13
    private val lineBreak = Regex("""[\r\n\u000B\u000C\u0085\u2028\u2029]""")
    private val horizontalWhitespace = Regex("""[\t\p{Zs}]+""")
    private val edgePunctuation = Regex("""^\p{P}+|\p{P}+$""")
    private val idToken = Regex("""[A-Za-z2-7]{56}|[A-Za-z2-7]{7}(?:-[A-Za-z2-7]{7}){7}""")
    private val groupToken = Regex("""[A-Za-z2-7]{7}""")

    /** Returns the ID in canonical form, or null if [input] is not a valid device ID. */
    fun normalize(input: String): String? {
        val raw = input.filterNot { it == '-' || it.isWhitespace() }
        if (raw.length != 4 * (CHUNK + 1) || raw.any { it !in ALPHABET && it !in 'a'..'z' }) return null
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

    /** Returns distinct IDs with valid check characters, each found entirely on one line. */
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
