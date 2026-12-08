package app.avoska.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.FolderOffer
import app.avoska.engine.SyncEngine
import app.avoska.ui.files.FilesScreen
import app.avoska.ui.files.FilesViewModel
import app.avoska.ui.theme.AvoskaTheme
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FilesScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun dismissingAFailedAcceptLetsTheNextMessageThroughWithoutRetrying() {
        val demo = DemoSyncEngine(CoroutineScope(Dispatchers.Main), autoAdvance = false)
        runBlocking { demo.addDevice(DemoData.SCANNED_DEVICE_ID) }
        demo.connectPendingDevices()
        val offer = demo.status.value.pendingOffers.single()
        val attempts = AtomicInteger()
        val engine = object : SyncEngine by demo {
            override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean {
                attempts.incrementAndGet()
                return false
            }
        }
        val notifications = Channel<Unit>(Channel.BUFFERED)
        val denials = notifications.receiveAsFlow()
        val settings = AppSettings()
        compose.setContent {
            AvoskaTheme {
                FilesScreen(
                    viewModel { FilesViewModel(engine, settings, DemoData.FOLDER_ID, "") },
                    onBack = {},
                    onOpenFolder = {},
                    onOpenSettings = {},
                    notificationDenials = denials,
                )
            }
        }

        compose.onNodeWithText(text(R.string.accept)).performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.folder_accept_failed, offer.label)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.retry)).assertIsDisplayed()
        compose.runOnIdle { check(notifications.trySend(Unit).isSuccess) }
        val next = text(R.string.message_notifications_off)
        compose.onNodeWithText(next).assertDoesNotExist()
        val dismiss = text(androidx.compose.material3.R.string.m3c_snackbar_dismiss)
        compose.onNodeWithContentDescription(dismiss).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(next).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(next).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.retry)).assertDoesNotExist()
        assertEquals(1, attempts.get())
    }

    private fun text(id: Int) = compose.activity.getString(id)
}
