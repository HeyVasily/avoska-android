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
import app.avoska.diagnostics.DiagnosticEvent
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.DiagnosticText
import app.avoska.diagnostics.LogNotice
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferResult
import app.avoska.ui.common.formatSize
import app.avoska.ui.settings.logText
import app.avoska.ui.theme.AvoskaTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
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

    @Test
    fun eventsReadInPlainWordsWithTheNamesTheUserKnows() {
        val status = DemoSyncEngine(CoroutineScope(Dispatchers.Main), autoAdvance = false).status.value
        val folder = status.folders.first()
        val computer = status.devices.first { it.name != null }
        val short = DiagnosticText.shortId(computer.id)
        fun shown(notice: LogNotice?) = logText(compose.activity.resources, status, DiagnosticEvent(0, DiagnosticLog.TAG, "technical", notice))

        assertEquals("${computer.name} connected", shown(LogNotice(LogNotice.Kind.CONNECTED, device = short)))
        assertEquals("ABCDEFG disconnected", shown(LogNotice(LogNotice.Kind.DISCONNECTED, device = "ABCDEFG")))
        assertEquals(
            "Sync failed in ${folder.label}: no connected computer could send a file",
            shown(LogNotice(LogNotice.Kind.FAILED, LogNotice.Subject.SYNC, LogNotice.Reason.NOT_SENT, folder.id)),
        )
        assertEquals(
            "Rename in ${folder.label} not sent: ${formatSize(3_100_000_000)} of free space needed, ${formatSize(1_200_000_000)} was free",
            shown(LogNotice(LogNotice.Kind.CHANGE_NOT_SENT, LogNotice.Subject.RENAME, LogNotice.Reason.NO_SPACE, folder.id, amount = 3_100_000_000, free = 1_200_000_000)),
        )
        assertEquals("Sync finished: 1 file downloaded", shown(LogNotice(LogNotice.Kind.FINISHED, LogNotice.Subject.SYNC, amount = 1)))
        assertEquals("technical", shown(null))
    }

    private fun text(id: Int) = compose.activity.getString(id)
}
