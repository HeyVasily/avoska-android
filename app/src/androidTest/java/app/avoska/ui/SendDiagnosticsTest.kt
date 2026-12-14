package app.avoska.ui

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppContainer
import app.avoska.BuildConfig
import app.avoska.R
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.Diagnostics
import app.avoska.ui.theme.AvoskaTheme
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SendDiagnosticsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun aboutSharesThePreviewedTextWithEmailExtrasAndReadableAttachment() {
        val chooser = AtomicReference<Intent>()
        openAbout(
            mailPackages = listOf("fixture.firstmail", "fixture.othermail", "fixture.mailtoonly", "fixture.restricted"),
            sendPackages = listOf("fixture.messaging", "fixture.firstmail", "fixture.othermail", "fixture.restricted"),
            launch = chooser::set,
        )
        val event = "Test diagnostic event ${System.nanoTime()}"
        DiagnosticLog.info("$event before preview")
        compose.onNodeWithText(text(R.string.view_diagnostics)).performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("Avoska diagnostics")).fetchSemanticsNodes().isNotEmpty()
        }
        DiagnosticLog.info("$event after preview")
        compose.onNodeWithText(text(R.string.send_diagnostics)).performClick()
        compose.waitUntil(15_000) { chooser.get() != null }

        val launched = chooser.get()
        assertEquals(Intent.ACTION_CHOOSER, launched.action)
        val send = checkNotNull(launched.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("fixture.firstmail", send.`package`)
        assertEquals("text/plain", send.type)
        assertArrayEquals(arrayOf("avoska@heyvasily.com"), send.getStringArrayExtra(Intent.EXTRA_EMAIL))
        assertEquals("Avoska diagnostics ${BuildConfig.VERSION_NAME}", send.getStringExtra(Intent.EXTRA_SUBJECT))
        val uri = checkNotNull(send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals("content", uri.scheme)
        assertEquals("${compose.activity.packageName}.diagnostics", uri.authority)
        val alternate = checkNotNull(launched.getParcelableArrayExtra(Intent.EXTRA_ALTERNATE_INTENTS, Intent::class.java)).single()
        assertEquals("fixture.othermail", alternate.`package`)
        assertEquals(uri, alternate.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        for (intent in listOf(launched, send, alternate)) {
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertFalse(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
            assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
        }

        val report = compose.activity.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        assertNotNull(report)
        checkNotNull(report)
        assertTrue(report.contains("Current screen: Settings > About"))
        assertTrue(report.contains("Navigation stack: folders > settings"))
        assertTrue(report.contains("App log (last 6 hours):"))
        assertTrue(report.contains("$event before preview"))
        assertFalse(report.contains("$event after preview"))

        // Age alone cannot remove an attachment while it is still among the ten newest.
        val directory = File(compose.activity.filesDir, "diagnostics")
        val original = File(directory, checkNotNull(uri.lastPathSegment))
        assertTrue(original.setLastModified(System.currentTimeMillis() - Duration.ofDays(2).toMillis()))
        chooser.set(null)
        val sendAgain = hasText(text(R.string.send_diagnostics)) and isEnabled()
        compose.waitUntil(15_000) { compose.onAllNodes(sendAgain).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(sendAgain).performClick()
        compose.waitUntil(15_000) { chooser.get() != null }
        val nextSend = checkNotNull(chooser.get().getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertTrue(uri != nextSend.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(report, compose.activity.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() })
    }

    @Test
    fun missingEmailAppLeavesAboutOpenAndExplainsHowToSend() {
        val directory = File(compose.activity.filesDir, "diagnostics").apply { mkdirs() }
        val legacy = File(compose.activity.cacheDir, "diagnostics").apply { mkdirs() }
        fun reports() = listOf(directory, legacy).flatMap { it.listFiles().orEmpty().asList() }
            .filter { it.name.startsWith("avoska-diagnostics-") && it.extension == "txt" }.toSet()
        val existing = reports()
        val old = System.currentTimeMillis() - Duration.ofDays(30).toMillis()
        val fixtures = (0 until 10).map { index ->
            val location = if (index == 0) legacy else directory
            File.createTempFile("avoska-diagnostics-fixture-", ".txt", location).apply {
                writeText("fixture")
                assertTrue(setLastModified(old + index * 1_000))
            }
        }
        try {
            openAbout(mailPackages = listOf("fixture.mailtoonly"), sendPackages = listOf("fixture.messaging")) {
                error("A package that handles only one of the intents must not receive the report")
            }
            compose.onNodeWithText(text(R.string.send_diagnostics)).performClick()
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasText(text(R.string.diagnostics_no_email))).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(text(R.string.diagnostics_no_email)).assertIsDisplayed()
            compose.onNodeWithText(text(R.string.view_diagnostics)).assertIsDisplayed()

            val newest = reports()
            assertEquals(10, newest.size)
            assertFalse(fixtures.first().exists())
            assertEquals(1, (newest - existing - fixtures.toSet()).size)
        } finally {
            (reports() - existing).forEach { it.delete() }
        }
    }

    private fun openAbout(mailPackages: List<String>, sendPackages: List<String>, launch: (Intent) -> Unit) {
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        compose.setContent {
            AvoskaTheme {
                AppNavigation(
                    container.engine, container.settings, listOf(Screen.Settings), onExit = {},
                    shareDiagnostics = { context, report ->
                        Diagnostics.share(
                            context,
                            report,
                            queryActivities = { intent ->
                                val packages = when (intent.action) {
                                    Intent.ACTION_SENDTO -> {
                                        assertEquals("mailto", intent.data?.scheme)
                                        mailPackages
                                    }
                                    Intent.ACTION_SEND -> {
                                        assertEquals("text/plain", intent.type)
                                        val uri = checkNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
                                        assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
                                        sendPackages
                                    }
                                    else -> error("Unexpected resolver intent")
                                }
                                packages.map { name ->
                                    ResolveInfo().apply {
                                        activityInfo = ActivityInfo().apply {
                                            packageName = name
                                            exported = true
                                            if (name == "fixture.restricted" && intent.action == Intent.ACTION_SEND) {
                                                permission = "fixture.permission.RESTRICTED"
                                            }
                                        }
                                    }
                                }
                            },
                            startActivity = launch,
                        )
                    },
                )
            }
        }
        compose.onNodeWithText(text(R.string.about)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.send_diagnostics)).assertIsDisplayed()
    }

    private fun text(id: Int) = compose.activity.getString(id)
}
