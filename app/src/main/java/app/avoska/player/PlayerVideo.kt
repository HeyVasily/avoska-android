package app.avoska.player

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import app.avoska.engine.FileRef
import app.avoska.engine.FileStamp
import app.avoska.engine.OpenTarget
import app.avoska.open.FileOpener
import java.io.File
import java.util.Locale

private const val FILE = "file"
private const val NAME = "name"
private const val SUBTITLES = "subtitles"
private const val CONTENT_ID = "contentId"
private const val FOLDER = "folder"
private const val PATH = "path"
private const val SIZE = "size"
private const val MODIFIED = "modified"

internal fun Intent.putTarget(target: OpenTarget): Intent =
    putExtra(FILE, target.file.path)
        .putExtra(NAME, target.name)
        .putExtra(SUBTITLES, target.subtitles.map { it.path }.toTypedArray())
        .putExtra(CONTENT_ID, target.contentId)
        .putExtra(FOLDER, target.ref?.folderId)
        .putExtra(PATH, target.ref?.path)
        .apply { target.stamp?.let { putExtra(SIZE, it.size).putExtra(MODIFIED, it.modifiedMillis) } }

internal fun Intent.target(): OpenTarget? {
    val file = getStringExtra(FILE) ?: return null
    val name = getStringExtra(NAME) ?: return null
    val ref = getStringExtra(FOLDER)?.let { folder -> getStringExtra(PATH)?.let { FileRef(folder, it) } }
    val stamp = if (hasExtra(SIZE)) FileStamp(getLongExtra(SIZE, 0), getLongExtra(MODIFIED, 0)) else null
    return OpenTarget(File(file), name, getStringArrayExtra(SUBTITLES).orEmpty().map(::File), getStringExtra(CONTENT_ID), ref, stamp)
}

/** The video that [mediaItem] was made from. */
internal fun MediaItem.target(): OpenTarget? = requestMetadata.extras?.let { Intent().putExtras(it).target() }

/**
 * The same file as it is on the device now: an update may have replaced it since it was opened. Null
 * when [find] no longer knows it, even if its data is still there: the user may have removed it.
 */
internal fun OpenTarget.published(find: (FileRef) -> OpenTarget?): OpenTarget? = if (ref == null) this else find(ref)

internal val OpenTarget.uri: Uri get() = Uri.fromFile(file)

/** The video with the subtitles Media3 can read. The media ID is the content ID, empty without one. */
internal fun OpenTarget.mediaItem(locale: Locale): MediaItem {
    val tracks = subtitleTracks()
    val shown = tracks.firstOrNull { it.locale?.language == normalized(locale.toLanguageTag()).language } ?: tracks.firstOrNull()
    return MediaItem.Builder()
        .setUri(uri)
        .setMediaId(contentId.orEmpty())
        // The session hides the URI from its controllers; this one tells them which file is open. The
        // extras open the same video from the notification.
        .setRequestMetadata(
            MediaItem.RequestMetadata.Builder().setMediaUri(uri).setExtras(Bundle(Intent().putTarget(this).extras)).build(),
        )
        .setMediaMetadata(MediaMetadata.Builder().setTitle(name).build())
        .setSubtitleConfigurations(
            tracks.map { track ->
                MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(track.file))
                    .setMimeType(track.mime)
                    .setLanguage(track.locale?.toLanguageTag())
                    .setLabel(track.label)
                    .setSelectionFlags(if (track === shown) C.SELECTION_FLAG_DEFAULT else 0)
                    .build()
            },
        )
        .build()
}

/** With one code for each language: "eng" and "en" are both "en". */
@OptIn(UnstableApi::class)
private fun normalized(tag: String): Locale = Locale.forLanguageTag(Util.normalizeLanguageCode(tag))

private class SubtitleTrack(val file: File, val mime: String, val locale: Locale?, val label: String?)

@OptIn(UnstableApi::class)
private fun OpenTarget.subtitleTracks(): List<SubtitleTrack> {
    val parsers = DefaultSubtitleParserFactory()
    return subtitles.mapNotNull { file ->
        val mime = FileOpener.mimeType(file.name)
        if (!parsers.supportsFormat(Format.Builder().setSampleMimeType(mime).build())) return@mapNotNull null
        // "Movie.en.srt" next to "Movie.mkv": a part that names a language, or else a label.
        val part = file.name.removePrefix(name.substringBeforeLast('.')).substringBeforeLast('.').removePrefix(".")
        val locale = normalized(part)
            .takeIf { it.language.length in 2..3 && it.displayLanguage != it.language }
        SubtitleTrack(file, mime, locale, if (locale == null) part.ifEmpty { file.name } else null)
    }
}
