package app.avoska.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.AppSettings
import app.avoska.ui.files.FilesScreen
import app.avoska.ui.files.FilesViewModel
import app.avoska.ui.theme.AvoskaTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FilesScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun rendersTheFileSizeAndIdleFreeSpaceHint() {
        val file = DemoData.files().first { it.ref.path == "Series/Episode 01.mkv" }
        compose.setContent {
            val scope = rememberCoroutineScope()
            val engine = remember {
                val state = DemoData.initialState().copy(connecting = false, files = mapOf(file.ref to file))
                DemoSyncEngine(scope, state, autoAdvance = false)
            }
            val model = viewModel { FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, dir = "Series") }
            AvoskaTheme {
                FilesScreen(model, onBack = {}, onOpenFolder = {}, onOpenSettings = {})
            }
        }

        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Episode 01.mkv").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasText("Episode 01.mkv") and hasText("1.8 GB", substring = true)).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.free_on_device, "41 GB")).assertIsDisplayed()
    }
}
