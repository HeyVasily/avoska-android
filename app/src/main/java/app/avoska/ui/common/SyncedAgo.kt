package app.avoska.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.avoska.R
import app.avoska.engine.SharedFolder
import kotlinx.coroutines.delay

/** How long ago a folder was synced or its list confirmed, in the largest whole unit up to days. */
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

/** What a folder's subtitle says after the connection state. */
sealed interface FolderAge {
    /** No computer of the folder has confirmed the list on its current connection: how old it is. */
    data class ListFrom(val millis: Long) : FolderAge

    data class Synced(val millis: Long) : FolderAge
}

/** The list's age while no computer confirms it now, otherwise when the folder was last synced. */
fun folderAge(folder: SharedFolder?): FolderAge? = when {
    folder == null -> null
    !folder.listCurrent && folder.listConfirmedMillis != null -> FolderAge.ListFrom(folder.listConfirmedMillis)
    else -> folder.syncedAtMillis?.let(FolderAge::Synced)
}

/** "Synced … ago" for a wall-clock time, refreshed while shown; null when never synced. */
@Composable
fun syncedAgo(syncedAtMillis: Long?): String? = folderAgeText(syncedAtMillis?.let(FolderAge::Synced))

/** "List from … ago" or "Synced … ago", refreshed while shown. */
@Composable
fun folderAgeText(age: FolderAge?): String? {
    if (age == null) return null
    val now = shownNow()
    return when (age) {
        is FolderAge.Synced -> when (val ago = ago(now - age.millis)) {
            Ago.JustNow -> stringResource(R.string.synced_just_now)
            is Ago.Minutes -> pluralStringResource(R.plurals.synced_minutes_ago, ago.count, ago.count)
            is Ago.Hours -> pluralStringResource(R.plurals.synced_hours_ago, ago.count, ago.count)
            is Ago.Days -> pluralStringResource(R.plurals.synced_days_ago, ago.count, ago.count)
        }
        is FolderAge.ListFrom -> when (val ago = ago(now - age.millis)) {
            Ago.JustNow -> stringResource(R.string.list_from_just_now)
            is Ago.Minutes -> pluralStringResource(R.plurals.list_from_minutes_ago, ago.count, ago.count)
            is Ago.Hours -> pluralStringResource(R.plurals.list_from_hours_ago, ago.count, ago.count)
            is Ago.Days -> pluralStringResource(R.plurals.list_from_days_ago, ago.count, ago.count)
        }
    }
}

/** "Last seen 3 h ago", refreshed while shown; "Never connected" without a time. */
@Composable
internal fun lastSeenText(millis: Long?): String {
    if (millis == null) return stringResource(R.string.never_connected)
    return when (val ago = ago(shownNow() - millis)) {
        Ago.JustNow -> stringResource(R.string.last_seen_just_now)
        is Ago.Minutes -> pluralStringResource(R.plurals.last_seen_minutes_ago, ago.count, ago.count)
        is Ago.Hours -> pluralStringResource(R.plurals.last_seen_hours_ago, ago.count, ago.count)
        is Ago.Days -> if (ago.count == 1) stringResource(R.string.last_seen_yesterday)
            else pluralStringResource(R.plurals.last_seen_days_ago, ago.count, ago.count)
    }
}

/** The clock, read again while shown. */
@Composable
private fun shownNow(): Long {
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(REFRESH_MILLIS)
            value = System.currentTimeMillis()
        }
    }
    return now
}

private const val MINUTE_MILLIS = 60_000L
private const val REFRESH_MILLIS = 30_000L
