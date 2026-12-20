package app.avoska.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppContainer
import app.avoska.R
import app.avoska.ui.settings.PRIVACY_POLICY_URL
import app.avoska.ui.theme.AvoskaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PrivacyPolicyRowTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun privacyPolicyRowOpensThePolicyPage() {
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        val opened = mutableListOf<String>()
        val uriHandler = object : UriHandler {
            override fun openUri(uri: String) {
                opened += uri
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides uriHandler) {
                AvoskaTheme {
                    AppNavigation(container, listOf(Screen.Settings), onExit = {})
                }
            }
        }

        compose.onNodeWithText(compose.activity.getString(R.string.privacy_policy)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(PRIVACY_POLICY_URL), opened) }
    }
}
