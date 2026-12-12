package app.avoska.engine

import kotlin.math.ceil
import kotlin.math.exp

/**
 * Time left of a transfer from a smoothed download rate. Each [sample] adds the bytes and time
 * since the previous one; older samples fade with [smoothingMillis], so a short burst or stall
 * moves the estimate gradually. The estimate appears once [warmupMillis] have been measured.
 */
internal class RemainingTime(
    private val smoothingMillis: Long = 20_000L,
    private val warmupMillis: Long = 5_000L,
) {
    private var lastMillis: Long? = null
    private var lastBytes = 0L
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
        // A restarted batch can report fewer bytes: measure on from the new value.
        if (last != null && nowMillis > last && doneBytes >= lastBytes) {
            val elapsed = nowMillis - last
            val fade = exp(-elapsed.toDouble() / smoothingMillis)
            fadedBytes = fadedBytes * fade + (doneBytes - lastBytes)
            fadedMillis = fadedMillis * fade + elapsed
            measuredMillis += elapsed
        }
        if (last == null || nowMillis > last) {
            lastMillis = nowMillis
            lastBytes = doneBytes
        }
        if (measuredMillis < warmupMillis || fadedBytes <= 0.0) return null
        val bytesPerSecond = fadedBytes / fadedMillis * 1_000.0
        return ceil((totalBytes - doneBytes).coerceAtLeast(0L) / bytesPerSecond).toLong()
    }
}
