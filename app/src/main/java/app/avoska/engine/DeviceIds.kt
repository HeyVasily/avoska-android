package app.avoska.engine

import java.math.BigInteger
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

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
    private val punctuation = setOf(
        CharCategory.CONNECTOR_PUNCTUATION, CharCategory.DASH_PUNCTUATION, CharCategory.START_PUNCTUATION,
        CharCategory.END_PUNCTUATION, CharCategory.INITIAL_QUOTE_PUNCTUATION, CharCategory.FINAL_QUOTE_PUNCTUATION,
        CharCategory.OTHER_PUNCTUATION,
    )
    /** What joins two words without a space: all but letters, digits, the dash of an ID and "_". */
    private val joint = Regex("""[^\p{L}\p{M}\p{N}\p{Pc}-]+""")
    private val idToken = Regex("$COMPACT_PATTERN|$DASHED_PATTERN")
    private val spacedId = Regex("$GROUP_PATTERN(?: $GROUP_PATTERN){7}")
    private val groupToken = Regex(GROUP_PATTERN)
    /** An ID retyped with 0, 1, 8 or 9, which it never has. */
    private val mistypedToken = Regex("[A-Za-z0-9]{7}(?:-[A-Za-z0-9]{7}){7}")
    private const val SCAN_LIMIT = 65_536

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

    /** The ID of a device with this certificate (PEM): SHA-256 of its DER form. Null when it is none. */
    fun ofCertificate(pem: String): String? {
        val body = pem.substringAfter("-----BEGIN CERTIFICATE-----", "").substringBefore("-----END CERTIFICATE-----", "")
        val der = runCatching { Base64.getMimeDecoder().decode(body) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        // 256 bits and four zero bits make 52 characters.
        val hash = BigInteger(1, MessageDigest.getInstance("SHA-256").digest(der)).shiftLeft(4)
        val raw = (51 downTo 0).map { ALPHABET[hash.shiftRight(5 * it).toInt() and 31] }.joinToString("")
        return raw.chunked(CHUNK).joinToString("") { it + luhnBase32(it) }.chunked(7).joinToString("-")
    }

    /** Literal variants of an ID already known to the app, for diagnostics redaction. */
    internal fun spellings(id: String): Set<String> = buildSet {
        val compact = horizontalWhitespace.replace(id.replace("-", ""), "")
        val spaced = horizontalWhitespace.replace(id.replace('-', ' '), " ")
        add(id)
        add(compact)
        add(spaced)
        add(spaced.replace(' ', '-'))
        val canonical = normalize(compact)
        if (canonical != null) {
            val legacy = canonical.replace("-", "").chunked(CHUNK + 1).joinToString("") { it.take(CHUNK) }
            add(canonical)
            add(canonical.replace('-', ' '))
            add(legacy)
        }
    }

    /** What [scan] found, in the order of the text: valid IDs with repeats, and the start of each mistyped one. */
    data class Scan(val ids: List<String>, val typos: List<String>)

    /**
     * Finds device IDs in clipboard text, each entirely on one line. A token with the shape of an ID
     * that is none is a typo; any other text, as a hash, is left out. Reads the first 65,536 characters.
     */
    fun scan(input: String): Scan {
        val ids = mutableListOf<String>()
        val typos = mutableListOf<String>()
        fun found(text: String) {
            val id = normalize(text)
            if (id != null) ids.add(id) else typos.add(text.take(7).uppercase(Locale.ROOT))
        }
        val groups = mutableListOf<String>()
        fun finishGroupRun() {
            if (groups.size == 8) found(groups.joinToString(""))
            groups.clear()
        }

        for (line in lineBreak.splitToSequence(input.take(SCAN_LIMIT))) {
            for (word in horizontalWhitespace.splitToSequence(line)) {
                val tokens = joint.splitToSequence(word.trim { it.category in punctuation })
                tokens.forEachIndexed { index, token ->
                    // The groups of one ID are joined by spaces only.
                    if (index > 0) finishGroupRun()
                    if (groupToken.matches(token)) {
                        groups.add(token)
                    } else {
                        finishGroupRun()
                        if (idToken.matches(token) || mistypedToken.matches(token)) found(token)
                    }
                }
            }
            finishGroupRun()
        }
        return Scan(ids, typos)
    }

    /** The start of an ID, which Syncthing's notices show first. */
    fun short(id: String): String = id.substringBefore('-')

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
