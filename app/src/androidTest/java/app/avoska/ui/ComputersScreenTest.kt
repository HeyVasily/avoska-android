package app.avoska.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.Setup
import app.avoska.engine.AddDeviceResult
import app.avoska.engine.DemoData
import app.avoska.engine.DemoState
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.Device
import app.avoska.engine.DeviceIds
import app.avoska.engine.FolderOffer
import app.avoska.engine.SharedFolder
import app.avoska.engine.SyncEngine
import app.avoska.engine.goHome
import app.avoska.engine.returnToApp
import app.avoska.ui.pairing.ComputersScreen
import app.avoska.ui.pairing.KeepScreenOnWhileWaiting
import app.avoska.ui.pairing.ScannedCode
import app.avoska.ui.pairing.SetupViewModel
import app.avoska.ui.theme.AvoskaTheme
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ComputersScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val settings = AppSettings()
    private val empty = DemoData.initialState().copy(devices = emptyList(), folders = emptyList(), files = emptyMap(), connecting = false)

    private fun demo(state: DemoState = empty) = DemoSyncEngine(CoroutineScope(Dispatchers.Main), initial = state, autoAdvance = false)

    private var filesOpened = 0
    private var passwordFor: String? = null

    private fun show(
        engine: SyncEngine,
        clipboard: ClipData? = null,
        cameraAllowed: Boolean = false,
        onPermission: (Any?) -> Unit = {},
        scanCodes: List<String>? = null,
    ): SetupViewModel {
        val model = SetupViewModel(engine, settings)
        compose.setContent {
            KeyboardClosed { AvoskaTheme {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides cameraRegistry(cameraAllowed, onPermission),
                    LocalClipboard provides clipboardWith(clipboard),
                ) {
                    ComputersScreen(
                        model, onBack = null, onOpenFiles = { filesOpened++ }, onShowDeviceId = {},
                        onOfferPassword = { folder, _ -> passwordFor = folder },
                        scanner = { _, onDone, _, onCode ->
                            Dialog(onDone) {
                                TextButton(onClick = {
                                    scanCodes.orEmpty().forEach { onCode(ScannedCode.Id(it)) }
                                    onDone()
                                    // Read before recomposition can remove the scanner.
                                    onCode(ScannedCode.Id(DemoData.NAS_ID))
                                }) { Text("Read codes") }
                            }
                        },
                    )
                }
            } }
        }
        return model
    }

    @Test
    fun pastingSeveralIdsAddsThemReportsTheRestAndUndoTakesThemBack() {
        val engine = demo()
        val typo = DemoData.LAPTOP_ID.dropLast(1) + "D"
        val clip = ClipData.newPlainText("", "Home ${DemoData.HOME_PC_ID}\n${DemoData.SCANNED_DEVICE_ID.lowercase()}")
        clip.addItem(ClipData.Item("${DemoData.HOME_PC_ID} ${DemoData.THIS_DEVICE_ID} $typo"))
        show(engine, clip)
        compose.onNodeWithText(label(R.string.add_a_device)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.paste)).performScrollTo().performClick()

        compose.onNodeWithText(label(R.string.computers_title)).assertIsDisplayed()
        for (id in listOf(DemoData.HOME_PC_ID, DemoData.SCANNED_DEVICE_ID)) {
            compose.onNodeWithText("${DeviceIds.short(id)}…").performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText(label(R.string.computers_ready, 0, 2)).performScrollTo().assertIsDisplayed()
        val typos = compose.activity.resources.getQuantityString(R.plurals.paste_typos, 1, 1, "${DeviceIds.short(typo)}…")
        compose.onNodeWithText(typos, substring = true).performScrollTo().assertIsDisplayed()
        val duplicates = compose.activity.resources.getQuantityString(R.plurals.paste_duplicates, 1, 1)
        compose.onNodeWithText("$duplicates, ${label(R.string.paste_own_id)}", substring = true).performScrollTo().assertIsDisplayed()

        val added = compose.activity.resources.getQuantityString(R.plurals.computers_added, 2, 2)
        compose.onNodeWithText(added).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.undo)).performClick()
        compose.onNodeWithText(label(R.string.add_a_device)).assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(engine.status.value.devices.isEmpty())
            assertEquals(null, settings.preferences.value.setup)
        }
    }

    @Test
    fun pastingWithoutAnIdSaysSo() = assertPasteFindsNothing(ClipData.newPlainText("", "No device ID here"))

    @Test
    fun pastingFromAnEmptyClipboardSaysSo() = assertPasteFindsNothing(null)

    @Test
    fun pastingANonTextClipSaysSo() =
        assertPasteFindsNothing(ClipData.newRawUri("Attachment", Uri.parse("content://app.avoska.test/file")))

    private fun assertPasteFindsNothing(clip: ClipData?) {
        show(demo(), clip)
        compose.onNodeWithText(label(R.string.paste)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.paste_nothing)).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun refusingCameraAccessKeepsPastingAvailable() {
        var requested: Any? = null
        show(demo(), ClipData.newPlainText("", DemoData.SCANNED_DEVICE_ID), onPermission = { requested = it })
        compose.onNodeWithText(label(R.string.scan_qr_code)).performClick()
        compose.runOnIdle { assertEquals(Manifest.permission.CAMERA, requested) }
        compose.onNodeWithText(label(R.string.scan_camera_permission)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.paste)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.computers_title)).assertIsDisplayed()
    }

    @Test
    fun theScannerAddsEachCodeAndACodeReadAsItClosesIsNotAdded() {
        val engine = demo()
        show(engine, cameraAllowed = true, scanCodes = listOf(DemoData.HOME_PC_ID, DemoData.SCANNED_DEVICE_ID))
        compose.onNodeWithText(label(R.string.scan_qr_code)).performClick()
        compose.onNodeWithText("Read codes").performClick()
        compose.onNodeWithText("Read codes").assertDoesNotExist()
        compose.onNodeWithText(compose.activity.resources.getQuantityString(R.plurals.computers_added, 2, 2)).assertIsDisplayed()
        assertEquals(setOf(DemoData.HOME_PC_ID, DemoData.SCANNED_DEVICE_ID), engine.status.value.devices.map { it.id }.toSet())
    }

    @Test
    fun aNearbyComputerIsAddedWithOneTap() {
        val engine = demo()
        engine.showNearbyDevices(listOf(DemoData.THIS_DEVICE_ID, DemoData.SCANNED_DEVICE_ID))
        show(engine)
        val short = DeviceIds.short(DemoData.SCANNED_DEVICE_ID)
        val add = compose.onNodeWithContentDescription(label(R.string.add_named, short))
        add.performScrollTo().performClick()
        compose.onNodeWithText("$short…").performScrollTo().assertIsDisplayed()
        add.assertDoesNotExist()
        assertEquals(setOf(DemoData.SCANNED_DEVICE_ID), settings.preferences.value.setup?.computers)
    }

    @Test
    fun aFailedSaveKeepsARowToTryAgain() {
        val demo = demo()
        var fails = true
        val engine = object : SyncEngine by demo {
            override suspend fun addDevice(deviceId: String, untrusted: Boolean): AddDeviceResult =
                if (fails) AddDeviceResult.Failed else demo.addDevice(deviceId, untrusted)
        }
        show(engine, ClipData.newPlainText("", DemoData.SCANNED_DEVICE_ID))
        compose.onNodeWithText(label(R.string.paste)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.computer_not_saved), substring = true).performScrollTo().assertIsDisplayed()
        fails = false
        compose.onNodeWithText(label(R.string.try_again)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.computer_not_saved), substring = true).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.computer_looking), substring = true).performScrollTo().assertIsDisplayed()
    }

    private val home = Device(DemoData.HOME_PC_ID, "Home PC", connected = true)
    private val lost = Device(DemoData.SCANNED_DEVICE_ID, null, connected = false)

    /** Your computers with [devices] on a screen of [width] by [height] dp, where a computer that does not answer is not found at once. */
    private fun showComputers(devices: List<Device>, width: Int, height: Int, fontScale: Float = 1f): DemoSyncEngine {
        val demo = demo(empty.copy(devices = devices))
        settings.updateSetup { Setup(devices.map { it.id }.toSet()) }
        val model = SetupViewModel(demo, settings, searchMillis = 0)
        compose.setContent {
            AvoskaTheme {
                Box(Modifier.requiredSize(width.dp, height.dp)) {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                        ComputersScreen(model, onBack = null, onOpenFiles = {}, onShowDeviceId = {}, onOfferPassword = { _, _ -> })
                    }
                }
            }
        }
        return demo
    }

    private fun waitForText(id: Int) =
        compose.waitUntil(10_000) { compose.onAllNodesWithText(label(id), substring = true).fetchSemanticsNodes().isNotEmpty() }

    private fun bounds(id: Int) = compose.onNodeWithText(label(id), substring = true, useUnmergedTree = true).getUnclippedBoundsInRoot()

    /** The user who waits sees what to check without scrolling: the approval steps close. */
    @Test
    fun theHelpForAComputerNotFoundIsInViewOnAUsualScreen() {
        showComputers(listOf(home, lost), 411, 731)
        waitForText(R.string.checks_title)
        compose.onNodeWithText(label(R.string.pairing_share_step)).assertDoesNotExist()
        val end = bounds(R.string.waiting_for_computers).top
        for (id in listOf(R.string.computer_not_found, R.string.checks_title, R.string.checks_paused, R.string.look_again)) {
            assertTrue("${label(id)} is below the button", bounds(id).bottom <= end)
        }
    }

    @Test
    fun aComputerNotFoundIsInViewOnASmallScreenWithLargeText() {
        showComputers(listOf(home, lost), 320, 568, fontScale = 2f)
        waitForText(R.string.checks_title)
        assertTrue(bounds(R.string.computer_not_found).bottom <= bounds(R.string.waiting_for_computers).top)
    }

    /** Another computer waits for approval: its steps stay open, under the help. */
    @Test
    fun theHelpStandsAboveTheApprovalStepsThatAreStillNeeded() {
        showComputers(listOf(home.copy(connected = false, awaitingApproval = true), lost), 411, 731)
        waitForText(R.string.checks_title)
        compose.onNodeWithText(label(R.string.pairing_share_step)).assertExists()
        assertTrue(bounds(R.string.look_again).bottom <= bounds(R.string.approve_phone_title).top)
    }

    /** Someone who scrolled down keeps the place when the help comes, and steps opened by hand stay open. */
    @Test
    fun theHelpMovesNothingUnderAReader() {
        val engine = showComputers(listOf(home, lost.copy(awaitingApproval = true)), 320, 568, fontScale = 2f)
        waitForText(R.string.computer_awaiting_approval)
        compose.onNodeWithText(label(R.string.enter_id_by_hand)).performScrollTo()
        val row = bounds(R.string.connected)
        compose.runOnIdle { engine.reset(empty.copy(devices = listOf(home, lost))) }
        waitForText(R.string.checks_title)
        assertEquals(row, bounds(R.string.connected))
        compose.onNodeWithText(label(R.string.pairing_share_step)).assertExists()
    }

    @Test
    fun approvalStepsOpenedByHandStayOpen() {
        val engine = showComputers(listOf(home, lost.copy(connected = true)), 411, 731)
        compose.onNodeWithText(label(R.string.pairing_share_step)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.approve_phone_title)).performClick()
        compose.runOnIdle { engine.reset(empty.copy(devices = listOf(home, lost))) }
        waitForText(R.string.checks_title)
        compose.onNodeWithText(label(R.string.pairing_share_step)).assertExists()
    }

    /** The card stands in the way of nothing: all of it can be read and its button tapped at 320 dp with large text. */
    @Test
    fun aComputerNobodyFoundShowsWhatToCheckOnASmallScreenWithLargeText() {
        val refreshes = AtomicInteger()
        val demo = demo(empty.copy(devices = listOf(Device(DemoData.SCANNED_DEVICE_ID, null, connected = false))))
        val engine = object : SyncEngine by demo {
            override suspend fun refreshList(folderId: String?): Boolean = false.also { refreshes.incrementAndGet() }
        }
        settings.updateSetup { Setup(setOf(DemoData.SCANNED_DEVICE_ID)) }
        val model = SetupViewModel(engine, settings, searchMillis = 0)
        compose.setContent {
            AvoskaTheme {
                Box(Modifier.requiredSize(320.dp, 568.dp)) {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                        ComputersScreen(model, onBack = null, onOpenFiles = {}, onShowDeviceId = {}, onOfferPassword = { _, _ -> })
                    }
                }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(label(R.string.checks_title)).fetchSemanticsNodes().isNotEmpty() }
        val id = DeviceIds.short(DemoData.SCANNED_DEVICE_ID)
        for (text in listOf(label(R.string.checks_online), label(R.string.checks_id, id), label(R.string.checks_paused), label(R.string.checks_keeps_looking))) {
            compose.onNodeWithText(text).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText(label(R.string.look_again)).performScrollTo().performClick()
        compose.waitUntil(10_000) { refreshes.get() == 1 }
    }

    @Test
    fun theTypedIdIsCheckedAndAdvancedKeepsTheTrustChoiceForIt() {
        val engine = demo()
        show(engine)
        val advanced = compose.onNodeWithText(label(R.string.pairing_advanced)).performScrollTo()
        val untrusted = compose.onNodeWithText(label(R.string.untrusted_device))
        fun state(id: Int) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label(id))
        advanced.assert(state(R.string.pairing_advanced_collapsed))
        untrusted.assertDoesNotExist()
        advanced.performClick().assert(state(R.string.pairing_advanced_expanded))
        untrusted.performScrollTo().performClick().assertIsOn()
        advanced.performScrollTo().performClick()
        untrusted.assertDoesNotExist()

        val field = compose.onNode(hasSetTextAction())
        field.performScrollTo().performTextInput("Computer: ${DemoData.SCANNED_DEVICE_ID}")
        compose.onNodeWithText(label(R.string.add_device)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.invalid_device_id)).performScrollTo().assertIsDisplayed()
        assertTrue(engine.status.value.devices.isEmpty())
        field.assert(hasText("Computer: ${DemoData.SCANNED_DEVICE_ID}"))

        // The choice is for this ID only: the next one is added as trusted.
        field.performTextReplacement(DemoData.SCANNED_DEVICE_ID)
        compose.onNodeWithText(label(R.string.add_device)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.enter_id_by_hand)).performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput(DemoData.LAPTOP_ID)
        compose.onNodeWithText(label(R.string.add_device)).performScrollTo().performClick()
        compose.waitUntil { engine.status.value.devices.size == 2 }
        compose.onNode(hasSetTextAction()).assertIsNotFocused()
        assertEquals(
            mapOf(DemoData.SCANNED_DEVICE_ID to true, DemoData.LAPTOP_ID to false),
            engine.status.value.devices.associate { it.id to it.untrusted },
        )
    }

    /** One of three is ready; a folder with a password and one that is already in use are asked. */
    @Test
    fun rowsSayWhatIsKnownAndAskOnlyWhatNeedsAnAnswer() {
        val folder = SharedFolder("photos", "Photos", 0, listOf(DemoData.HOME_PC_ID))
        val engine = demo(empty.copy(
            devices = listOf(
                Device(DemoData.HOME_PC_ID, "Home PC", connected = true),
                Device(DemoData.LAPTOP_ID, "Laptop", connected = true),
                Device(DemoData.SCANNED_DEVICE_ID, null, connected = false, awaitingApproval = true),
            ),
            offers = listOf(
                FolderOffer("private", "Private", DemoData.LAPTOP_ID, remoteEncrypted = true),
                FolderOffer("videos", "Videos", DemoData.LAPTOP_ID),
            ),
            removedFolders = setOf("videos"),
        ))
        settings.updateSetup { Setup(engine.status.value.devices.map { it.id }.toSet()) }
        show(engine)
        compose.onNodeWithText(label(R.string.waiting_for_computers)).assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.pairing_share_step)).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { engine.reset(empty.copy(
            devices = engine.status.value.devices, offers = engine.status.value.pendingOffers, folders = listOf(folder), removedFolders = setOf("videos"),
        )) }

        val ready = compose.activity.resources.getQuantityString(R.plurals.computer_ready, 1, 1)
        for ((name, state) in listOf(
            "Home PC" to ready, "Laptop" to label(R.string.connected),
            "${DeviceIds.short(DemoData.SCANNED_DEVICE_ID)}…" to label(R.string.computer_awaiting_approval),
        )) {
            // Name and state are one node for a screen reader.
            compose.onNode(hasText(name) and hasText(state)).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText(label(R.string.computers_ready, 1, 3)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.remove_named, "Home PC")).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.offer_banner, "Laptop", "Private")).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.offer_banner, "Laptop", "Videos")).performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText(label(R.string.accept)).assertCountEquals(2)[0].performScrollTo().performClick()
        compose.runOnIdle { assertEquals("private", passwordFor) }
        compose.onNodeWithText(label(R.string.open_files)).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, filesOpened) }

        compose.onNodeWithContentDescription(label(R.string.remove_named, "Laptop")).performScrollTo().performClick()
        compose.onNodeWithText("Laptop").assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.remove_named, "Photos")).performScrollTo().performClick()
        compose.onNodeWithText("Photos").assertDoesNotExist()
        compose.onNodeWithText(label(R.string.waiting_for_computers)).assertIsNotEnabled()
    }

    @Test
    fun offlineModeDisablesAddingAndKeepsTheComputers() {
        val engine = demo()
        runBlocking { engine.addDevice(DemoData.SCANNED_DEVICE_ID) }
        engine.setOffline(true)
        val model = SetupViewModel(engine, settings)
        compose.setContent {
            AvoskaTheme {
                ComputersScreen(model, onBack = null, onOpenFiles = {}, onShowDeviceId = {}, onOfferPassword = { _, _ -> }, onTurnOffOffline = {})
            }
        }
        compose.onNodeWithText(label(R.string.pairing_offline_banner)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.computer_never_connected), substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.scan_another)).performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.paste_ids)).performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun stopsKeepingScreenOnAndHonorsElapsedDeadlineOnResume() {
        var elapsed = 1_000L
        lateinit var content: View
        compose.setContent {
            val view = LocalView.current
            SideEffect { content = view }
            KeepScreenOnWhileWaiting(waiting = true, elapsedRealtime = { elapsed })
        }
        compose.runOnIdle { assertTrue(content.keepScreenOn) }
        val scenario = compose.activityRule.scenario
        scenario.goHome()
        scenario.onActivity {
            assertFalse(content.keepScreenOn)
            elapsed += 600_001L
        }
        scenario.returnToApp()
        compose.runOnIdle { assertFalse(content.keepScreenOn) }
    }

    private fun clipboardWith(clip: ClipData?): Clipboard = object : Clipboard {
        @Deprecated("Unused")
        override val nativeClipboard = compose.activity.getSystemService(ClipboardManager::class.java)
        override suspend fun getClipEntry(): ClipEntry? = clip?.let(::ClipEntry)
        override suspend fun setClipEntry(clipEntry: ClipEntry?) = Unit
    }

    private fun cameraRegistry(allowed: Boolean, onPermission: (Any?) -> Unit): ActivityResultRegistryOwner =
        object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    onPermission(input)
                    if (allowed) dispatchResult(requestCode, true) else dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                }
            }
        }

    private fun label(id: Int, vararg args: Any) = compose.activity.getString(id, *args)
}
