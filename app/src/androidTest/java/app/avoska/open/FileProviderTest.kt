package app.avoska.open

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.engine.OpenTarget
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Flow 8: the library is readable by another app only through a grant for one file. */
@RunWith(AndroidJUnit4::class)
class FileProviderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val dir = File(context.filesDir, "library/provider-test")
    private val video = File(dir, "Episode 01.mkv")
    private val subtitles = File(dir, "Episode 01.en.srt")
    private val bytes = ByteArray(70_000) { (it * 31 % 251).toByte() }

    init {
        dir.mkdirs()
        video.writeBytes(bytes)
        subtitles.writeText("1\n00:00:00,000 --> 00:00:05,000\nHello\n")
    }

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    /** What the shell, another app's uid, reads from the URI. */
    private fun shellRead(uri: Uri): ByteArray {
        val output = automation.executeShellCommand("content read --uri $uri")
        return ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
    }

    @Test
    fun anotherAppReadsTheExactBytesOnlyWithAGrant() {
        val uri = FileOpener.uri(context, video)
        assertEquals("content", uri.scheme)
        assertEquals("${context.packageName}.files", uri.authority)
        assertFalse("read without a grant", shellRead(uri).contentEquals(bytes))

        context.grantUriPermission("com.android.shell", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            assertArrayEquals(bytes, shellRead(uri))
        } finally {
            context.revokeUriPermission("com.android.shell", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    @Test
    fun providerReportsDisplayNameAndSize() {
        context.contentResolver.query(FileOpener.uri(context, video), null, null, null, null).use { cursor ->
            assertTrue(cursor!!.moveToFirst())
            assertEquals(video.name, cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
            assertEquals(bytes.size.toLong(), cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE)))
        }
    }

    @Test
    fun viewIntentGrantsReadForTheVideoAndItsSubtitles() {
        val intent = FileOpener.viewIntent(context, OpenTarget(video, "Series/Episode 01.mkv", listOf(subtitles)))
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("video/x-matroska", intent.type)
        assertEquals(FileOpener.uri(context, video), intent.data)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(0, intent.flags and (Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
        val clip = requireNotNull(intent.clipData)
        assertEquals(listOf(FileOpener.uri(context, video), FileOpener.uri(context, subtitles)), (0 until clip.itemCount).map { clip.getItemAt(it).uri })
    }

    @Test
    fun missingFilesAndFilesNoAppOpensAreReported() {
        assertEquals(OpenResult.MISSING, FileOpener.open(context, null))
        assertEquals(OpenResult.MISSING, FileOpener.open(context, OpenTarget(File(dir, "gone.mkv"), "gone.mkv")))
        val outside = File(context.cacheDir, "outside.mkv").apply { writeBytes(bytes) }
        try {
            assertEquals(OpenResult.MISSING, FileOpener.open(context, OpenTarget(outside, "outside.mkv"), chooseApp = true))
        } finally {
            outside.delete()
        }
        // A type of the test's own, under a top-level type no app registers, so no installed app can
        // claim it. Generic types such as application/octet-stream have handlers on some images.
        val unknown = OpenTarget(File(dir, "probe.bin").apply { writeBytes(bytes) }, "probe.bin")
        // Names the cause if an image ever has a handler; it sees only the apps visible to this app.
        val handlers = context.packageManager.queryIntentActivities(FileOpener.viewIntent(context, unknown, NO_APP_TYPE), 0)
        assertEquals("apps that open $NO_APP_TYPE", emptyList<String>(), handlers.map { it.activityInfo.packageName + "/" + it.activityInfo.name })
        assertEquals(OpenResult.NO_APP, FileOpener.open(context, unknown, NO_APP_TYPE))
        assertEquals(OpenResult.NO_APP, FileOpener.open(context, unknown, NO_APP_TYPE, chooseApp = true))
    }

    /** Flow 8: an app package goes to the package installer, with a read grant, once installs are allowed. */
    @Test
    fun anAppPackageOpensInTheInstallerOnlyWhenInstallsAreAllowed() {
        // Without the declaration the installer refuses the package, and Android offers no switch to allow it.
        val requested = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions
        assertTrue(Manifest.permission.REQUEST_INSTALL_PACKAGES in requested.orEmpty())
        val apk = OpenTarget(File(dir, "Tool.apk").apply { writeBytes(bytes) }, "Tool.apk")
        val intent = FileOpener.viewIntent(context, apk)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val handler = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
        assertTrue("handler $handler", handler?.packageName.orEmpty().endsWith(".packageinstaller"))

        // Changing the setting from a test would kill the app's process, so the test sees the default.
        assumeFalse("installs are allowed on this device", context.packageManager.canRequestPackageInstalls())
        assertEquals(OpenResult.INSTALL_NOT_ALLOWED, FileOpener.open(context, apk))
        assertEquals(OpenResult.INSTALL_NOT_ALLOWED, FileOpener.open(context, apk, chooseApp = true))
    }

    private companion object {
        const val NO_APP_TYPE = "x-avoska-test/no-app"
    }
}
