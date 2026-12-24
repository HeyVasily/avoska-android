package app.avoska

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerOnlyTest {
    private val changes = mutableListOf<Boolean>()
    private val screens = PlayerOnly(changes::add)

    private fun start(screen: String) = screens.started(screen, screen.startsWith("player"))

    @Test
    fun aVideoCountsOnceItCoversTheAppAndUntilAnotherScreenShows() {
        start("files")
        start("player")
        assertEquals("Files still shows", emptyList<Boolean>(), changes)
        screens.stopped("files")
        assertEquals(listOf(true), changes)
        // Back: Files shows before the player goes.
        start("files")
        screens.stopped("player")
        assertEquals(listOf(true, false), changes)
        // Rotation of Files: for a moment nothing shows.
        screens.stopped("files")
        start("files 2")
        assertEquals(listOf(true, false), changes)
    }

    @Test
    fun leavingAndReturningToAVideoOrRecreatingItKeepsTheAnswer() {
        start("player")
        screens.stopped("player")
        start("player")
        screens.stopped("player")
        start("player 2")
        assertEquals(listOf(true), changes)
        // Another app shares a file while the video is behind it.
        start("share")
        screens.stopped("player 2")
        assertEquals(listOf(true, false), changes)
        // Only a screen that was started counts when it stops.
        screens.stopped("unknown")
        assertEquals(listOf(true, false), changes)
    }
}
