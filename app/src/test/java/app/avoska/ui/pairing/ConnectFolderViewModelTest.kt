package app.avoska.ui.pairing

import androidx.lifecycle.viewModelScope
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.FolderOffer
import app.avoska.engine.ListSource
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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
