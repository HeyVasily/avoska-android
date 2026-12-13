package app.avoska.engine

import kotlin.math.ceil
import kotlin.math.exp

/**
 * Time left of a transfer from a smoothed download rate. Each [sample] adds the bytes and time
 * since the previous one; older samples fade with [smoothingMillis], so a short burst or stall
 * moves the estimate gradually. The estimate appears once [warmupMillis] have been measured.
 * After [stallMillis] without progress the rate says nothing useful: the estimate disappears and
 * measuring starts again from the first new bytes.
 */
internal class RemainingTime(
    private val smoothingMillis: Long = 20_000L,
    private val warmupMillis: Long = 5_000L,
    private val stallMillis: Long = 15_000L,
) {
    private var lastMillis: Long? = null
    private var lastBytes = 0L
    private var progressMillis = 0L
    private var measuredMillis = 0L
    private var fadedBytes = 0.0
    private var fadedMillis = 0.0

    /** Measuring starts again at the next sample, for example after the device reconnects. */
    fun reset() {
        lastMillis = null
        measuredMillis = 0L
        fadedBytes = 0.0
        fadedMillis = 0.0
    }

    /** Seconds until [totalBytes] at the smoothed rate, or null while the rate is not known. */
    fun sample(doneBytes: Long, totalBytes: Long, nowMillis: Long): Long? {
        val last = lastMillis
        if (last == null) progressMillis = nowMillis
        // A sample with fewer bytes (a restarted batch) only moves the baseline: its interval is skipped.
        if (last != null && nowMillis > last && doneBytes >= lastBytes) {
            if (doneBytes > lastBytes) {
                progressMillis = nowMillis
            } else if (nowMillis - progressMillis >= stallMillis) {
                reset()
            }
            if (lastMillis != null) {
                val elapsed = nowMillis - last
                val fade = exp(-elapsed.toDouble() / smoothingMillis)
                fadedBytes = fadedBytes * fade + (doneBytes - lastBytes)
                fadedMillis = fadedMillis * fade + elapsed
                measuredMillis += elapsed
            }
        }
        if (last == null || nowMillis > last) {
            lastMillis = nowMillis
            lastBytes = doneBytes
        }
        if (measuredMillis < warmupMillis || fadedBytes <= 0.0) return null
        val seconds = (totalBytes - doneBytes).coerceAtLeast(0L) / (fadedBytes / fadedMillis * 1_000.0)
        return if (seconds > MAX_SECONDS) null else ceil(seconds).toLong()
    }

    private companion object {
        /** Beyond a week an estimate helps nobody. */
        const val MAX_SECONDS = 7.0 * 24 * 3_600
    }
}
