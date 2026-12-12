package app.avoska.ui.pairing

import androidx.lifecycle.viewModelScope
import app.avoska.engine.AutomaticFolderAcceptResult
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.Device
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.ListSource
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectFolderViewModelTest {
    private val peer = DemoData.SCANNED_DEVICE_ID
    private val offer = FolderOffer("media", "Media", peer)
    private val other = offer.copy(folderId = "books", label = "Books")

    @Test
    fun settingsShowsOnlyTheNewComputersOffersAndAllowsAcceptingSeveral() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val unrelated = offer.copy(deviceId = DemoData.HOME_PC_ID)
        val demo = DemoSyncEngine(backgroundScope, initial = DemoData.initialState().copy(
            devices = listOf(Device(peer, "Computer", connected = true)),
            offers = listOf(offer, other, unrelated),
        ), autoAdvance = false)
        val model = ConnectFolderViewModel(demo, peer, firstLaunch = false)
        try {
            backgroundScope.launch { model.uiState.collect {} }
            assertEquals(listOf(offer, other), model.uiState.value.offers)
            model.accept(offer)
            runCurrent()
            assertEquals(listOf(other), model.uiState.value.offers)
            assertFalse(model.uiState.value.acceptance.accepting)
            model.accept(other)
            runCurrent()
            assertTrue(model.uiState.value.offers.isEmpty())
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun singleOfferIsAcceptedAfterAFullSecondOfStability() = runTest {
        withAutomaticAcceptance { engine, _ ->
            advanceTimeBy(900)
            engine.status.value = engine.status.value.copy(pendingOffers = listOf(offer, other))
            runCurrent()
            advanceTimeBy(200)
            assertTrue(engine.attempts.isEmpty())

            engine.status.value = engine.status.value.copy(pendingOffers = listOf(other))
            runCurrent()
            advanceTimeBy(500)
            engine.status.value = engine.status.value.copy(freeBytes = 1L)
            advanceTimeBy(499)
            runCurrent()
            assertTrue(engine.attempts.isEmpty())
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(other), engine.attempts)
            assertEquals(other.folderId, engine.status.value.folders.single().id)
        }
    }

    @Test
    fun offersRequiringAChoiceRemainManual() = runTest {
        withAutomaticAcceptance { engine, model ->
            val trusted = engine.status.value
            val untrusted = trusted.copy(devices = listOf(trusted.devices.single().copy(untrusted = true)))
            for (status in listOf(
                trusted.copy(pendingOffers = emptyList()),
                trusted.copy(pendingOffers = listOf(offer, other)),
                trusted.copy(pendingOffers = listOf(offer.copy(remoteEncrypted = true))),
                trusted.copy(pendingOffers = listOf(offer.copy(receiveEncrypted = true))),
                trusted.copy(pendingOffers = listOf(offer.copy(deviceId = DemoData.HOME_PC_ID))),
                trusted.copy(removedFolders = setOf(offer.folderId)),
                untrusted,
            )) {
                engine.status.value = status
                advanceTimeBy(1_100)
                assertTrue(engine.attempts.isEmpty())
                assertEquals(status.pendingOffers, model.uiState.value.offers)
            }
        }
    }

    @Test
    fun automaticFailureWaitsForRetryAndIgnoreClearsIt() = runTest {
        withAutomaticAcceptance { engine, model ->
            engine.accepts = false
            advanceTimeBy(3_000)
            assertEquals(listOf(offer), engine.attempts)
            assertEquals(offer, model.uiState.value.acceptance.failed)

            model.retryAcceptance()
            runCurrent()
            assertEquals(listOf(offer, offer), engine.attempts)
            model.ignore(offer)
            // The real engine publishes Ignore asynchronously, so the old offer can still be present.
            advanceTimeBy(2_000)
            assertEquals(OfferAcceptance(), model.uiState.value.acceptance)
            assertEquals(listOf(offer, offer), engine.attempts)
        }
    }

    @Test
    fun liveReplacementClearsRetryAndWaitsForTheReplacementToStabilize() = runTest {
        withAutomaticAcceptance { engine, model ->
            engine.accepts = false
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(offer, model.uiState.value.acceptance.failed)

            engine.accepts = true
            engine.status.value = engine.status.value.copy(pendingOffers = listOf(other))
            model.retryAcceptance()
            runCurrent()
            assertEquals(OfferAcceptance(), model.uiState.value.acceptance)
            advanceTimeBy(999)
            runCurrent()
            assertEquals(listOf(offer), engine.attempts)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(offer, other), engine.attempts)
            assertEquals(other.folderId, engine.status.value.folders.single().id)
        }
    }

    @Test
    fun changedOfferSetReturnsToObservingWithoutRetry() = runTest {
        withAutomaticAcceptance { engine, model ->
            engine.restOffers = listOf(offer, other)
            advanceTimeBy(1_010)
            runCurrent()
            assertEquals(OfferAcceptance(), model.uiState.value.acceptance)
            assertEquals(listOf(offer), model.uiState.value.offers)
            engine.publishOffers()
            runCurrent()
            assertEquals(listOf(offer, other), model.uiState.value.offers)
            advanceTimeBy(1_000)
            assertEquals(listOf(offer), engine.attempts)
        }
    }

    @Test
    fun rejectedOfferWaitsForFreshPublicationEvenWhenTheSecondOfferIsWithdrawn() = runTest {
        withAutomaticAcceptance { engine, model ->
            advanceTimeBy(900)
            engine.restOffers = listOf(offer, other)
            advanceTimeBy(110)
            runCurrent()
            assertEquals(listOf(offer), engine.attempts)
            assertEquals(OfferAcceptance(), model.uiState.value.acceptance)

            advanceTimeBy(190)
            engine.restOffers = listOf(offer)
            engine.status.value = engine.status.value.copy(freeBytes = 1L)
            advanceTimeBy(1_100)
            assertEquals(listOf(offer), engine.attempts)

            engine.publishOffers()
            runCurrent()
            advanceTimeBy(999)
            runCurrent()
            assertEquals(listOf(offer), engine.attempts)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(offer, offer), engine.attempts)
            assertEquals(offer.folderId, engine.status.value.folders.single().id)
        }
    }

    @Test
    fun ignoringAnOfferDuringTheDelayPreventsAutomaticAcceptance() = runTest {
        withAutomaticAcceptance { engine, model ->
            advanceTimeBy(900)
            model.ignore(offer)
            advanceTimeBy(2_000)
            assertTrue(engine.attempts.isEmpty())
        }
    }

    private suspend fun TestScope.withAutomaticAcceptance(
        test: suspend (AutomaticAcceptanceEngine, ConnectFolderViewModel) -> Unit,
    ) {
        val demo = DemoSyncEngine(backgroundScope, initial = DemoData.initialState().copy(
            devices = listOf(Device(peer, "Computer", connected = true)),
            folders = emptyList(),
            offers = listOf(offer),
            connecting = false,
        ), autoAdvance = false)
        val engine = AutomaticAcceptanceEngine(demo)
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val model = ConnectFolderViewModel(engine, peer)
        val observer = backgroundScope.launch { model.autoAcceptWhileWaiting() }
        val ui = backgroundScope.launch { model.uiState.collect {} }
        try {
            runCurrent()
            test(engine, model)
        } finally {
            observer.cancel()
            ui.cancel()
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    private class AutomaticAcceptanceEngine(private val demo: DemoSyncEngine) : SyncEngine by demo {
        override val status: MutableStateFlow<EngineStatus> = MutableStateFlow(demo.status.value)
        val attempts = mutableListOf<FolderOffer>()
        var accepts = true
        var restOffers: List<FolderOffer>? = null

        override suspend fun acceptFolderAutomatically(offer: FolderOffer): AutomaticFolderAcceptResult {
            if ((restOffers ?: status.value.pendingOffers).singleOrNull { it.deviceId == offer.deviceId } != offer) {
                attempts += offer
                val offerRefresh = status.value.offerRefresh
                delay(10)
                return AutomaticFolderAcceptResult.OfferChanged(offerRefresh)
            }
            return if (acceptFolder(offer)) AutomaticFolderAcceptResult.Accepted else AutomaticFolderAcceptResult.Failed
        }

        fun publishOffers() {
            status.value = status.value.copy(pendingOffers = checkNotNull(restOffers), offerRefresh = status.value.offerRefresh + 1)
        }

        override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean {
            assertEquals(null, password)
            attempts += offer
            if (!accepts) return false
            val accepted = demo.acceptFolder(offer, password)
            status.value = demo.status.value
            return accepted
        }

        override fun ignoreFolder(offer: FolderOffer) = Unit
    }

    @Test
    fun showsEveryOfferAndKeepsAcceptanceBusyAfterSuccess() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val engine = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val first = DemoData.SCANNED_DEVICE_ID
        val second = DemoData.THIS_DEVICE_ID.replaceFirstChar { 'Z' }
        engine.addDevice(first)
        engine.connectPendingDevices()
        engine.addDevice(second)
        engine.connectPendingDevices()
        val model = ConnectFolderViewModel(engine, second)
        try {
            backgroundScope.launch { model.uiState.collect {} }
            val state = model.uiState.value
            assertEquals(second, state.device!!.id)
            assertEquals(setOf(first, second), state.offers.map { it.deviceId }.toSet())
            assertEquals("Pixel 8", state.phoneName)
            assertEquals(engine.status.value.thisDeviceId, state.phoneId)

            val offer = state.offers.first { it.deviceId == first }
            model.accept(offer)
            runCurrent()
            assertTrue(engine.status.value.folders.any { it.id == offer.folderId })
            assertEquals(OfferAcceptance(accepting = true), model.uiState.value.acceptance)
            assertFalse(model.uiState.value.canUseAnotherId)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun onlyLiveIdleRemovalRunsAndFailureAllowsAnotherAttempt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val peer = DemoData.SCANNED_DEVICE_ID
        var result = CompletableDeferred<Boolean>()
        val engine = object : SyncEngine by demo {
            override val status = MutableStateFlow(demo.status.value)
            var attempts = 0
            override suspend fun removeDevice(deviceId: String): Boolean {
                assertEquals(peer, deviceId)
                attempts++
                return result.await()
            }
        }
        val model = ConnectFolderViewModel(engine, peer)
        try {
            backgroundScope.launch { model.uiState.collect {} }
            for (source in listOf(ListSource.STARTING, ListSource.OFFLINE, ListSource.FAILED)) {
                engine.status.value = engine.status.value.copy(listSource = source)
                runCurrent()
                assertFalse(model.uiState.value.canUseAnotherId)
                model.useAnotherId()
            }
            assertEquals(0, engine.attempts)

            engine.status.value = engine.status.value.copy(listSource = ListSource.LIVE)
            runCurrent()
            assertTrue(model.uiState.value.canUseAnotherId)
            model.useAnotherId()
            model.useAnotherId()
            runCurrent()
            assertEquals(1, engine.attempts)
            assertFalse(model.uiState.value.canUseAnotherId)
            assertEquals(DeviceRemoval(running = true), model.uiState.value.removal)

            result.complete(false)
            runCurrent()
            assertTrue(model.uiState.value.canUseAnotherId)
            assertEquals(DeviceRemoval(failed = true), model.uiState.value.removal)

            result = CompletableDeferred()
            model.useAnotherId()
            runCurrent()
            result.complete(true)
            runCurrent()
            assertEquals(2, engine.attempts)
            assertEquals(DeviceRemoval(removed = true), model.uiState.value.removal)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun ignoringTheFailedOfferClearsRetryAndLeavesAnotherOfferAlone() = runTest {
        val peer = DemoData.SCANNED_DEVICE_ID
        val failed = FolderOffer("media", "Media", peer)
        val other = FolderOffer("books", "Books", peer)
        val demo = DemoSyncEngine(backgroundScope, initial = DemoData.initialState().copy(offers = listOf(failed, other)), autoAdvance = false)
        var attempts = 0
        val engine = object : SyncEngine by demo {
            override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean {
                attempts++
                return false
            }
        }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val model = ConnectFolderViewModel(engine, peer)
        try {
            backgroundScope.launch { model.uiState.collect {} }
            model.accept(failed)
            runCurrent()
            assertEquals(failed, model.uiState.value.acceptance.failed)

            model.ignore(other)
            runCurrent()
            assertEquals(failed, model.uiState.value.acceptance.failed)
            model.ignore(failed)
            runCurrent()
            assertEquals(null, model.uiState.value.acceptance.failed)
            assertFalse(failed in model.uiState.value.offers)
            model.retryAcceptance()
            runCurrent()
            assertEquals(1, attempts)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
