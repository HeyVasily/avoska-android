package app.avoska.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.MultiParagraph
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.PasswordCheck
import app.avoska.engine.PhoneChange
import app.avoska.engine.SyncEngine
import app.avoska.engine.SyncFailure
import app.avoska.ui.common.FolderAge
import app.avoska.ui.common.SettingsAction
import app.avoska.ui.files.FilesScreen
import app.avoska.ui.files.FilesTopBar
import app.avoska.ui.files.FilesViewModel
import app.avoska.ui.files.StatusActions
import app.avoska.ui.files.SyncDetails
import app.avoska.ui.files.SyncReason
import app.avoska.ui.files.SyncStatus
import app.avoska.ui.theme.AvoskaTheme
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncStatusTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val computers = DemoData.initialState().devices.map { it.copy(connected = false, lastSeen = null) }
    private val movies = DemoData.initialState().folders.first()
    private val change = PhoneChange("1", movies.id, PhoneChange.Kind.DELETE, from = "Plan.pdf", failures = 1)

    /** Every reason the status line can name. */
    private val reasons = listOf(
        null, SyncReason.OfflineMode, SyncReason.EngineFailed(false), SyncReason.EngineFailed(true), SyncReason.NoNetwork,
        SyncReason.WaitingForWifi, SyncReason.MeteredWifi, SyncReason.Roaming, SyncReason.LocalOnly, SyncReason.NoComputers,
        SyncReason.FolderWithoutComputers,
        SyncReason.Connecting, SyncReason.NotAccepted(computers.first()), SyncReason.NotFound(false), SyncReason.NotFound(true),
        SyncReason.NotShared(movies, computers.first()), SyncReason.FolderPaused(movies, computers.first()),
        SyncReason.HeldByUser(false, 1_000, 1), SyncReason.HeldByUser(true, 1_000, 0), SyncReason.HeldByUser(true, 0, 2),
        SyncReason.NoSpace(1_000, 2_000, 1_000), SyncReason.ChangesFailed(2, change),
    ) + PasswordCheck.entries.map { SyncReason.Password(movies, computers.first(), it) } + SyncFailure.entries.map { SyncReason.Failed(it) }

    /** A small screen, 320 dp wide, with text at twice its size. */
    private fun showSmall(content: @Composable () -> Unit) = compose.setContent {
        AvoskaTheme {
            Box(Modifier.requiredSize(320.dp, 568.dp).testTag("screen")) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f), content = content)
            }
        }
    }

    @Test
    fun everyStatusShowsWholeOnASmallScreenWithLargeText() {
        var reason by mutableStateOf<SyncReason?>(null)
        showSmall { Box(Modifier.testTag("header")) { FilesTopBar("Movies", SyncDetails(reason, computers), {}, {}, {}) } }
        for (next in reasons) {
            compose.runOnIdle { reason = next }
            val texts = compose.onAllNodes(hasAnyAncestor(hasTestTag("header")), useUnmergedTree = true).fetchSemanticsNodes()
                .mapNotNull(::layout).filter { it.layoutInput.text.text != "Movies" }
            assertEquals("the status of $next", 1, texts.size)
            assertFalse("'${texts.single().layoutInput.text}' is cut", texts.single().isLineEllipsized(0))
        }
    }

    /** Below the sizes with a header of their own, the bar grows with its three lines. */
    @Test
    fun theHeaderShowsItsThreeLinesWholeAtEveryTextSize() {
        var scale by mutableFloatStateOf(1f)
        var width by mutableStateOf(320.dp)
        val age = FolderAge.ListFrom(System.currentTimeMillis() - 25 * 60_000)
        compose.setContent {
            AvoskaTheme {
                Box(Modifier.requiredWidth(width).testTag("header")) {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                        FilesTopBar("Movies", SyncDetails(SyncReason.NotFound(false), computers), {}, {}, {}, age) { repeat(2) { SettingsAction {} } }
                    }
                }
            }
        }
        for (nextWidth in listOf(320.dp, 411.dp)) for (nextScale in listOf(1f, 1.15f, 1.3f, 1.45f)) {
            compose.runOnIdle {
                scale = nextScale
                width = nextWidth
            }
            val header = compose.onNodeWithTag("header").fetchSemanticsNode().size.height
            val nodes = compose.onAllNodes(hasAnyAncestor(hasTestTag("header")), useUnmergedTree = true).fetchSemanticsNodes()
            val texts = nodes.mapNotNull { node -> layout(node)?.let { node to it } }
            assertEquals("texts at $nextScale on $nextWidth", 3, texts.size)
            for ((node, text) in texts) {
                val whole = MultiParagraph(text.multiParagraph.intrinsics, Constraints(maxWidth = text.size.width), text.layoutInput.maxLines)
                val what = "'${text.layoutInput.text}' at $nextScale on $nextWidth"
                assertFalse("$what is cut short", whole.didExceedMaxLines)
                assertTrue("$what has ${node.size.height} of ${whole.height} px", node.size.height >= whole.height - 1)
            }
            assertTrue("the lines need more than $header px at $nextScale on $nextWidth", header >= texts.sumOf { it.first.size.height })
        }
    }

    private fun layout(node: SemanticsNode): TextLayoutResult? {
        val action = node.config.getOrElseNullable(SemanticsActions.GetTextLayoutResult) { null } ?: return null
        val layouts = mutableListOf<TextLayoutResult>()
        compose.runOnIdle { action.action?.invoke(layouts) }
        return layouts.firstOrNull()
    }

    /** Nothing of the sheet leaves the sides, and all of it can be scrolled to. */
    @Test
    fun theWholeSheetIsInReachOnASmallScreenWithLargeText() {
        var reason by mutableStateOf<SyncReason?>(null)
        showSmall {
            SyncStatus(SyncDetails(reason, computers, backgroundOff = true), StatusActions(), mapOf(movies.id to movies.label), "Synced 25 min ago") {}
        }
        for (next in reasons) {
            compose.runOnIdle { reason = next }
            val screen = compose.onNodeWithTag("screen").getUnclippedBoundsInRoot()
            val texts = compose.onAllNodes(hasAnyAncestor(hasTestTag("screen")), useUnmergedTree = true)
            val shown = texts.fetchSemanticsNodes().indices.filter { layout(texts[it].fetchSemanticsNode()) != null }
            // The title, the age, three computers with their states, and the background line.
            assertTrue("the sheet of $next has ${shown.size} texts", shown.size >= 11)
            for (i in shown) {
                val bounds = texts[i].performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue("$bounds leaves $screen", bounds.left >= screen.left && bounds.right <= screen.right)
            }
        }
    }

    @Test
    fun theStatusAndTheBarOpenTheSheetAndLookAgainRefreshesTheList() {
        val refreshes = AtomicInteger()
        compose.setContent {
            val scope = rememberCoroutineScope()
            val engine = remember {
                val initial = DemoData.initialState()
                val demo = DemoSyncEngine(scope, initial.copy(connecting = false, devices = computers), autoAdvance = false)
                object : SyncEngine by demo {
                    override suspend fun refreshList(folderId: String?): Boolean {
                        refreshes.incrementAndGet()
                        return false
                    }
                }
            }
            val model = viewModel { FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, dir = "") }
            AvoskaTheme { FilesScreen(model, onBack = {}, onOpenFolder = { _, _ -> }, onOpenSettings = {}) }
        }
        val status = hasText(text(R.string.status_not_found))
        val lookAgain = text(R.string.look_again)
        // The title with its status, then the detail line of the sync bar.
        for ((n, place) in listOf("Movies", "6.8 GB to download").withIndex()) {
            compose.waitUntil(10_000) { compose.onAllNodes(status and hasText(place)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(status and hasText(place)).performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText(lookAgain).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(lookAgain).performClick()
            compose.waitUntil(5_000) { refreshes.get() == n + 1 }
            compose.waitUntil(5_000) { compose.onAllNodesWithText(lookAgain).fetchSemanticsNodes().isEmpty() }
        }
    }

    private fun text(id: Int) = compose.activity.getString(id)
}
