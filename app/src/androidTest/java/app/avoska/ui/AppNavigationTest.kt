package app.avoska.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppContainer
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.ui.theme.AvoskaTheme
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun folderListBackAndRestoreThenAcceptAndRemove() {
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        val engine = container.engine as DemoSyncEngine
        engine.autoAdvance = false
        engine.connectPendingDevices()
        val restore = StateRestorationTester(compose)
        val initialStack = startStack(engine.status.value)
        restore.setContent { AvoskaTheme { AppNavigation(container, initialStack, onExit = {}) } }

        fun label(id: Int) = compose.activity.getString(id)
        val back = compose.onNodeWithContentDescription(label(R.string.back))
        val books = compose.onNodeWithText("Books")
        val files = compose.onNodeWithText(label(R.string.tab_all_files))
        books.assertIsDisplayed().performClick()
        files.assertIsDisplayed()
        restore.emulateSavedInstanceStateRestore()
        files.assertIsDisplayed()
        back.assertIsDisplayed().performClick()
        books.assertIsDisplayed()

        compose.runOnIdle { engine.removeFolder("books") }
        files.assertIsDisplayed()
        back.assertDoesNotExist()
        runBlocking { engine.addDevice(DemoData.SCANNED_DEVICE_ID) }
        compose.runOnIdle { engine.connectPendingDevices() }
        compose.onNodeWithText(label(R.string.accept)).performClick()
        compose.onNodeWithText("Photos").assertIsDisplayed()
        files.assertIsDisplayed()
        back.assertIsDisplayed()

        compose.runOnIdle {
            engine.removeFolder(DemoData.FOLDER_ID)
            engine.removeFolder(DemoData.OFFERED_FOLDER_ID)
        }
        compose.onNodeWithText(label(R.string.confirm_on_computer)).assertIsDisplayed()
    }
}
