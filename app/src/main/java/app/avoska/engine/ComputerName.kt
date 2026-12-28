package app.avoska.engine

/** The longest name of a computer, in Unicode characters. */
internal const val COMPUTER_NAME_LENGTH = 64

/** Letters and symbols that Unicode does not call spaces and that show nothing. */
private val BLANK = setOf(0x115F, 0x1160, 0x2800, 0x3164, 0xFFA0)

/** Zero-width non-joiner and joiner: part of the spelling in Persian and Indic scripts and of joined emoji. */
private val JOINERS = 0x200C..0x200D

/** What a reader sees as one character, such as a letter with its accents or a joined emoji. */
private val WHOLE_CHARACTER = Regex("\\X")

/**
 * The name of a computer as the app shows it. A computer chooses its own name, also one the phone
 * does not know, so the name stays on one line, short, and without characters that are invisible
 * or change the direction of the text around it. A joiner stays after a character beyond ASCII,
 * where it has a use. Syncthing holds the names computers gave and those the user typed alike, so
 * there is one rule for both. Empty when nothing visible is left.
 */
internal fun computerName(text: String): String {
    val shown = StringBuilder()
    var previous = 0
    text.codePoints().forEach { char ->
        val kept = when {
            char in JOINERS -> char.takeIf { previous > 0x7F && previous !in JOINERS }
            char in BLANK -> ' '.code
            else -> when (Character.getType(char).toByte()) {
                Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED -> null
                Character.CONTROL, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SPACE_SEPARATOR -> ' '.code
                else -> char
            }
        }
        if (kept != null) {
            shown.appendCodePoint(kept)
            previous = kept
        }
    }
    val name = shown.trim().replace(Regex(" +"), " ")
    if (name.codePoints().noneMatch(::isVisible)) return ""
    if (name.codePointCount(0, name.length) <= COMPUTER_NAME_LENGTH) return name
    return shortened(name, COMPUTER_NAME_LENGTH - 1).trimEnd() + "…"
}

/** Marks and joiners show only on another character; among the marks are variation selectors, which never show. */
private fun isVisible(char: Int) = char !in JOINERS && char != ' '.code && when (Character.getType(char).toByte()) {
    Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.COMBINING_SPACING_MARK -> false
    else -> true
}

/** At most [limit] Unicode characters of [text], without cutting what a reader sees as one character. */
internal fun shortened(text: String, limit: Int = COMPUTER_NAME_LENGTH): String {
    if (text.codePointCount(0, text.length) <= limit) return text
    val end = WHOLE_CHARACTER.findAll(text).map { it.range.last + 1 }
        .takeWhile { text.codePointCount(0, it) <= limit }.lastOrNull()
    // One character with more marks than fit has no better place to end.
    return text.substring(0, end ?: text.offsetByCodePoints(0, limit))
}
