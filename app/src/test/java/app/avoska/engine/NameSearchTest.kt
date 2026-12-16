package app.avoska.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NameSearchTest {
    private fun finds(query: String, path: String) = NameSearch(query).matches(path)

    @Test
    fun caseAndAccentsDoNotMatter() {
        assertTrue(finds("CONF", "Conference talk.mp4"))
        assertTrue(finds("cafe", "Café.mkv"))
        assertTrue(finds("CAFÉ", "cafe.mkv"))
        assertTrue(finds("strasse", "Straße.pdf"))
        // Cyrillic: "\u0435" (ie) and "\u0451" (io) find each other.
        assertTrue(finds("\u0435\u0436\u0438\u043a", "\u0401\u0436\u0438\u043a \u0432 \u0442\u0443\u043c\u0430\u043d\u0435.mkv"))
        assertTrue(finds("\u0401\u0436\u0438\u043a", "\u0435\u0436\u0438\u043a \u0432 \u0442\u0443\u043c\u0430\u043d\u0435.mkv"))
        // The short i is a letter of its own.
        assertFalse(finds("\u0438\u043e\u0433", "\u0419\u043e\u0433\u0430.mkv"))
        assertFalse(finds("\u0439", "\u0418\u0433\u0440\u0430.mkv"))
        assertTrue(finds("\u0439\u043e\u0433", "\u0419\u043e\u0433\u0430.mkv"))
        assertTrue(finds("\u0419", "\u0438\u0306\u043e\u0433\u0430.mkv"))
        // A Greek sigma at the end of the query also finds one inside a word.
        assertTrue(finds("\u03b4\u03bf\u03c3", "\u0394\u03bf\u03c3\u03b1.mkv"))
        // NFKD also folds compatibility forms: a ligature and a full-width digit.
        assertTrue(finds("file 2", "ﬁle ２.txt"))
        // Precomposed and decomposed forms are the same name.
        assertTrue(finds("e\u0301té", "éte\u0301.mp4"))
    }

    @Test
    fun onlyTheNameIsSearched() {
        assertTrue(finds("talk", "Series/Conference talk.mp4"))
        assertFalse(finds("series", "Series/Conference talk.mp4"))
        assertFalse(finds("keynote", "Conference talk.mp4"))
    }
}
