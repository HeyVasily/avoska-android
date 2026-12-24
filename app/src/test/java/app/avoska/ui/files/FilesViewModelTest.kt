package app.avoska.ui.files

import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.Setup
import app.avoska.R
import app.avoska.SortOrder
import app.avoska.engine.Connection
import app.avoska.ui.pairing.AcceptMemory
import app.avoska.ui.pairing.REFUSALS_BEFORE_ASKING
import java.io.File
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.FileRef
import app.avoska.engine.NetworkLevel
import app.avoska.engine.NetworkWait
import app.avoska.engine.TransferClass
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.StateFlow
import app.avoska.engine.SyncStatus
import app.avoska.engine.SyncKind
import app.avoska.engine.EngineStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import app.avoska.engine.FileKind
import app.avoska.engine.EntryState
import app.avoska.engine.Entry
import app.avoska.engine.FileList
import app.avoska.engine.Listing
import app.avoska.engine.MB
import app.avoska.engine.AddFilesResult
import app.avoska.engine.NewFile
import app.avoska.engine.OpenTarget
import app.avoska.engine.SyncEngine
import app.avoska.open.OpenResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.Assert.assertNotSame
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.asCoroutineDispatcher
import app.avoska.ui.common.FolderAge
import kotlinx.coroutines.cancelAndJoin

