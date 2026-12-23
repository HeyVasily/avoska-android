package app.avoska.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.window.Dialog
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AppSettings
import app.avoska.AppContainer
import app.avoska.R
import app.avoska.Setup
import app.avoska.engine.AutomaticFolderAcceptResult
import app.avoska.engine.Connection
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.Device
import app.avoska.engine.DeviceIds
import app.avoska.engine.FolderOffer
import app.avoska.engine.LocalCopy
import app.avoska.engine.NetworkMode
import app.avoska.engine.PendingDevice
import app.avoska.engine.SharedFolder
import app.avoska.engine.SyncEngine
import app.avoska.ui.pairing.ScannedCode
import app.avoska.ui.theme.AvoskaTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun configuredFoldersRemainReachableBelowAScreenfulOfOffers() {
        val offers = (1..24).map {
            FolderOffer("offered-$it", "Offered folder $it", DemoData.HOME_PC_ID)
        }
        val engine = DemoSyncEngine(
            CoroutineScope(Dispatchers.Main), initial = DemoData.initialState().copy(offers = offers), autoAdvance = false,
        )
        val settings = AppSettings()
        compose.setContent { AvoskaTheme { AppNavigation(engine, settings, listOf(Screen.Folders), onExit = {}) } }
        val books = compose.onNodeWithText("Books")
        val top = compose.onNodeWithContentDescription(label(R.string.settings))
        top.assertIsDisplayed()
        books.assertDoesNotExist()
        // By key: the list brings the row fully above the Sync bar, where a tap reaches it.
        compose.onNode(hasScrollAction()).performScrollToKey(DemoData.BOOKS_ID)
        top.assertIsDisplayed()
        books.assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription(label(R.string.back)).assertIsDisplayed()
    }

    @Test
    fun lastFolderRemovedOfflineLeavesPairingWithAWorkingTurnOffAction() {
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        val engine = container.engine as DemoSyncEngine
        engine.autoAdvance = false
        engine.removeFolder("books")
        engine.removeFolder(DemoData.FOLDER_ID)
        val offer = FolderOffer(DemoData.OFFERED_FOLDER_ID, DemoData.OFFERED_FOLDER_LABEL, DemoData.SCANNED_DEVICE_ID)
        runBlocking {
            engine.addDevice(offer.deviceId)
            engine.acceptFolder(offer)
        }
        val stack = startStack(engine.status.value)
        compose.setContent { AvoskaTheme { AppNavigation(container, stack, onExit = {}) } }
        fun label(id: Int) = compose.activity.getString(id)

        compose.runOnIdle { container.settings.setOfflineMode(true) }
        compose.waitUntil(5_000) { engine.status.value.connection == Connection.Disabled }
        compose.runOnIdle { engine.removeFolder(offer.folderId) }
        val computers = compose.onNodeWithText(label(R.string.computers_title))
        compose.waitUntil(5_000) { computers.isDisplayed() }
        compose.onNodeWithText(label(R.string.turn_off)).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(5_000) { engine.status.value.connection != Connection.Disabled }
        compose.runOnIdle { engine.connectPendingDevices() }
        val offeredFolder = compose.onNodeWithText(DemoData.OFFERED_FOLDER_LABEL, substring = true)
        compose.waitUntil(5_000) { offeredFolder.isDisplayed() }
    }

    @Test
    fun addDeviceCanTurnOffOfflineModeWithNoConfiguredFoldersOrComputers() {
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        val engine = container.engine as DemoSyncEngine
        engine.autoAdvance = false
        engine.status.value.folders.forEach { engine.removeFolder(it.id) }
        runBlocking { engine.status.value.devices.forEach { engine.removeDevice(it.id) } }
        container.settings.setOfflineMode(true)
        val stack = startStack(engine.status.value)
        compose.setContent { AvoskaTheme { AppNavigation(container, stack, onExit = {}) } }
        compose.waitUntil(5_000) { engine.status.value.connection == Connection.Disabled }
        val turnOff = compose.onNodeWithText(compose.activity.getString(R.string.turn_off))
        compose.waitUntil(5_000) { turnOff.isDisplayed() }
        compose.onNodeWithText(compose.activity.getString(R.string.add_a_device)).assertIsDisplayed()
        turnOff.performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(5_000) { engine.status.value.connection != Connection.Disabled }
    }

    @Test
    fun firstRunAddCanRepairUnreadableDiscoverySettings() = repairDiscoveryOnFirstRun(withDevice = false)

    @Test
    fun firstRunWaitCanRepairUnreadableDiscoverySettings() = repairDiscoveryOnFirstRun(withDevice = true)

    private fun repairDiscoveryOnFirstRun(withDevice: Boolean) {
        val file = File.createTempFile("network-settings", ".properties", compose.activity.cacheDir)
        try {
            file.writeText("networkServers=INVALID\n")
            val settings = AppSettings(file)
            val initial = DemoData.initialState()
            val demo = DemoSyncEngine(CoroutineScope(Dispatchers.Main), initial.copy(
                folders = emptyList(),
                devices = if (withDevice) initial.devices.take(1) else emptyList(),
            ), autoAdvance = false)
            val engine = object : SyncEngine by demo {
                override val status = MutableStateFlow(demo.status.value.copy(connection = Connection.Failed("test")))
                var retries = 0
                override fun retryEngineStart() { retries++ }
            }
            val pairingTitle = label(if (withDevice) R.string.computers_title else R.string.add_a_device)
            val stack = startStack(engine.status.value)
            compose.setContent {
                AvoskaTheme { AppNavigation(engine, settings, stack, onExit = {}) }
            }
            compose.onNodeWithText(pairingTitle).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.status_engine_failed)).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.retry)).performClick()
            compose.runOnIdle { assertEquals(1, engine.retries) }
            val discovery = label(R.string.network_servers)
            compose.onNodeWithText(discovery).performClick()
            compose.onNodeWithText(label(R.string.network_servers_unreadable)).assertIsDisplayed()
            // Settings opens from the first-run editor too, and Back returns to it.
            compose.onNodeWithContentDescription(label(R.string.settings)).performClick()
            compose.onNodeWithText(label(R.string.section_devices)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithContentDescription(label(R.string.back)).performClick()
            compose.onNodeWithText(label(R.string.network_servers_unreadable)).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.network_servers_public)).performClick()
            compose.onNodeWithText(label(R.string.save)).performScrollTo().performClick()
            compose.onNodeWithText(label(R.string.network_servers_saved)).assertIsDisplayed()
            val saved = AppSettings(file).preferences.value
            assertFalse(saved.networkUnreadable)
            assertEquals(NetworkMode.PUBLIC, saved.networkServers.mode)
            compose.onNodeWithContentDescription(label(R.string.back)).performClick()
            compose.onNodeWithText(pairingTitle).assertIsDisplayed()
            compose.onNodeWithText(discovery).assertDoesNotExist()
        } finally {
            file.delete()
        }
    }

    @Test
    fun storageDefaultsApplyOnlyAtTheSharedFolderRoot() {
        val initial = DemoData.initialState()
        val episode = DemoData.files().single { it.ref.name == "Episode 01.mkv" }.copy(local = LocalCopy.NONE)
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Main), initial.copy(
            folders = initial.folders.filter { it.id == DemoData.FOLDER_ID },
            files = mapOf(episode.ref to episode),
            connecting = false,
        ), autoAdvance = false)
        val settings = AppSettings()
        val stack = startStack(engine.status.value)
        compose.setContent {
            AvoskaTheme { AppNavigation(engine, settings, stack, onExit = {}) }
        }
        compose.onNodeWithContentDescription(label(R.string.settings)).performClick()
        compose.onNodeWithText(label(R.string.storage)).performScrollTo().performClick()
        val allFiles = compose.onNodeWithText(label(R.string.tab_all_files))
        allFiles.assertIsNotSelected()
        // The sort menu of each screen stays open; the next screen has its own.
        fun assertSortedBy(order: Int) {
            compose.onNodeWithContentDescription(label(R.string.sort_by)).performClick()
            compose.onNodeWithText(label(order)).assertIsSelected()
        }
        assertSortedBy(R.string.sort_size)
        allFiles.performClick()
        compose.onNodeWithText("Series").assertIsDisplayed().performClick()
        allFiles.assertIsSelected()
        assertSortedBy(R.string.sort_name)
        compose.onNodeWithText("Episode 01.mkv").assertIsDisplayed()
    }

    @Test
    fun foldersShowsNotificationDenialWhereSyncWasStarted() {
        val container = AppContainer(compose.activity.applicationContext, demo = true)
        val engine = container.engine as DemoSyncEngine
        engine.autoAdvance = false
        engine.connectPendingDevices()
        val stack = startStack(engine.status.value)
        compose.setContent { AvoskaTheme { AppNavigation(container, stack, onExit = {}) } }
        compose.onNodeWithText(compose.activity.getString(R.string.action_download_now)).performClick()
        compose.runOnIdle { container.notificationsDenied() }
        compose.onNodeWithText(compose.activity.getString(R.string.message_notifications_off)).assertIsDisplayed()
        compose.onNodeWithText("Books").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.message_notifications_off)).assertDoesNotExist()
    }

    @Test
    fun addOnARequestNeitherUsesNorHidesTheTrustChoiceOfTheIdField() {
        val request = PendingDevice(DemoData.SCANNED_DEVICE_ID, "Incoming computer")
        val engine = demoWithRequest(request, firstRun = true)
        compose.setContent {
            AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.Computers), onExit = {}) }
        }

        compose.onNodeWithText(label(R.string.pairing_advanced)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.untrusted_device)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.add)).performScrollTo().performClick()

        compose.onNodeWithText(label(R.string.computers_title)).assertIsDisplayed()
        compose.onNodeWithText(request.name).performScrollTo().assertIsDisplayed()
        assertFalse(engine.status.value.devices.single { it.id == request.id }.untrusted)
        // The choice made for the field is still there, and in sight.
        compose.onNodeWithText(label(R.string.enter_id_by_hand)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.untrusted_device)).performScrollTo().assertIsOn()
    }

    @Test
    fun aComputerAcceptedOnMyDeviceIdIsSetUpOnYourComputersAndItsCrossReturnsToTheFirstScreen() {
        val request = PendingDevice(DemoData.SCANNED_DEVICE_ID, "Incoming computer")
        val engine = demoWithRequest(request, firstRun = true, offerRemovedBefore = true)
        val settings = AppSettings()
        compose.setContent { AvoskaTheme { AppNavigation(engine, settings, listOf(Screen.Computers), onExit = {}) } }
        compose.onNodeWithText(label(R.string.show_my_device_id)).performClick()
        compose.onNodeWithText(label(R.string.add)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.computers_title)).assertIsDisplayed()
        compose.runOnIdle { assertEquals(setOf(request.id), settings.preferences.value.setup?.computers) }
        // The folder was removed before, so it is asked.
        compose.runOnIdle { engine.connectPendingDevices() }
        compose.onNodeWithText(label(R.string.accept)).assertIsDisplayed()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.remove_named, request.name)).performScrollTo().performClick()

        compose.onNodeWithText(label(R.string.scan_qr_code)).assertIsDisplayed()
        assertTrue(engine.status.value.devices.none { it.id == request.id })
        compose.runOnIdle { assertEquals(null, settings.preferences.value.setup) }
    }

    @Test
    fun uncertainIgnoresRemainIndependentlyRetryableAcrossSettingsAndMyDeviceId() {
        val first = PendingDevice(DemoData.SCANNED_DEVICE_ID, "First incoming computer")
        val second = PendingDevice(DemoData.NAS_ID, "Second incoming computer")
        val initial = DemoData.initialState()
        val demo = DemoSyncEngine(CoroutineScope(Dispatchers.Main), initial = initial.copy(
            devices = initial.devices.filterNot { it.id == second.id },
            pendingDevices = listOf(first, second),
            connecting = false,
        ), autoAdvance = false)
        val engine = object : SyncEngine by demo {
            val tried = mutableSetOf<String>()

            override suspend fun ignoreDevice(deviceId: String): Boolean {
                val ignored = demo.ignoreDevice(deviceId)
                return !tried.add(deviceId) && ignored
            }
        }
        compose.setContent {
            AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.Settings), onExit = {}) }
        }

        val ignores = compose.onAllNodesWithText(label(R.string.ignore))
        val failed = compose.onNodeWithText(label(R.string.pairing_save_failed))
        val firstRow = compose.onNodeWithText(requestLabel(first))
        val secondRow = compose.onNodeWithText(requestLabel(second))
        ignores[0].performScrollTo().performClick()
        failed.assertIsDisplayed()
        compose.onNodeWithText(label(R.string.show_my_device_id)).performScrollTo().performClick()
        firstRow.performScrollTo().assertIsDisplayed()

        // Live requests come before the retained retry rows.
        ignores[0].performScrollTo().performClick()
        firstRow.performScrollTo().assertIsDisplayed()
        secondRow.performScrollTo().assertIsDisplayed()
        ignores[0].performScrollTo().performClick()
        firstRow.assertDoesNotExist()
        secondRow.performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()

        firstRow.assertDoesNotExist()
        secondRow.performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.ignore)).performScrollTo().performClick()
        secondRow.assertDoesNotExist()
        failed.assertDoesNotExist()
        compose.onNodeWithText(label(R.string.section_devices)).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun theStripLeadsToTheQuestionAboveTheChangesAndAddOpensYourComputers() {
        val first = PendingDevice(DemoData.SCANNED_DEVICE_ID, "Home PC")
        val second = PendingDevice(DemoData.NAS_ID, "Office PC")
        val initial = DemoData.initialState()
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Main), initial.copy(
            devices = initial.devices.filterNot { it.id == second.id },
            pendingDevices = listOf(first, second),
            connecting = false,
        ), autoAdvance = false)
        engine.deleteEverywhere(DemoData.FOLDER_ID, "Notes.pdf")
        compose.setContent { AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.Folders), onExit = {}) } }
        compose.onNodeWithText("1 change waits for the next Sync").assertIsDisplayed()
        compose.onNodeWithText("2 computers want to connect").assertIsDisplayed().performClick()

        // A name the phone knows from another computer is only what this one calls itself.
        val question = compose.onNodeWithText(requestLabel(first)).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.device_request_id, DeviceIds.short(first.id))).assertIsDisplayed()
        val change = compose.onNodeWithText("Deleting Notes.pdf").assertIsDisplayed()
        assertTrue(question.getUnclippedBoundsInRoot().bottom < change.getUnclippedBoundsInRoot().top)
        assertEquals(listOf(first, second), engine.status.value.pendingDevices)

        compose.onAllNodesWithText(label(R.string.ignore))[0].performClick()
        question.assertDoesNotExist()
        compose.onNodeWithText(label(R.string.add)).performClick()
        compose.onNodeWithText(label(R.string.computers_title)).assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(engine.status.value.devices.none { it.id == first.id })
            assertFalse(engine.status.value.devices.single { it.id == second.id }.untrusted)
        }
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()
        compose.onNodeWithText("Deleting Notes.pdf").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.pending_changes_empty)).assertDoesNotExist()
    }

    @Test
    fun aTapOnTheNotificationOpensYourComputersWithTheQuestion() {
        val request = PendingDevice(DemoData.SCANNED_DEVICE_ID, "Office PC")
        val taps = Channel<Unit>(Channel.CONFLATED)
        val openRequests = taps.receiveAsFlow()
        val engine = demoWithRequest(request, firstRun = false)
        compose.setContent {
            AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.Folders), onExit = {}, openRequests = openRequests) }
        }
        compose.onNodeWithText(label(R.string.computers_title)).assertDoesNotExist()
        taps.trySend(Unit)
        compose.onNodeWithText(label(R.string.computers_title)).assertIsDisplayed()
        compose.onNodeWithText(requestLabel(request)).assertIsDisplayed()
        assertEquals("nothing is accepted by itself", listOf(request), engine.status.value.pendingDevices)
    }

    @Test
    fun theUsersNameOfAComputerShowsEverywhereAndAnEmptyOneReturnsItsOwn() {
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Main), DemoData.initialState().copy(connecting = false), autoAdvance = false)
        val own = checkNotNull(engine.status.value.devices.single { it.id == DemoData.HOME_PC_ID }.name)
        compose.setContent {
            KeyboardClosed { AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.Folders, Screen.Settings), onExit = {}) } }
        }
        fun rename(from: String, to: String) {
            compose.onNodeWithText(from).performScrollTo().performClick()
            compose.onNodeWithText(label(R.string.action_rename)).performClick()
            compose.onNode(hasSetTextAction()).performTextReplacement(to)
            compose.onNode(hasText(label(R.string.rename_confirm)) and hasClickAction()).performClick()
            compose.onNode(hasSetTextAction()).assertDoesNotExist()
            // The sheet is a window of its own, so Back goes through the system.
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            compose.waitUntil(5_000) { compose.onAllNodesWithText(label(R.string.action_rename)).fetchSemanticsNodes().isEmpty() }
        }
        rename(own, "Attic server")
        compose.onNodeWithText(label(R.string.add_device)).performScrollTo().performClick()
        // On Your computers: its own row, and the row of the folder only it shares.
        val shown = compose.onAllNodesWithText("Attic server")
        shown.assertCountEquals(2)
        shown[0].performScrollTo().assertIsDisplayed()
        shown[1].performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()
        rename("Attic server", "")
        compose.onNodeWithText(own).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun theFieldForAComputersNameEndsAfterAWholeCharacter() {
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Main), DemoData.initialState().copy(connecting = false), autoAdvance = false)
        val own = checkNotNull(engine.status.value.devices.single { it.id == DemoData.HOME_PC_ID }.name)
        compose.setContent {
            KeyboardClosed { AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.Folders, Screen.Settings), onExit = {}) } }
        }
        compose.onNodeWithText(own).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.action_rename)).performClick()
        // Three Unicode characters each, 64 fit.
        val coder = "👩\u200D💻"
        compose.onNode(hasSetTextAction()).performTextReplacement(coder.repeat(30))
        compose.onNode(hasSetTextAction()).assert(hasText(coder.repeat(21)))
    }

    private fun requestLabel(device: PendingDevice) = compose.activity.getString(R.string.device_request, device.name)

    @Test
    fun aComputerAddedFromSettingsIsSetUpAboveItAndBackReturnsThere() {
        val peer = DemoData.SCANNED_DEVICE_ID
        val protectedOffer = FolderOffer("private", "Private photos", peer, remoteEncrypted = true)
        val other = FolderOffer("notes", "Shared notes", peer)
        val initial = DemoData.initialState()
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Main), initial = initial.copy(
            pendingDevices = listOf(PendingDevice(peer, "New computer")),
            offers = listOf(protectedOffer, other),
            connecting = false,
        ), autoAdvance = false)
        compose.setContent {
            KeyboardClosed { AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.Settings), onExit = {}) } }
        }
        compose.onNodeWithText(label(R.string.add_device)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.add)).performScrollTo().performClick()
        compose.runOnIdle { engine.setDeviceConnected(peer, true) }
        // The plain folder comes by itself, the one with a password is asked.
        compose.waitUntil(5_000) { engine.status.value.folders.any { it.id == other.folderId } }
        compose.onNodeWithText(label(R.string.accept)).performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("folder password")
        compose.onNodeWithText(label(R.string.accept)).performScrollTo().performClick()

        compose.onNodeWithText(label(R.string.computers_title)).assertIsDisplayed()
        compose.onNodeWithText(protectedOffer.label).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(other.label).performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()
        compose.onNodeWithText(label(R.string.section_devices)).performScrollTo().assertIsDisplayed()
    }

    /** [offerRemovedBefore]: the folder the computer offers once connected stays on a card. */
    private fun demoWithRequest(request: PendingDevice, firstRun: Boolean, offerRemovedBefore: Boolean = false): DemoSyncEngine {
        val initial = DemoData.initialState()
        return DemoSyncEngine(CoroutineScope(Dispatchers.Main), initial = initial.copy(
            devices = if (firstRun) emptyList() else initial.devices,
            folders = if (firstRun) emptyList() else initial.folders,
            pendingDevices = listOf(request),
            connecting = false,
            removedFolders = if (offerRemovedBefore) setOf(DemoData.OFFERED_FOLDER_ID) else emptySet(),
        ), autoAdvance = false)
    }

    @Test
    fun firstAutomaticAcceptOpensFiles() {
        val engine = firstRunOffer()
        openPairing(engine)
        val files = hasText(label(R.string.tab_all_files))
        compose.waitUntil(5_000) { compose.onAllNodes(files).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(files).assertIsDisplayed()
    }

    @Test
    fun settingsOpenedDuringTheFirstAcceptStaysOpenAndFilesOpensAfterIt() {
        val demo = firstRunOffer()
        val accepting = CompletableDeferred<Unit>()
        val publish = CompletableDeferred<Unit>()
        val engine = object : SyncEngine by demo {
            override suspend fun acceptFolderAutomatically(offer: FolderOffer) = withContext(NonCancellable) {
                accepting.complete(Unit)
                publish.await()
                demo.acceptFolderAutomatically(offer)
            }
        }
        try {
            openPairing(engine)
            val back = compose.onNodeWithContentDescription(label(R.string.back))
            back.assertDoesNotExist()
            compose.waitUntil(10_000) { accepting.isCompleted }
            compose.onNodeWithContentDescription(label(R.string.settings)).performClick()
            val devices = compose.onNodeWithText(label(R.string.section_devices))
            devices.performScrollTo().assertIsDisplayed()
            compose.runOnIdle { publish.complete(Unit) }
            compose.waitUntil(5_000) { demo.status.value.folders.isNotEmpty() }
            compose.waitForIdle()
            devices.performScrollTo().assertIsDisplayed()
            back.performClick()
            val files = hasText(label(R.string.tab_all_files))
            compose.waitUntil(5_000) { compose.onAllNodes(files).fetchSemanticsNodes().isNotEmpty() }
        } finally {
            publish.complete(Unit)
        }
    }

    @Test
    fun filesOpensOnlyOnceTheScannerIsClosed() {
        val engine = openScanner()
        compose.onNodeWithText("Read a code").performClick()
        compose.runOnIdle { engine.connectPendingDevices() }
        compose.waitUntil(10_000) { engine.status.value.folders.isNotEmpty() }
        compose.mainClock.advanceTimeBy(5_000)
        val files = compose.onNodeWithText(label(R.string.tab_all_files))
        files.assertDoesNotExist()
        compose.onNodeWithText("Close the scanner").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(label(R.string.tab_all_files)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Close the scanner").assertDoesNotExist()
    }

    @Test
    fun anotherScreenEndsTheUndo() {
        openScanner()
        compose.onNodeWithText("Read a code").performClick()
        compose.onNodeWithText("Close the scanner").performClick()
        val undo = compose.onNodeWithText(label(R.string.undo))
        undo.assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.settings)).performClick()
        compose.onNodeWithText(label(R.string.section_devices)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()
        compose.onNodeWithText(label(R.string.computers_title)).assertIsDisplayed()
        undo.assertDoesNotExist()
    }

    /** The first screen with its scanner open; the scanner reads one computer. */
    private fun openScanner(): DemoSyncEngine {
        val engine = DemoSyncEngine(
            CoroutineScope(Dispatchers.Main),
            initial = DemoData.initialState().copy(devices = emptyList(), folders = emptyList(), files = emptyMap(), connecting = false),
            autoAdvance = false,
        )
        val cameraAllowed = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    dispatchResult(requestCode, true)
                }
            }
        }
        compose.setContent {
            AvoskaTheme {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides cameraAllowed) {
                    AppNavigation(engine, AppSettings(), listOf(Screen.Computers), onExit = {}, scanner = { _, onDone, _, onCode ->
                        Dialog(onDone) {
                            Column {
                                TextButton(onClick = { onCode(ScannedCode.Id(DemoData.SCANNED_DEVICE_ID)) }) { Text("Read a code") }
                                TextButton(onClick = onDone) { Text("Close the scanner") }
                            }
                        }
                    })
                }
            }
        }
        compose.onNodeWithText(label(R.string.scan_qr_code)).performClick()
        return engine
    }

    /** The computer keeps changing its offer as it is accepted, so the user decides, on every screen. */
    @Test
    fun anOfferRefusedTooOftenIsAskedInTheFolderListAndInFiles() {
        val initial = DemoData.initialState()
        val peer = DemoData.HOME_PC_ID
        val demo = DemoSyncEngine(CoroutineScope(Dispatchers.Main), initial = initial.copy(
            devices = listOf(Device(peer, "Home PC", connected = true)), files = emptyMap(), connecting = false,
            folders = listOf(SharedFolder("photos", "Photos", 0, listOf(peer)), SharedFolder("music", "Music", 0, listOf(peer))),
            offers = listOf(FolderOffer("books", "Books", peer)),
        ), autoAdvance = false)
        val engine = object : SyncEngine by demo {
            override suspend fun acceptFolderAutomatically(offer: FolderOffer) = AutomaticFolderAcceptResult.OfferChanged(offerRefresh = -1)
        }
        val settings = AppSettings()
        settings.updateSetup { Setup(setOf(peer), filesOpened = true) }
        val start = startStack(engine.status.value, settings.preferences.value.setup)
        assertEquals(listOf(Screen.Folders), start)
        compose.setContent { AvoskaTheme { AppNavigation(engine, settings, start, onExit = {}) } }
        val accept = compose.onNodeWithText(label(R.string.accept))
        compose.waitUntil(15_000) { compose.onAllNodesWithText(label(R.string.accept)).fetchSemanticsNodes().isNotEmpty() }
        accept.assertIsDisplayed()
        compose.onNodeWithText("Photos").performClick()
        compose.onNodeWithText(label(R.string.tab_all_files)).assertIsDisplayed()
        accept.assertIsDisplayed()
    }

    /** Two computers: Files is opened by the user, asks to finish the setup, and stops asking once both are ready. */
    @Test
    fun finishSetupLeadsBackToYourComputersUntilEveryComputerIsReady() {
        val slow = DemoData.HOME_PC_ID
        val fast = DemoData.SCANNED_DEVICE_ID
        val initial = DemoData.initialState()
        val photos = SharedFolder("photos", "Photos", 0, listOf(fast))
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Main), initial = initial.copy(
            devices = listOf(Device(fast, "Fast PC", connected = true), Device(slow, null, connected = false)),
            folders = listOf(photos), files = emptyMap(), connecting = false,
        ), autoAdvance = false)
        val settings = AppSettings()
        settings.updateSetup { Setup(setOf(fast, slow)) }
        val restore = StateRestorationTester(compose)
        val start = startStack(engine.status.value, settings.preferences.value.setup)
        restore.setContent { AvoskaTheme { AppNavigation(engine, settings, start, onExit = {}) } }

        val computers = compose.onNodeWithText(label(R.string.computers_title))
        val files = compose.onNodeWithText(label(R.string.tab_all_files))
        val finish = compose.onNodeWithText(label(R.string.finish_setup))
        computers.assertIsDisplayed()
        restore.emulateSavedInstanceStateRestore()
        computers.assertIsDisplayed()
        compose.onNodeWithText(label(R.string.open_files)).performClick()
        files.assertIsDisplayed()
        compose.onNodeWithText(compose.activity.resources.getQuantityString(R.plurals.setup_not_ready, 1, 1)).assertIsDisplayed()
        finish.performClick()
        computers.assertIsDisplayed()
        restore.emulateSavedInstanceStateRestore()
        computers.assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()
        files.assertIsDisplayed()

        // The slow computer comes while the user is in Files: both its folders come without a tap.
        compose.runOnIdle {
            engine.reset(initial.copy(
                devices = engine.status.value.devices.map { it.copy(connected = true) },
                folders = listOf(photos), files = emptyMap(), connecting = false,
                offers = listOf(FolderOffer(photos.id, photos.label, slow), FolderOffer("music", "Music", slow)),
            ))
        }
        compose.waitUntil(10_000) {
            engine.status.value.folders.associate { it.id to it.deviceIds.toSet() } == mapOf(photos.id to setOf(fast, slow), "music" to setOf(slow))
        }
        finish.assertDoesNotExist()
        files.assertIsDisplayed()
    }

    /** One computer, connected, that offers a folder. */
    private fun firstRunOffer(): DemoSyncEngine {
        val engine = DemoSyncEngine(
            CoroutineScope(Dispatchers.Main),
            initial = DemoData.initialState().copy(devices = emptyList()),
            autoAdvance = false,
        )
        engine.status.value.folders.forEach { engine.removeFolder(it.id) }
        runBlocking { engine.addDevice(DemoData.SCANNED_DEVICE_ID) }
        engine.connectPendingDevices()
        return engine
    }

    private fun openPairing(engine: SyncEngine) {
        val settings = AppSettings()
        settings.updateSetup { Setup(setOf(DemoData.SCANNED_DEVICE_ID)) }
        val stack = listOf(Screen.Computers)
        compose.setContent { AvoskaTheme { AppNavigation(engine, settings, stack, onExit = {}) } }
    }

    private fun label(id: Int) = compose.activity.getString(id)

    @Test
    fun settingsOpensFromEveryFirstRunScreenAndBackReturnsThere() {
        val request = PendingDevice(DemoData.SCANNED_DEVICE_ID, "Incoming computer")
        val engine = demoWithRequest(request, firstRun = true, offerRemovedBefore = true)
        compose.setContent {
            KeyboardClosed { AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.Computers), onExit = {}) } }
        }
        val gear = compose.onNodeWithContentDescription(label(R.string.settings))
        val devices = compose.onNodeWithText(label(R.string.section_devices))
        val back = compose.onNodeWithContentDescription(label(R.string.back))
        fun openSettingsAndReturn(screen: SemanticsMatcher) {
            compose.onNode(screen).assertIsDisplayed()
            gear.performClick()
            devices.performScrollTo().assertIsDisplayed()
            back.performClick()
            compose.onNode(screen).assertIsDisplayed()
        }
        openSettingsAndReturn(hasText(label(R.string.add_a_device)))
        compose.onNodeWithText(label(R.string.show_my_device_id)).performClick()
        openSettingsAndReturn(hasText(label(R.string.my_device_id)))
        back.performClick()
        // An untrusted computer offers its folder encrypted, so Accept asks for the folder password.
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput(request.id)
        compose.onNodeWithText(label(R.string.pairing_advanced)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.untrusted_device)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.add_device)).performScrollTo().performClick()
        openSettingsAndReturn(hasText(label(R.string.computers_title)))
        compose.runOnIdle { engine.connectPendingDevices() }
        compose.onNodeWithText(label(R.string.accept)).performScrollTo().performClick()
        openSettingsAndReturn(hasSetTextAction())
    }

    @Test
    fun addADeviceInSettingsReturnsToTheFirstScreenWhileItIsHome() {
        val engine = demoWithRequest(PendingDevice(DemoData.SCANNED_DEVICE_ID, "Incoming computer"), firstRun = true)
        compose.setContent { AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.Computers), onExit = {}) } }
        compose.onNodeWithContentDescription(label(R.string.settings)).performClick()
        compose.onNodeWithText(label(R.string.add_device)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.add_a_device)).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.back)).assertDoesNotExist()
    }

    @Test
    fun aPendingBooksPasswordStaysOpenAfterMoviesIsRemovedAndTheStackIsRestored() {
        val demo = DemoSyncEngine(CoroutineScope(Dispatchers.Main), autoAdvance = false).apply { connectPendingDevices() }
        val receipt = CompletableDeferred<Boolean>()
        val peer = DemoData.HOME_PC_ID
        val engine = object : SyncEngine by demo {
            override fun setFolderPassword(folderId: String, deviceId: String, password: String): Deferred<Boolean> {
                assertEquals("books", folderId)
                assertEquals(peer, deviceId)
                return receipt
            }

            override fun activeFolderPasswordWrite(folderId: String, deviceId: String): Deferred<Boolean>? =
                receipt.takeIf { folderId == "books" && deviceId == peer }
        }
        val movies = Screen.Files(DemoData.FOLDER_ID)
        val stack = listOf(movies, Screen.FolderPassword(movies.folderId, peer, forOffer = false))
        val settings = AppSettings()
        val restore = StateRestorationTester(compose)
        restore.setContent { KeyboardClosed { AvoskaTheme { AppNavigation(engine, settings, stack, onExit = {}) } } }

        compose.onNodeWithText("Books").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("fixture entry")
        compose.onNodeWithText(label(R.string.save)).performClick()
        val saving = compose.onNodeWithText(label(R.string.folder_password_saving))
        saving.assertIsDisplayed()

        compose.runOnIdle { demo.removeFolder(movies.folderId) }
        saving.assertIsDisplayed()
        restore.emulateSavedInstanceStateRestore()
        saving.assertIsDisplayed()
        compose.runOnIdle { receipt.complete(true) }
        compose.onNodeWithText(label(R.string.folder_password_saved)).assertIsDisplayed()
    }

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
        compose.onNodeWithText(label(R.string.computers_title)).assertIsDisplayed()
    }

    @Test
    fun theStripOfChangesOpensThePendingChangesWhereACancelDropsTheChange() {
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Main), autoAdvance = false).apply { connectPendingDevices() }
        engine.deleteEverywhere(DemoData.FOLDER_ID, "Notes.pdf")
        engine.renameFile(DemoData.FOLDER_ID, "Altai trip 2024.mp4", "Altai 2024.mp4")
        compose.setContent { AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.Folders), onExit = {}) } }
        val strip = compose.onNodeWithText("2 changes wait for the next Sync")
        strip.assertIsDisplayed().performClick()
        compose.onNodeWithText(label(R.string.pending_changes_title)).assertIsDisplayed()
        compose.onNodeWithText("Renaming Altai trip 2024.mp4 to Altai 2024.mp4").assertIsDisplayed()
        compose.onNodeWithContentDescription("Cancel Deleting Notes.pdf").performClick()
        compose.waitUntil(5_000) { engine.phoneChanges.value.size == 1 }
        compose.onNodeWithText("Deleting Notes.pdf").assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()
        compose.onNodeWithText("1 change waits for the next Sync").assertIsDisplayed()
    }
}
