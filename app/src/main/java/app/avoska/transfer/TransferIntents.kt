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
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (request != null) {
            intent.action = ACTION_RESUME
            intent.putExtra(EXTRA_TOKEN, resumeToken(context))
            intent.putExtra(EXTRA_REQUEST, encode(request))
        }
        return PendingIntent.getActivity(
            context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    fun takeResume(context: Context, intent: Intent): TransferRequest? {
        if (intent.action != ACTION_RESUME || intent.getStringExtra(EXTRA_TOKEN) != resumeToken(context)) {
            return null
        }
        val extras = intent.getParcelableExtra(EXTRA_REQUEST, PersistableBundle::class.java) ?: return null
        intent.removeExtra(EXTRA_REQUEST)
        return decode(extras)
    }

    // The launcher activity is exported. Only this app can mint a resume request, including after
    // a process restart while a paused notification remains visible.
    @Synchronized
    private fun resumeToken(context: Context): String {
        val privatePrefs = context.getSharedPreferences("transfer_notifications", Context.MODE_PRIVATE)
        return privatePrefs.getString(EXTRA_TOKEN, null) ?: UUID.randomUUID().toString().also {
            privatePrefs.edit().putString(EXTRA_TOKEN, it).commit()
        }
    }
}