@OptIn(ExperimentalCoroutinesApi::class)
class FilesViewModelTest {
    private val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false).apply {
        connectPendingDevices()
    }
    private lateinit var viewModel: FilesViewModel
    private val models = mutableListOf<FilesViewModel>()
    private val drone = FileRef(DemoData.FOLDER_ID, "Drone footage raw.mov")

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        viewModel = modelFor(engine, AppSettings(), DemoData.FOLDER_ID, dir = "")
    }

    @After
    fun tearDown() {
        val jobs = models.map { checkNotNull(it.viewModelScope.coroutineContext[Job]) }
        jobs.forEach { it.cancel() }
        runBlocking { withTimeout(TIMEOUT) { jobs.joinAll() } }
        Dispatchers.resetMain()
    }

    private fun modelFor(
        engine: SyncEngine,
        settings: AppSettings,
        folderId: String,
        dir: String,
        isNetworkMetered: () -> Boolean? = { false },
        fromStorage: Boolean = false,
    ) = FilesViewModel(engine, settings, folderId, dir, isNetworkMetered, fromStorage).also(models::add)

    @Test
    fun theChosenSortOrderIsSavedAndAppliesInEveryFolder() {
        val settings = AppSettings()
        val root = modelFor(engine, settings, DemoData.FOLDER_ID, "")
        root.selectSort(SortOrder.SIZE)
        assertEquals(SortOrder.SIZE, settings.preferences.value.sortOrder)
        val series = modelFor(engine, settings, DemoData.FOLDER_ID, "Series")
        val rows = runBlocking { withTimeout(TIMEOUT) { series.uiState.first { !it.rows.isNullOrEmpty() } } }
        assertEquals(SortOrder.SIZE, rows.sort)
        assertEquals(sortRows(rows.rows!!, SortOrder.SIZE), rows.rows)
        // Storage shows sizes first without changing the saved order; a choice there is saved.
        settings.setSortOrder(SortOrder.DATE)
        val storage = modelFor(engine, settings, DemoData.FOLDER_ID, "", fromStorage = true)
        assertEquals(SortOrder.SIZE, storage.uiState.value.sort)
        assertEquals(SortOrder.DATE, settings.preferences.value.sortOrder)
        storage.selectSort(SortOrder.NAME)
        assertEquals(SortOrder.NAME, settings.preferences.value.sortOrder)
        assertEquals(SortOrder.NAME, runBlocking { withTimeout(TIMEOUT) { storage.uiState.first { it.sort == SortOrder.NAME } } }.sort)
    }

    @Test
    fun anOnDeviceGroupIsRemovedAfterOneConfirmation() {
        viewModel.selectTab(FilesTab.ON_DEVICE)
        val shown = runBlocking { withTimeout(TIMEOUT) { viewModel.uiState.first { (it.list as? FilesList.Rows)?.groups != null } } }
        val groups = (shown.list as FilesList.Rows).groups!!
        assertEquals(listOf("", "Series"), groups.map { it.path })
        assertEquals(groups.flatMap { it.rows }, shown.rows)
        assertEquals(DemoData.FOLDER_LABEL, shown.folderLabel)
        val series = groups[1]
        viewModel.requestRemoveGroup(series)
        // The state is combined on another dispatcher: wait for each change.
        runBlocking { withTimeout(TIMEOUT) { viewModel.uiState.first { it.confirmRemoveGroup == series } } }
        viewModel.confirmRemoveGroup(series)
        val after = runBlocking {
            withTimeout(TIMEOUT) {
                viewModel.uiState.first { s -> s.confirmRemoveGroup == null && (s.list as? FilesList.Rows)?.groups?.size == 1 }
            }
        }
        assertEquals(listOf(""), (after.list as FilesList.Rows).groups!!.map { it.path })
        // A confirmation without a request does nothing.
        viewModel.confirmRemoveGroup(groups[0])
        val onDevice = runBlocking { engine.fileList(DemoData.FOLDER_ID, "").first() }.onDevice.map { it.ref }
        assertEquals(groups[0].rows.map { it.entry.ref }, groups[0].rows.map { it.entry.ref }.filter { it in onDevice })
    }

    @Test
    fun aGroupConfirmationExpiresWhenItsFilesLeaveAndStaysClosedWhenTheyReturn() {
        fun groups(state: FilesUiState) = (state.list as? FilesList.Rows)?.groups
        fun await(condition: (FilesUiState) -> Boolean) =
            runBlocking { withTimeout(TIMEOUT) { viewModel.uiState.first(condition) } }
        viewModel.selectTab(FilesTab.ON_DEVICE)
        val series = groups(await { groups(it)?.size == 2 })!!.single { it.path == "Series" }
        viewModel.requestRemoveGroup(series)
        await { it.confirmRemoveGroup == series }

        // The copies leave the device some other way: the confirmation closes for good.
        assertTrue(engine.removeLocal(DemoData.FOLDER_ID, series.rows.map { it.entry.ref.path }))
        await { it.confirmRemoveGroup == null && groups(it)?.size == 1 }

        // The same files downloaded again do not reopen it.
        engine.setKeep(FileRef(DemoData.FOLDER_ID, "Series"), true)
        assertTrue(engine.startSync())
        // One file per step, the sync's other files included.
        repeat(20) { engine.advance(20_000 * MB) }
        val back = await { groups(it)?.any { g -> g.path == "Series" && g.rows.size == series.rows.size } == true }
        assertNull(back.confirmRemoveGroup)
        assertNull(viewModel.uiState.value.confirmRemoveGroup)
    }

    @Test
    fun theFolderOpensOnOnDeviceInOfflineModeOrWithoutANetwork() {
        assertEquals(FilesTab.ALL, modelFor(engine, AppSettings(), DemoData.FOLDER_ID, "").uiState.value.tab)
        assertEquals(FilesTab.ALL, modelFor(engine, AppSettings(), DemoData.FOLDER_ID, "", { true }).uiState.value.tab)
        val offline = AppSettings().apply { setOfflineMode(true) }
        assertEquals(FilesTab.ON_DEVICE, modelFor(engine, offline, DemoData.FOLDER_ID, "").uiState.value.tab)
        assertEquals(FilesTab.ON_DEVICE, modelFor(engine, AppSettings(), DemoData.FOLDER_ID, "", { null }).uiState.value.tab)
        // A subfolder is opened from All files, so it stays there.
        assertEquals(FilesTab.ALL, modelFor(engine, offline, DemoData.FOLDER_ID, "Series", { null }).uiState.value.tab)
    }

    private fun row(name: String) = runBlocking {
        withTimeout(TIMEOUT) { viewModel.uiState.first { s -> s.rows.orEmpty().any { it.entry.name == name } } }
            .rows!!.single { it.entry.name == name }
    }

    @Test
    fun withoutAComputerTheStoredListShowsItsAgeAndAPullRefreshesUntilOneConnects() {
        engine.status.value.devices.forEach { engine.setDeviceConnected(it.id, false) }
        engine.confirmList(DemoData.FOLDER_ID, 1_000)
        assertEquals(FolderAge.ListFrom(1_000), runBlocking { withTimeout(TIMEOUT) { viewModel.uiState.first { it.age is FolderAge.ListFrom } } }.age)
        viewModel.refresh()
        assertTrue(viewModel.refreshing.value)
        engine.setDeviceConnected(DemoData.LAPTOP_ID, true)
        runBlocking { withTimeout(TIMEOUT) { viewModel.refreshing.first { !it } } }
        // The state is built on another dispatcher: wait for it rather than read it.
        runBlocking { withTimeout(TIMEOUT) { viewModel.uiState.first { it.age is FolderAge.Synced } } }
    }

    @Test
    fun pullToRefreshSendsChangesOnceAndAsksOnlyWhileRoamingAndDownloadNowAsksForWaitingFiles() {
        val waits = mapOf(TransferClass.CHANGES to NetworkWait.WIFI, TransferClass.LARGE to NetworkWait.WIFI)
        val wrapped = object : SyncEngine by engine {
            override val status = MutableStateFlow(engine.status.value.copy(networkWaits = waits, network = NetworkLevel.WIFI_MOBILE))
            val once = mutableListOf<Set<TransferClass>>()
            override fun syncOnce(classes: Set<TransferClass>): Boolean = once.add(classes)
        }
        val model = modelFor(wrapped, AppSettings(), DemoData.FOLDER_ID, "")
        fun shows(once: OnceConfirm?) = runBlocking { withTimeout(TIMEOUT) { model.uiState.first { it.once == once } } }
        // On mobile data: no question, the changes go once.
        model.refresh()
        shows(null)
        assertEquals(listOf(setOf(TransferClass.CHANGES)), wrapped.once)
        // Roaming: asked first; Cancel does nothing.
        wrapped.status.value = wrapped.status.value.copy(network = NetworkLevel.EVERYWHERE)
        model.refresh()
        shows(OnceConfirm(OnceTarget.Refresh, setOf(TransferClass.CHANGES), 0, 0, NetworkLevel.EVERYWHERE))
        model.dismissOnce()
        assertEquals(1, wrapped.once.size)
        model.refresh()
        model.confirmOnce()
        assertEquals(2, wrapped.once.size)
        shows(null)

        // Download now of a file whose class waits asks first.
        val file = row("Drone footage raw.mov")
        model.onMenuAction(file, MenuAction.DOWNLOAD_NOW)
        shows(OnceConfirm(OnceTarget.Download(file.entry.ref), waits.keys, file.entry.sizeBytes, 0, NetworkLevel.EVERYWHERE))
    }

    /** Many rounds: the state is built on another thread, which can see the question between its opening and its answer. */
    @Test
    fun aQuestionAnsweredAtOnceNeverStaysOnTheScreen() = runBlocking {
        val waits = mapOf(TransferClass.CHANGES to NetworkWait.WIFI)
        val wrapped = object : SyncEngine by engine {
            override val status = MutableStateFlow(engine.status.value.copy(networkWaits = waits, network = NetworkLevel.EVERYWHERE))
        }
        val model = modelFor(wrapped, AppSettings(), DemoData.FOLDER_ID, "")
        repeat(3_000) {
            model.refresh()
            withTimeout(TIMEOUT) { model.uiState.first { it.once != null } }
            model.dismissOnce()
            model.refresh()
            model.dismissOnce()
            withTimeout(TIMEOUT) { model.uiState.first { it.once == null } }
        }
    }

    @Test
    fun disconnectedStatusListsTheComputersAndSuggestsConnectingThem() {
        val disconnected = engine.status.value.copy(
            connection = Connection.NoDevice,
            devices = engine.status.value.devices.map { it.copy(connected = false) },
        )
        val wrapped = object : SyncEngine by engine {
            override val status = MutableStateFlow(disconnected)
        }
        val model = modelFor(wrapped, AppSettings(), DemoData.FOLDER_ID, "")
        val details = model.uiState.value.connectionDetails
        assertEquals(disconnected.devices, details.devices)
        assertEquals(R.string.status_advice_connect, details.advice)
        assertFalse(details.canRetry)
        assertFalse(details.canOpenDiscovery)
    }

    /** A connected computer that does not have this folder cannot bring its files. */
    @Test
    fun filesLooksAtTheComputersOfItsOwnFolder() {
        val status = engine.status.value.let { s ->
            s.copy(
                devices = s.devices.map { it.copy(connected = it.id == DemoData.HOME_PC_ID) },
                folders = s.folders.map { if (it.id == DemoData.FOLDER_ID) it.copy(deviceIds = listOf(DemoData.LAPTOP_ID, DemoData.NAS_ID)) else it },
                connection = Connection.Online(1, 3),
            )
        }
        val wrapped = object : SyncEngine by engine {
            override val status = MutableStateFlow(status)
        }
        val details = modelFor(wrapped, AppSettings(), DemoData.FOLDER_ID, "").uiState.value.connectionDetails
        assertEquals(listOf(DemoData.LAPTOP_ID, DemoData.NAS_ID), details.devices.map { it.id })
        assertEquals(Connection.NoDevice, details.connection)
    }

    @Test
    fun startupFailureCanRetryAndOffersDiscoveryForAnUnreadableChoice() {
        val wrapped = object : SyncEngine by engine {
            override val status = MutableStateFlow(engine.status.value.copy(connection = Connection.Failed("test")))
            var retries = 0
            override fun retryEngineStart() { retries++ }
        }
        val settingsFile = File.createTempFile("status", ".properties")
        try {
            settingsFile.writeText("networkServers=INVALID")
            val model = modelFor(wrapped, AppSettings(settingsFile), DemoData.FOLDER_ID, "")
            val failed = model.uiState.value.connectionDetails
            assertTrue(failed.canRetry)
            assertTrue(failed.canOpenDiscovery)
            assertEquals(R.string.network_servers_unreadable, failed.advice)
            model.retryEngineStart()
            assertEquals(1, wrapped.retries)

            val readable = modelFor(wrapped, AppSettings(), DemoData.FOLDER_ID, "").uiState.value.connectionDetails
            assertTrue(readable.canRetry)
            assertFalse(readable.canOpenDiscovery)
            assertEquals(R.string.status_advice_retry, readable.advice)
        } finally {
            settingsFile.delete()
        }
    }

    @Test
    fun firstTrustedPairedComputerIsOfferedAndSaveFailureCanBeRetried() = runBlocking {
        val peer = DemoData.HOME_PC_ID
        val initial = DemoData.initialState()
        val demo = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), initial.copy(
            devices = initial.devices.filter { it.id == peer },
        ), autoAdvance = false).apply { connectPendingDevices() }
        val wrapped = object : SyncEngine by demo {
            var saves = false
            var writes = 0
            override suspend fun setIntroducer(deviceId: String, enabled: Boolean): Boolean {
                assertEquals(peer, deviceId)
                assertTrue(enabled)
                writes++
                return saves && demo.setIntroducer(deviceId, enabled)
            }
        }
        val settings = AppSettings()
        val model = modelFor(wrapped, settings, DemoData.FOLDER_ID, "")
        assertEquals(peer, model.uiState.value.introducerOffer?.deviceId)
        model.answerIntroducerOffer(peer, accept = true)
        val failed = withTimeout(TIMEOUT) { model.uiState.first { it.introducerOffer?.failed == true } }
        assertEquals(peer, failed.introducerOffer?.deviceId)
        assertFalse(settings.preferences.value.introducerOfferAnswered)

        wrapped.saves = true
        model.answerIntroducerOffer(peer, accept = true)
        withTimeout(TIMEOUT) { model.uiState.first { it.introducerOffer == null } }
        assertEquals(2, wrapped.writes)
        assertTrue(demo.status.value.devices.single().introducer)
        assertTrue(settings.preferences.value.introducerOfferAnswered)
        assertNull(modelFor(wrapped, settings, DemoData.FOLDER_ID, "").uiState.value.introducerOffer)
    }

    @Test
    fun failedIntroducerOfferCanBeRetriedOnlyWhileThePeerStillSharesThisFolder() = runBlocking {
        val peer = DemoData.HOME_PC_ID
        val initial = DemoData.initialState()
        val demo = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), initial.copy(
            devices = initial.devices.filter { it.id == peer },
        ), autoAdvance = false).apply { connectPendingDevices() }
        val wrapped = object : SyncEngine by demo {
            override val status = MutableStateFlow(demo.status.value)
            var writes = 0

            override suspend fun setIntroducer(deviceId: String, enabled: Boolean): Boolean {
                writes++
                // Syncthing can apply a write in memory before reporting a save failure.
                assertTrue(demo.setIntroducer(deviceId, enabled))
                status.value = demo.status.value
                return false
            }
        }
        val model = modelFor(wrapped, AppSettings(), DemoData.FOLDER_ID, "")
        model.answerIntroducerOffer(peer, accept = true)
        withTimeout(TIMEOUT) { model.uiState.first { it.introducerOffer?.failed == true } }
        assertTrue(demo.status.value.devices.single().introducer)
        model.answerIntroducerOffer(peer, accept = true)
        assertEquals(2, wrapped.writes)

        wrapped.status.value = demo.status.value.copy(folders = demo.status.value.folders.map {
            if (it.id == DemoData.FOLDER_ID) it.copy(deviceIds = emptyList()) else it
        })
        withTimeout(TIMEOUT) { model.uiState.first { it.introducerOffer == null } }
        model.answerIntroducerOffer(peer, accept = true)
        assertEquals(2, wrapped.writes)

        wrapped.status.value = demo.status.value
        withTimeout(TIMEOUT) { model.uiState.first { it.introducerOffer?.failed == true } }
        assertTrue(demo.removeDevice(peer))
        assertTrue(demo.status.value.folders.any { it.id == DemoData.FOLDER_ID })
        wrapped.status.value = demo.status.value
        withTimeout(TIMEOUT) { model.uiState.first { it.introducerOffer == null } }
        model.answerIntroducerOffer(peer, accept = true)
        assertEquals(2, wrapped.writes)
    }

    @Test
    fun untrustedPeerGetsNoIntroducerOfferAndDismissalIsRemembered() {
        val peer = DemoData.HOME_PC_ID
        val initial = DemoData.initialState()
        val onlyPeer = initial.devices.single { it.id == peer }
        val settings = AppSettings()
        fun model(untrusted: Boolean): FilesViewModel {
            val demo = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), initial.copy(
                devices = listOf(onlyPeer.copy(untrusted = untrusted)),
            ), autoAdvance = false).apply { connectPendingDevices() }
            return modelFor(demo, settings, DemoData.FOLDER_ID, "")
        }
        assertNull(model(untrusted = true).uiState.value.introducerOffer)
        val trusted = model(untrusted = false)
        assertEquals(peer, trusted.uiState.value.introducerOffer?.deviceId)
        trusted.answerIntroducerOffer(peer, accept = false)
        assertTrue(settings.preferences.value.introducerOfferAnswered)
        assertNull(model(untrusted = false).uiState.value.introducerOffer)
    }

    @Test
    fun aSetupHidesTheOffersItAcceptsAndCountsTheComputersNotReady() {
        runBlocking { engine.addDevice(DemoData.SCANNED_DEVICE_ID) }
        engine.connectPendingDevices()
        val settings = AppSettings()
        val accepts = MutableStateFlow(AcceptMemory())
        val viewModel = FilesViewModel(engine, settings, DemoData.FOLDER_ID, "", setupAccepts = accepts).also(models::add)
        assertEquals(1, viewModel.uiState.value.offers.size)
        assertEquals(0, viewModel.uiState.value.notReady)
        settings.updateSetup { Setup.adding(it, DemoData.SCANNED_DEVICE_ID, hasFolders = true) }
        val state = runBlocking { withTimeout(TIMEOUT) { viewModel.uiState.first { it.notReady == 1 } } }
        assertEquals(emptyList<OfferItem>(), state.offers)
        // The engine refused it too often: here it is asked as on Your computers.
        val offer = engine.status.value.pendingOffers.single()
        accepts.value = AcceptMemory(refused = mapOf(offer to AcceptMemory.Refusal(REFUSALS_BEFORE_ASKING, 0)))
        runBlocking { withTimeout(TIMEOUT) { viewModel.uiState.first { state -> state.offers.map { it.offer } == listOf(offer) } } }
    }

    @Test
    fun acceptingABannerPublishesOneNavigationResult() = runBlocking {
        engine.addDevice(DemoData.SCANNED_DEVICE_ID)
        engine.connectPendingDevices()
        val offer = engine.status.value.pendingOffers.single()
        viewModel.acceptOffer(offer)
        assertEquals(offer, withTimeout(TIMEOUT) { viewModel.uiState.first { it.accepted != null } }.accepted)
        assertEquals(offer, viewModel.consumeAccepted())
        assertNull(viewModel.consumeAccepted())
    }

    @Test
    fun tappingAFileNotOnTheDeviceOpensItWhenTheDownloadEnds() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        viewModel.openFile(row("Drone footage raw.mov"))
        viewModel.awaitSelectionWrites()
        assertNull(viewModel.uiState.value.message)
        engine.advance(12_800 * MB)
        assertEquals(drone, withTimeout(TIMEOUT) { viewModel.uiState.first { it.open != null } }.open?.ref)
        viewModel.openConsumed()
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.open == null } }
        collector.cancel()
    }

    @Test
    fun cancellingTapDownloadStopsItAndClearsSelection() = runBlocking {
        viewModel.openFile(row("Drone footage raw.mov"))
        val download = withTimeout(TIMEOUT) { viewModel.uiState.first { it.tapDownload != null } }.tapDownload!!
        assertEquals(drone, download.ref)
        assertTrue(engine.status.value.sync != null)
        viewModel.cancelTapDownload(download)
        val state = withTimeout(TIMEOUT) {
            viewModel.uiState.first { it.tapDownload == null && it.rows.orEmpty().any { row ->
                row.entry.ref == drone && !row.entry.keep
            } }
        }
        assertNull(state.open)
        viewModel.awaitSelectionWrites()
        assertNull(engine.status.value.sync)
    }

    @Test
    fun meteredTapWaitsForConfirmationAndMenuDownloadStartsDirectly() = runBlocking {
        val file = row("Drone footage raw.mov")
        viewModel.openFile(file, metered = true)
        val confirmation = withTimeout(TIMEOUT) {
            viewModel.uiState.first { it.confirmDownload != null }
        }.confirmDownload
        assertEquals(file.entry.sizeBytes, confirmation?.sizeBytes)
        assertNull(engine.status.value.sync)
        viewModel.dismissDownload()
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.confirmDownload == null } }
        assertNull(engine.status.value.sync)

        viewModel.openFile(file, metered = true)
        viewModel.confirmDownload(file.entry)
        val download = withTimeout(TIMEOUT) { viewModel.uiState.first { it.tapDownload != null } }.tapDownload!!
        viewModel.cancelTapDownload(download)
        viewModel.onMenuAction(file, MenuAction.DOWNLOAD_NOW)
        viewModel.awaitSelectionWrites()
        assertTrue(engine.status.value.sync != null)
    }

    @Test
    fun unknownDefaultNetworkRequiresConfirmationBeforeScheduling() = runBlocking {
        val model = FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, "", isNetworkMetered = { null })
            .also(models::add)
        model.openFile(row(drone.name))
        assertEquals(drone, withTimeout(TIMEOUT) {
            model.uiState.first { it.confirmDownload != null }
        }.confirmDownload?.ref)
        assertNull(engine.status.value.sync)
        assertFalse(engine.fileList(drone.folderId, drone.parent).first().entries.single { it.ref == drone }.keep)
    }

    @Test
    fun meteredConfirmationUsesTheCurrentSizeAndAsksAgainWhenItChanges() = runBlocking {
        val file = row(drone.name)
        val listing = MutableStateFlow(listOf(file.entry))
        val model = modelWithListing(listing)
        model.openFile(file, metered = true)
        val updatedSize = file.entry.sizeBytes + 1_000 * MB
        listing.value = listOf(file.entry.copy(sizeBytes = updatedSize))
        model.confirmDownload(file.entry)

        val updated = withTimeout(TIMEOUT) { model.uiState.first { it.confirmDownload?.sizeBytes == updatedSize } }
            .confirmDownload!!
        model.confirmDownload(file.entry)
        assertNull(engine.status.value.sync)
        model.confirmDownload(updated)
        withTimeout(TIMEOUT) { model.uiState.first { it.tapDownload != null } }
        assertEquals(SyncKind.SINGLE_DOWNLOAD, engine.status.value.sync?.kind)
    }

    @Test
    fun meteredConfirmationClosesWhenTheFileDisappearsOrBecomesAFolder() = runBlocking {
        val file = row(drone.name)
        val listing = MutableStateFlow(listOf(file.entry))
        val model = modelWithListing(listing)
        for (replacement in listOf(emptyList(), listOf(file.entry.copy(kind = FileKind.FOLDER)))) {
            listing.value = listOf(file.entry)
            model.openFile(file, metered = true)
            withTimeout(TIMEOUT) { model.uiState.first { it.confirmDownload != null } }
            listing.value = replacement
            model.confirmDownload(file.entry)
            withTimeout(TIMEOUT) { model.uiState.first { it.confirmDownload == null } }
            assertNull(engine.status.value.sync)
        }
    }

    @Test
    fun meteredTapOpensAnOutdatedEmptyLocalCopy() = runBlocking {
        val original = row("Conference talk.mp4")
        val file = original.copy(entry = original.entry.copy(localBytes = 0))
        assertEquals(EntryState.Outdated, file.entry.state)
        val target = OpenTarget(java.io.File("/library/empty.mp4"), file.entry.name)
        val model = modelFor(object : SyncEngine by engine {
            override fun openTarget(ref: FileRef): OpenTarget? = target.takeIf { ref == file.entry.ref }
        }, AppSettings(), DemoData.FOLDER_ID, "")
        model.openFile(file, metered = true)
        val state = withTimeout(TIMEOUT) { model.uiState.first { it.open != null } }
        assertEquals(OpenRequest(file.entry.ref, target), state.open)
        assertNull(state.confirmDownload)
        assertNull(engine.status.value.sync)
    }

    @Test
    fun meteredTapOpensAnEmptyCopyDuringAnUpdateAndDeselectAsksBeforeRemoval() = runBlocking {
        val original = row("Conference talk.mp4")
        val updating = original.entry.copy(localBytes = 0, state = EntryState.Downloading(10, original.entry.sizeBytes))
        val target = OpenTarget(java.io.File("/library/empty.mp4"), updating.name)
        val deselected = CompletableDeferred<Unit>()
        val model = modelFor(object : SyncEngine by engine {
            override fun fileList(folderId: String, dir: String): Flow<FileList> =
                MutableStateFlow(FileList(Listing.INDEXED, listOf(updating), listOf(updating)))

            override fun openTarget(ref: FileRef): OpenTarget? = target.takeIf { ref == updating.ref }

            override fun setKeep(ref: FileRef, keep: Boolean): Boolean {
                if (ref == updating.ref && !keep) deselected.complete(Unit)
                return true
            }
        }, AppSettings(), DemoData.FOLDER_ID, "")
        val row = withTimeout(TIMEOUT) { model.uiState.first { !it.rows.isNullOrEmpty() } }.rows!!.single()

        model.openFile(row, metered = true)
        val opened = withTimeout(TIMEOUT) { model.uiState.first { it.open != null } }
        assertEquals(OpenRequest(updating.ref, target), opened.open)
        assertNull(opened.confirmDownload)
        model.toggleKeep(row, false)
        val removal = withTimeout(TIMEOUT) { model.uiState.first { it.confirmRemove != null } }
        assertEquals(row, removal.confirmRemove)
        assertFalse(deselected.isCompleted)
        model.confirmRemove()
        withTimeout(TIMEOUT) { deselected.await() }
    }

    private fun modelWithListing(entries: MutableStateFlow<List<Entry>>): FilesViewModel = modelFor(
        object : SyncEngine by engine {
            override fun fileList(folderId: String, dir: String): Flow<FileList> =
                entries.map { FileList(Listing.INDEXED, it, emptyList()) }
        },
        AppSettings(), DemoData.FOLDER_ID, "",
    )

    @Test
    fun leavingTheScreenCancelsTheOpen() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        viewModel.openFile(row("Drone footage raw.mov"))
        viewModel.awaitSelectionWrites()
        viewModel.cancelPendingOpen()
        engine.advance(12_800 * MB)
        withTimeout(TIMEOUT) {
            viewModel.uiState.first { s -> s.rows.orEmpty().any { it.entry.name == "Drone footage raw.mov" && it.entry.localBytes > 0 } }
        }
        assertNull(viewModel.uiState.value.message)
        assertNull(viewModel.uiState.value.open)
        collector.cancel()
    }

    @Test
    fun stoppingTheTapDownloadEndsThePendingOpenEvenWithASetAsideSync() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        engine.startSync()
        engine.pauseSync()
        viewModel.openFile(row("Drone footage raw.mov"))
        viewModel.awaitSelectionWrites()
        engine.stopSync() // stops the tap-download; the paused sync is still there
        // The view model sees the stop on another thread. Without this wait the later download
        // could reach it first, and the file would open.
        withTimeout(TIMEOUT) { viewModel.openJob?.join() }
        assertFalse(viewModel.isOpenPending)
        assertTrue(engine.status.value.sync!!.paused)
        engine.resumeSync()
        engine.advance(6_800 * MB) // the sync finishes; the drone file was not part of it
        engine.downloadNow(drone)
        engine.advance(12_800 * MB) // downloaded later by another action: must not open now
        withTimeout(TIMEOUT) {
            viewModel.uiState.first { s -> s.rows.orEmpty().any { it.entry.name == "Drone footage raw.mov" && it.entry.localBytes > 0 } }
        }
        assertNull(viewModel.uiState.value.message)
        assertNull(viewModel.uiState.value.open)
        collector.cancel()
    }

    @Test
    fun stoppingTheTapDownloadEndsThePendingOpenWhateverTheViewModelSawOfIt() = runBlocking {
        // The file list reaches the view model only after the stop, so it never sees the tap's
        // download fetch the file: the losing order of the race on a busy machine.
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var gated = false
        val model = modelFor(
            object : SyncEngine by engine {
                override fun fileList(folderId: String, dir: String): Flow<FileList> =
                    if (!gated) {
                        gated = true
                        engine.fileList(folderId, dir)
                    } else {
                        flow {
                            gate.await()
                            emitAll(engine.fileList(folderId, dir))
                        }
                    }
            },
            AppSettings(),
            DemoData.FOLDER_ID,
            dir = "",
        )
        val collector = launch(Dispatchers.Default) { model.uiState.collect {} }
        val row = withTimeout(TIMEOUT) { model.uiState.first { s -> s.rows.orEmpty().any { it.entry.ref == drone } } }
            .rows!!.single { it.entry.ref == drone }
        engine.startSync()
        engine.pauseSync()
        model.openFile(row)
        model.awaitSelectionWrites()
        engine.stopSync() // stops the tap-download; the paused sync is still there
        gate.complete(Unit)
        withTimeout(TIMEOUT) { model.openJob?.join() }
        assertFalse(model.isOpenPending)
        assertNull(model.uiState.value.open)
        collector.cancel()
    }

    @Test
    fun deselectingTheTappedFileEndsItsOpenAtOnceEvenWhenItWasSelectedAgain() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        engine.startSync()
        val row = row("Drone footage raw.mov")
        viewModel.openFile(row) // joins the running sync
        assertTrue(viewModel.isOpenPending)
        viewModel.toggleKeep(row, false)
        assertFalse("ends with the deselect, without waiting for any state", viewModel.isOpenPending)
        viewModel.awaitSelectionWrites()
        // Selected again and fetched by the same sync: not opened without a new tap.
        engine.setKeep(drone, true)
        assertEquals(engine.status.value.sync!!.id, engine.downloadNow(drone))
        engine.advance(12_800 * MB)
        withTimeout(TIMEOUT) {
            viewModel.uiState.first { s -> s.rows.orEmpty().any { it.entry.ref == drone && it.entry.localBytes > 0 } }
        }
        assertNull(viewModel.uiState.value.open)
        collector.cancel()
    }

    @Test
    fun removingTheTappedFileEndsItsOpenAtOnce() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        val row = row("Drone footage raw.mov")
        viewModel.openFile(row)
        viewModel.awaitSelectionWrites()
        engine.advance(1_000 * MB)
        viewModel.requestRemove(drone)
        viewModel.confirmRemove()
        assertFalse(viewModel.isOpenPending)
        collector.cancel()
    }

    @Test
    fun deselectingAnotherFileKeepsTheOpen() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        viewModel.openFile(row("Drone footage raw.mov"))
        viewModel.awaitSelectionWrites()
        viewModel.toggleKeep(row("Conference talk.mp4").let { it.copy(entry = it.entry.copy(localBytes = 0)) }, false)
        assertTrue(viewModel.isOpenPending)
        engine.advance(12_800 * MB)
        assertEquals(drone, withTimeout(TIMEOUT) { viewModel.uiState.first { it.open != null } }.open?.ref)
        collector.cancel()
    }

    @Test
    fun anOutdatedCopyOpensAsItIsWithoutADownload() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        val talk = row("Conference talk.mp4")
        viewModel.openFile(talk)
        assertEquals(talk.entry.ref, withTimeout(TIMEOUT) { viewModel.uiState.first { it.open != null } }.open?.ref)
        assertEquals(null, engine.status.value.sync)
        collector.cancel()
    }

    @Test
    fun openOutcomes() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        val video = FileRef(DemoData.FOLDER_ID, "Altai trip 2024.mp4")
        val pdf = FileRef(DemoData.FOLDER_ID, "Notes.pdf")
        viewModel.opened(OpenRequest(video, null), OpenResult.MISSING)
        // The state is combined on another thread: wait for this message, not the previous one.
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.message == FilesMessage.FileMissing } }
        viewModel.messageShown()
        viewModel.opened(OpenRequest(pdf, null), OpenResult.NO_APP)
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.message == FilesMessage.NoApp } }
        viewModel.messageShown()

        viewModel.opened(OpenRequest(video, null), OpenResult.NO_APP)
        assertEquals(NoPlayer(video), withTimeout(TIMEOUT) { viewModel.uiState.first { it.noPlayer != null } }.noPlayer)
        assertNull(viewModel.uiState.value.message)
        viewModel.vlcPageOpened(false)
        assertEquals(NoPlayer(video, showAddress = true), withTimeout(TIMEOUT) { viewModel.uiState.first { it.noPlayer?.showAddress == true } }.noPlayer)
        viewModel.vlcPageOpened(true)
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.noPlayer == null } }
        viewModel.opened(OpenRequest(video, null), OpenResult.OPENED)
        assertNull(viewModel.uiState.value.noPlayer)
        assertNull(viewModel.uiState.value.message)

        // A share that found no app is not about playing the video.
        viewModel.opened(OpenRequest(video, null, share = true), OpenResult.NO_APP)
        assertEquals(FilesMessage.NoApp, withTimeout(TIMEOUT) { viewModel.uiState.first { it.message != null || it.noPlayer != null } }.message)
        viewModel.messageShown()

        // An app package opens again once the user allowed installs in the system screen.
        val apk = OpenRequest(FileRef(DemoData.FOLDER_ID, "App.apk"), null, chooseApp = true)
        viewModel.opened(apk, OpenResult.INSTALL_NOT_ALLOWED)
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.allowInstalls == AllowInstalls(apk) } }
        viewModel.allowInstallsInSettings()
        viewModel.allowInstallsReturned(allowed = false)
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.allowInstalls == null } }
        assertNull(viewModel.uiState.value.open)
        viewModel.opened(apk, OpenResult.INSTALL_NOT_ALLOWED)
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.allowInstalls != null } }
        viewModel.allowInstallsInSettings()
        viewModel.allowInstallsReturned(allowed = true)
        assertEquals(apk, withTimeout(TIMEOUT) { viewModel.uiState.first { it.open != null } }.open)
        assertNull(viewModel.uiState.value.allowInstalls)
        collector.cancel()
    }

    @Test
    fun deselectAsksOnlyWhenSomethingIsOnTheDevice() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        val onDevice = withTimeout(TIMEOUT) {
            viewModel.uiState.first { s -> s.rows.orEmpty().any { it.entry.localBytes > 0 && !it.entry.isFolder } }
        }.rows!!.first { it.entry.localBytes > 0 && !it.entry.isFolder }
        viewModel.toggleKeep(onDevice, false)
        assertEquals(onDevice.entry.ref, withTimeout(TIMEOUT) { viewModel.uiState.first { it.confirmRemove != null } }.confirmRemove?.entry?.ref)
        assertTrue(engine.status.value.onDeviceBytes > 0)
        viewModel.confirmRemove()
        withTimeout(TIMEOUT) {
            viewModel.uiState.first { s -> s.confirmRemove == null && s.rows.orEmpty().any { it.entry.ref == onDevice.entry.ref && it.entry.localBytes == 0L } }
        }

        engine.setKeep(drone, true)
        val selected = withTimeout(TIMEOUT) { viewModel.uiState.first { s -> s.rows.orEmpty().any { it.entry.ref == drone && it.entry.keep } } }
            .rows!!.single { it.entry.ref == drone }
        viewModel.toggleKeep(selected, false)
        assertNull(viewModel.uiState.value.confirmRemove)
        withTimeout(TIMEOUT) { viewModel.uiState.first { s -> s.rows.orEmpty().any { it.entry.ref == drone && !it.entry.keep } } }
        assertNull(viewModel.uiState.value.message)
        collector.cancel()
    }

    @Test
    fun choicesShowAtOnceAndReachTheEngineInTheOrderOfTheTaps() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val model = modelFor(object : SyncEngine by engine {
            override fun setKeep(ref: FileRef, keep: Boolean): Boolean {
                // A select that waits for Syncthing's index.
                if (keep) runBlocking { gate.await() }
                calls += if (keep) "select" else "deselect"
                return engine.setKeep(ref, keep)
            }

            override fun downloadNow(ref: FileRef): Long? {
                calls += "download"
                return engine.downloadNow(ref)
            }
        }, AppSettings(), DemoData.FOLDER_ID, dir = "")
        val collector = launch(Dispatchers.Default) { model.uiState.collect {} }
        suspend fun shown(keep: Boolean) = withTimeout(TIMEOUT) {
            model.uiState.first { s -> s.rows.orEmpty().any { it.entry.ref == drone && it.entry.keep == keep } }
        }.rows!!.single { it.entry.ref == drone }
        try {
            val row = shown(keep = false)
            model.toggleKeep(row, true)
            shown(keep = true)
            model.toggleKeep(row, false)
            shown(keep = false)
            model.onMenuAction(row, MenuAction.DOWNLOAD_NOW)
            assertTrue(calls.isEmpty())
        } finally {
            // The writes of every files screen share one queue.
            gate.complete(Unit)
        }
        model.awaitSelectionWrites()
        assertEquals(listOf("select", "deselect", "download"), calls)
        assertTrue(shown(keep = true).entry.keep)
        collector.cancel()
    }

    @Test
    fun aDeselectQueuedBehindDownloadNowStaysShown() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val deselecting = CompletableDeferred<Unit>()
        val model = modelFor(object : SyncEngine by engine {
            override fun setKeep(ref: FileRef, keep: Boolean): Boolean {
                deselecting.complete(Unit)
                runBlocking { gate.await() }
                return engine.setKeep(ref, keep)
            }
        }, AppSettings(), DemoData.FOLDER_ID, dir = "")
        val collector = launch(Dispatchers.Default) { model.uiState.collect {} }
        try {
            val row = withTimeout(TIMEOUT) { model.uiState.first { s -> s.rows.orEmpty().any { it.entry.ref == drone } } }
                .rows!!.single { it.entry.ref == drone }
            model.onMenuAction(row, MenuAction.DOWNLOAD_NOW)
            model.toggleKeep(row, false)
            withTimeout(TIMEOUT) { deselecting.await() }
            // The listing already has the download's select; the deselect is still being saved and
            // shows. A state combined before the deselect was made can still show the select first.
            withTimeout(TIMEOUT) {
                model.uiState.first { s -> s.rows.orEmpty().any { it.entry.ref == drone && it.entry.state != EntryState.NotSelected && !it.entry.keep } }
            }
        } finally {
            gate.complete(Unit)
        }
        model.awaitSelectionWrites()
        collector.cancel()
    }

    @Test
    fun aChoiceQueuedBehindASlowWriteIsSavedAfterTheScreenCloses() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val slow = object : SyncEngine by engine {
            override fun setKeep(ref: FileRef, keep: Boolean): Boolean {
                if (keep) runBlocking { gate.await() }
                calls += if (keep) "select" else "deselect"
                return engine.setKeep(ref, keep)
            }
        }
        val store = androidx.lifecycle.ViewModelStore()
        val model = androidx.lifecycle.ViewModelProvider(store, object : androidx.lifecycle.ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                FilesViewModel(slow, AppSettings(), DemoData.FOLDER_ID, "") as T
        })[FilesViewModel::class.java]
        try {
            val row = withTimeout(TIMEOUT) { model.uiState.first { s -> s.rows.orEmpty().any { it.entry.ref == drone } } }
                .rows!!.single { it.entry.ref == drone }
            model.toggleKeep(row, true)
            model.toggleKeep(row, false)
            store.clear() // Back
        } finally {
            gate.complete(Unit)
        }
        model.awaitSelectionWrites()
        assertEquals(listOf("select", "deselect"), calls)
        assertFalse(engine.fileList(DemoData.FOLDER_ID, "").first().entries.single { it.ref == drone }.keep)
    }

    @Test
    fun aChoiceThatCouldNotBeSavedSaysSo() = runBlocking {
        val failing = object : SyncEngine by engine {
            override fun setKeep(ref: FileRef, keep: Boolean): Boolean {
                engine.setKeep(ref, keep)
                return false
            }
        }
        val model = modelFor(failing, AppSettings(), DemoData.FOLDER_ID, dir = "")
        val collector = launch(Dispatchers.Default) { model.uiState.collect {} }
        val row = withTimeout(TIMEOUT) { model.uiState.first { s -> s.rows.orEmpty().any { it.entry.ref == drone } } }
            .rows!!.single { it.entry.ref == drone }
        model.toggleKeep(row, true)
        assertEquals(FilesMessage.SelectionNotSaved, withTimeout(TIMEOUT) { model.uiState.first { it.message != null } }.message)
        collector.cancel()
    }

    @Test
    fun changedRowsStayWithTheirCancelAndAddedFilesShowInTheirDirectory() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        engine.deleteEverywhere(DemoData.FOLDER_ID, "Notes.pdf")
        engine.renameFile(DemoData.FOLDER_ID, "Altai trip 2024.mp4", "Courses/Altai trip 2024.mp4")
        engine.deleteEverywhere(DemoData.FOLDER_ID, "Series")
        val added = engine.addFiles(
            DemoData.FOLDER_ID,
            listOf(NewFile("Boarding pass.pdf", 2 * MB) { "".byteInputStream() }, NewFile("Series/Extra.mkv", MB) { "".byteInputStream() }),
        ) as AddFilesResult.Queued
        engine.failCopy(added.ids[1])
        fun rows() = runBlocking { withTimeout(TIMEOUT) { viewModel.uiState.first { s -> s.rows?.any { it.added } == true } } }.rows!!
            .associateBy { it.entry.name }

        val root = rows()
        val notes = root.getValue("Notes.pdf")
        assertEquals(ChangeKind.DELETE, notes.change?.kind)
        assertTrue(MenuAction.CANCEL_CHANGE in notes.menuActions && MenuAction.DELETE !in notes.menuActions)
        assertEquals(ChangeKind.MOVE, root.getValue("Altai trip 2024.mp4").change?.kind)
        // Added on the phone and in no index yet: a row of its own directory, with only its cancel.
        val pass = root.getValue("Boarding pass.pdf")
        assertTrue(pass.entry.keep)
        assertEquals(listOf(MenuAction.CANCEL_CHANGE), pass.menuActions)
        assertFalse("Extra.mkv" in root)

        // Inside a deleted folder every file carries the folder's change; a failed copy offers Dismiss.
        val series = modelFor(engine, AppSettings(), DemoData.FOLDER_ID, dir = "Series")
        val inside = withTimeout(TIMEOUT) { series.uiState.first { s -> s.rows?.any { it.added } == true } }.rows!!
        assertTrue(inside.filterNot { it.added }.all { it.change?.inside == true && it.change?.kind == ChangeKind.DELETE })
        assertTrue(inside.single { it.added }.change!!.pending.failed)

        viewModel.onMenuAction(notes, MenuAction.CANCEL_CHANGE)
        viewModel.onMenuAction(pass, MenuAction.CANCEL_CHANGE)
        withTimeout(TIMEOUT) {
            viewModel.uiState.first { s -> s.rows?.none { it.added } == true && s.rows?.single { it.entry.name == "Notes.pdf" }?.change == null }
        }
        assertTrue(engine.phoneChanges.value.none { it.from == "Notes.pdf" || it.to == "Boarding pass.pdf" })
        collector.cancel()
    }

    @Test
    fun anAddedFileTheListAlreadyHasStaysOneRowWithItsChange() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        // A computer has the file, or one of a name that differs only in case, before the phone recorded it.
        engine.addFiles(
            DemoData.FOLDER_ID,
            listOf(NewFile("Drone footage raw.mov", MB) { "".byteInputStream() }, NewFile("notes.PDF", MB) { "".byteInputStream() }),
        )
        // The engine queues the files one by one: the first state that shows both changes.
        val rows = withTimeout(TIMEOUT) {
            viewModel.uiState.first { s -> s.rows.orEmpty().count { it.change?.kind == ChangeKind.ADD } >= 2 }
        }.rows!!
        assertEquals(rows.map { it.entry.ref }.distinct(), rows.map { it.entry.ref })
        assertEquals(listOf("Drone footage raw.mov", "Notes.pdf"), rows.filter { it.change?.kind == ChangeKind.ADD }.map { it.entry.name }.sorted())
        assertTrue(rows.none { it.added || it.entry.name == "notes.PDF" })
        collector.cancel()
    }

    @Test
    fun rowsAreNullUntilLoaded() {
        // The model starts reading at once, so the listing here never answers.
        val unanswered = object : SyncEngine by engine {
            override fun fileList(folderId: String, dir: String): Flow<FileList> = flow { awaitCancellation() }
        }
        val fresh = modelFor(unanswered, AppSettings(), DemoData.FOLDER_ID, dir = "")
        assertNull(fresh.uiState.value.rows)
        assertNull(fresh.uiState.value.onDeviceBytes)
        assertEquals("Movies", fresh.uiState.value.title)
    }

    /** The engine with a lookup that waits for [gate], as on a large catalogue. */
    private fun slowLookup(gate: kotlinx.coroutines.CompletableDeferred<Unit>) = modelFor(
        object : SyncEngine by engine {
            override fun openTarget(ref: FileRef): OpenTarget? {
                runBlocking { gate.await() }
                return OpenTarget(java.io.File("/library/${ref.path}"), ref.name)
            }
        },
        AppSettings(),
        DemoData.FOLDER_ID,
        dir = "",
    )

    @Test
    fun theViewModelLooksUpTheFileBeforeTheScreenOpensIt() = runBlocking {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val model = slowLookup(gate)
        val collector = launch(Dispatchers.Default) { model.uiState.collect {} }
        val talk = withTimeout(TIMEOUT) { model.uiState.first { s -> s.rows.orEmpty().any { it.entry.name == "Conference talk.mp4" } } }
            .rows!!.single { it.entry.name == "Conference talk.mp4" }
        model.openFile(talk)
        assertTrue(model.isOpenPending)
        assertNull("nothing to open before the lookup ends", model.uiState.value.open)
        gate.complete(Unit)
        val request = withTimeout(TIMEOUT) { model.uiState.first { it.open != null } }.open!!
        assertEquals(talk.entry.ref, request.ref)
        assertEquals(OpenTarget(java.io.File("/library/Conference talk.mp4"), "Conference talk.mp4"), request.target)
        collector.cancel()
    }

    @Test
    fun shareHandsTheCopyOverAsItIsWithoutADownload() = runBlocking {
        // An outdated copy: Share must not fetch the new version first.
        val talk = row("Conference talk.mp4")
        assertEquals(EntryState.Outdated, talk.entry.state)
        val model = slowLookup(CompletableDeferred(Unit))
        model.onMenuAction(talk, MenuAction.SHARE)
        val request = withTimeout(TIMEOUT) { model.uiState.first { it.open != null } }.open
        val target = OpenTarget(java.io.File("/library/Conference talk.mp4"), "Conference talk.mp4")
        assertEquals(OpenRequest(talk.entry.ref, target, share = true), request)
        assertNull(engine.status.value.sync)
    }

    @Test
    fun leavingTheScreenDuringTheLookupCancelsTheOpen() = runBlocking {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val model = slowLookup(gate)
        val collector = launch(Dispatchers.Default) { model.uiState.collect {} }
        val talk = withTimeout(TIMEOUT) { model.uiState.first { s -> s.rows.orEmpty().any { it.entry.name == "Conference talk.mp4" } } }
            .rows!!.single { it.entry.name == "Conference talk.mp4" }
        model.openFile(talk)
        model.cancelPendingOpen()
        gate.complete(Unit)
        withTimeout(TIMEOUT) { model.openJob?.join() }
        assertFalse(model.isOpenPending)
        assertNull(model.uiState.value.open)
        collector.cancel()
    }

    @Test
    fun aStateFromBeforeTheDownloadStartedDoesNotEndTheOpen() = runBlocking {
        // A real engine selects and queues the file after downloadNow returns, so the first state
        // the view model reads is still "not selected".
        val clip = FileRef(DemoData.FOLDER_ID, "Clip.avi")
        fun entry(state: EntryState, local: Long = 0) = Entry(clip, FileKind.VIDEO, 100, 0, state != EntryState.NotSelected, state, local, hasLocalCopy = local > 0)
        val rows = MutableStateFlow(listOf(entry(EntryState.NotSelected)))
        val target = OpenTarget(java.io.File("/library/Clip.avi"), "Clip.avi")
        val model = modelFor(
            object : SyncEngine by engine {
                override fun fileList(folderId: String, dir: String): Flow<FileList> = rows.map { FileList(Listing.INDEXED, it, emptyList()) }
                override fun downloadNow(ref: FileRef) = TRANSFER
                override fun transferPresent(id: Long): Flow<Boolean> = MutableStateFlow(id == TRANSFER)
                override fun openTarget(ref: FileRef) = target
            },
            AppSettings(),
            DemoData.FOLDER_ID,
            dir = "",
        )
        val collector = launch(Dispatchers.Default) { model.uiState.collect {} }
        val row = withTimeout(TIMEOUT) { model.uiState.first { !it.rows.isNullOrEmpty() } }.rows!!.single()
        model.openFile(row)
        withTimeout(TIMEOUT) { model.uiState.first { s -> s.rows.orEmpty().any { it.entry.state == EntryState.NotSelected } } }
        assertTrue("still waiting for the download", model.isOpenPending)
        rows.value = listOf(entry(EntryState.Downloading(10, 100)))
        rows.value = listOf(entry(EntryState.OnDevice, local = 100))
        assertEquals(OpenRequest(clip, target), withTimeout(TIMEOUT) { model.uiState.first { it.open != null } }.open)
        collector.cancel()
    }

    @Test
    fun aDownloadThatEndsBeforeFetchingTheFileEndsTheOpen() = runBlocking {
        // The Download now ends before the file is ever queued (Syncthing failed to start, Stop
        // during start, nothing to fetch). A later Sync must not open the file without a tap.
        val clip = FileRef(DemoData.FOLDER_ID, "Clip.avi")
        fun entry(state: EntryState, local: Long = 0) = Entry(clip, FileKind.VIDEO, 100, 0, true, state, local, hasLocalCopy = local > 0)
        val rows = MutableStateFlow(listOf(entry(EntryState.Waiting(queued = false))))
        val running = SyncStatus(SyncKind.SINGLE_DOWNLOAD, 0, 100, 0, 1, paused = false, starting = true, id = TRANSFER)
        val status = MutableStateFlow(engine.status.value.copy(sync = null))
        val model = modelFor(
            object : SyncEngine by engine {
                override val status: StateFlow<EngineStatus> = status
                override fun fileList(folderId: String, dir: String): Flow<FileList> = rows.map { FileList(Listing.INDEXED, it, emptyList()) }
                override fun downloadNow(ref: FileRef): Long {
                    status.value = status.value.copy(sync = running)
                    return TRANSFER
                }
                override fun transferPresent(id: Long): Flow<Boolean> = status.map { it.sync?.id == id }
                override fun openTarget(ref: FileRef) = OpenTarget(java.io.File("/library/Clip.avi"), "Clip.avi")
            },
            AppSettings(),
            DemoData.FOLDER_ID,
            dir = "",
        )
        val collector = launch(Dispatchers.Default) { model.uiState.collect {} }
        val row = withTimeout(TIMEOUT) { model.uiState.first { !it.rows.isNullOrEmpty() } }.rows!!.single()
        model.openFile(row)
        model.awaitSelectionWrites()
        status.value = status.value.copy(sync = null)
        withTimeout(TIMEOUT) { model.openJob?.join() }
        assertFalse(model.isOpenPending)
        rows.value = listOf(entry(EntryState.OnDevice, local = 100)) // a later Sync fetched it
        withTimeout(TIMEOUT) { model.uiState.first { s -> s.rows.orEmpty().any { it.entry.state == EntryState.OnDevice } } }
        assertNull(model.uiState.value.open)
        collector.cancel()
    }

    @Test
    fun theTransferEndingBeforeItsFileShowsOnTheDeviceStillOpensIt() = runBlocking {
        // The status and the file list arrive independently; the file was marked first.
        val clip = FileRef(DemoData.FOLDER_ID, "Clip.avi")
        fun entry(state: EntryState, local: Long = 0) = Entry(clip, FileKind.VIDEO, 100, 0, true, state, local, hasLocalCopy = local > 0)
        val current = MutableStateFlow(listOf(entry(EntryState.Downloading(50, 100))))
        var calls = 0
        var collections = 0
        // The wait's own collection lags behind; a fresh collection reads the current list.
        val lagging = flow {
            if (collections++ == 0) {
                emit(listOf(entry(EntryState.Downloading(50, 100))))
                awaitCancellation()
            } else {
                emitAll(current)
            }
        }
        val status = MutableStateFlow(engine.status.value.copy(sync = SyncStatus(SyncKind.SINGLE_DOWNLOAD, 50, 100, 1, 1, paused = false, id = TRANSFER)))
        val target = OpenTarget(java.io.File("/library/Clip.avi"), "Clip.avi")
        val model = modelFor(
            object : SyncEngine by engine {
                override val status: StateFlow<EngineStatus> = status
                override fun fileList(folderId: String, dir: String): Flow<FileList> = (if (calls++ == 0) current else lagging)
                    .map { FileList(Listing.INDEXED, it, emptyList()) }
                override fun downloadNow(ref: FileRef) = TRANSFER
                override fun transferPresent(id: Long): Flow<Boolean> = status.map { it.sync?.id == id }
                override fun openTarget(ref: FileRef) = target
            },
            AppSettings(),
            DemoData.FOLDER_ID,
            dir = "",
        )
        val collector = launch(Dispatchers.Default) { model.uiState.collect {} }
        val row = withTimeout(TIMEOUT) { model.uiState.first { !it.rows.isNullOrEmpty() } }.rows!!.single()
        model.openFile(row)
        model.awaitSelectionWrites()
        current.value = listOf(entry(EntryState.OnDevice, local = 100))
        status.value = status.value.copy(sync = null)
        assertEquals(OpenRequest(clip, target), withTimeout(TIMEOUT) { model.uiState.first { it.open != null } }.open)
        collector.cancel()
    }

    @Test
    fun leavingTheScreenDropsAnOpenThatWasAlreadyFound() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        viewModel.openFile(row("Conference talk.mp4"))
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.open != null } }
        viewModel.cancelPendingOpen()
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.open == null } }
        collector.cancel()
    }

    @Test
    fun aFolderKeepsItsListWhenItsScreenReturns() = runBlocking {
        val reads = MutableStateFlow(0)
        val running = MutableStateFlow(0)
        val wrapped = object : SyncEngine by engine {
            // Only the first read answers; later ones hang, like a slow index after a return.
            override fun fileList(folderId: String, dir: String): Flow<FileList> = flow {
                running.update { it + 1 }
                try {
                    if (reads.getAndUpdate { it + 1 } > 0) awaitCancellation()
                    emitAll(engine.fileList(folderId, dir))
                } finally {
                    running.update { it - 1 }
                }
            }
        }
        val settings = AppSettings()
        val model = FilesViewModel(wrapped, settings, DemoData.FOLDER_ID, "Series", stopTimeoutMillis = 0).also(models::add)
        val shown = launch(Dispatchers.Default) { model.uiState.collect {} }
        val rows = withTimeout(TIMEOUT) { model.uiState.first { !it.rows.isNullOrEmpty() } }.rows
        // The screen leaves: once nothing collects, every read stops.
        shown.cancelAndJoin()
        withTimeout(TIMEOUT) { running.first { it == 0 } }
        val before = reads.value

        val back = launch(Dispatchers.Default) { model.uiState.collect {} }
        withTimeout(TIMEOUT) { reads.first { it > before } }
        settings.setSortOrder(SortOrder.DATE)
        val returned = withTimeout(TIMEOUT) { model.uiState.first { it.sort == SortOrder.DATE } }
        assertEquals(sortRows(rows!!, SortOrder.DATE), returned.rows)
        back.cancel()
    }

    @Test
    fun aFolderListIsReadOffTheMainThread() = runBlocking {
        // The setUp model would dispatch on this test's Main, which is closed at the end.
        checkNotNull(viewModel.viewModelScope.coroutineContext[Job]).cancelAndJoin()
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        try {
            val readOn = CompletableDeferred<Thread>()
            val wrapped = object : SyncEngine by engine {
                override fun fileList(folderId: String, dir: String): Flow<FileList> = flow {
                    readOn.complete(Thread.currentThread())
                    emitAll(engine.fileList(folderId, dir))
                }
            }
            val (mainThread, model) = withContext(main) {
                Thread.currentThread() to FilesViewModel(wrapped, AppSettings(), DemoData.FOLDER_ID, "Series")
            }
            try {
                assertNotSame(mainThread, withTimeout(TIMEOUT) { readOn.await() })
            } finally {
                checkNotNull(model.viewModelScope.coroutineContext[Job]).cancelAndJoin()
            }
        } finally {
            Dispatchers.setMain(Dispatchers.Unconfined)
            main.close()
        }
    }

    private companion object {
        const val TIMEOUT = 5_000L
        const val TRANSFER = 7L
    }
}
