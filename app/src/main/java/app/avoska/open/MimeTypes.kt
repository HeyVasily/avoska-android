package app.avoska.open

/**
 * The MIME type an opened file is offered under. Video rows always get a `video/` type, so a
 * player is chosen even where the platform table does not know the extension.
 */
object MimeTypes {
    /** The extensions the file list shows as video, with their types. */
    val VIDEO = mapOf(
        "mp4" to "video/mp4", "m4v" to "video/x-m4v", "mkv" to "video/x-matroska", "webm" to "video/webm",
        "mov" to "video/quicktime", "avi" to "video/x-msvideo", "ts" to "video/mp2t", "m2ts" to "video/mp2t",
        "mpg" to "video/mpeg", "mpeg" to "video/mpeg", "wmv" to "video/x-ms-wmv", "flv" to "video/x-flv",
        "3gp" to "video/3gpp",
    )

    /** Subtitle files that open with a video when they sit next to it. */
    val SUBTITLES = mapOf(
        "srt" to "application/x-subrip", "ass" to "text/x-ssa", "ssa" to "text/x-ssa",
        "vtt" to "text/vtt", "sub" to "text/x-microdvd",
    )

    /** An Android app package; the system's package installer opens it. */
    const val PACKAGE = "application/vnd.android.package-archive"

    private const val FALLBACK = "application/octet-stream"

    fun extension(name: String): String = name.substringAfterLast('/').substringAfterLast('.', "").lowercase()

    fun isVideo(name: String): Boolean = extension(name) in VIDEO

    fun isSubtitle(name: String): Boolean = extension(name) in SUBTITLES

    /**
     * Whether [candidate] is a subtitle file of the video [video], both file names in one directory:
     * the video's exact stem, then `.`, an optional language part without dots, and a subtitle
     * extension ("Movie.srt", "Movie.en.srt"; not "Movie 2.srt").
     */
    fun isSubtitleFor(video: String, candidate: String): Boolean {
        val stem = video.substringBeforeLast('.')
        if (!isSubtitle(candidate) || !candidate.startsWith("$stem.")) return false
        return candidate.removePrefix("$stem.").count { it == '.' } <= 1
    }

    /** [platform] is the system's table, such as `MimeTypeMap.getMimeTypeFromExtension`. */
    fun of(name: String, platform: (String) -> String?): String {
        val extension = extension(name)
        return VIDEO[extension] ?: SUBTITLES[extension] ?: PACKAGE.takeIf { extension == "apk" }
            ?: extension.takeIf { it.isNotEmpty() }?.let(platform)?.takeIf { '/' in it } ?: FALLBACK
    }
}
