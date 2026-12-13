package app.avoska.ui.common

import android.content.res.Resources
import app.avoska.R

/** Whole minutes rounded up; from an hour on, rounded up to 5 minutes. */
data class TimeLeft(val hours: Long, val minutes: Long)

fun timeLeft(seconds: Long): TimeLeft {
    val minutes = (seconds / 60 + if (seconds % 60 > 0) 1 else 0).coerceAtLeast(1)
    if (minutes < 60) return TimeLeft(0, minutes)
    val rounded = (minutes + 4) / 5 * 5
    return TimeLeft(rounded / 60, rounded % 60)
}

/** "about 12 min left" for the sync bar and the notification. */
fun timeLeftText(resources: Resources, seconds: Long): String {
    val left = timeLeft(seconds)
    return when {
        left.hours == 0L -> resources.getString(R.string.time_left_minutes, left.minutes)
        left.minutes == 0L -> resources.getString(R.string.time_left_hours, left.hours)
        else -> resources.getString(R.string.time_left_hours_minutes, left.hours, left.minutes)
    }
}
