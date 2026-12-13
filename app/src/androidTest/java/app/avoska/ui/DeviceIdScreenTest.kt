package app.avoska.ui

import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.ui.settings.DeviceIdScreen
import app.avoska.ui.settings.DeviceIdViewModel
import app.avoska.ui.theme.AvoskaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceIdScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun shareSendsTheInstructionAndDisplayedIdInAChooser() {
        var outgoing: Intent? = null
        val context = object : ContextWrapper(compose.activity) {
            override fun startActivity(intent: Intent) {
                outgoing = intent
            }
        }
        compose.setContent {
            val scope = rememberCoroutineScope()
            val engine = remember { DemoSyncEngine(scope, autoAdvance = false) }
            AvoskaTheme {
                CompositionLocalProvider(LocalContext provides context) {
                    DeviceIdScreen(viewModel { DeviceIdViewModel(engine) }, onBack = {})
                }
            }
        }

        val id = DemoData.THIS_DEVICE_ID
        val displayed = id.split('-').chunked(4).joinToString("\n") { it.joinToString("-") }
        compose.onNodeWithText(displayed).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.share)).performClick()
        compose.runOnIdle {
            val chooser = checkNotNull(outgoing)
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val send = checkNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals("text/plain", send.type)
            assertEquals(
                "In Syncthing choose Add Remote Device and paste this ID\n$id",
                send.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
            )
        }
    }
}
