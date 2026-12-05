package app.avoska.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AppContainer
import app.avoska.AvoskaApp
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

    @Before
    fun openScreen() {
        container = (compose.activity.application as AvoskaApp).container()
        compose.setContent {
            AvoskaTheme { AppNavigation(container, listOf(Screen.Settings, Screen.NetworkServers), onExit = {}) }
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

        // System Back.
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        // The dialog is its own window: it exists before that window reports being displayed.
        compose.onNodeWithText(text(R.string.network_servers_discard_title)).assertExists()
        compose.onNodeWithText(text(R.string.keep_editing)).performClick()
        compose.onNodeWithText(text(R.string.network_servers_discard_title)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.network_servers_intro)).assertIsDisplayed()

        // The top bar's arrow.
        compose.onNodeWithContentDescription(text(R.string.back)).performClick()
        compose.onNodeWithText(text(R.string.network_servers_discard_title)).assertExists()
        compose.onNodeWithText(text(R.string.discard)).performClick()
        compose.onNodeWithText(text(R.string.network_servers_intro)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.settings)).assertIsDisplayed()
        assertEquals(saved, container.settings.preferences.value.networkServers)
    }
}
