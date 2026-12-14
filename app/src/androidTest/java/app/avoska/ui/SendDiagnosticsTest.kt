package app.avoska.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppContainer
import app.avoska.BuildConfig
import app.avoska.R
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.ui.theme.AvoskaTheme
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
        openAbout { intent ->
            chooser.set(intent)
            true
        }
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
        assertEquals("text/plain", send.type)
        assertArrayEquals(arrayOf("avoska@heyvasily.com"), send.getStringArrayExtra(Intent.EXTRA_EMAIL))
        assertEquals("Avoska diagnostics ${BuildConfig.VERSION_NAME}", send.getStringExtra(Intent.EXTRA_SUBJECT))
        val uri = checkNotNull(send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals("content", uri.scheme)
        assertEquals("${compose.activity.packageName}.diagnostics", uri.authority)
        for (intent in listOf(launched, send)) {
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
    }

    @Test
    fun missingEmailAppLeavesAboutOpenAndExplainsHowToSend() {
        openAbout { false }
        compose.onNodeWithText(text(R.string.send_diagnostics)).performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText(text(R.string.diagnostics_no_email))).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(text(R.string.diagnostics_no_email)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.view_diagnostics)).assertIsDisplayed()
    }

    private fun openAbout(launch: (Intent) -> Boolean) {
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        compose.setContent {
            AvoskaTheme {
                AppNavigation(
                    container.engine, container.settings, listOf(Screen.Settings), onExit = {},
                    launchDiagnostics = { _, intent -> launch(intent) },
                )
            }
        }
        compose.onNodeWithText(text(R.string.about)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.send_diagnostics)).assertIsDisplayed()
    }

    private fun text(id: Int) = compose.activity.getString(id)
}
