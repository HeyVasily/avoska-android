package app.avoska.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppContainer
import app.avoska.R
import app.avoska.ui.theme.AvoskaTheme
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OpenSourceLicensesScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun opensLicensesInLightTheme() = checkLicenses(dark = false)

    @Test
    fun opensLicensesInDarkTheme() = checkLicenses(dark = true)

    private fun checkLicenses(dark: Boolean) {
        val theme = if (dark) "dark" else "light"
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        val softwareTitle = compose.activity.getString(R.string.open_source_software)
        var openedUri = ""
        val uriHandler = object : UriHandler {
            override fun openUri(uri: String) {
                openedUri = uri
                if (dark) throw IllegalArgumentException("No HTTPS handler")
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides uriHandler) {
                AvoskaTheme(darkTheme = dark) {
                    AppNavigation(container, listOf(Screen.Settings), onExit = {})
                }
            }
        }

        val subtitle = compose.activity.getString(R.string.open_source_software_hint)
        compose.onNodeWithText(subtitle).performScrollTo().assertIsDisplayed()
        capture("open-source-software-settings-$theme")
        compose.onNodeWithText(softwareTitle).performClick()
        compose.onNodeWithText(softwareTitle).assertIsDisplayed()
        compose.onNodeWithText("Syncthing").assertIsDisplayed()
        compose.onNodeWithText("Mozilla Public License 2.0", substring = true).assertIsDisplayed()
        compose.onNodeWithText("2.1.7 (d6d0181f7d46)", substring = true).assertIsDisplayed()
        capture("open-source-software-$theme")

        compose.onNodeWithText("Syncthing").performClick()
        compose.onNodeWithText("Mozilla Public License Version 2.0", substring = true).assertIsDisplayed()
        capture("syncthing-license-$theme")
        compose.onNodeWithText(compose.activity.getString(R.string.license_source)).performClick()
        compose.runOnIdle {
            assertTrue(openedUri.matches(Regex("https://github.com/syncthing/syncthing/tree/[a-f0-9]{12}|https://github.com/syncthing/syncthing/tree/v[^/]+")))
        }

        if (dark) {
            compose.onNodeWithText(openedUri).assertIsDisplayed()
        }

        compose.onNodeWithContentDescription(compose.activity.getString(R.string.back)).performClick()
        compose.onNodeWithText(softwareTitle).assertIsDisplayed()
    }

    private fun capture(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.filesDir, "$name.png").outputStream().use { output ->
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
    }
}
