package app.avoska.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.avoska.R
import kotlinx.coroutines.delay

/** How long ago a folder was synced, in the largest whole unit up to days. */
internal sealed interface Ago {
    data object JustNow : Ago
    data class Minutes(val count: Int) : Ago
    data class Hours(val count: Int) : Ago
    data class Days(val count: Int) : Ago
}

/** A clock set back makes [elapsedMillis] negative: that reads as just now. */
internal fun ago(elapsedMillis: Long): Ago {
    val minutes = elapsedMillis / MINUTE_MILLIS
    return when {
        minutes < 1 -> Ago.JustNow
        minutes < 60 -> Ago.Minutes(minutes.toInt())
        minutes < 24 * 60 -> Ago.Hours((minutes / 60).toInt())
        else -> Ago.Days((minutes / (24 * 60)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }
}

/** "Synced … ago" for a wall-clock time, refreshed while shown; null when never synced. */
@Composable
fun syncedAgo(syncedAtMillis: Long?): String? {
    if (syncedAtMillis == null) return null
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(REFRESH_MILLIS)
            value = System.currentTimeMillis()
        }
    }
    return when (val ago = ago(now - syncedAtMillis)) {
        Ago.JustNow -> stringResource(R.string.synced_just_now)
        is Ago.Minutes -> pluralStringResource(R.plurals.synced_minutes_ago, ago.count, ago.count)
        is Ago.Hours -> pluralStringResource(R.plurals.synced_hours_ago, ago.count, ago.count)
        is Ago.Days -> pluralStringResource(R.plurals.synced_days_ago, ago.count, ago.count)
    }
}

private const val MINUTE_MILLIS = 60_000L
private const val REFRESH_MILLIS = 30_000L
