package app.avoska.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteFoldersTest {
    private val folders = mapOf("movies" to listOf("PC", "NAS"), "books" to listOf("NAS"))
    private fun config(id: String) = SyncthingEvent("ClusterConfigReceived", device = id)

    @Test
    fun aComputerIsAskedAboutOncePerConfigurationAndForgottenWhenItLeaves() {
        val connected = RemoteFolders().reduce(listOf(config("PC")))
        val question = connected.questions(folders).single()
        assertEquals("PC" to listOf("movies"), question.device to question.folders)
        val paused = connected.with(question, mapOf("movies" to RemoteFolder.PAUSED))
        assertEquals(emptyList<RemoteFolders.Question>(), paused.questions(folders))
        assertEquals(setOf("PC"), paused.computers("movies", RemoteFolder.PAUSED))

        // The computer resumed the folder: the old answer stands until the new one, and a late old one is dropped.
        val changed = paused.reduce(listOf(config("PC")))
        assertEquals(setOf("PC"), changed.computers("movies", RemoteFolder.PAUSED))
        assertEquals(changed, changed.with(question, mapOf("movies" to RemoteFolder.NOT_SHARED)))
        val resumed = changed.with(changed.questions(folders).single(), mapOf("movies" to RemoteFolder.SHARED))
        assertEquals(emptySet<String>(), resumed.computers("movies", RemoteFolder.PAUSED))

        // The new answer did not come yet, or could not be read: the earlier one stands.
        assertEquals(setOf("PC"), changed.with(changed.questions(folders).single(), emptyMap()).computers("movies", RemoteFolder.PAUSED))

        val left = paused.reduce(listOf(SyncthingEvent("DeviceDisconnected", device = "PC")))
        assertEquals(emptySet<String>(), left.computers("movies", RemoteFolder.PAUSED))
        // A folder that could not be read, or was added since, is asked about without a new configuration.
        assertEquals(listOf("extra"), paused.questions(folders + ("extra" to listOf("PC"))).single().folders)
    }

    /** Nothing is known until the first answer; a question that keeps failing is asked again, and not for ever. */
    @Test
    fun anUnansweredQuestionIsAskedAgainAFewTimes() {
        var state = RemoteFolders().reduce(listOf(config("PC")))
        repeat(RemoteFolders.MAX_ASKED) {
            assertEquals(true to setOf("PC"), state.askAgain(folders) to state.unknown("movies"))
            state = state.with(state.questions(folders).single(), emptyMap())
        }
        assertEquals(false to emptySet<String>(), state.askAgain(folders) to state.unknown("movies"))
        // The next refresh and the next configuration still ask.
        assertEquals("PC", state.questions(folders).single().device)
        val again = state.reduce(listOf(config("PC")))
        assertEquals(true to setOf("PC"), again.askAgain(folders) to again.unknown("movies"))
        val answered = again.with(again.questions(folders).single(), mapOf("movies" to RemoteFolder.SHARED))
        assertEquals(false to emptySet<String>(), answered.askAgain(folders) to answered.unknown("movies"))
    }
}
