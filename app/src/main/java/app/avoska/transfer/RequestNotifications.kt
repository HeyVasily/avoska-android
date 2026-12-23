package app.avoska.transfer

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import app.avoska.MainActivity
import app.avoska.R
import app.avoska.engine.DeviceIds
import app.avoska.engine.OpenRequests
import app.avoska.engine.computerName

private const val CHANNEL = "requests"
private const val NOTIFICATION_ID = 722
private const val ACTION_OPEN = "app.avoska.requests.OPEN"
private const val EXTRA_TAP = "app.avoska.requests.TAP"
private const val EXTRA_KEYS = "app.avoska.requests.KEYS"
private const val NOTIFIED = "notified"

/** What the notification of requests shows after a run. [alert]: one of them is new, so it makes a sound. */
internal data class RequestNotice(val shown: Set<String>, val alert: Boolean, val notified: Set<String>)

/**
 * Each request is new once: not [notified] before and not in the notification [showing] now. The
 * notification keeps its other requests while they are [open]; one the user dismissed does not return.
 */
internal fun requestNotice(open: Set<String>, notified: Set<String>, showing: Set<String>): RequestNotice {
    val new = open - notified - showing
    return RequestNotice(
        shown = open.filterTo(mutableSetOf()) { it in showing || it in new },
        alert = new.isNotEmpty(),
        notified = open,
    )
}

/**
 * One notification, on a channel of its own, for the computers that ask to connect and the folders
 * they newly share. It opens Your computers, where the questions are; it answers nothing itself.
 */
internal class RequestNotifications(
    private val context: Context,
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java),
    /** Android shows them: the permission is granted and the user left the channel on. */
    private val allowed: () -> Boolean = {
        manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    },
) {
    /** The requests the user was notified about and that were still open at the last run. */
    private val saved = context.getSharedPreferences("request-notifications", Context.MODE_PRIVATE)

    fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL, context.getString(R.string.notification_channel_requests), NotificationManager.IMPORTANCE_DEFAULT,
        )
        channel.description = context.getString(R.string.notification_channel_requests_description)
        manager.createNotificationChannel(channel)
    }

    /** Avoska is on the screen, with the questions on its own screens. */
    fun clear() = manager.cancel(NOTIFICATION_ID)

    /** The [requests] at the end of a run. Those nobody could be told about now stay new for a later run. */
    fun update(requests: OpenRequests, onScreen: Boolean) {
        val lines = requests.lines()
        val notified = saved.getStringSet(NOTIFIED, null).orEmpty()
        if (onScreen || !allowed()) {
            clear()
            save(notified intersect lines.keys)
            return
        }
        val showing = manager.activeNotifications.firstOrNull { it.id == NOTIFICATION_ID }
            ?.notification?.extras?.getStringArray(EXTRA_KEYS).orEmpty().toSet()
        val notice = requestNotice(lines.keys, notified, showing)
        if (notice.shown.isEmpty()) clear()
        else if (notice.alert || notice.shown != showing) show(lines.filterKeys { it in notice.shown }, notice.alert)
        // Saved after the notification: a process that ends in between finds the requests in it.
        save(notice.notified)
    }

    private fun save(notified: Set<String>) {
        saved.edit().putStringSet(NOTIFIED, notified).commit()
    }

    /** One request: [title] says it alone, [text] stands under it, [line] says it in a list. */
    private class Line(val title: String, val text: String?, val line: String)

    private fun OpenRequests.lines(): Map<String, Line> = buildMap {
        devices.forEach { device ->
            val id = DeviceIds.short(device.id)
            put(
                "computer\n${device.id}",
                Line(
                    context.getString(R.string.device_request, device.name),
                    context.getString(R.string.device_request_notification_id, id),
                    context.getString(R.string.device_request_line, device.name, id),
                ),
            )
        }
        offers.forEach { offer ->
            val label = computerName(offer.label).ifEmpty { offer.folderId }
            val title = context.getString(R.string.folder_request, names[offer.deviceId] ?: DeviceIds.short(offer.deviceId), label)
            put("folder\n${offer.deviceId}\n${offer.folderId}", Line(title, null, title))
        }
    }

    @SuppressLint("MissingPermission")
    private fun show(lines: Map<String, Line>, alert: Boolean) {
        val only = lines.values.singleOrNull()
        val title = only?.title ?: context.resources.getQuantityString(R.plurals.requests_title, lines.size, lines.size)
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_pc)
            .setContentTitle(title)
            .setContentText(if (only == null) lines.values.first().line else only.text ?: context.getString(R.string.folder_request_text))
            .setContentIntent(open())
            .setAutoCancel(true)
            .setOnlyAlertOnce(!alert)
            .addExtras(Bundle().apply { putStringArray(EXTRA_KEYS, lines.keys.toTypedArray()) })
        if (only == null) {
            // Android shows about six lines; the title has the number of all.
            builder.setStyle(Notification.InboxStyle().also { style -> lines.values.forEach { style.addLine(it.line) } })
        }
        manager.notify(NOTIFICATION_ID, builder.build())
    }

    private fun open() = PendingIntent.getActivity(
        context, 0, openIntent(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        internal fun openIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java).setAction(ACTION_OPEN).putExtra(EXTRA_TAP, true)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)

        /**
         * Whether [intent] is a tap on the notification, true once. The activity is exported, so any
         * app can send it: it only shows a screen.
         */
        fun takeOpen(intent: Intent): Boolean {
            if (intent.action != ACTION_OPEN || !intent.hasExtra(EXTRA_TAP)) return false
            intent.removeExtra(EXTRA_TAP)
            return intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
        }
    }
}
