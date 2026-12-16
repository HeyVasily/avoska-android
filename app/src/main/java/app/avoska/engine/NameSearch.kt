package app.avoska.engine

import java.text.Normalizer
import java.util.Locale

/**
 * File name search: [query] matches a name that contains it after both are normalised by [fold],
 * so case and accents do not matter: "e" finds "é", and Cyrillic "\u0435" finds "\u0451". The Cyrillic short i
 * ("\u0439") stays a letter of its own.
 */
class NameSearch(query: String) {
    private val needle = fold(query.trim())

    /** Whether the last segment of [path] contains the query. */
    fun matches(path: String): Boolean = fold(path.substringAfterLast('/')).contains(needle)

    companion object {
        private val MARKS = Regex("\\p{M}+")
        /** NFKD splits the short i into i and a breve; in Russian they are different letters. */
        private val SHORT_I = Regex("([\u0418\u0438])\u0306")

        /**
         * NFKD, combining marks removed except the breve of the Cyrillic short i, then case folded
         * (upper then lower case, so "ß" folds to "ss").
         */
        fun fold(text: String): String {
            val decomposed = SHORT_I.replace(Normalizer.normalize(text, Normalizer.Form.NFKD)) {
                if (it.groupValues[1] == "\u0418") "\u0419" else "\u0439"
            }
            val stripped = MARKS.replace(decomposed, "")
            // Lower case gives a Greek sigma at the end of a word its final form; searches use one.
            return stripped.uppercase(Locale.ROOT).lowercase(Locale.ROOT).replace('\u03c2', '\u03c3')
        }
    }
}
