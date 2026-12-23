package app.avoska.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class OpenRequestsTest {
    @Test
    fun aNameIsShortOnOneLineAndWithoutHiddenOrDirectionCharacters() {
        assertEquals("Home PC", computerName("Home PC"))
        assertEquals("Büro 🏠", computerName("Büro 🏠"))
        assertEquals("Home PC", computerName("  Home\n\t PC \u2028"))
        // Right-to-left override and zero-width characters.
        assertEquals("exe.photo", computerName("\u202Eexe.\u200Bphoto\u2066"))
        assertEquals("", computerName(" \u200B\u202E\n"))
        val long = computerName("🏠".repeat(500))
        assertEquals(COMPUTER_NAME_LENGTH, long.codePointCount(0, long.length))
        assertEquals("🏠".repeat(COMPUTER_NAME_LENGTH - 1) + "…", long)
        assertEquals("a".repeat(COMPUTER_NAME_LENGTH), computerName("a".repeat(COMPUTER_NAME_LENGTH)))
    }
}
