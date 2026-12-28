package app.avoska.ui

import android.app.Activity
import android.app.Instrumentation.ActivityMonitor
import android.app.Instrumentation.ActivityResult
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.engine.DemoFile
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.Entry
import app.avoska.engine.EntryState
import app.avoska.engine.FileKind
import app.avoska.engine.FileRef
import app.avoska.engine.FolderOffer
import app.avoska.engine.LocalCopy
import app.avoska.engine.MB
import app.avoska.engine.OpenTarget
import app.avoska.engine.SyncEngine
import app.avoska.engine.TransferPause
import app.avoska.open.FileOpener
import app.avoska.ui.files.FileMenuSheet
import app.avoska.ui.files.FileRow
import app.avoska.ui.files.StatusActions
import app.avoska.ui.files.SyncDetails
import app.avoska.ui.files.SyncReason
import app.avoska.ui.files.SyncStatusSheet
import app.avoska.ui.files.FilesScreen
import app.avoska.ui.files.FilesViewModel
import app.avoska.ui.files.SyncBar
import app.avoska.ui.files.SyncBlock
import app.avoska.ui.files.SyncBottomBar
import app.avoska.ui.theme.AvoskaTheme
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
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
    fun changeOpensSyncNetworkFromTheWaitingBar() {
        val changes = AtomicInteger()
        compose.setContent {
            AvoskaTheme {
                SyncBottomBar(
                    bar = SyncBar.Running(
                        1, 2, 1, 1, paused = true, resumeBlock = SyncBlock.NETWORK_NOT_ALLOWED,
                        pauseReason = TransferPause.NETWORK,
                    ),
                    onSync = { error("Sync is waiting") },
                    onPause = { error("Sync is waiting") },
                    onResume = { error("Sync resumes automatically") },
                    onStop = { error("Change opens Sync network") },
                    onSyncNetwork = { changes.incrementAndGet() },
                )
            }
        }
        compose.onNodeWithText(text(R.string.change)).performClick()
        compose.runOnIdle { assertEquals(1, changes.get()) }
    }

    @Test
    fun rendersTheFileSizeAndIdleFreeSpaceHint() {
        // Selected and not on the phone yet: the bar shows only with work.
        val file = DemoData.files().first { it.ref.path == "Series/Episode 01.mkv" }.copy(local = LocalCopy.NONE)
        compose.setContent {
            val scope = rememberCoroutineScope()
            val engine = remember {
                val state = DemoData.initialState().copy(connecting = false, files = mapOf(file.ref to file))
                DemoSyncEngine(scope, state, autoAdvance = false)
            }
            val model = viewModel { FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, dir = "Series") }
            AvoskaTheme {
                FilesScreen(model, onBack = {}, onOpenFolder = { _, _ -> }, onOpenSettings = {})
            }
        }

        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Episode 01.mkv").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasText("Episode 01.mkv") and hasText("1.8 GB", substring = true)).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.free_on_device, "41 GB")).assertIsDisplayed()
    }

    @Test
    fun theLostSelectionIsSaidUntilTheUserHasChosenAgain() {
        compose.setContent {
            val scope = rememberCoroutineScope()
            val engine = remember {
                DemoSyncEngine(scope, DemoData.initialState().copy(connecting = false), autoAdvance = false).apply { loseSelection() }
            }
            val model = viewModel { FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, dir = "") }
            AvoskaTheme { FilesScreen(model, onBack = {}, onOpenFolder = { _, _ -> }, onOpenSettings = {}) }
        }
        compose.onNodeWithText(text(R.string.selection_lost)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.done)).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text(R.string.selection_lost)).fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun openWithFromTheFileMenuReportsAMissingCopy() = missingCopyIsReportedBy(R.string.action_open_with)

    @Test
    fun shareFromTheFileMenuReportsAMissingCopy() = missingCopyIsReportedBy(R.string.action_share)

    private fun missingCopyIsReportedBy(menuAction: Int) {
        val file = DemoData.files().first { it.ref.path == "Series/Episode 01.mkv" }
        compose.setContent {
            val scope = rememberCoroutineScope()
            val engine = remember {
                val state = DemoData.initialState().copy(connecting = false, files = mapOf(file.ref to file))
                DemoSyncEngine(scope, state, autoAdvance = false)
            }
            val model = viewModel { FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, dir = "Series") }
            AvoskaTheme { FilesScreen(model, onBack = {}, onOpenFolder = { _, _ -> }, onOpenSettings = {}) }
        }

        val missing = text(R.string.message_file_missing)
        tapInMenu(file.ref.name, text(menuAction))
        compose.waitUntil(5_000) { compose.onAllNodesWithText(missing).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(missing).assertIsDisplayed()
    }

    private fun tapInMenu(name: String, action: String) {
        compose.waitUntil(10_000) { compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.more_actions, name)).performClick()
        // The sheet's actions reach the merged tree only once it has slid in.
        compose.waitUntil(5_000) { compose.onAllNodesWithText(action).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(action).performClick()
    }

    /** The sheet's window draws the system bars: light ones under a dark menu would stand out. */
    @Test
    fun theSystemBarsUnderASheetFollowTheTheme() {
        val file = DemoData.files().first { it.ref.path == "Series/Episode 01.mkv" }
        val entry = Entry(
            ref = file.ref, kind = FileKind.VIDEO, sizeBytes = MB, modifiedMillis = 0, keep = true,
            state = EntryState.OnDevice, localBytes = MB, hasLocalCopy = true,
        )
        val sheets: List<Pair<Int, @Composable () -> Unit>> = listOf(
            R.string.action_open to { FileMenuSheet(FileRow(entry), canDownload = true, onAction = {}, onDismiss = {}) },
            R.string.sheet_no_network_text to {
                SyncStatusSheet(SyncDetails(SyncReason.NoNetwork, emptyList()), StatusActions(), emptyMap(), ageText = null, onDismiss = {})
            },
        )
        var dark by mutableStateOf(false)
        var shown by mutableStateOf(sheets.first())
        compose.setContent { key(dark, shown) { AvoskaTheme(darkTheme = dark) { shown.second() } } }
        for ((sheet, theme) in sheets.flatMap { listOf(it to false, it to true) }) {
            compose.runOnIdle {
                shown = sheet
                dark = theme
            }
            val open = text(sheet.first)
            compose.waitUntil(5_000) { compose.onAllNodesWithText(open).fetchSemanticsNodes().size == 1 }
            val view = (compose.onNodeWithText(open).fetchSemanticsNode().root as ViewRootForTest).view
            val window = generateSequence(view.parent) { it.parent }.filterIsInstance<DialogWindowProvider>().first().window
            val bars = compose.runOnIdle {
                WindowCompat.getInsetsController(window, view).run { isAppearanceLightNavigationBars to isAppearanceLightStatusBars }
            }
            assertEquals("light navigation and status bars, dark theme $theme", !theme to !theme, bars)
        }
    }

    /** Opened instead of shared, a video would start the built-in player. */
    @Test
    fun shareInTheMenuOfAVideoOpensTheShareSheetForIt() {
        val file = DemoData.files().first { it.ref.path == "Series/Episode 01.mkv" }
        val copy = File(compose.activity.filesDir, "library/share-screen-test/${file.ref.name}")
        copy.parentFile!!.mkdirs()
        copy.writeText("video")
        val started = CopyOnWriteArrayList<Intent>()
        // Records every activity the app starts and lets none of them show.
        val monitor = object : ActivityMonitor() {
            override fun onStartActivity(intent: Intent): ActivityResult {
                started += intent
                return ActivityResult(Activity.RESULT_OK, null)
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.addMonitor(monitor)
        try {
            compose.setContent {
                val scope = rememberCoroutineScope()
                val engine = remember {
                    val state = DemoData.initialState().copy(connecting = false, files = mapOf(file.ref to file))
                    object : SyncEngine by DemoSyncEngine(scope, state, autoAdvance = false) {
                        override fun openTarget(ref: FileRef) = OpenTarget(copy, ref.name, ref = ref).takeIf { ref == file.ref }
                    }
                }
                val model = viewModel { FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, dir = "Series") }
                AvoskaTheme { FilesScreen(model, onBack = {}, onOpenFolder = { _, _ -> }, onOpenSettings = {}) }
            }
            tapInMenu(file.ref.name, text(R.string.action_share))
            compose.waitUntil(5_000) { started.isNotEmpty() }
            compose.waitForIdle()

            val chooser = started.single()
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            assertEquals(Intent.ACTION_SEND, send?.action)
            assertEquals(FileOpener.uri(compose.activity, copy), send?.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        } finally {
            instrumentation.removeMonitor(monitor)
            copy.parentFile!!.deleteRecursively()
        }
    }

    @Test
    fun searchShowsMatchesOfEveryFolderWithTheirPlaceAndBackClosesIt() {
        val opened = mutableListOf<Pair<String, String>>()
        compose.setContent {
            val scope = rememberCoroutineScope()
            val engine = remember { DemoSyncEngine(scope, DemoData.initialState().copy(connecting = false), autoAdvance = false) }
            val model = viewModel { FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, dir = "") }
            AvoskaTheme { FilesScreen(model, onBack = {}, onOpenFolder = { id, path -> opened += id to path }, onOpenSettings = {}) }
        }
        fun shown(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        compose.waitUntil(10_000) { shown("Altai trip 2024.mp4") }

        // A Movies screen finds a file of Books, with its shared folder and path under its name.
        compose.onNodeWithContentDescription(text(R.string.search)).performClick()
        compose.onNode(hasSetTextAction()).performTextInput("CORSICA")
        compose.waitUntil(5_000) { !shown("Altai trip 2024.mp4") }
        compose.onNode(hasText("Corsica guide.pdf") and hasText("Books \u00b7 Travel")).assertIsDisplayed()

        // A folder of another shared folder opens there.
        compose.onNode(hasSetTextAction()).performTextReplacement("travel")
        compose.waitUntil(5_000) { !shown("Corsica guide.pdf") }
        compose.onNode(hasText("Travel") and hasText("Books")).performClick()
        compose.runOnIdle { assertEquals(listOf(DemoData.BOOKS_ID to "Travel"), opened) }

        compose.onNode(hasSetTextAction()).performTextReplacement("zzz")
        val none = compose.activity.getString(R.string.search_no_match, "zzz")
        compose.waitUntil(5_000) { shown(none) }

        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntil(5_000) { shown("Altai trip 2024.mp4") }
        compose.onNodeWithContentDescription(text(R.string.search)).assertIsDisplayed()
    }

    @Test
    fun rendersAMinoritySelectionInItsOwnUnit() {
        val files = DemoData.files().filter { it.ref.path.startsWith("Courses/") }.map {
            when (it.ref.name) {
                "Kotlin basics.mp4" -> it.copy(sizeBytes = 10 * MB, keep = true)
                "Compose layouts.mp4" -> it.copy(sizeBytes = 5_990 * MB)
                else -> it
            }
        }
        compose.setContent {
            val scope = rememberCoroutineScope()
            val engine = remember {
                val state = DemoData.initialState().copy(connecting = false, files = files.associateBy { it.ref })
                DemoSyncEngine(scope, state, autoAdvance = false)
            }
            val model = viewModel { FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, dir = "") }
            AvoskaTheme { FilesScreen(model, onBack = {}, onOpenFolder = { _, _ -> }, onOpenSettings = {}) }
        }

        compose.waitUntil(10_000) { compose.onAllNodesWithText("Courses").fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasText("Courses") and hasText("10 MB of 8.4 GB selected", substring = true)).assertIsDisplayed()
    }

    /** After a start the engine lists the files on the device first and the others once it has read the index. */
    @Test
    fun theListStaysAtItsTopWhenMoreFilesArriveAboveTheFirstOnes() {
        val template = DemoData.files().first()
        val files = (1..30).map { template.copy(ref = FileRef(DemoData.FOLDER_ID, "Clip %02d.mkv".format(it))) }
        fun engineWith(files: List<DemoFile>) = DemoSyncEngine(
            CoroutineScope(Dispatchers.Main),
            DemoData.initialState().copy(connecting = false, files = files.associateBy { it.ref }),
            autoAdvance = false,
        )
        val onDevice = engineWith(files.takeLast(1))
        val all = engineWith(files)
        val indexRead = MutableStateFlow(false)
        val engine = object : SyncEngine by onDevice {
            override fun fileList(folderId: String, dir: String) = combine(
                indexRead, onDevice.fileList(folderId, dir), all.fileList(folderId, dir),
            ) { read, first, full -> if (read) full else first }
        }
        compose.setContent {
            val model = viewModel { FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, dir = "") }
            AvoskaTheme { FilesScreen(model, onBack = {}, onOpenFolder = { _, _ -> }, onOpenSettings = {}) }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Clip 30.mkv").fetchSemanticsNodes().isNotEmpty() }
        indexRead.value = true
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Clip 30.mkv").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Clip 01.mkv").assertIsDisplayed()
    }

    @Test
    fun dismissingAFailedAcceptLetsTheNextMessageThroughWithoutRetrying() {
        val scenario = failedAcceptScenario()
        compose.onNodeWithText(text(R.string.accept)).performClick()
        compose.onNodeWithText(scenario.failure).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.retry)).assertIsDisplayed()
        compose.runOnIdle { check(scenario.notifications.trySend(Unit).isSuccess) }
        val next = text(R.string.message_notifications_off)
        compose.onNodeWithText(next).assertDoesNotExist()
        val dismiss = text(androidx.compose.material3.R.string.m3c_snackbar_dismiss)
        compose.onNodeWithContentDescription(dismiss).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(next).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(next).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.retry)).assertDoesNotExist()
        assertEquals(1, scenario.attempts.get())
    }

    @Test
    fun ignoringTheOfferInvalidatesItsQueuedRetry() {
        val scenario = failedAcceptScenario()
        compose.runOnIdle { check(scenario.notifications.trySend(Unit).isSuccess) }
        val first = text(R.string.message_notifications_off)
        compose.onNodeWithText(first).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.accept)).performClick()
        compose.waitForIdle()
        assertEquals(1, scenario.attempts.get())
        compose.onNodeWithText(first).assertIsDisplayed()
        compose.onNodeWithText(scenario.failure).assertDoesNotExist()

        compose.onNodeWithText(text(R.string.ignore)).performClick()
        compose.onNodeWithText(text(R.string.accept)).assertDoesNotExist()
        // The notifications message is a Short (4 s) snackbar; pass its timeout on the test clock.
        compose.mainClock.advanceTimeBy(5_000)
        compose.onNodeWithText(scenario.failure).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.retry)).performClick()
        compose.waitForIdle()
        assertEquals(1, scenario.attempts.get())
    }

    private data class FailedAcceptScenario(
        val failure: String,
        val attempts: AtomicInteger,
        val notifications: Channel<Unit>,
    )

    private fun failedAcceptScenario(): FailedAcceptScenario {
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
                    onOpenFolder = { _, _ -> },
                    onOpenSettings = {},
                    notificationDenials = denials,
                )
            }
        }

        return FailedAcceptScenario(compose.activity.getString(R.string.folder_accept_failed, offer.label), attempts, notifications)
    }

    private fun text(id: Int) = compose.activity.getString(id)
}
