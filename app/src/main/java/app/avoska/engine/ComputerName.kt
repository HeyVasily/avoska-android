package app.avoska.engine

/** The longest name of a computer, in characters as the user counts them. */
internal const val COMPUTER_NAME_LENGTH = 64

/**
 * The name of a computer as the app shows it. A computer chooses its own name, also one the phone
 * does not know, so the name stays on one line, short, and without characters that are invisible
 * or change the direction of the text around it. Empty when nothing is left.
 */
internal fun computerName(text: String): String {
    val shown = StringBuilder()
    text.codePoints().forEach { char ->
        when (Character.getType(char).toByte()) {
            Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED -> Unit
            Character.CONTROL, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SPACE_SEPARATOR -> shown.append(' ')
            else -> shown.appendCodePoint(char)
        }
    }
    val name = shown.trim().replace(Regex(" +"), " ")
    if (name.codePointCount(0, name.length) <= COMPUTER_NAME_LENGTH) return name
    return name.substring(0, name.offsetByCodePoints(0, COMPUTER_NAME_LENGTH - 1)).trimEnd() + "…"
}
