package app.avoska.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TapSeekTest {
    private val minute = 60_000L
    private val hour = 60 * minute

    /** The end of the last tap. */
    private var end = 1_000L

    /** A tap of [length] ms that goes down [gap] ms after the last one ended. */
    private fun TapSeek.tapAfter(gap: Long, forward: Boolean, position: Long, duration: Long? = hour, length: Long = 50): TapSeek.Seek? {
        down(forward, end + gap, waits = true)
        end += gap + length
        return tap(end, position, duration)
    }

    @Test
    fun aDoubleTapSeeksFiveSecondsAndEachFurtherTapTen() {
        val seek = TapSeek(doubleTapMs = 300)
        assertNull("a single tap does not seek", seek.tapAfter(0, forward = true, position = minute))
        assertEquals(TapSeek.Seek(minute + 5_000, 5_000), seek.tapAfter(200, forward = true, position = minute))
        assertEquals(TapSeek.Seek(minute + 15_000, 15_000), seek.tapAfter(600, forward = true, position = minute + 5_000))
        assertEquals(TapSeek.Seek(minute + 25_000, 25_000), seek.tapAfter(600, forward = true, position = minute + 15_000))

        assertNull("the other side starts afresh", seek.tapAfter(100, forward = false, position = minute + 25_000))
        assertEquals(TapSeek.Seek(minute + 20_000, -5_000), seek.tapAfter(100, forward = false, position = minute + 25_000))
        assertEquals(TapSeek.Seek(minute + 10_000, -15_000), seek.tapAfter(100, forward = false, position = minute + 20_000))
    }

    @Test
    fun aSlowDoubleTapIsDecidedWhenTheSecondTapGoesDown() {
        val seek = TapSeek(doubleTapMs = 300)
        seek.tapAfter(0, forward = true, position = minute)
        // Goes down 200 ms after the first tap, so its single tap never shows or hides the controls,
        // and is released 320 ms after it.
        assertTrue("the single tap is cancelled", seek.down(true, end + 200, waits = true))
        assertEquals(TapSeek.Seek(minute + 5_000, 5_000), seek.tap(end + 320, minute, hour))
        end += 320

        assertNull("the series has ended", seek.tapAfter(TapSeek.SERIES_MS + 1, forward = true, position = minute + 5_000))
        assertFalse("too late for a double tap", seek.down(true, end + 301, waits = true))
        seek.reset()
        assertNull("another gesture came between", seek.tapAfter(100, forward = true, position = minute + 5_000))
    }

    @Test
    fun aSecondTapAfterTheFirstTookEffectStartsAfresh() {
        val seek = TapSeek(doubleTapMs = 300)
        seek.tapAfter(0, forward = true, position = minute)
        // Within the timeout by its event time, but delivered after the first tap showed or hid the controls.
        assertFalse(seek.down(true, end + 290, waits = false))
        assertNull("a new first tap", seek.tap(end + 340, minute, hour))
        end += 340
        assertEquals(TapSeek.Seek(minute + 5_000, 5_000), seek.tapAfter(100, forward = true, position = minute))
    }

    @Test
    fun aSeriesStopsAtTheBeginningAndTheEndAndShowsWhatItMoved() {
        val seek = TapSeek(doubleTapMs = 300)
        seek.tapAfter(0, forward = false, position = 3_000)
        assertEquals(TapSeek.Seek(0, -3_000), seek.tapAfter(100, forward = false, position = 3_000))
        seek.tapAfter(100, forward = true, position = hour - 8_000)
        assertEquals(TapSeek.Seek(hour - 3_000, 5_000), seek.tapAfter(100, forward = true, position = hour - 8_000))
        assertEquals(TapSeek.Seek(hour, 8_000), seek.tapAfter(100, forward = true, position = hour - 3_000))
        assertEquals("no end while the duration is unknown", hour + 7_000, seek.tapAfter(100, forward = true, position = hour - 3_000, duration = null)?.target)
    }
}
