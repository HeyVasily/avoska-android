package app.avoska.ui.settings

import android.content.res.Resources
import androidx.annotation.StringRes
import app.avoska.R
import app.avoska.diagnostics.DiagnosticEvent
import app.avoska.diagnostics.DiagnosticText
import app.avoska.diagnostics.LogNotice
import app.avoska.diagnostics.LogNotice.Kind
import app.avoska.diagnostics.LogNotice.Reason
import app.avoska.diagnostics.LogNotice.Subject
import app.avoska.engine.EngineStatus
import app.avoska.ui.common.formatSize

/** What View log shows for [event]: plain words with the names the user knows, or its technical message. */
internal fun logText(resources: Resources, status: EngineStatus, event: DiagnosticEvent): String {
    val notice = event.notice ?: return DiagnosticText.plain(event.message)
    fun text(@StringRes id: Int, vararg args: Any) = resources.getString(id, *args)
    // One removed since is known by its ID alone.
    val computer = notice.device?.let { id -> status.devices.firstOrNull { it.id.startsWith(id) }?.name ?: id }.orEmpty()
    val folder = notice.folder?.let { id ->
        status.folders.firstOrNull { it.id == id }?.label ?: status.pendingOffers.firstOrNull { it.folderId == id }?.label ?: id
    }.orEmpty()
    val subject = notice.subject?.let { text(subjectText(it)) }.orEmpty()
    val reason = when {
        notice.reason == Reason.NO_SPACE && notice.amount > 0 -> text(R.string.log_reason_space, formatSize(notice.amount), formatSize(notice.free))
        else -> notice.reason?.let { text(reasonText(it)) }.orEmpty()
    }
    return when (notice.kind) {
        Kind.REPORT_ONLY -> DiagnosticText.plain(event.message)
        Kind.CONNECTED -> text(R.string.log_connected, computer)
        Kind.DISCONNECTED -> text(R.string.log_disconnected, computer)
        Kind.FOLDER_NOT_ADDED -> text(R.string.log_folder_not_added, folder, computer, reason)
        Kind.FINISHED -> notice.amount.toInt().let {
            if (it == 0) text(R.string.log_finished, subject) else resources.getQuantityString(R.plurals.log_finished_files, it, subject, it)
        }
        Kind.STOPPED -> text(R.string.log_stopped, subject, reason)
        Kind.FAILED -> if (notice.folder == null) text(R.string.log_failed, subject, reason) else text(R.string.log_failed_in, subject, folder, reason)
        Kind.RESTRICTED -> text(R.string.log_restricted)
        Kind.LEFT_FOR_LATER -> text(R.string.log_left_for_later, folder)
        Kind.DOWNLOADED -> text(R.string.log_downloaded, subject, formatSize(notice.amount))
        Kind.CHANGE_NOT_SENT -> text(R.string.log_change_not_sent, subject, folder, reason)
        Kind.CHANGE_DROPPED -> text(R.string.log_change_dropped, subject, folder, reason)
        Kind.NOT_PUT_BACK -> text(R.string.log_not_put_back)
    }
}

@StringRes
private fun subjectText(subject: Subject): Int = when (subject) {
    Subject.SYNC -> R.string.log_sync
    Subject.DOWNLOAD_NOW -> R.string.action_download_now
    Subject.AUTOMATIC_SYNC -> R.string.log_automatic_sync
    Subject.VIDEO -> R.string.log_video
    Subject.DOCUMENT -> R.string.log_document
    Subject.ADDITION -> R.string.log_addition
    Subject.DELETION -> R.string.log_deletion
    Subject.RENAME -> R.string.log_rename
    Subject.MOVE -> R.string.log_move
}

@StringRes
private fun reasonText(reason: Reason): Int = when (reason) {
    Reason.NO_COMPUTER -> R.string.log_reason_no_computer
    Reason.NO_SPACE -> R.string.log_reason_no_space
    Reason.NOT_SENT -> R.string.log_reason_not_sent
    Reason.STORAGE -> R.string.change_problem_storage
    Reason.LIST_UNREAD -> R.string.log_reason_list_unread
    Reason.NO_ANSWER -> R.string.log_reason_no_answer
    Reason.REFUSED -> R.string.log_reason_refused
    Reason.NOT_CONFIRMED -> R.string.change_problem_not_confirmed
    Reason.UNFINISHED -> R.string.change_problem_other
    Reason.FILE_CHANGED -> R.string.log_reason_file_changed
    Reason.FOLDER_CHANGED -> R.string.log_reason_folder_changed
    Reason.NEWER_CHANGE -> R.string.log_reason_newer_change
}
