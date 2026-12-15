package app.avoska.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppContainer
import app.avoska.R
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.DiagnosticText
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferResult
import app.avoska.ui.theme.AvoskaTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ViewLogTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun aboutOpensTheLogWithAFailedAutomaticRun() {
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        compose.setContent { AvoskaTheme { AppNavigation(container, listOf(Screen.Settings), onExit = {}) } }
        // The text of a failed run, as Transfers logs it, with a cause that marks this test's event.
        val failure = DiagnosticText.outcome(SyncKind.UPDATE, TransferResult.Failed(SyncFailure.OTHER), "Fixture${System.nanoTime()}")
        DiagnosticLog.info(failure)

        compose.onNodeWithText(text(R.string.about)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.view_log)).performClick()
        compose.waitUntil(15_000) { compose.onAllNodes(hasText(failure)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(failure).assertIsDisplayed()
    }

    private fun text(id: Int) = compose.activity.getString(id)
}
