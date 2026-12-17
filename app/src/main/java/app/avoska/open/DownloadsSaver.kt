package app.avoska.open

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.DiagnosticText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Save to Downloads: copies a file of the library to Download/Avoska in shared storage, where file
 * managers see it. The copy is the user's own and sync never tracks it. MediaStore needs no
 * permission for it and renames a clash ("Notes (1).pdf").
 */
object DownloadsSaver {
    private val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/Avoska"
    private const val BUFFER_BYTES = 256 * 1024

    /**
     * The app's own type for [name], else the platform's, when MediaStore maps [name]'s extension
     * to that type and so keeps the name; otherwise a generic type, which MediaStore accepts in
     * Downloads under any name, without adding a second extension.
     */
    fun mimeType(name: String, platform: (String) -> String? = MimeTypeMap.getSingleton()::getMimeTypeFromExtension): String {
        val type = MimeTypes.of(name, platform)
        val extension = MimeTypes.extension(name)
        return if (extension.isNotEmpty() && platform(extension) == type) type else GENERIC
    }

    private const val GENERIC = "application/octet-stream"

    /**
     * Copies [source] as [name] away from the main thread. The entry stays pending, hidden from
     * other apps, until the copy is complete; a failed or cancelled copy is deleted. Returns the
     * saved entry, or null on failure.
     */
    suspend fun save(context: Context, source: File, name: String): Uri? = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType(name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        var uri: Uri? = null
        var saved = false
        try {
            uri = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IOException("MediaStore refused the entry")
            val output = resolver.openOutputStream(uri, "w") ?: throw IOException("MediaStore gave no stream")
            output.use { out ->
                source.inputStream().use { input ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                    }
                }
            }
            val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, published, null, null) != 1) throw IOException("MediaStore did not publish the entry")
            saved = true
            DiagnosticLog.info("Saved to Downloads: ${DiagnosticText.file(name, source.length())}")
            uri
        } catch (e: CancellationException) {
            DiagnosticLog.info("Save to Downloads cancelled")
            throw e
        } catch (e: IOException) {
            DiagnosticLog.error("Save to Downloads", e)
            null
        } catch (e: SecurityException) {
            DiagnosticLog.error("Save to Downloads", e)
            null
        } catch (e: IllegalStateException) {
            // MediaStore throws it for a volume that is not mounted.
            DiagnosticLog.error("Save to Downloads", e)
            null
        } finally {
            val pending = uri
            if (!saved && pending != null) {
                withContext(NonCancellable) { runCatching { resolver.delete(pending, null, null) } }
            }
        }
    }
}
