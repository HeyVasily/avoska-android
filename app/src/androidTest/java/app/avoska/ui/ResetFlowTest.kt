package app.avoska.ui

import android.content.res.Configuration
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.ResetOutcome
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.ui.theme.AvoskaTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/** Reset Avoska… from its row in Settings to the answer that nothing was reset; the test never clears the app. */
@RunWith(AndroidJUnit4::class)
class ResetFlowTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val resources = instrumentation.targetContext.resources
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val resets = AtomicInteger()

    @After
    fun clean() = scope.cancel()

    private fun text(id: Int) = resources.getString(id)

    private fun await(id: Int) = compose.waitUntil(30_000) { compose.onAllNodesWithText(text(id)).fetchSemanticsNodes().isNotEmpty() }

    /** Opens an activity and waits until it has the configuration [ready] asks for; a change recreates it. */
    private fun open(ready: (Configuration) -> Boolean): ActivityScenario<ComponentActivity> {
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        compose.waitUntil(30_000) {
            var matches = false
            scenario.onActivity { matches = ready(it.resources.configuration) }
            matches
        }
        return scenario
    }

    private fun flow(ready: (Configuration) -> Boolean) {
        val engine = DemoSyncEngine(scope, autoAdvance = false)
        engine.deleteEverywhere(DemoData.FOLDER_ID, "Notes.pdf")
        open(ready).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    AvoskaTheme {
                        AppNavigation(
                            engine, AppSettings(), listOf(Screen.Files(DemoData.FOLDER_ID), Screen.Settings), onExit = {},
                            reset = { resets.incrementAndGet(); ResetOutcome.UNCHANGED },
                        )
                    }
                }
            }
            await(R.string.reset_avoska)
            compose.onNodeWithText(text(R.string.reset_avoska)).performScrollTo().performClick()
            await(R.string.reset_title)
            val unsent = resources.getQuantityString(R.plurals.reset_unsent, 1, 1)
            for (line in listOf(unsent, text(R.string.reset_text), text(R.string.reset_computers), text(R.string.reset_google))) {
                compose.onNodeWithText(line).performScrollTo().assertIsDisplayed()
            }

            // Save backup… opens over the dialog, which is back once the save ends.
            compose.onAllNodesWithText(text(R.string.save_backup))[1].performScrollTo().performClick()
            await(R.string.save_backup_title)
            compose.onNodeWithText(text(R.string.reset_title)).assertDoesNotExist()
            compose.onNodeWithText(text(R.string.cancel)).performClick()
            await(R.string.reset_title)

            compose.onNodeWithText(text(R.string.cancel)).assertIsDisplayed()
            compose.onNodeWithText(text(R.string.reset_continue)).assertIsDisplayed().performClick()
            await(R.string.reset_confirm_title)
            compose.onNodeWithText(text(R.string.reset_confirm_text)).performScrollTo().assertIsDisplayed()
            assertEquals(0, resets.get())
            compose.onNodeWithText(text(R.string.reset_action)).assertIsDisplayed().performClick()
            await(R.string.reset_failed)
            assertEquals(1, resets.get())
            compose.onNodeWithText(text(R.string.reset_action)).assertIsEnabled()
            compose.onNodeWithText(text(R.string.cancel)).assertIsDisplayed().performClick()
            compose.onNodeWithText(text(R.string.reset_confirm_title)).assertDoesNotExist()
        }
    }

    @Test
    fun theDialogsExplainOfferABackupAndConfirm() = flow { true }

    /** A dialog takes its density from the display, so the display itself changes. */
    @Test
    fun theDialogsFitASmallScreenWithLargeText() {
        // Some emulators are 320 dp wide already, so only their own width tells that the reset is done.
        var width = 0
        open { width = it.screenWidthDp; true }.close()
        try {
            shell("wm size 640x1136")
            shell("wm density 320")
            shell("settings put system font_scale 2.0")
            flow { it.fontScale == 2f && it.screenWidthDp == 320 }
        } finally {
            shell("wm size reset")
            shell("wm density reset")
            shell("settings put system font_scale 1.0")
            open { it.fontScale == 1f && it.screenWidthDp == width }.close()
        }
    }

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
}
