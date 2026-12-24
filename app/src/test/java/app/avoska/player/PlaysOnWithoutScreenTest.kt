package app.avoska.player

import androidx.media3.common.Player
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaysOnWithoutScreenTest {
    @Test
    fun aVideoThatPlaysOrBuffersGoesOn() {
        assertTrue(playsOnWithoutScreen(true, Player.STATE_READY, silent = false))
        assertTrue(playsOnWithoutScreen(true, Player.STATE_BUFFERING, silent = false))
    }

    @Test
    fun aPausedEndedOrUnplayableVideoEnds() {
        assertFalse(playsOnWithoutScreen(false, Player.STATE_READY, silent = false))
        assertFalse(playsOnWithoutScreen(false, Player.STATE_BUFFERING, silent = false))
        assertFalse(playsOnWithoutScreen(true, Player.STATE_ENDED, silent = false))
        // After an error, and before a file is open.
        assertFalse(playsOnWithoutScreen(true, Player.STATE_IDLE, silent = false))
    }

    @Test
    fun aVideoWithoutSoundEnds() = assertFalse(playsOnWithoutScreen(true, Player.STATE_READY, silent = true))
}
