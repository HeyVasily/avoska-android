package app.avoska.ui.pairing

import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.Setup
import app.avoska.engine.AddDeviceResult
import app.avoska.engine.AutomaticFolderAcceptResult
import app.avoska.engine.Connection
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.Device
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.ListSource
import app.avoska.engine.NetworkWait
import app.avoska.engine.SharedFolder
import app.avoska.engine.SyncEngine
import app.avoska.engine.TransferClass
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class SetupViewModelTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Syncthing's configuration in memory, with the failures a test asks for. */
    private class Engine(demo: DemoSyncEngine) : SyncEngine by demo {
        override val status = MutableStateFlow(
            demo.status.value.copy(
                folders = emptyList(), devices = emptyList(), pendingOffers = emptyList(), removedFolders = emptySet(),
                listSource = ListSource.LIVE, offersRead = true, connection = Connection.NoDevice, thisDeviceId = OWN,
            ),
        )
        val refusedSaves = mutableSetOf<String>()
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
        val added = mutableListOf<Pair<String, Boolean>>()
        val removed = mutableListOf<String>()
        var refreshes = 0
        /** Off: a save returns before the configuration was read again. */
        var publishes = true
        var removes = true
        val accepts = mutableListOf<FolderOffer>()
        var acceptResult: (FolderOffer) -> AutomaticFolderAcceptResult = { AutomaticFolderAcceptResult.Accepted }

        fun change(change: (EngineStatus) -> EngineStatus) = status.update(change)

        override suspend fun addDevice(deviceId: String, untrusted: Boolean): AddDeviceResult {
            added += deviceId to untrusted
            gates[deviceId]?.await()
            if (deviceId == OWN) return AddDeviceResult.OwnId
            if (deviceId in refusedSaves) return AddDeviceResult.Failed
            if (publishes) change { it.copy(devices = it.devices + Device(deviceId, null, connected = false, untrusted = untrusted)) }
            return AddDeviceResult.Added
        }

        override suspend fun refreshList(folderId: String?): Boolean {
            refreshes++
            return false
        }

        override suspend fun removeDevice(deviceId: String): Boolean {
            removed += deviceId
            if (removes) change { status -> status.copy(devices = status.devices.filterNot { it.id == deviceId }) }
            return removes
        }

        override suspend fun acceptFolderAutomatically(offer: FolderOffer): AutomaticFolderAcceptResult {
            accepts += offer
            return acceptResult(offer).also { if (it == AutomaticFolderAcceptResult.Accepted) share(offer) }
        }

        private fun share(offer: FolderOffer) = change { status ->
            val folder = status.folders.firstOrNull { it.id == offer.folderId } ?: SharedFolder(offer.folderId, offer.label, 0)
            status.copy(
                folders = status.folders.filterNot { it.id == folder.id } + folder.copy(deviceIds = folder.deviceIds + offer.deviceId),
                pendingOffers = status.pendingOffers - offer,
            )
        }

        fun connect(vararg ids: String, offers: List<FolderOffer> = emptyList()) = change { status ->
            status.copy(
                devices = status.devices.map { if (it.id in ids) it.copy(connected = true) else it },
                connection = Connection.Online(ids.size, status.devices.size),
                pendingOffers = offers,
                offerRefresh = status.offerRefresh + 1,
            )
        }
    }

    private inner class Phone(scope: TestScope) {
        val engine = Engine(DemoSyncEngine(scope.backgroundScope, autoAdvance = false))
        val settings = AppSettings(File(tmp.newFolder(), "settings.properties"))
        var now = 0L
        val model = SetupViewModel(engine, settings, { now }, { scope.currentTime })
        val state get() = model.uiState.value
        val setup get() = settings.preferences.value.setup
        fun row(id: String) = state.computers.firstOrNull { it.id == id }?.state
    }

    private fun test(body: suspend TestScope.(Phone) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val phone = Phone(this)
        try {
            backgroundScope.launch { phone.model.uiState.collect {} }
            runCurrent()
            body(phone)
        } finally {
            phone.model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aFailedSaveStopsNoOtherAndIsTriedAgain() = test { phone ->
        phone.engine.refusedSaves += B
        phone.engine.gates[C] = CompletableDeferred()
        phone.model.paste("$A\n$B\n$A $C")
        runCurrent()
        assertEquals(listOf(ComputerState.LOOKING, ComputerState.NOT_SAVED, ComputerState.ADDING), listOf(A, B, C).map(phone::row))
        assertEquals(1, phone.state.paste?.duplicates)
        assertEquals("only confirmed saves are in the setup", setOf(A), phone.setup?.computers)
        assertNull("the paste has not ended", phone.state.undo)

        phone.engine.gates.getValue(C).complete(Unit)
        runCurrent()
        assertEquals(setOf(A, C), phone.state.undo?.saved)

        phone.engine.refusedSaves.clear()
        phone.model.saveAgain(B)
        runCurrent()
        assertEquals(setOf(A, B, C), phone.setup?.computers)
        assertEquals(setOf(A, B, C), phone.state.undo?.saved)
        assertEquals(false, phone.setup?.filesOpened)
    }

    @Test
    fun eachComputerIsLookedForAMinuteBeforeTheScreenSaysWhatToCheck() = test { phone ->
        phone.model.paste(A)
        runCurrent()
        advanceTimeBy(30_000)
        phone.model.paste(B)
        runCurrent()
        advanceTimeBy(29_999)
        runCurrent()
        assertEquals(listOf(ComputerState.LOOKING, ComputerState.LOOKING), listOf(A, B).map(phone::row))
        advanceTimeBy(2)
        runCurrent()
        assertEquals(listOf(ComputerState.NOT_FOUND, ComputerState.LOOKING), listOf(A, B).map(phone::row))

        // Look again dials at once and gives every computer its minute anew.
        phone.model.lookAgain()
        runCurrent()
        assertEquals(1, phone.engine.refreshes)
        advanceTimeBy(59_999)
        assertEquals(listOf(ComputerState.LOOKING, ComputerState.LOOKING), listOf(A, B).map(phone::row))
        advanceTimeBy(2)
        runCurrent()
        assertEquals(listOf(ComputerState.NOT_FOUND, ComputerState.NOT_FOUND), listOf(A, B).map(phone::row))

        // Without a network nobody is looked for, so the minute starts again after it.
        phone.engine.change { it.copy(networkWaits = mapOf(TransferClass.CHANGES to NetworkWait.NO_NETWORK)) }
        runCurrent()
        assertEquals(ComputerState.NO_NETWORK, phone.row(A))
        phone.engine.change { it.copy(networkWaits = emptyMap()) }
        runCurrent()
        assertEquals(ComputerState.LOOKING, phone.row(A))
        advanceTimeBy(60_001)
        phone.engine.connect(B)
        runCurrent()
        assertEquals(listOf(ComputerState.NOT_FOUND, ComputerState.CONNECTED), listOf(A, B).map(phone::row))
    }

    @Test
    fun undoTakesBackSavedPendingAndFailedComputersOnly() = test { phone ->
        assertNull(phone.model.addTyped(D, untrusted = true))
        runCurrent()
        assertNull("one typed by hand has no Undo", phone.state.undo)
        assertEquals(D to true, phone.engine.added.single())

        phone.engine.refusedSaves += B
        phone.engine.gates[C] = CompletableDeferred()
        phone.model.paste("$A $B $C")
        runCurrent()
        phone.model.undo(AddedBatch(setOf(A, B, C)))
        runCurrent()
        assertEquals(listOf(D), phone.state.computers.map { it.id })
        assertEquals(setOf(D), phone.setup?.computers)
        phone.engine.gates.getValue(C).complete(Unit)
        runCurrent()
        assertEquals("the pending save was cancelled", listOf(D), phone.engine.status.value.devices.map { it.id })
        assertNull(phone.state.removeFailed)
    }

    @Test
    fun aRemovalThatFailsKeepsTheComputerAndSaysSo() = test { phone ->
        phone.model.addNearby(A)
        runCurrent()
        phone.engine.removes = false
        phone.model.undo(checkNotNull(phone.state.undo))
        runCurrent()
        assertEquals(R.string.remove_device_failed, phone.state.removeFailed)
        assertEquals(setOf(A), phone.setup?.computers)
        phone.engine.removes = true
        phone.model.remove(setOf(A))
        runCurrent()
        assertNull(phone.state.removeFailed)
        assertNull("nothing is left to set up", phone.setup)
    }

    /** The save returns before the read that shows the computer. */
    @Test
    fun aComputerAddedAgainAfterUndoIsInTheSetupBeforeTheStatusShowsIt() = test { phone ->
        phone.model.paste(A)
        runCurrent()
        phone.model.undo(checkNotNull(phone.state.undo))
        runCurrent()
        phone.engine.publishes = false
        phone.model.paste(A)
        runCurrent()
        backgroundScope.launch { phone.model.prune(onScreen = true) }
        runCurrent()
        assertEquals(setOf(A), phone.setup?.computers)
        assertEquals(ComputerState.ADDING, phone.row(A))
        assertNull(phone.state.undo)
    }

    @Test
    fun aTypedIdSaysWhyItIsNotAdded() = test { phone ->
        assertEquals(R.string.invalid_device_id, phone.model.addTyped("Device ID: $A", untrusted = false))
        assertEquals(R.string.pairing_own_id, phone.model.addTyped(OWN, untrusted = false))
        assertNull(phone.model.addTyped(A.lowercase().replace('-', ' '), untrusted = false))
        runCurrent()
        assertEquals(R.string.pairing_already_added, phone.model.addTyped(A, untrusted = false))
        assertEquals(R.string.pairing_already_trusted, phone.model.addTyped(A, untrusted = true))
        assertEquals(listOf(A to false), phone.engine.added)
    }

    /** Before Syncthing's first start the phone's own ID is not known. */
    @Test
    fun thePhonesOwnIdFoundByTheEngineLeavesNoRow() = test { phone ->
        phone.engine.change { it.copy(thisDeviceId = "") }
        phone.model.paste("$OWN $A")
        runCurrent()
        assertEquals(listOf(A), phone.state.computers.map { it.id })
        assertEquals(true, phone.state.paste?.ownId)
        assertEquals(setOf(A), phone.state.undo?.saved)
    }

    @Test
    fun theScannerCountsConfirmedSavesAndOffersUndoOnceClosed() = test { phone ->
        fun see(code: ScannedCode, afterMillis: Long = 3_000) {
            phone.now += afterMillis
            phone.model.onCode(code)
            runCurrent()
        }
        phone.model.openScanner()
        phone.engine.refusedSaves += B
        see(ScannedCode.Id(A))
        assertEquals(ScanMessage.Added(A), phone.state.scan.message)
        see(ScannedCode.Id(A), afterMillis = 100)
        assertEquals("the code is still in view", ScanMessage.Added(A), phone.state.scan.message)
        see(ScannedCode.Id(A))
        assertEquals(ScanMessage.AlreadyAdded(A), phone.state.scan.message)
        see(ScannedCode.Id(OWN))
        assertEquals(ScanMessage.OwnId, phone.state.scan.message)
        see(ScannedCode.Other)
        assertEquals(ScanMessage.NotAnId, phone.state.scan.message)
        see(ScannedCode.Id(B))
        assertEquals(ScanMessage.NotSaved(B), phone.state.scan.message)
        assertEquals(setOf(A), phone.state.scan.saved)
        phone.engine.refusedSaves.clear()
        see(ScannedCode.Id(B))
        assertEquals(setOf(A, B), phone.state.scan.saved)
        assertNull("not while the scanner is open", phone.state.undo)

        phone.model.closeScanner()
        runCurrent()
        assertEquals(AddedBatch(setOf(A, B), setOf(A, B)), phone.state.undo)
        phone.model.undoShown(checkNotNull(phone.state.undo))
        runCurrent()
        assertNull(phone.state.undo)
        see(ScannedCode.Id(C))
        assertNull("a frame read as the scanner closes adds nothing", phone.row(C))
    }

    @Test
    fun nearbyShowsUpToFiveUnknownComputers() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val choices = List(6) { "discovered-$it" }
        demo.showNearbyDevices(listOf(DemoData.THIS_DEVICE_ID, DemoData.HOME_PC_ID) + choices)
        val model = SetupViewModel(demo, AppSettings(File(tmp.root, "settings.properties")), { 0 })
        try {
            backgroundScope.launch { model.uiState.collect {} }
            backgroundScope.launch { model.watchNearby() }
            runCurrent()
            assertEquals(choices.take(5), model.uiState.value.nearby)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    // Accepting folders

    private val photos = FolderOffer("photos", "Photos", A)
    private val music = FolderOffer("music", "Music", A)

    /** Runs the loop with the computers A and B added on the screen and C configured before. */
    private fun accepting(body: suspend TestScope.(Phone) -> Unit) = test { phone ->
        phone.engine.change { it.copy(devices = listOf(Device(C, "Old", connected = false))) }
        phone.model.paste("$A $B")
        backgroundScope.launch { phone.model.acceptOffers() }
        runCurrent()
        body(phone)
    }

    @Test
    fun offersOfTheSetupAreAcceptedInOrderAndTheRestAreAsked() = accepting { phone ->
        val joined = photos.copy(deviceId = B)
        val old = FolderOffer("docs", "Docs", C)
        val secret = FolderOffer("secret", "Secret", A, remoteEncrypted = true)
        phone.engine.connect(A, B, C, offers = listOf(old, music, photos, joined, secret))
        advanceTimeBy(1_000)
        assertTrue("an offer has to hold for a second", phone.engine.accepts.isEmpty())
        advanceTimeBy(10_000)
        assertEquals(listOf(music, photos, joined), phone.engine.accepts)
        assertEquals(listOf(old, secret), phone.state.asked.map { it.offer })
        assertEquals(mapOf("music" to listOf(A), "photos" to listOf(A, B)), phone.engine.status.value.folders.associate { it.id to it.deviceIds })
        assertEquals(2, phone.state.ready.also { assertEquals(3, phone.state.computers.size) })
    }

    @Test
    fun aFailedAcceptWaitsForTryAgainAndHoldsUpNoOther() = accepting { phone ->
        phone.engine.acceptResult = { if (it == music) AutomaticFolderAcceptResult.Failed else AutomaticFolderAcceptResult.Accepted }
        phone.engine.connect(A, offers = listOf(music, photos))
        advanceTimeBy(20_000)
        assertEquals(listOf(music, photos), phone.engine.accepts)
        assertEquals(music, phone.state.folders.single { it.id == "music" }.failed)

        phone.engine.acceptResult = { AutomaticFolderAcceptResult.Accepted }
        phone.model.acceptAgain(music)
        advanceTimeBy(2_000)
        assertEquals(setOf("music", "photos"), phone.engine.status.value.folders.map { it.id }.toSet())
    }

    @Test
    fun aChangedOfferWaitsForTheNextRead() = accepting { phone ->
        phone.engine.acceptResult = { AutomaticFolderAcceptResult.OfferChanged(phone.engine.status.value.offerRefresh) }
        phone.engine.connect(A, offers = listOf(photos))
        advanceTimeBy(20_000)
        assertEquals(listOf(photos), phone.engine.accepts)
        phone.engine.acceptResult = { AutomaticFolderAcceptResult.Accepted }
        phone.engine.change { it.copy(offerRefresh = it.offerRefresh + 1) }
        advanceTimeBy(2_000)
        assertEquals("photos", phone.engine.status.value.folders.single().id)
    }

    @Test
    fun nothingIsAcceptedOnceTheLoopStopsAndAnOfferGoneInItsSecondIsNot() = test { phone ->
        phone.model.paste(A)
        val loop = backgroundScope.launch { phone.model.acceptOffers() }
        runCurrent()
        phone.engine.connect(A, offers = listOf(photos))
        advanceTimeBy(900)
        phone.engine.connect(A, offers = emptyList())
        advanceTimeBy(5_000)
        phone.engine.connect(A, offers = listOf(photos))
        advanceTimeBy(900)
        loop.cancel()
        advanceTimeBy(5_000)
        assertTrue(phone.engine.accepts.isEmpty())
    }

    @Test
    fun filesOpensByItselfForOneReadyComputerAndTheSetupEndsOffTheScreen() = test { phone ->
        phone.model.paste(A)
        backgroundScope.launch { phone.model.acceptOffers() }
        runCurrent()
        phone.engine.connect(A, offers = listOf(photos))
        advanceTimeBy(500)
        assertEquals(false, phone.state.opensFiles)
        advanceTimeBy(1_000)
        assertEquals(true, phone.state.opensFiles)
        val screen = backgroundScope.launch { phone.model.prune(onScreen = true) }
        advanceTimeBy(100_000)
        assertEquals(Setup(setOf(A)), phone.setup)
        screen.cancel()
        phone.model.openFiles()
        assertEquals(Setup(setOf(A), filesOpened = true), phone.setup)
        backgroundScope.launch { phone.model.prune(onScreen = false) }
        advanceTimeBy(59_000)
        assertEquals(setOf(A), phone.setup?.computers)
        advanceTimeBy(1_001)
        assertNull(phone.setup)
    }

    @Test
    fun filesWaitsForTheScannerAndLeavingEndsTheScannerAndTheUndo() = accepting { phone ->
        phone.model.openScanner()
        phone.model.onCode(ScannedCode.Id(D))
        phone.model.closeScanner()
        runCurrent()
        assertEquals(setOf(D), phone.state.undo?.saved)
        phone.model.openScanner()
        phone.model.left()
        runCurrent()
        assertFalse(phone.state.scan.open)
        assertNull(phone.state.undo)

        phone.model.remove(setOf(B, C, D))
        phone.engine.connect(A, offers = listOf(photos))
        phone.model.openScanner()
        advanceTimeBy(5_000)
        assertEquals(listOf(photos), phone.engine.accepts)
        assertFalse(phone.state.opensFiles)
        phone.model.closeScanner()
        runCurrent()
        assertTrue(phone.state.opensFiles)
    }

    /** The user went on to Files; the slow computer shares two folders at once and a third a little later. */
    @Test
    fun everyFolderOfASlowComputerIsAcceptedInFilesUntilAMinuteAfterItsLast() = accepting { phone ->
        phone.engine.connect(A, offers = listOf(photos))
        advanceTimeBy(1_500)
        phone.model.openFiles()
        backgroundScope.launch { phone.model.prune(onScreen = false) }
        val offers = listOf("music", "books", "later", "next").map { FolderOffer(it, it, B) }
        phone.engine.connect(A, B, offers = offers.take(2))
        advanceTimeBy(5_000)
        assertEquals(listOf(photos) + offers.take(2), phone.engine.accepts)
        advanceTimeBy(50_000)
        phone.engine.connect(A, B, offers = listOf(offers[2]))
        advanceTimeBy(50_000)
        assertEquals("a minute from the last folder", setOf(B), phone.setup?.computers)
        assertEquals(listOf(photos) + offers.take(3), phone.engine.accepts)
        advanceTimeBy(20_000)
        assertNull(phone.setup)
        phone.engine.connect(A, B, offers = listOf(offers[3]))
        advanceTimeBy(5_000)
        assertEquals("the setup has ended, so it is asked", listOf(offers[3]), phone.state.asked.map { it.offer })
        assertEquals(4, phone.engine.accepts.size)
    }

    /** Open files is there from the first folder on; the others of the same computer still come. */
    @Test
    fun openFilesDuringTheAcceptsOfTheOnlyComputerKeepsThemComing() = accepting { phone ->
        phone.engine.connect(A, offers = listOf(music, photos))
        advanceTimeBy(1_500)
        assertEquals(listOf(music), phone.engine.accepts)
        phone.model.openFiles()
        backgroundScope.launch { phone.model.prune(onScreen = false) }
        advanceTimeBy(5_000)
        assertEquals(listOf(music, photos), phone.engine.accepts)
    }

    /** The app was closed within the minute; it opens much later with a new offer already read. */
    @Test
    fun anOfferFoundAfterTheMinuteIsAskedAlsoWhenTheAppWasClosed() = accepting { phone ->
        phone.engine.connect(A, offers = listOf(photos))
        advanceTimeBy(3_000)
        phone.model.remove(setOf(B))
        phone.model.openFiles()
        phone.settings.updateSetup { it?.copy(doneAt = mapOf(A to currentTime)) }
        advanceTimeBy(36_000_000)
        phone.engine.connect(A, offers = listOf(music))
        backgroundScope.launch { phone.model.prune(onScreen = false) }
        advanceTimeBy(5_000)
        assertEquals(listOf(photos), phone.engine.accepts)
        assertEquals(listOf(music), phone.state.asked.map { it.offer })
        assertNull(phone.setup)
    }

    /** Both computers are off with an offer Syncthing kept from before; only the second one comes back. */
    @Test
    fun theSecondOfTwoOfflineComputersIsSetUpWhileTheFirstStaysAway() = accepting { phone ->
        phone.engine.change { it.copy(pendingOffers = listOf(photos, photos.copy(deviceId = B))) }
        advanceTimeBy(10_000)
        assertTrue(phone.engine.accepts.isEmpty())
        assertTrue(phone.state.asked.isEmpty())
        phone.engine.connect(B, offers = listOf(photos, photos.copy(deviceId = B)))
        advanceTimeBy(5_000)
        assertEquals(listOf(photos.copy(deviceId = B)), phone.engine.accepts)
        assertEquals(listOf(ComputerState.LOOKING, ComputerState.READY), listOf(A, B).map(phone::row))
        assertEquals(setOf(A), phone.engine.status.value.notReady(phone.setup))
    }

    private companion object {
        const val A = DemoData.SCANNED_DEVICE_ID
        const val B = DemoData.HOME_PC_ID
        const val C = DemoData.LAPTOP_ID
        const val D = "RGQ5EWL-HQUESEI-3X5I7MW-4SAFQSZ-XD2UNGT-RJLECAK-DMO4UUH-FGQDGA2"
        const val OWN = DemoData.THIS_DEVICE_ID
    }
}
