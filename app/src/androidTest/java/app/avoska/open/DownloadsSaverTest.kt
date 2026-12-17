package app.avoska.open

import android.content.ContentUris
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Save to Downloads: the copy is in shared Download/Avoska with the library file's bytes. */
@RunWith(AndroidJUnit4::class)
class DownloadsSaverTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.filesDir, "library/downloads-test")
    private val name = "Save test ${UUID.randomUUID()}.apk"
    private val file = File(dir, name)
    private val bytes = ByteArray(700_000) { (it * 31 % 251).toByte() }
    private var saved: Uri? = null

    init {
        dir.mkdirs()
        file.writeBytes(bytes)
    }

    @After
    fun cleanUp() {
        saved?.let { context.contentResolver.delete(it, null, null) }
        dir.deleteRecursively()
    }

    @Test
    fun savesTheExactBytesToDownloadAvoska() {
        saved = runBlocking { DownloadsSaver.save(context, file, name) }
        assertNotNull("saved", saved)

        // A query lists only published entries, so one left pending would not be found.
        val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.MIME_TYPE)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
        val found = context.contentResolver.query(downloads, columns, selection, arrayOf("Download/Avoska/", name), null)!!.use { cursor ->
            assertEquals("entries", 1, cursor.count)
            cursor.moveToFirst()
            assertEquals("application/vnd.android.package-archive", cursor.getString(1))
            ContentUris.withAppendedId(downloads, cursor.getLong(0))
        }
        assertArrayEquals(bytes, context.contentResolver.openInputStream(found)!!.use { it.readBytes() })
    }
}
