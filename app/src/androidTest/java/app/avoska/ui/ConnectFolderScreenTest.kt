package app.avoska.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.ui.pairing.ConnectFolderScreen
import app.avoska.ui.pairing.ConnectFolderViewModel
import app.avoska.ui.theme.AvoskaTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConnectFolderScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun showsInstructionsWhileWaitingAndHidesTheHintWhenAnOfferArrives() {
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Main), autoAdvance = false)
        val peer = DemoData.SCANNED_DEVICE_ID
        engine.addDevice(peer)
        compose.setContent {
            AvoskaTheme {
                ConnectFolderScreen(
                    viewModel { ConnectFolderViewModel(engine, peer) },
                    firstLaunch = true,
                    onBack = {},
                    onAccepted = {},
                    onDone = {},
                )
            }
        }
        fun text(id: Int) = compose.activity.getString(id)
        val phone = engine.status.value
        val confirm = compose.activity.getString(
            R.string.pairing_confirm_step, phone.thisDeviceName, phone.thisDeviceId.substringBefore('-'),
        )
        compose.onNodeWithText(text(R.string.confirm_on_computer)).assertIsDisplayed()
        for (line in listOf(confirm, text(R.string.pairing_share_step), text(R.string.pairing_save_step),
            text(R.string.pairing_keep_open), text(R.string.no_offer_hint))) {
            compose.onNodeWithText(line).performScrollTo().assertIsDisplayed()
        }

        compose.runOnIdle { engine.connectPendingDevices() }
        compose.onNodeWithText(text(R.string.accept)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.no_offer_hint)).assertDoesNotExist()
    }
}
