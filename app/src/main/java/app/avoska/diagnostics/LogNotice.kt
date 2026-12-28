package app.avoska.diagnostics

import app.avoska.engine.ChangeProblem
import app.avoska.engine.PhoneChange
import app.avoska.engine.RestHttpError
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferResult
import java.io.InterruptedIOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * What View log says about an event in plain words, kept beside its technical message and never part
 * of the report. [folder] is a folder's ID and [device] the start of a computer's: their names are
 * looked up when the log is shown. It never names a file.
 */
internal data class LogNotice(
    val kind: Kind,
    val subject: Subject? = null,
    val reason: Reason? = null,
    val folder: String? = null,
    val device: String? = null,
    /** The files of [Kind.FINISHED], the size of [Kind.DOWNLOADED] or the space needed for [Reason.NO_SPACE]. */
    val amount: Long = 0,
    /** The space that was free, with [Reason.NO_SPACE]. */
    val free: Long = 0,
) {
    enum class Kind {
        /** Means nothing without the report around it: View log leaves it out. */
        REPORT_ONLY,
        CONNECTED, DISCONNECTED, FOLDER_NOT_ADDED,
        FINISHED, STOPPED, FAILED,
        /** Android stopped automatic sync over the limit on background use. */
        RESTRICTED,
        LEFT_FOR_LATER, DOWNLOADED, CHANGE_NOT_SENT, CHANGE_DROPPED,
        /** The files of a deletion are still in Syncthing's folder. */
        NOT_PUT_BACK,
    }

    enum class Subject { SYNC, DOWNLOAD_NOW, AUTOMATIC_SYNC, VIDEO, DOCUMENT, ADDITION, DELETION, RENAME, MOVE }

    enum class Reason {
        NO_COMPUTER, NO_SPACE, NOT_SENT, STORAGE, LIST_UNREAD, NO_ANSWER, REFUSED,
        NOT_CONFIRMED, UNFINISHED, FILE_CHANGED, FOLDER_CHANGED, NEWER_CHANGE,
    }

    fun encode(): String = JsonObject(buildMap {
        put("kind", JsonPrimitive(kind.name))
        subject?.let { put("subject", JsonPrimitive(it.name)) }
        reason?.let { put("reason", JsonPrimitive(it.name)) }
        folder?.let { put("folder", JsonPrimitive(it)) }
        device?.let { put("device", JsonPrimitive(it)) }
        if (amount != 0L) put("amount", JsonPrimitive(amount))
        if (free != 0L) put("free", JsonPrimitive(free))
    }).toString()

    companion object {
        val REPORT_ONLY = LogNotice(Kind.REPORT_ONLY)

        /** Null for what this version does not know: the event then shows its message. */
        fun decode(text: String): LogNotice? = runCatching {
            val json = Json.parseToJsonElement(text).jsonObject
            fun value(key: String) = (json[key] as? JsonPrimitive)?.contentOrNull
            fun number(key: String) = (json[key] as? JsonPrimitive)?.longOrNull ?: 0L
            LogNotice(
                Kind.valueOf(checkNotNull(value("kind"))),
                value("subject")?.let(Subject::valueOf),
                value("reason")?.let(Reason::valueOf),
                value("folder"),
                value("device"),
                number("amount"),
                number("free"),
            )
        }.getOrNull()

        fun subject(kind: SyncKind?): Subject? = when (kind) {
            SyncKind.SYNC -> Subject.SYNC
            SyncKind.SINGLE_DOWNLOAD -> Subject.DOWNLOAD_NOW
            SyncKind.UPDATE -> Subject.AUTOMATIC_SYNC
            null -> null
        }

        private fun subject(change: PhoneChange): Subject = when (change.kind) {
            PhoneChange.Kind.NEW -> Subject.ADDITION
            PhoneChange.Kind.DELETE -> Subject.DELETION
            PhoneChange.Kind.RENAME ->
                if (change.from.orEmpty().substringBeforeLast('/', "") == change.to.orEmpty().substringBeforeLast('/', "")) Subject.RENAME
                else Subject.MOVE
        }

        /** Why Syncthing's API call failed; null when only the technical cause says it. */
        fun reason(error: Exception): Reason? = when (error) {
            is InterruptedIOException -> Reason.NO_ANSWER
            is RestHttpError -> Reason.REFUSED
            else -> null
        }

        /** How a transfer ended; null when its message is plain already, or names a cause without words of its own. */
        fun of(kind: SyncKind?, result: TransferResult, problem: TransferProblem?): LogNotice? {
            val run = subject(kind) ?: return null
            return when (result) {
                is TransferResult.Finished -> LogNotice(Kind.FINISHED, run, amount = result.files.toLong())
                is TransferResult.Failed -> when (result.reason) {
                    SyncFailure.CONNECTION_LOST -> LogNotice(Kind.STOPPED, run, Reason.NO_COMPUTER)
                    SyncFailure.OUT_OF_SPACE -> LogNotice(Kind.STOPPED, run, Reason.NO_SPACE)
                    SyncFailure.NOT_SENT -> LogNotice(Kind.FAILED, run, Reason.NOT_SENT, problem?.folder)
                    SyncFailure.STORAGE -> LogNotice(Kind.FAILED, run, Reason.STORAGE, problem?.folder)
                    SyncFailure.LIST_UNREAD -> LogNotice(Kind.FAILED, run, Reason.LIST_UNREAD)
                    SyncFailure.REFUSED -> null
                    SyncFailure.OTHER -> problem?.reason?.let { LogNotice(Kind.FAILED, run, it, problem.folder) }
                }
                else -> null
            }
        }

        fun notSent(change: PhoneChange, problem: ChangeProblem) = LogNotice(
            Kind.CHANGE_NOT_SENT,
            subject(change),
            when (problem.reason) {
                ChangeProblem.Reason.NO_SPACE -> Reason.NO_SPACE
                ChangeProblem.Reason.NOT_CONFIRMED -> Reason.NOT_CONFIRMED
                ChangeProblem.Reason.STORAGE -> Reason.STORAGE
                ChangeProblem.Reason.OTHER -> Reason.UNFINISHED
            },
            change.folderId,
            amount = problem.neededBytes,
            free = problem.freeBytes,
        )

        fun dropped(change: PhoneChange, reason: Reason) = LogNotice(Kind.CHANGE_DROPPED, subject(change), reason, change.folderId)
    }
}

/** The cause of a failed transfer: the [text] of its log message, and what View log can say of it. */
internal data class TransferProblem(val text: String, val folder: String? = null, val reason: LogNotice.Reason? = null) {
    constructor(error: Exception) : this(DiagnosticText.reason(error), reason = LogNotice.reason(error))
}
