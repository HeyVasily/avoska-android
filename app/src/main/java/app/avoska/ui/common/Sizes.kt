package app.avoska.ui.common

import java.util.Locale
import kotlin.math.abs

private val UNITS = listOf("B", "KB", "MB", "GB", "TB")
private const val STEP = 1000.0

/** Decimal units as Android uses them: "2 MB", "14.2 GB", "41 GB". One decimal, dropped when zero. */
fun formatSize(bytes: Long, locale: Locale = Locale.getDefault()): String {
    val unit = unitIndex(bytes)
    return "${formatNumber(bytes, unit, locale)} ${UNITS[unit]}"
}

/** Both values in the unit of [total], with the unit included in the second part. */
fun formatProgress(done: Long, total: Long, locale: Locale = Locale.getDefault()): Pair<String, String> {
    val unit = unitIndex(total)
    return formatNumber(done, unit, locale) to "${formatNumber(total, unit, locale)} ${UNITS[unit]}"
}

/** Keeps a positive selection visible when rounding in the total's unit would show zero. */
fun formatSelection(selected: Long, total: Long, locale: Locale = Locale.getDefault()): Pair<String, String> {
    val (amount, fullSize) = formatProgress(selected, total, locale)
    val subtotal = if (selected > 0 && amount == formatNumber(0, 0, locale)) formatSize(selected, locale) else amount
    return subtotal to fullSize
}

/** Nearest whole percent, never 100 until [done] reaches [total]. */
fun percent(done: Long, total: Long): Int =
    if (total <= 0) 0 else if (done >= total) 100 else ((done * 100 + total / 2) / total).toInt().coerceAtMost(99)

private fun unitIndex(bytes: Long): Int {
    var value = abs(bytes.toDouble())
    var unit = 0
    while (value >= STEP && unit < UNITS.lastIndex) {
        value /= STEP
        unit++
    }
    return unit
}

private fun formatNumber(bytes: Long, unit: Int, locale: Locale): String {
    var value = bytes.toDouble()
    repeat(unit) { value /= STEP }
    val rounded = Math.round(value * 10) / 10.0
    return if (rounded == Math.floor(rounded)) {
        String.format(locale, "%d", rounded.toLong())
    } else {
        String.format(locale, "%.1f", rounded)
    }
}
