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
import app.avoska.engine.OpenTarget
import app.avoska.open.FileOpener
import java.io.File
import java.util.Locale

private const val FILE = "file"
private const val NAME = "name"
private const val SUBTITLES = "subtitles"
private const val FOLDER = "folder"
private const val PATH = "path"

internal fun Intent.putTarget(target: OpenTarget): Intent =
    putExtra(FILE, target.file.path)
        .putExtra(NAME, target.name)
        .putExtra(SUBTITLES, target.subtitles.map { it.path }.toTypedArray())
        .putExtra(FOLDER, target.ref?.folderId)
        .putExtra(PATH, target.ref?.path)

internal fun Intent.target(): OpenTarget? {
    val file = getStringExtra(FILE) ?: return null
    val name = getStringExtra(NAME) ?: return null
    val ref = getStringExtra(FOLDER)?.let { folder -> getStringExtra(PATH)?.let { FileRef(folder, it) } }
    return OpenTarget(File(file), name, getStringArrayExtra(SUBTITLES).orEmpty().map(::File), ref)
}

/**
 * The same file as it is on the device now: an update may have replaced it since it was opened. Null
 * when [find] no longer knows it, even if its data is still there: the user may have removed it.
 */
internal fun OpenTarget.published(find: (FileRef) -> OpenTarget?): OpenTarget? = if (ref == null) this else find(ref)

/** The video with the subtitles Media3 can read. [key] names the open file ([PinnedVideo.key]). */
@OptIn(UnstableApi::class)
internal fun OpenTarget.mediaItem(locale: Locale, key: String): MediaItem {
    val tracks = subtitleTracks()
    val shown = tracks.firstOrNull { it.locale?.language == normalized(locale.toLanguageTag()).language } ?: tracks.firstOrNull()
    return MediaItem.Builder()
        .setUri(Uri.fromFile(file))
        .setMediaId(key)
        // Tells the video's own reads from those of its subtitles.
        .setCustomCacheKey(key)
        // They open the same video from the notification.
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setExtras(Bundle(Intent().putTarget(this).extras)).build())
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
