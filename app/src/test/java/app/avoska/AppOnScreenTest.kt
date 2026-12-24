package app.avoska

import app.avoska.transfer.HeldLock
import org.junit.Assert.assertEquals
import org.junit.Test

class AppOnScreenTest {
    private var locks = 0
    private val told = mutableListOf<Boolean>()
    private val app = AppOnScreen({ locks++; HeldLock { locks-- } }, told::add)

    @Test
    fun theDiscoveryLockIsHeldOnlyWhileAScreenOtherThanThePlayerShows() {
        app.screens.started("files", isPlayer = false)
        app.visible(true)
        assertEquals("Files shows", 1, locks)
        app.screens.started("player", isPlayer = true)
        app.screens.stopped("files")
        assertEquals("only the video shows", 0, locks)
        // Home, and back into the video.
        app.screens.stopped("player")
        app.visible(false)
        app.screens.started("player", isPlayer = true)
        app.visible(true)
        assertEquals("the video again", 0, locks)
        app.screens.started("files", isPlayer = false)
        app.screens.stopped("player")
        assertEquals("Files is back", 1, locks)
        app.screens.stopped("files")
        app.visible(false)
        assertEquals("the app left the screen", 0, locks)
        assertEquals(listOf(true, false), told)
    }
}
