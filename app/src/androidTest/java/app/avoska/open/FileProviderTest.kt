package app.avoska.open

import android.Manifest
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.engine.OpenTarget
import app.avoska.ui.share.ShareActivity
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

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

    /** The chooser [FileOpener.share] opens for [target]; it does not show. */
    private fun chooserFor(target: OpenTarget): Intent {
        var started: Intent? = null
        val recorder = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                started = intent
            }
        }
        assertEquals(OpenResult.OPENED, FileOpener.share(recorder, target))
        return requireNotNull(started)
    }

    private fun sentBy(chooser: Intent): Intent = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))

    @Test
    fun shareOffersOneFileToOtherAppsWithAReadGrantOnly() {
        val uri = FileOpener.uri(context, video)
        val chooser = chooserFor(OpenTarget(video, video.name, listOf(subtitles)))
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val excluded = chooser.getParcelableArrayExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, ComponentName::class.java)
        assertEquals(listOf(ComponentName(context, ShareActivity::class.java)), excluded?.toList())

        val send = sentBy(chooser)
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("video/x-matroska", send.type)
        assertNull(send.data)
        assertEquals(uri, send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(setOf(Intent.EXTRA_STREAM), send.extras?.keySet())
        // The system's chooser passes the grant on, so both intents carry it, for the video alone.
        for (intent in listOf(chooser, send)) {
            val grants = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags and grants)
            val clip = requireNotNull(intent.clipData)
            assertEquals(listOf(uri), (0 until clip.itemCount).map { clip.getItemAt(it).uri })
        }

        // Sharing an app package installs nothing, so it does not wait for that permission.
        val apk = File(dir, "Tool.apk").apply { writeBytes(bytes) }
        assertEquals(MimeTypes.PACKAGE, sentBy(chooserFor(OpenTarget(apk, apk.name))).type)
    }

    @Test
    fun theReceivingAppReadsTheSharedFileUnderItsNameAndCannotChangeIt() {
        val file = File(dir, "R\u00e9sum\u00e9 \u65e5\u672c 100% #1.qzx").apply { writeBytes(bytes) }
        val send = sentBy(chooserFor(OpenTarget(file, file.name)))
        assertEquals("application/octet-stream", send.type)

        val report = CompletableFuture<Bundle>()
        val messenger = Messenger(Handler(Looper.getMainLooper()) { report.complete(it.data) })
        context.startActivity(
            Intent(send).setClass(InstrumentationRegistry.getInstrumentation().context, ShareReceiverActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(ShareReceiverActivity.REPORT, messenger)
                .putExtra(ShareReceiverActivity.OTHER, FileOpener.uri(context, video)),
        )
        val received = report.get(30, TimeUnit.SECONDS)
        val refused = SecurityException::class.java.name
        assertEquals(ShareReceiverActivity.ALLOWED, received.getString("read"))
        assertEquals(file.name, received.getString("name"))
        assertArrayEquals(bytes, received.getByteArray("bytes"))
        assertEquals("another file", refused, received.getString("readOther"))
        assertEquals("write", refused, received.getString("write"))
        assertEquals("delete", refused, received.getString("delete"))
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test
    fun shareReportsAMissingCopy() {
        assertEquals(OpenResult.MISSING, FileOpener.share(context, null))
        assertEquals(OpenResult.MISSING, FileOpener.share(context, OpenTarget(File(dir, "gone.pdf"), "gone.pdf")))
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
