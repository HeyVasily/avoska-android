package app.avoska.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.R
import app.avoska.engine.Connection
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.Device
import app.avoska.ui.pairing.ComputersScreen
import app.avoska.ui.theme.AvoskaTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Duration
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class ComputersScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun label(id: Int, vararg args: Any) = compose.activity.getString(id, *args)

    @Test
    fun listsEveryComputerWithItsConnectionAndTheNextSteps() {
        val now = Instant.parse("2026-12-13T12:00:00Z")
        val status = DemoSyncEngine(CoroutineScope(Dispatchers.Main), autoAdvance = false).status.value.copy(
            devices = listOf(
                Device("OFFICEX-AAAAAAA", "Office PC", connected = true),
                Device("LAPTOPX-BBBBBBB", "Laptop", connected = false, lastSeen = now.minus(Duration.ofHours(3))),
                Device("NASXXXX-CCCCCCC", null, connected = false),
            ),
            folders = emptyList(),
            pendingOffers = emptyList(),
            connection = Connection.Online(1, 3),
        )
        var added = 0
        var settings = 0
        compose.setContent {
            AvoskaTheme {
                ComputersScreen(status, active = true, onAddComputer = { added++ }, onOpenSettings = { settings++ }, now = { now })
            }
        }
        compose.onNodeWithText(label(R.string.computers_title)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.computers_share_folder)).assertIsDisplayed()
        compose.onNodeWithText("Office PC").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.connected)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.computer_offline_seen, "3 hours ago")).assertIsDisplayed()
        compose.onNodeWithText("NASXXXX").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.computer_never_connected)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.pairing_keep_open)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.add_another_computer)).performClick()
        compose.onNodeWithContentDescription(label(R.string.settings)).performClick()
        compose.onNodeWithContentDescription(label(R.string.back)).assertDoesNotExist()
        compose.runOnIdle { assertEquals(1 to 1, added to settings) }
    }

    @Test
    fun whileSyncthingStartsComputersAreConnecting() {
        val status = DemoSyncEngine(CoroutineScope(Dispatchers.Main), autoAdvance = false).status.value.copy(
            devices = listOf(Device("LAPTOPX-BBBBBBB", "Laptop", connected = false)),
            folders = emptyList(),
            pendingOffers = emptyList(),
            connection = Connection.Connecting,
        )
        compose.setContent { AvoskaTheme { ComputersScreen(status, active = true, onAddComputer = {}, onOpenSettings = {}) } }
        compose.onNodeWithText(label(R.string.computers_none_connected)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.status_connecting)).assertIsDisplayed()
    }
}
