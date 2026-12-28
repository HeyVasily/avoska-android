package app.avoska.transfer

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import app.avoska.MainActivity
import app.avoska.engine.FileRef
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferRequest
import java.util.UUID

internal object TransferIntents {
    private const val ACTION_RESUME = "app.avoska.transfer.RESUME"
    private const val EXTRA_TOKEN = "transferToken"
    private const val EXTRA_REQUEST = "request"
    private const val KIND = "kind"
    private const val FOLDERS = "folders"
    private const val PATHS = "paths"

    internal fun encode(request: TransferRequest) = PersistableBundle().apply {
        putString(KIND, request.kind.name)
        putStringArray(FOLDERS, request.refs.map { it.folderId }.toTypedArray())
        putStringArray(PATHS, request.refs.map { it.path }.toTypedArray())
    }

    internal fun decode(extras: PersistableBundle): TransferRequest? {
        val kind = SyncKind.entries.firstOrNull { it.name == extras.getString(KIND) } ?: return null
        val folders = extras.getStringArray(FOLDERS) ?: return null
        val paths = extras.getStringArray(PATHS) ?: return null
        if (folders.size != paths.size) return null
        return TransferRequest(kind, folders.zip(paths, ::FileRef))
    }

    internal fun open(context: Context, request: TransferRequest? = null): PendingIntent {
        return PendingIntent.getActivity(
            context, request?.kind?.ordinal ?: 0, activityIntent(context, request),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    internal fun activityIntent(context: Context, request: TransferRequest?): Intent =
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP).apply {
            if (request != null) {
                action = ACTION_RESUME
                sign(context, this)
                putExtra(EXTRA_REQUEST, encode(request))
            }
        }

    fun discardResume(intent: Intent) {
        if (intent.action == ACTION_RESUME) intent.removeExtra(EXTRA_REQUEST)
    }

    fun takeResume(context: Context, intent: Intent): TransferRequest? {
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) {
            discardResume(intent)
            return null
        }
        if (intent.action != ACTION_RESUME || !isOwn(context, intent)) {
            return null
        }
        val extras = intent.getParcelableExtra(EXTRA_REQUEST, PersistableBundle::class.java) ?: return null
        discardResume(intent)
        return decode(extras)
    }

    /** Whether [intent] has the token of this app's own notifications, as [sign] puts it there. */
    fun isOwn(context: Context, intent: Intent): Boolean = intent.getStringExtra(EXTRA_TOKEN) == ownToken(context)

    fun sign(context: Context, intent: Intent): Intent = intent.putExtra(EXTRA_TOKEN, ownToken(context))

    // The launcher activity is exported. Only this app can mint what its notifications ask for,
    // including after a process restart while a notification remains visible.
    @Synchronized
    private fun ownToken(context: Context): String {
        val privatePrefs = context.getSharedPreferences("transfer_notifications", Context.MODE_PRIVATE)
        return privatePrefs.getString(EXTRA_TOKEN, null) ?: UUID.randomUUID().toString().also {
            privatePrefs.edit().putString(EXTRA_TOKEN, it).commit()
        }
    }
}
