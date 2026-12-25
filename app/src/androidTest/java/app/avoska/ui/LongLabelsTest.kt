package app.avoska.ui

import android.content.res.Resources
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.MultiParagraph
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.ui.pairing.DeviceRequests
import app.avoska.ui.pairing.DeviceRequestsViewModel
import app.avoska.ui.pairing.SetupViewModel
import app.avoska.ui.pairing.ComputersScreen
import app.avoska.engine.SharedFolder
import app.avoska.engine.DeviceIds
import app.avoska.engine.Device
import app.avoska.Setup
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.Entry
import app.avoska.engine.EntryState
import app.avoska.engine.FileKind
import app.avoska.engine.FileRef
import app.avoska.engine.FolderOffer
import app.avoska.engine.MB
import app.avoska.engine.PendingDevice
import app.avoska.engine.computerName
import app.avoska.ui.files.FileMenu
import app.avoska.ui.files.FileRow
import app.avoska.ui.files.FilesScreen
import app.avoska.ui.files.FilesViewModel
import app.avoska.ui.files.OfflineBanner
import app.avoska.ui.files.OfferItem
import app.avoska.ui.files.PendingChangesScreen
import app.avoska.ui.files.PendingChangesViewModel
import app.avoska.ui.files.PendingFolderBanner
import app.avoska.ui.files.SyncBar
import app.avoska.ui.files.SyncBottomBar
import app.avoska.ui.settings.SettingsRow
import app.avoska.ui.theme.AvoskaTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import app.avoska.ui.files.FilesTopBar
import app.avoska.ui.files.SelectionLostBanner
import app.avoska.ui.common.SettingsAction
import app.avoska.engine.Connection
import app.avoska.ui.files.ConnectionDetails
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LongLabelsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun pausedBarPlacesLongActionsBelowTheText() {
        val title = "Synchronization is paused"
        val detail = "1 of 2 files"
        val resume = "Keep going"
        val stop = "Abort"
        show(mapOf(R.string.sync_paused to title, R.string.sync_file_progress to detail, R.string.resume to resume, R.string.stop to stop)) {
            PausedBar()
        }
        visibleText(title)
        val detailBounds = visibleText(detail)
        val resumeBounds = visibleText(resume)
        val stopBounds = visibleText(stop)
        assertTrue("Resume is below the bar text", resumeBounds.top >= detailBounds.bottom)
        assertTrue("Stop is below the bar text", stopBounds.top >= detailBounds.bottom)
        assertTrue(resumeBounds.right <= stopBounds.left)
    }

    @Test
    fun pausedBarKeepsShortActionsBesideTheText() {
        val detail = "1 of 2 files"
        show(mapOf(R.string.sync_file_progress to detail)) { PausedBar() }
        val detailBounds = visibleText(detail)
        val resumeBounds = visibleText(compose.activity.getString(R.string.resume))
        assertTrue("Resume is beside the bar text", resumeBounds.top < detailBounds.bottom)
    }

    @Test
    fun offerBannerPlacesBothActionsBelowTheMessage() {
        val ignore = "Ignore now"
        val accept = "Allow it"
        val offer = FolderOffer("photos", "Holiday photographs", DemoData.HOME_PC_ID)
        val message = compose.activity.getString(R.string.offer_banner, "Home PC", offer.label)
        show(mapOf(R.string.ignore to ignore, R.string.accept to accept)) {
            PendingFolderBanner(OfferItem(offer, "Home PC", needsPassword = false), {}, {}, { _, _, _ -> })
        }
        val messageBounds = visibleText(message)
        val ignoreBounds = visibleText(ignore)
        val acceptBounds = visibleText(accept)
        assertTrue(ignoreBounds.top >= messageBounds.bottom)
        assertTrue(acceptBounds.top >= messageBounds.bottom)
        assertTrue(ignoreBounds.right <= acceptBounds.left)
    }

    @Test
    fun offerBannerKeepsActionsBesideTextAt360Dp() = checkOfferBanner(360.dp, stacked = false)

    @Test
    fun offerBannerStacksActionsAt280Dp() = checkOfferBanner(280.dp, stacked = true)

    private fun checkOfferBanner(width: Dp, stacked: Boolean) {
        val message = "Photos from Home PC"
        val offer = FolderOffer("photos", "Photos", DemoData.HOME_PC_ID)
        show(mapOf(R.string.offer_banner to message), width = width) {
            PendingFolderBanner(OfferItem(offer, "Home PC", needsPassword = false), {}, {}, { _, _, _ -> })
        }
        checkActionPlacement(message, R.string.ignore, stacked)
        checkActionPlacement(message, R.string.accept, stacked)
    }

    @Test
    fun offlineBannerKeepsItsActionBesideTextAt360Dp() = checkOfflineBanner(360.dp, stacked = false)

    @Test
    fun offlineBannerStacksItsActionAt280Dp() = checkOfflineBanner(280.dp, stacked = true)

    private fun checkOfflineBanner(width: Dp, stacked: Boolean) {
        val message = "Offline mode shows the last file list."
        show(mapOf(R.string.offline_banner to message), width = width) { OfflineBanner(onTurnOff = {}) }
        checkActionPlacement(message, R.string.turn_off, stacked)
    }

    private fun checkActionPlacement(message: String, action: Int, stacked: Boolean) {
        val messageBounds = visibleText(message)
        val buttonBounds = visibleText(compose.activity.getString(action))
        if (stacked) {
            assertTrue("Action is below the message", buttonBounds.top >= messageBounds.bottom)
        } else {
            assertTrue("Action is to the right of the message", buttonBounds.left >= messageBounds.right)
            assertTrue("Action overlaps the message vertically", buttonBounds.top < messageBounds.bottom)
        }
    }

    /** The longest name a stranger can show, on a small screen with the largest text: the ID and both answers stay in sight. */
    @Test
    fun aRequestWithTheLongestNameKeepsTheIdAndBothAnswers() {
        val request = PendingDevice(DemoData.SCANNED_DEVICE_ID, computerName("W".repeat(1_000)))
        val engine = DemoSyncEngine(
            CoroutineScope(Dispatchers.Main), DemoData.initialState().copy(pendingDevices = listOf(request), connecting = false), autoAdvance = false,
        )
        show(width = 320.dp) {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                PendingChangesScreen(
                    viewModel { PendingChangesViewModel(engine) }, onBack = {},
                    deviceRequests = { DeviceRequests(viewModel { DeviceRequestsViewModel(engine) }, active = true) },
                )
            }
        }
        val viewport = compose.onNodeWithTag("label viewport").getUnclippedBoundsInRoot()
        val resources = compose.activity.resources
        val texts = listOf(
            resources.getString(R.string.device_request_id, DeviceIds.short(request.id)),
            resources.getString(R.string.ignore), resources.getString(R.string.add),
        )
        for (text in texts) {
            val bounds = compose.onNodeWithText(text).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$bounds leaves $viewport", bounds.left >= viewport.left && bounds.right <= viewport.right)
        }
    }

    /** Your computers on a small screen with the largest text: nothing leaves its sides, and the bottom button stays. */
    @Test
    fun yourComputersFitsLongNamesAtDoubleTextSize() {
        val name = "Family desktop computer in the upstairs study"
        val initial = DemoData.initialState()
        val peer = Device(DemoData.HOME_PC_ID, name, connected = true)
        val settings = AppSettings()
        settings.updateSetup { Setup(setOf(peer.id, DemoData.LAPTOP_ID)) }
        show(width = 320.dp) {
            val scope = rememberCoroutineScope()
            val engine = remember {
                DemoSyncEngine(scope, initial.copy(
                    devices = listOf(peer, Device(DemoData.LAPTOP_ID, null, connected = false, awaitingApproval = true)),
                    folders = listOf(SharedFolder("photos", "Photographs from every holiday since 1998", 0, listOf(peer.id))),
                    files = emptyMap(), connecting = false,
                ), autoAdvance = false).apply { showNearbyDevices(listOf(DemoData.SCANNED_DEVICE_ID)) }
            }
            val model = viewModel { SetupViewModel(engine, settings) }
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                ComputersScreen(model, onBack = null, onOpenFiles = {}, onShowDeviceId = {}, onOfferPassword = { _, _ -> })
            }
        }
        val viewport = compose.onNodeWithTag("label viewport").getUnclippedBoundsInRoot()
        val resources = compose.activity.resources
        val nodes = listOf(
            compose.onNodeWithContentDescription(resources.getString(R.string.remove_named, DeviceIds.short(DemoData.LAPTOP_ID))),
            compose.onNodeWithContentDescription(resources.getString(R.string.remove_named, "Photographs from every holiday since 1998")),
            compose.onNodeWithText(resources.getString(R.string.scan_another)),
            compose.onNodeWithText(resources.getString(R.string.paste_ids)),
            compose.onNodeWithContentDescription(resources.getString(R.string.add_named, DeviceIds.short(DemoData.SCANNED_DEVICE_ID))),
        )
        for (node in nodes) {
            val bounds = node.performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$bounds leaves $viewport", bounds.left >= viewport.left && bounds.right <= viewport.right)
            assertTrue("$bounds is smaller than a touch target", bounds.bottom - bounds.top >= 48.dp - 0.5.dp)
        }
        compose.onNodeWithText(resources.getString(R.string.open_files)).assertIsDisplayed()
    }

    @Test
    fun settingsPlacesTheValueBelowALongTitle() {
        val title = "Nearby device configuration"
        val value = "Automatic discovery and relays"
        show {
            SettingsRow(title, icon = R.drawable.ic_pc, value = value, chevron = true, onClick = {})
        }
        val titleBounds = visibleText(title)
        val valueBounds = visibleText(value)
        assertTrue(valueBounds.top >= titleBounds.bottom)
        assertTrue(titleBounds.left == valueBounds.left)
    }

    /** Files while a sync runs, on a small screen with the largest text: a whole row shows between the header and the bar. */
    @Test
    fun filesShowsAWholeRowAboveARunningSyncAtDoubleTextSize() {
        show(width = 320.dp, height = 568.dp) {
            val scope = rememberCoroutineScope()
            val engine = remember {
                val initial = DemoData.initialState()
                DemoSyncEngine(scope, initial.copy(connecting = false), autoAdvance = false).apply {
                    startSync()
                    advance(2_300 * MB)
                }
            }
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                FilesScreen(
                    viewModel { FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, "") },
                    onBack = {}, onOpenFolder = { _, _ -> }, onOpenSettings = {},
                )
            }
        }
        val header = compose.onNodeWithText(compose.activity.getString(R.string.tab_all_files)).getUnclippedBoundsInRoot()
        val bar = compose.onNodeWithText("Syncing", substring = true).assertIsDisplayed().getUnclippedBoundsInRoot()
        val row = compose.onNode(hasText("Courses") and hasClickAction()).getUnclippedBoundsInRoot()
        assertTrue("the row ${row.top}..${row.bottom} is not between ${header.bottom} and ${bar.top}", row.top >= header.bottom && row.bottom <= bar.top)
    }

    /** One line, never higher than the 64 dp of an empty top bar, so the list keeps its room. */
    @Test
    fun aFolderNameStaysOnOneLineAtDoubleTextSize() {
        var name by mutableStateOf("Movies")
        var style = TextStyle.Default
        show(width = 320.dp) {
            style = MaterialTheme.typography.titleLarge
            FolderHeader(name, 2f)
        }
        val short = titleLayout(name)
        val shortSize = shownSize(short, name, style)
        assertOneLineInTheBar(short)
        assertFalse("the whole name shows", short.isLineEllipsized(0))

        name = LONG_NAME
        val long = titleLayout(name)
        val longSize = shownSize(long, name, style)
        assertOneLineInTheBar(long)
        assertTrue("$longSize sp is smaller than $shortSize sp", longSize < shortSize - 1)
        // The width gives the size only to a few percent: glyph widths do not scale evenly.
        assertEquals("the smallest size", 14f, longSize, 1f)
        assertTrue("too long at the smallest size", long.isLineEllipsized(0))
    }

    @Test
    fun aLongFolderNameShowsWholeAtNormalTextSize() {
        show(width = 320.dp) { FolderHeader(LONG_NAME, 1f) }
        val layout = titleLayout(LONG_NAME)
        assertTrue("${layout.lineCount} lines", layout.lineCount > 1)
        visibleText(LONG_NAME)
    }

    private fun assertOneLineInTheBar(title: TextLayoutResult) {
        assertEquals("lines", 1, title.lineCount)
        val height = with(title.layoutInput.density) { title.size.height.toDp() }
        assertTrue("$height fits the top bar", height <= 64.dp)
    }

    @Composable
    private fun FolderHeader(name: String, fontScale: Float) {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
            FilesTopBar(name, ConnectionDetails(Connection.Online(1, 1), emptyList(), canOpenDiscovery = false), {}, {}, {}, {}) {
                // As many buttons as Files has.
                repeat(2) { SettingsAction {} }
            }
        }
    }

    private fun titleLayout(name: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(name).assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    /**
     * The font size, in sp, that [layout] of [name] was drawn with. The style in its input is the one before
     * the size was fitted, so the size follows from the width of the whole name, against that of [style].
     */
    private fun shownSize(layout: TextLayoutResult, name: String, style: TextStyle): Float {
        val density = layout.layoutInput.density
        val full = TextMeasurer(createFontFamilyResolver(compose.activity), density, LayoutDirection.Ltr).measure(name, style)
        val ratio = layout.multiParagraph.intrinsics.maxIntrinsicWidth / full.multiParagraph.intrinsics.maxIntrinsicWidth
        return with(density) { (style.fontSize.toPx() * ratio).toSp().value }
    }

    @Test
    fun aBannerWithItsActionBelowHasEvenSidesAndNoGap() {
        show { SelectionLostBanner {} }
        val viewport = compose.onNodeWithTag("label viewport").getUnclippedBoundsInRoot()
        val text = visibleText(compose.activity.getString(R.string.selection_lost))
        val done = visibleText(compose.activity.getString(R.string.done))
        assertTrue("$text in $viewport", viewport.right - text.right >= text.left - viewport.left)
        assertTrue("$done under $text", done.top >= text.bottom && done.top - text.bottom <= 20.dp)
    }

    @Test
    fun onDeviceLabelFitsItsHalf() {
        val label = "Stored here · 123.45 GB"
        show(mapOf(R.string.tab_on_device to label, R.string.tab_on_device_plain to label)) {
            val scope = rememberCoroutineScope()
            val engine = remember { DemoSyncEngine(scope, autoAdvance = false) }
            val model = viewModel { FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, "") }
            FilesScreen(model, onBack = {}, onOpenFolder = { _, _ -> }, onOpenSettings = {})
        }
        val labelBounds = visibleText(label)
        val viewport = compose.onNodeWithTag("label viewport").getUnclippedBoundsInRoot()
        val midpoint = (viewport.left + viewport.right) / 2f
        assertTrue("$labelBounds starts in the right half of $viewport", labelBounds.left >= midpoint)
        assertTrue("$labelBounds ends inside $viewport", labelBounds.right <= viewport.right)
    }

    @Test
    fun everyLineOfTheFileMenuIsInReachOnASmallScreenWithLargeText() {
        val file = Entry(
            ref = FileRef(DemoData.FOLDER_ID, "Films of the summer holidays by the sea.mp4"), kind = FileKind.VIDEO, sizeBytes = 900 * MB,
            modifiedMillis = 0, keep = true, state = EntryState.OnDevice, localBytes = 900 * MB, hasLocalCopy = true,
        )
        val row = FileRow(file, changes = true)
        show(width = 320.dp, height = 568.dp) {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                FileMenu(row, canDownload = true, onAction = {})
            }
        }
        listOf(
            R.string.action_open, R.string.action_open_with, R.string.action_share, R.string.action_save_to_downloads,
            R.string.action_rename, R.string.action_move, R.string.action_delete, R.string.action_details,
        ).forEach { action ->
            val label = compose.activity.getString(action)
            compose.onNodeWithText(label).performScrollTo()
            visibleText(label)
        }
    }

    private companion object {
        const val LONG_NAME = "Films of the summer holidays"
    }

    private fun visibleText(text: String) = compose.onNodeWithText(text, useUnmergedTree = true)
        .assertIsDisplayed()
        .also {
            val layouts = mutableListOf<TextLayoutResult>()
            it.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { get -> get(layouts) }
            val layout = layouts.single()
            // Semantics reconstructs the paragraph with the incoming constraints. Use the text's measured size.
            val paragraph = MultiParagraph(
                layout.multiParagraph.intrinsics,
                constraints = Constraints(maxWidth = layout.size.width, maxHeight = layout.size.height),
                maxLines = layout.layoutInput.maxLines,
                overflow = layout.layoutInput.overflow,
            )
            assertFalse("Text is clipped: $text", paragraph.didExceedMaxLines || paragraph.height > layout.size.height)
        }
        .getUnclippedBoundsInRoot()

    @Composable
    private fun PausedBar() {
        SyncBottomBar(SyncBar.Running(1, 2, 1, 2, paused = true, resumeBlock = null), {}, {}, {}, {}, {})
    }

    @Suppress("DEPRECATION")
    private fun show(labels: Map<Int, String> = emptyMap(), width: Dp = 360.dp, height: Dp? = null, content: @Composable () -> Unit) {
        val base = compose.activity.resources
        val resources = object : Resources(base.assets, base.displayMetrics, base.configuration) {
            override fun getString(id: Int) = labels[id] ?: base.getString(id)
            override fun getString(id: Int, vararg formatArgs: Any?) = labels[id] ?: base.getString(id, *formatArgs)
        }
        compose.setContent {
            CompositionLocalProvider(LocalResources provides resources) {
                AvoskaTheme { Box(Modifier.requiredWidth(width).then(if (height == null) Modifier else Modifier.requiredHeight(height)).testTag("label viewport")) { content() } }
            }
        }
    }
}
