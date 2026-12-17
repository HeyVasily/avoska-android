package app.avoska.ui.share

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.InputStream

/** One item another app shares: its display name, its size when known, and its content. */
class SharedSource(val name: String, val size: Long?, val open: () -> InputStream)

/** Reads what an `ACTION_SEND` or `ACTION_SEND_MULTIPLE` intent shares. */
object SharedSources {
    fun read(context: Context, intent: Intent): List<SharedSource> {
        val resolver = context.contentResolver
        val uris = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return emptyList()
        }.ifEmpty {
            val clip = intent.clipData
            (0 until (clip?.itemCount ?: 0)).mapNotNull { clip?.getItemAt(it)?.uri }
        }
        val streams = uris.distinct().filter { foreign(it.scheme, it.authority, context.packageName) }.map { source(resolver, it) }
        if (streams.isNotEmpty() || intent.action != Intent.ACTION_SEND) return streams
        // Text shared without a file, such as a link: saved as a text file.
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() ?: return emptyList()
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.let(::fileName)?.takeIf { it.isNotEmpty() }
        val bytes = text.toByteArray(Charsets.UTF_8)
        return listOf(SharedSource("${subject ?: "Shared text"}.txt", bytes.size.toLong()) { bytes.inputStream() })
    }

    /**
     * Only another app's content: never a plain file path nor one of this app's own providers,
     * so a sharing app cannot make Avoska send its own private files.
     */
    internal fun foreign(scheme: String?, authority: String?, packageName: String): Boolean =
        scheme == ContentResolver.SCHEME_CONTENT && authority != null &&
            authority != packageName && !authority.startsWith("$packageName.")

    private fun source(resolver: ContentResolver, uri: Uri): SharedSource {
        var name: String? = null
        var size: Long? = null
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !c.isNull(it) }?.let { name = c.getString(it) }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                }
            }
        }
        val fallback = uri.lastPathSegment?.let(::fileName)?.takeIf { it.isNotEmpty() && '.' in it }
            ?: ("Shared file" + (runCatching { resolver.getType(uri) }.getOrNull()
                ?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }?.let { ".$it" } ?: ""))
        return SharedSource(name?.let(::fileName)?.takeIf { it.isNotEmpty() } ?: fallback, size?.takeIf { it >= 0 }) {
            checkNotNull(resolver.openInputStream(uri)) { "The shared file could not be opened" }
        }
    }

    /** The last part of a name that may hold a path. */
    private fun fileName(name: String) = name.substringAfterLast('/').trim()
}
