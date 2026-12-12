package app.avoska.ui

import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.ui.pairing.ConnectFolderScreen
import app.avoska.ui.pairing.ConnectFolderViewModel
import app.avoska.ui.pairing.KeepScreenOnWhileWaiting
import app.avoska.ui.theme.AvoskaTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        runBlocking { engine.addDevice(peer) }
        openWaitScreen(engine, firstLaunch = true)
        val phone = engine.status.value
        val confirm = compose.activity.getString(
            R.string.pairing_confirm_step, phone.thisDeviceName,
        )
        compose.onNodeWithText(text(R.string.confirm_on_computer)).assertIsDisplayed()
        for (line in listOf(confirm, phone.thisDeviceId, text(R.string.pairing_share_step), text(R.string.pairing_save_step),
            text(R.string.pairing_keep_open), text(R.string.no_offer_hint))) {
            compose.onNodeWithText(line).performScrollTo().assertIsDisplayed()
        }

        compose.runOnIdle { engine.connectPendingDevices() }
        compose.onNodeWithText(text(R.string.accept)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.no_offer_hint)).assertDoesNotExist()
    }

    @Test
    fun settingsKeepsTheOfferVisibleAndDisablesDoneWhenTheComputerDisconnects() {
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Main), autoAdvance = false)
        val peer = DemoData.SCANNED_DEVICE_ID
        runBlocking { engine.addDevice(peer) }
        engine.connectPendingDevices()
        openWaitScreen(engine, firstLaunch = false)
        val offer = compose.onNodeWithText(DemoData.OFFERED_FOLDER_LABEL)
        val done = compose.onNodeWithText(text(R.string.done))
        compose.onNodeWithText(text(R.string.connected)).assertIsDisplayed()
        offer.assertIsDisplayed()
        done.assertIsEnabled()

        compose.runOnIdle { engine.setDeviceConnected(peer, false) }
        assertTrue(engine.status.value.pendingOffers.any { it.deviceId == peer })
        compose.onNodeWithText(text(R.string.waiting_for_device)).assertIsDisplayed()
        offer.assertIsDisplayed()
        done.assertIsNotEnabled()
    }

    @Test
    fun stopsKeepingScreenOnAndHonorsElapsedDeadlineOnResume() {
        var elapsed = 1_000L
        lateinit var content: View
        compose.setContent {
            val view = LocalView.current
            SideEffect { content = view }
            KeepScreenOnWhileWaiting(waiting = true, elapsedRealtime = { elapsed })
        }
        compose.runOnIdle { assertTrue(content.keepScreenOn) }
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.onActivity {
            assertFalse(content.keepScreenOn)
            elapsed += 600_001L
        }
        scenario.moveToState(Lifecycle.State.RESUMED)
        compose.runOnIdle { assertFalse(content.keepScreenOn) }
    }

    private fun openWaitScreen(engine: DemoSyncEngine, firstLaunch: Boolean) {
        compose.setContent {
            AvoskaTheme {
                ConnectFolderScreen(
                    viewModel { ConnectFolderViewModel(engine, DemoData.SCANNED_DEVICE_ID, firstLaunch) },
                    firstLaunch = firstLaunch,
                    onBack = {},
                    onUseAnotherId = {},
                    onDone = {},
                )
            }
        }
    }

    private fun text(id: Int) = compose.activity.getString(id)
}
