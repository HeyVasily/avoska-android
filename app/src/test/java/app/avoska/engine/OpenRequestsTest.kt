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

    @Test
    fun onlyWhatStillNeedsAnAnswerIsOpen() {
        val config = ConfigSnapshot(
            devices = listOf(ConfigDevice("PC-1", "Home PC"), ConfigDevice("NAS-1", "")),
            folders = listOf(ConfigFolder("films", "Films", "/films", listOf("PC-1"))),
        )
        val stranger = PendingDevice("NEW-1", "Home PC")
        val new = FolderOffer("photos", "Photos", "NAS-1")
        val second = FolderOffer("films", "Films", "NAS-1")
        val requests = openRequests(
            config,
            pending = listOf(stranger, PendingDevice("PC-1", "Home PC")),
            offers = listOf(
                new, second,
                FolderOffer("films", "Films", "PC-1"),
                FolderOffer("removed", "Removed", "PC-1"),
                FolderOffer("photos", "Photos", "GONE-1"),
            ),
            removedFolders = setOf("removed"),
        )
        assertEquals(OpenRequests(listOf(stranger), listOf(new, second), mapOf("PC-1" to "Home PC", "NAS-1" to "NAS")), requests)
    }
}
