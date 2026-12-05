package app.avoska.open

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MimeTypesTest {
    private val platform = mapOf("pdf" to "application/pdf", "mkv" to "application/octet-stream", "odd" to "not a type")

    private fun of(name: String) = MimeTypes.of(name, platform::get)

    @Test
    fun everyVideoRowGetsAVideoTypeWhateverThePlatformSays() {
        assertEquals("video/x-matroska", of("Series/Episode 01.MKV"))
        assertEquals("video/mp4", of("a.b.mp4"))
        for (extension in MimeTypes.VIDEO.keys) assertTrue(of("x.$extension").startsWith("video/"))
    }

    @Test
    fun subtitlesThenThePlatformThenAGenericType() {
        assertEquals("application/x-subrip", of("Episode 01.en.srt"))
        assertEquals("text/vtt", of("x.VTT"))
        assertEquals("application/pdf", of("Notes.pdf"))
        assertEquals("application/octet-stream", of("notes"))
        assertEquals("application/octet-stream", of("dir.v2/notes"))
        assertEquals("application/octet-stream", of("x.odd"))
        assertEquals("application/octet-stream", of("x.unknown"))
    }

    @Test
    fun kinds() {
        assertTrue(MimeTypes.isVideo("a/b/c.webm"))
        assertFalse(MimeTypes.isVideo("c.srt"))
        assertTrue(MimeTypes.isSubtitle("c.ass"))
        assertFalse(MimeTypes.isSubtitle("srt"))
    }

    @Test
    fun subtitlesBelongToTheVideoWithTheExactStem() {
        assertTrue(MimeTypes.isSubtitleFor("Movie.mkv", "Movie.srt"))
        assertTrue(MimeTypes.isSubtitleFor("Movie.mkv", "Movie.en.srt"))
        assertTrue(MimeTypes.isSubtitleFor("Movie.2024.mkv", "Movie.2024.de.ass"))
        assertFalse(MimeTypes.isSubtitleFor("Movie.mkv", "Movie 2.srt"))
        assertFalse(MimeTypes.isSubtitleFor("Movie.mkv", "Movies.srt"))
        assertFalse(MimeTypes.isSubtitleFor("Movie.mkv", "Movie.en.forced.srt"))
        assertFalse(MimeTypes.isSubtitleFor("Movie.mkv", "Movie.txt"))
    }
}
