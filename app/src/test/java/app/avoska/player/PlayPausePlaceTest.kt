package app.avoska.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayPausePlaceTest {
    @Test
    fun aPhoneShowsItInFullInTheMiddle() {
        val place = place(400, 800, Insets(0, 24, 0, 48))
        assertEquals(128, place.size)
        assertEquals(0f, place.shift)
        // The icon takes two thirds of the 112 dp circle.
        assertEquals(26, place.iconPadding)
    }

    @Test
    fun aSmallPhoneInPortraitKeepsItInTheMiddleThird() = assertEquals(106, place(320, 568, Insets(0, 24, 0, 48)).size)

    @Test
    fun aSmallPhoneInLandscapeMovesItBetweenTheTopBarAndTheTimeBar() {
        val place = place(568, 320, Insets(0, 24, 0, 24))
        assertEquals(124, place.size)
        assertEquals(-26f, place.shift)
    }

    @Test
    fun buttonNavigationAtASideMovesTheMiddleAndNotTheThirds() {
        // The middle of the controls is 24 dp left of the video's.
        assertEquals(112, place(480, 480, Insets(0, 24, 48, 0)).size)
    }

    @Test
    fun aWindowTooLowForBothBarsKeepsASmallButtonInTheMiddle() {
        val place = place(400, 180, Insets(0, 0, 0, 0))
        assertEquals(48, place.size)
        assertEquals(0f, place.shift)
    }

    @Test
    fun itFitsEveryWindowThatHasRoomForIt() {
        for (width in 200..1300 step 7) for (height in 244..1300 step 7) {
            val insets = Insets(0, 24, 0, 24)
            val place = place(width, height, insets)
            val middle = (insets.top + height - insets.bottom) / 2f + place.shift
            val at = "$width x $height: $place"
            assertTrue(at, place.size in 48..128 && place.size <= width / 3f)
            assertTrue(at, middle - place.size / 2f >= 24 + 48 - 0.5f)
            assertTrue(at, middle + place.size / 2f <= height - 24 - 100 + 0.5f)
        }
    }

    private fun place(width: Int, height: Int, insets: Insets) = placePlayPause(width, height, insets, density = 1f)
}
