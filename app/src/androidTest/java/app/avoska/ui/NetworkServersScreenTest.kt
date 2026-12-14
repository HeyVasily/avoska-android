package app.avoska.ui

import android.view.KeyEvent
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AppContainer
import app.avoska.R
import app.avoska.engine.NetworkMode
import app.avoska.engine.PublicServers
import app.avoska.ui.settings.networkServersTitle
import app.avoska.ui.theme.AvoskaTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Discovery and relays inside the app's navigation, opened from Settings, in the debug build's
 * empty activity. Nothing is saved.
 */
@RunWith(AndroidJUnit4::class)
class NetworkServersScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var container: AppContainer

    private fun text(id: Int) = compose.activity.getString(id)

    /**
     * Waits until the text is shown, or gone. The discard dialog is its own window, which joins the
     * hierarchy some frames after the state that opens it, and leaves it some frames after it closes.
     */
    private fun waitForText(id: Int, shown: Boolean = true) =
        compose.waitUntil(UI_TIMEOUT_MILLIS) { compose.onAllNodesWithText(text(id)).fetchSemanticsNodes().isNotEmpty() == shown }

    /**
     * An injected key goes to the focused window, and Android grants a resumed activity its window
     * focus only afterwards. Names the window holding focus if this one never gets it.
     */
    private fun awaitWindowFocus() {
        try {
            compose.waitUntil(UI_TIMEOUT_MILLIS) { compose.runOnUiThread<Boolean> { compose.activity.hasWindowFocus() } }
        } catch (e: ComposeTimeoutException) {
            val dump = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("dumpsys window")
            val focus = ParcelFileDescriptor.AutoCloseInputStream(dump).bufferedReader().useLines { lines ->
                lines.filter { "mCurrentFocus" in it || "mFocusedApp" in it }.joinToString("; ") { it.trim() }
            }
            throw AssertionError("the test window never got input focus: $focus", e)
        }
    }

    @Before
    fun openScreen() {
        container = AppContainer(compose.activity.applicationContext, demo = true)
        compose.setContent {
            AvoskaTheme { AppNavigation(container, listOf(Screen.Settings, Screen.NetworkServers()), onExit = {}) }
        }
    }

    @Test
    fun publicAddressesAreCollapsedUntilShown() {
        compose.onNodeWithText(text(networkServersTitle(NetworkMode.PUBLIC))).performClick()
        val address = PublicServers.discovery.first()
        compose.onNodeWithText(address).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.network_servers_show_addresses)).performScrollTo().performClick()
        compose.onNodeWithText(address).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.network_servers_hide_addresses)).performScrollTo().performClick()
        compose.onNodeWithText(address).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.network_servers_show_addresses)).assertExists()
    }

    @Test
    fun backWithUnsavedChangesAsksBeforeDiscarding() {
        val saved = container.settings.preferences.value.networkServers
        val other = if (saved.mode == NetworkMode.OFF) NetworkMode.PUBLIC else NetworkMode.OFF
        compose.onNodeWithText(text(networkServersTitle(other))).performClick()

        // System Back: the dialog asks, and the screen stays open under it.
        compose.waitForIdle()
        awaitWindowFocus()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitForText(R.string.network_servers_discard_title)
        compose.onNodeWithText(text(R.string.network_servers_intro)).assertExists()
        compose.onNodeWithText(text(R.string.keep_editing)).performClick()
        waitForText(R.string.network_servers_discard_title, shown = false)
        compose.onNodeWithText(text(R.string.network_servers_intro)).assertIsDisplayed()

        // The top bar's arrow.
        compose.onNodeWithContentDescription(text(R.string.back)).performClick()
        waitForText(R.string.network_servers_discard_title)
        compose.onNodeWithText(text(R.string.network_servers_intro)).assertExists()
        compose.onNodeWithText(text(R.string.discard)).performClick()
        waitForText(R.string.network_servers_intro, shown = false)
        compose.onNodeWithText(text(R.string.settings)).assertIsDisplayed()
        assertEquals(saved, container.settings.preferences.value.networkServers)
    }

    private companion object {
        const val UI_TIMEOUT_MILLIS = 10_000L
    }
}
