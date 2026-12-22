package app.avoska.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.avoska.AppSettings
import app.avoska.AppContainer
import app.avoska.R
import app.avoska.engine.Connection
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.LocalCopy
import app.avoska.engine.NetworkMode
import app.avoska.engine.PendingDevice
import app.avoska.engine.SyncEngine
import app.avoska.ui.theme.AvoskaTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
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
        val offeredFolder = compose.onNodeWithText(DemoData.OFFERED_FOLDER_LABEL)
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
    fun incomingAddFromTheFormUsesTheSelectedTrust() {
        val request = PendingDevice(DemoData.SCANNED_DEVICE_ID, "Incoming computer")
        val engine = demoWithRequest(request, firstRun = true)
        compose.setContent {
            AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.AddDevice(firstRun = true)), onExit = {}) }
        }

        compose.onNodeWithText(label(R.string.pairing_advanced)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.untrusted_device)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.add)).performScrollTo().performClick()

        compose.onNodeWithText(label(R.string.computers_title)).assertIsDisplayed()
        compose.onNodeWithText(request.name).assertIsDisplayed()
        assertTrue(engine.status.value.devices.single { it.id == request.id }.untrusted)
    }

    @Test
    fun usingAnotherIdAfterAcceptingOnMyDeviceIdReturnsToTheForm() {
        val request = PendingDevice(DemoData.SCANNED_DEVICE_ID, "Incoming computer")
        val engine = demoWithRequest(request, firstRun = true, offerRemovedBefore = true)
        compose.setContent {
            AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.AddDevice(firstRun = true)), onExit = {}) }
        }
        compose.onNodeWithText(label(R.string.show_my_device_id)).performClick()
        compose.onNodeWithText(label(R.string.add)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.computers_title)).assertIsDisplayed()
        compose.runOnIdle { engine.connectPendingDevices() }
        compose.onNodeWithText(label(R.string.confirm_on_computer)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.use_another_id)).assertIsEnabled().performClick()

        compose.onNodeWithText(label(R.string.scan_qr_code)).assertIsDisplayed()
        assertTrue(engine.status.value.devices.none { it.id == request.id })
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

    private fun requestLabel(device: PendingDevice) = compose.activity.getString(
        R.string.device_connect_request, device.name, device.id.substringBefore('-'),
    )

    @Test
    fun doneReturnsToSettingsAfterAcceptingAnIncomingComputerFromMyDeviceId() {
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
            AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.Settings), onExit = {}) }
        }
        compose.onNodeWithText(label(R.string.add_device)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.show_my_device_id)).performClick()
        compose.onNodeWithText(label(R.string.add)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.confirm_on_computer)).assertIsDisplayed()
        compose.runOnIdle { engine.setDeviceConnected(peer, true) }

        compose.onAllNodesWithText(label(R.string.accept))[0].performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("folder password")
        compose.onNodeWithText(label(R.string.accept)).performScrollTo().performClick()

        compose.onNodeWithText(label(R.string.confirm_on_computer)).assertIsDisplayed()
        compose.onNodeWithText(protectedOffer.label).assertDoesNotExist()
        compose.onNodeWithText(other.label).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.accept)).performScrollTo().performClick()
        compose.onNodeWithText(other.label).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.done)).performClick()
        compose.onNodeWithText(label(R.string.section_devices)).assertIsDisplayed()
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
        val engine = firstRunOffer(previouslyRemoved = false)
        openPairing(engine)
        val files = hasText(label(R.string.tab_all_files))
        compose.waitUntil(5_000) { compose.onAllNodes(files).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(files).assertIsDisplayed()
    }

    @Test
    fun settingsOpenedDuringFirstAcceptStaysOpenAboveFiles() {
        val demo = firstRunOffer()
        val accepting = CompletableDeferred<Unit>()
        val publish = CompletableDeferred<Unit>()
        val engine = object : SyncEngine by demo {
            override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean = withContext(NonCancellable) {
                accepting.complete(Unit)
                publish.await()
                demo.acceptFolder(offer, password)
            }
        }
        try {
            openPairing(engine)
            val back = compose.onNodeWithContentDescription(label(R.string.back))
            back.assertDoesNotExist()
            compose.onNodeWithText(label(R.string.accept)).performClick()
            compose.waitUntil(5_000) { accepting.isCompleted }
            compose.onNodeWithContentDescription(label(R.string.settings)).performClick()
            val devices = compose.onNodeWithText(label(R.string.section_devices))
            devices.performScrollTo().assertIsDisplayed()
            compose.runOnIdle { publish.complete(Unit) }
            compose.waitForIdle()
            devices.performScrollTo().assertIsDisplayed()
            back.performClick()
            compose.onNodeWithText(label(R.string.tab_all_files)).assertIsDisplayed()
        } finally {
            publish.complete(Unit)
        }
    }

    @Test
    fun useAnotherIdStaysOnTheWaitScreenOnFailureAndReturnsOnSuccess() {
        val demo = firstRunOffer()
        val firstResult = CompletableDeferred<Boolean>()
        val secondResult = CompletableDeferred<Boolean>()
        var attempts = 0
        val engine = object : SyncEngine by demo {
            override suspend fun removeDevice(deviceId: String): Boolean {
                check(deviceId == DemoData.SCANNED_DEVICE_ID)
                return (if (attempts++ == 0) firstResult else secondResult).await() && demo.removeDevice(deviceId)
            }
        }
        openPairing(engine)
        val button = compose.onNodeWithText(label(R.string.use_another_id))
        val accept = compose.onNodeWithText(label(R.string.accept))
        val error = compose.onNodeWithText(label(R.string.remove_device_failed))
        button.assertIsEnabled().performClick()
        button.assertIsNotEnabled()
        accept.assertIsNotEnabled()
        firstResult.complete(false)
        error.assertIsDisplayed()
        button.assertIsEnabled().performClick()
        button.assertIsNotEnabled()
        secondResult.complete(true)
        val form = hasText(label(R.string.add_a_device))
        compose.waitUntil(5_000) { compose.onAllNodes(form).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(form).assertIsDisplayed()
    }

    private fun firstRunOffer(previouslyRemoved: Boolean = true): DemoSyncEngine {
        val engine = DemoSyncEngine(
            CoroutineScope(Dispatchers.Main),
            initial = DemoData.initialState().copy(
                devices = emptyList(),
                removedFolders = setOf(DemoData.OFFERED_FOLDER_ID).takeIf { previouslyRemoved }.orEmpty(),
            ),
            autoAdvance = false,
        )
        engine.status.value.folders.forEach { engine.removeFolder(it.id) }
        runBlocking { engine.addDevice(DemoData.SCANNED_DEVICE_ID) }
        engine.connectPendingDevices()
        return engine
    }

    private fun openPairing(engine: SyncEngine) {
        val settings = AppSettings()
        val stack = listOf(Screen.ConnectFolder(DemoData.SCANNED_DEVICE_ID, firstRun = true))
        compose.setContent { AvoskaTheme { AppNavigation(engine, settings, stack, onExit = {}) } }
    }

    private fun label(id: Int) = compose.activity.getString(id)

    @Test
    fun settingsOpensFromEveryFirstRunScreenAndBackReturnsThere() {
        val request = PendingDevice(DemoData.SCANNED_DEVICE_ID, "Incoming computer")
        val engine = demoWithRequest(request, firstRun = true, offerRemovedBefore = true)
        compose.setContent {
            AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.AddDevice(firstRun = true)), onExit = {}) }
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
        compose.onNodeWithText(label(R.string.pairing_advanced)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.untrusted_device)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.add)).performScrollTo().performClick()
        openSettingsAndReturn(hasText(label(R.string.computers_title)))
        compose.runOnIdle { engine.connectPendingDevices() }
        openSettingsAndReturn(hasText(label(R.string.confirm_on_computer)))
        compose.onNodeWithText(label(R.string.accept)).performScrollTo().performClick()
        openSettingsAndReturn(hasSetTextAction())
    }

    @Test
    fun computersAddedFromSettingsOpenTheirWaitScreensOnceTheConfigIsPublished() {
        val first = PendingDevice(DemoData.SCANNED_DEVICE_ID, "First incoming computer")
        val second = PendingDevice(DemoData.NAS_ID, "Second incoming computer")
        val added = setOf(first.id, second.id)
        val initial = DemoData.initialState()
        val demo = DemoSyncEngine(CoroutineScope(Dispatchers.Main), initial = initial.copy(
            devices = initial.devices.filterNot { it.id in added }, pendingDevices = listOf(first, second), connecting = false,
        ), autoAdvance = false)
        // The adds' own config reads failed: the computers appear with a later refresh.
        val published = MutableStateFlow(false)
        val requests = MutableStateFlow(listOf(first))
        fun shown(status: EngineStatus, publish: Boolean, pending: List<PendingDevice>) = status.copy(
            devices = status.devices.filter { publish || it.id !in added },
            pendingDevices = pending.filter { request -> status.devices.none { it.id == request.id } },
        )
        val shown = MutableStateFlow(shown(demo.status.value, false, requests.value))
        val scope = CoroutineScope(Dispatchers.Main)
        scope.launch { combine(demo.status, published, requests, ::shown).collect { shown.value = it } }
        val engine = object : SyncEngine by demo { override val status = shown }
        fun add(request: PendingDevice) {
            compose.onNodeWithText(label(R.string.add)).performScrollTo().performClick()
            compose.waitUntil(5_000) { demo.status.value.devices.any { it.id == request.id } }
            compose.waitForIdle()
            compose.onNodeWithText(label(R.string.confirm_on_computer)).assertDoesNotExist()
        }
        try {
            compose.setContent { AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.Settings), onExit = {}) } }
            // The first computer's request is accepted in Settings, the second one's on Add a device.
            add(first)
            compose.onNodeWithText(label(R.string.add_device)).performScrollTo().performClick()
            compose.runOnIdle { requests.value = listOf(first, second) }
            add(second)
            compose.onNodeWithText(label(R.string.add_a_device)).assertIsDisplayed()
            compose.runOnIdle {
                added.forEach { demo.setDeviceConnected(it, true) }
                published.value = true
            }
            // Each gets its confirmation; Done on the second returns to Settings, where the first one opens.
            for (computer in listOf(second, first)) {
                compose.onNodeWithText(label(R.string.confirm_on_computer)).assertIsDisplayed()
                compose.onAllNodesWithText(checkNotNull(computer.name), substring = true)[0].assertIsDisplayed()
                compose.onNodeWithText(label(R.string.done)).assertIsEnabled().performClick()
            }
            compose.onNodeWithText(label(R.string.confirm_on_computer)).assertDoesNotExist()
            compose.onNodeWithText(label(R.string.section_devices)).performScrollTo().assertIsDisplayed()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun settingsKeepsItsHistoryDuringFirstRun() {
        val request = PendingDevice(DemoData.SCANNED_DEVICE_ID, "Incoming computer")
        val engine = demoWithRequest(request, firstRun = true, offerRemovedBefore = true)
        var exits = 0
        compose.setContent {
            AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.AddDevice(firstRun = true)), onExit = { exits++ }) }
        }
        val gear = compose.onNodeWithContentDescription(label(R.string.settings))
        val devices = compose.onNodeWithText(label(R.string.section_devices))
        val back = compose.onNodeWithContentDescription(label(R.string.back))
        // Add device from Settings above the first-run form returns to Settings, then to the form.
        gear.performClick()
        compose.onNodeWithText(label(R.string.add_device)).performScrollTo().performClick()
        back.assertIsDisplayed().performClick()
        devices.performScrollTo().assertIsDisplayed()
        back.performClick()
        compose.onNodeWithText(label(R.string.add_a_device)).assertIsDisplayed()
        back.assertDoesNotExist()
        // A computer added from Settings opens its wait screen there; Done returns to Settings.
        gear.performClick()
        compose.onNodeWithText(label(R.string.add_device)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.add)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.confirm_on_computer)).assertIsDisplayed()
        compose.runOnIdle { engine.connectPendingDevices() }
        compose.onNodeWithText(label(R.string.done)).performClick()
        devices.performScrollTo().assertIsDisplayed()
        // Below Settings, pairing now shows the computer's offer.
        back.performClick()
        compose.onNodeWithText(label(R.string.confirm_on_computer)).assertIsDisplayed()
        compose.onNodeWithText(DemoData.OFFERED_FOLDER_LABEL).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, exits) }
    }

    @Test
    fun aStaleFormGivesWayToTheWaitScreenWhichAcceptsAnOfferThatArrivedDuringSettings() {
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Main), initial = DemoData.initialState().copy(
            devices = emptyList(),
            folders = emptyList(),
            connecting = false,
        ), autoAdvance = false)
        runBlocking { engine.addDevice(DemoData.SCANNED_DEVICE_ID) }
        compose.setContent { AvoskaTheme { AppNavigation(engine, AppSettings(), listOf(Screen.AddDevice(firstRun = true)), onExit = {}) } }
        compose.onNodeWithText(label(R.string.computers_title)).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.settings)).performClick()
        compose.runOnIdle { engine.connectPendingDevices() }
        compose.onNodeWithText(label(R.string.section_devices)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()
        val files = hasText(label(R.string.tab_all_files))
        compose.waitUntil(5_000) { compose.onAllNodes(files).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(files).assertIsDisplayed()
        assertTrue(engine.status.value.folders.any { it.id == DemoData.OFFERED_FOLDER_ID })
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
        restore.setContent { AvoskaTheme { AppNavigation(engine, settings, stack, onExit = {}) } }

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
