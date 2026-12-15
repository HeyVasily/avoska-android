package app.avoska.player

import android.content.Intent
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import app.avoska.engine.OpenTarget
import app.avoska.open.FileOpener
import java.io.File
import java.util.Locale

private const val FILE = "file"
private const val NAME = "name"
private const val SUBTITLES = "subtitles"
private const val CONTENT_ID = "contentId"

internal fun Intent.putTarget(target: OpenTarget): Intent =
    putExtra(FILE, target.file.path)
        .putExtra(NAME, target.name)
        .putExtra(SUBTITLES, target.subtitles.map { it.path }.toTypedArray())
        .putExtra(CONTENT_ID, target.contentId)

internal fun Intent.target(): OpenTarget? {
    val file = getStringExtra(FILE) ?: return null
    val name = getStringExtra(NAME) ?: return null
    return OpenTarget(File(file), name, getStringArrayExtra(SUBTITLES).orEmpty().map(::File), getStringExtra(CONTENT_ID))
}

internal val OpenTarget.uri: Uri get() = Uri.fromFile(file)

/** The video with the subtitles Media3 can read. The media ID is the content ID, empty without one. */
internal fun OpenTarget.mediaItem(locale: Locale): MediaItem {
    val tracks = subtitleTracks()
    val shown = tracks.firstOrNull { it.locale?.language == locale.language } ?: tracks.firstOrNull()
    return MediaItem.Builder()
        .setUri(uri)
        .setMediaId(contentId.orEmpty())
        // The session hides the URI from its controllers; this one tells them which file is open.
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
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

private class SubtitleTrack(val file: File, val mime: String, val locale: Locale?, val label: String?)

@OptIn(UnstableApi::class)
private fun OpenTarget.subtitleTracks(): List<SubtitleTrack> {
    val parsers = DefaultSubtitleParserFactory()
    return subtitles.mapNotNull { file ->
        val mime = FileOpener.mimeType(file.name)
        if (!parsers.supportsFormat(Format.Builder().setSampleMimeType(mime).build())) return@mapNotNull null
        // "Movie.en.srt" next to "Movie.mkv": a part that names a language, or else a label.
        val part = file.name.removePrefix(name.substringBeforeLast('.')).substringBeforeLast('.').removePrefix(".")
        val locale = Locale.forLanguageTag(part.replace('_', '-'))
            .takeIf { it.language.length in 2..3 && it.displayLanguage != it.language }
        SubtitleTrack(file, mime, locale, if (locale == null) part.ifEmpty { file.name } else null)
    }
}
