package app.avoska.open

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.annotation.VisibleForTesting
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import app.avoska.DebugHooks
import app.avoska.R
import app.avoska.engine.OpenTarget
import app.avoska.player.PlayerActivity
import app.avoska.ui.share.ShareActivity
import java.io.File

/** [INSTALL_NOT_ALLOWED]: an app package, and the user has not allowed Avoska to install apps. */
enum class OpenResult { OPENED, NO_APP, MISSING, INSTALL_NOT_ALLOWED }

/**
 * Flow 8: opens a video on the device in the built-in player, and any other file, or a video with
 * Open with, in another app through `content://` URIs from the app's
 * [FileProvider], with a read grant only. The system picks the app, or asks when several match.
 * Share… hands a file out the same way, through the share sheet.
 */
object FileOpener {
    const val VLC_PACKAGE = "org.videolan.vlc"
    const val VLC_PAGE = "https://www.videolan.org/vlc/download-android.html"

    fun authority(context: Context): String = "${context.packageName}.files"

    fun uri(context: Context, file: File): Uri = FileProvider.getUriForFile(context, authority(context), file)

    fun mimeType(name: String): String = MimeTypes.of(name) { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }

    /**
     * ACTION_VIEW with a read grant for the file and its subtitles, which travel in the clip data.
     * [mime] is the type the file is offered under.
     */
    fun viewIntent(context: Context, target: OpenTarget, mime: String = mimeType(target.name)): Intent {
        val uri = uri(context, target.file)
        val clip = ClipData(target.name, arrayOf(mime), ClipData.Item(uri))
        target.subtitles.forEach { clip.addItem(ClipData.Item(uri(context, it))) }
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun open(context: Context, target: OpenTarget?, chooseApp: Boolean = false): OpenResult {
        if (target != null && !chooseApp && MimeTypes.isVideo(target.name)) {
            if (!target.file.isFile) return OpenResult.MISSING
            val player = PlayerActivity.intent(context, target)
            if (context !is Activity) player.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(player)
            return OpenResult.OPENED
        }
        return open(context, target, target?.let { mimeType(it.name) }, chooseApp)
    }

    /** [open] with the type the file is offered under: tests pass one that no installed app handles. */
    @VisibleForTesting
    internal fun open(context: Context, target: OpenTarget?, mime: String?, chooseApp: Boolean = false): OpenResult {
        if (target == null || mime == null || !target.file.isFile) return OpenResult.MISSING
        // The installer silently refuses a package from an app the user has not allowed.
        if (mime == MimeTypes.PACKAGE && !context.packageManager.canRequestPackageInstalls()) return OpenResult.INSTALL_NOT_ALLOWED
        val view = try {
            viewIntent(context, target, mime)
        } catch (_: IllegalArgumentException) {
            return OpenResult.MISSING // outside the provider's library path
        }
        DebugHooks.decorateOpen(context, view)
        val intent = if (chooseApp) {
            // Starting the chooser itself succeeds even when the file has no viewer.
            if (view.resolveActivity(context.packageManager) == null) return OpenResult.NO_APP
            Intent.createChooser(view, context.getText(R.string.action_open_with))
                .putExtra(Intent.EXTRA_AUTO_LAUNCH_SINGLE_CHOICE, false)
        } else {
            view
        }
        return start(context, intent)
    }

    /** ACTION_SEND with a read grant for the file alone: its subtitles do not go along. */
    private fun sendIntent(context: Context, target: OpenTarget): Intent {
        val uri = uri(context, target.file)
        val mime = mimeType(target.name)
        return Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData(target.name, arrayOf(mime), ClipData.Item(uri))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** Share…: Android's share sheet for the file, without Avoska's own share target. */
    fun share(context: Context, target: OpenTarget?): OpenResult {
        if (target == null || !target.file.isFile) return OpenResult.MISSING
        val send = try {
            sendIntent(context, target)
        } catch (_: IllegalArgumentException) {
            return OpenResult.MISSING // outside the provider's library path
        }
        val chooser = Intent.createChooser(send, null)
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, ShareActivity::class.java)))
        return start(context, chooser)
    }

    private fun start(context: Context, intent: Intent): OpenResult {
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            OpenResult.OPENED
        } catch (_: ActivityNotFoundException) {
            OpenResult.NO_APP
        }
    }

    /** The system screen where the user allows Avoska to install apps ("Install unknown apps"). */
    fun allowInstallsIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())

    /** Opens VLC's store page, in any store app, or else VideoLAN's page. False if neither opens. */
    fun getVlc(context: Context): Boolean = listOf("market://details?id=$VLC_PACKAGE", VLC_PAGE).any { address ->
        val intent = Intent(Intent.ACTION_VIEW, address.toUri())
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }
}
