package app.avoska.player

/**
 * Seeking by taps at the edges of the video, as in VLC. A double tap on one side starts a series
 * and seeks [FIRST_STEP_MS]; each further tap on that side, at most [SERIES_MS] after the last one,
 * adds [STEP_MS], from the end of one tap to the start of the next. A tap continues the series
 * when it goes down, so the single tap before it is cancelled before it takes effect. Times are
 * event times in milliseconds.
 */
internal class TapSeek(private val doubleTapMs: Long) {
    /** Seek to [target]; [total] is the signed amount the series has moved so far, as the overlay shows it. */
    data class Seek(val target: Long, val total: Long)

    private var forward = false
    /** Taps on this side in a row: 1 is a tap that can still become a double tap. */
    private var taps = 0
    private var last = 0L
    private var total = 0L
    /** The side of the touch that is down, null outside the sides. */
    private var side: Boolean? = null
    private var continues = false

    /**
     * A touch went down at [time] on the [forward] side, or outside the sides when null. True when
     * it continues a double tap or a series: the single tap that waits is not one. As in
     * GestureDetector, a second tap makes a double tap only while the first one [waits] to take
     * effect; one that has taken effect starts afresh.
     */
    fun down(forward: Boolean?, time: Long, waits: Boolean): Boolean {
        side = forward
        continues = forward != null && taps > 0 && forward == this.forward &&
            if (taps == 1) waits && time - last <= doubleTapMs else time - last <= SERIES_MS
        if (forward == null) taps = 0
        return continues
    }

    /**
     * The touch on a side ended as a tap at [time], with the player at [position] in a video of
     * [duration], null when unknown. Null when it is a single tap, which a next [down] can still
     * continue.
     */
    fun tap(time: Long, position: Long, duration: Long?): Seek? {
        val forward = side ?: return null
        side = null
        last = time
        if (!continues) {
            this.forward = forward
            taps = 1
            total = 0
            return null
        }
        taps++
        val step = if (taps == 2) FIRST_STEP_MS else STEP_MS
        val target = (position + if (forward) step else -step).coerceAtMost(duration ?: Long.MAX_VALUE).coerceAtLeast(0)
        total += target - position
        return Seek(target, total)
    }

    /** The touch was not a tap, or another gesture came between: the next tap starts afresh. */
    fun reset() {
        side = null
        taps = 0
    }

    companion object {
        const val FIRST_STEP_MS = 5_000L
        const val STEP_MS = 10_000L
        const val SERIES_MS = 750L
    }
}
