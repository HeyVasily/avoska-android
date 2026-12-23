package app.avoska.engine

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
    fun aNameThatShowsNothingIsEmptyAndFallsBackToTheId() {
        listOf("\u3164", "\u115F\u1160", "\uFFA0", "\u2800\u2800", "\uFE0F", "\u200D\u200C", "\u3164\u200D").forEach { blank ->
            assertEquals("", computerName(blank))
            val pending = parsePendingDevices(JsonObject(mapOf("NEW1234-REST" to JsonObject(mapOf("name" to JsonPrimitive(blank))))))
            assertEquals("NEW1234", pending.single().name)
        }
        assertEquals("Home PC", computerName("\u2800Home\u3164\u3164PC"))
    }

    @Test
    fun joinedEmojiAndPersianSpellingStay() {
        listOf("👩\u200D💻 laptop", "❤️\u200D🔥", "👩🏽\u200D💻", "\u0645\u06CC\u200C\u062E\u0648\u0627\u0647\u0645").forEach {
            assertEquals(it, computerName(it))
        }
        // Without a use a joiner only hides.
        assertEquals("Home PC", computerName("Ho\u200Dme\u200C PC\u200D"))
        assertEquals("👩\u200D", computerName("👩\u200D\u200D\u200C"))
    }

    @Test
    fun aNameIsCutBetweenWholeCharacters() {
        val coder = "👩\u200D💻"
        assertEquals(coder.repeat(21), shortened(coder.repeat(30)))
        assertEquals(coder.repeat(21) + "…", computerName(coder.repeat(30)))
        assertEquals("a" + coder.repeat(20) + "…", computerName("a" + coder.repeat(30)))
        assertEquals("🏠".repeat(COMPUTER_NAME_LENGTH), shortened("🏠".repeat(COMPUTER_NAME_LENGTH) + "x"))
        assertEquals("e\u0301".repeat(32), shortened("e\u0301".repeat(40)))
        val marks = "e" + "\u0301".repeat(500)
        assertEquals(marks.take(COMPUTER_NAME_LENGTH), shortened(marks))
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
