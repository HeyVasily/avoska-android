package app.avoska.engine

import app.avoska.ui.common.TimeLeft
import app.avoska.ui.common.timeLeft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemainingTimeTest {
    private val total = 7_200L * MB

    /** A virtual clock: one sample per second at a given rate. */
    private class Feed(val remaining: RemainingTime, var nowMillis: Long = 0L, var done: Long = 0L) {
        fun run(seconds: Int, bytesPerSecond: Long, total: Long): Long? {
            var left: Long? = null
            repeat(seconds) {
                nowMillis += 1_000
                done += bytesPerSecond
                left = remaining.sample(done, total, nowMillis)
            }
            return left
        }
    }

    @Test
    fun aSteadyRateGivesTheTimeLeftAfterTheWarmup() {
        val feed = Feed(RemainingTime())
        assertNull(feed.remaining.sample(0, total, 0))
        assertNull("still warming up", feed.run(4, 10 * MB, total))
        // 7,150 MB left at 10 MB/s.
        assertEquals(715.0, feed.run(1, 10 * MB, total)!!.toDouble(), 1.0)
        assertEquals(TimeLeft(0, 12), timeLeft(715))
    }

    @Test
    fun aShortBurstOrStallMovesTheEstimateGradually() {
        val feed = Feed(RemainingTime())
        feed.remaining.sample(0, total, 0)
        val steady = feed.run(60, 10 * MB, total)!!
        val afterBurst = feed.run(2, 100 * MB, total)!!
        val leftBytes = total - feed.done
        // Far from the 100 MB/s of the burst, still close to 10 MB/s.
        assertTrue("$afterBurst", afterBurst > leftBytes / (20 * MB))
        assertTrue(afterBurst < steady)
        val afterStall = feed.run(3, 0, total)!!
        assertTrue("$afterStall", afterStall < leftBytes / (5 * MB))
        // A sustained new rate takes over.
        val settled = feed.run(120, 20 * MB, total)
        assertEquals((total - feed.done) / (20 * MB).toDouble(), settled!!.toDouble(), 2.0)
    }

    @Test
    fun aSustainedStallHidesTheEstimateAndProgressBringsItBackFromFreshMeasurements() {
        val feed = Feed(RemainingTime())
        feed.remaining.sample(0, total, 0)
        val steady = feed.run(60, 10 * MB, total)!!
        // A short pause still shows an estimate, a growing one.
        assertTrue(feed.run(10, 0, total)!! > steady)
        // From 15 seconds without progress, with the device still connected, nothing is shown.
        assertNull(feed.run(5, 0, total))
        assertNull(feed.run(15 * 60, 0, total))
        // New bytes measure afresh: nothing during the warmup, then the new rate alone.
        assertNull(feed.run(4, 20 * MB, total))
        val recovered = feed.run(1, 20 * MB, total)!!
        assertEquals((total - feed.done) / (20 * MB).toDouble(), recovered.toDouble(), 1.0)
    }

    @Test
    fun anEstimateBeyondAWeekIsHidden() {
        val feed = Feed(RemainingTime())
        feed.remaining.sample(0, Long.MAX_VALUE / 2, 0)
        assertNull(feed.run(10, 1, Long.MAX_VALUE / 2))
    }

    @Test
    fun aResetOrFewerBytesMeasureOnFromThere() {
        val feed = Feed(RemainingTime())
        feed.remaining.sample(0, total, 0)
        feed.run(10, 10 * MB, total)
        feed.remaining.reset()
        assertNull(feed.remaining.sample(feed.done, total, feed.nowMillis))
        assertNull(feed.run(4, 10 * MB, total))
        feed.done -= 50 * MB // a restarted batch reports less
        assertNull(feed.run(1, 10 * MB, total))
        val left = feed.run(1, 10 * MB, total)!!
        assertEquals((total - feed.done) / (10 * MB).toDouble(), left.toDouble(), 1.0)
    }

    @Test
    fun theTimeLeftRoundsUpToMinutesAndToFiveMinutesFromAnHour() {
        assertEquals(TimeLeft(0, 1), timeLeft(0))
        assertEquals(TimeLeft(0, 1), timeLeft(60))
        assertEquals(TimeLeft(0, 2), timeLeft(61))
        assertEquals(TimeLeft(1, 0), timeLeft(59 * 60 + 1))
        assertEquals(TimeLeft(1, 25), timeLeft(81 * 60))
        assertEquals(TimeLeft(2, 0), timeLeft(116 * 60))
        // The largest value rounds without overflowing.
        val largest = timeLeft(Long.MAX_VALUE)
        assertTrue("$largest", largest.hours > 0 && largest.minutes in 0..55)
    }
}
