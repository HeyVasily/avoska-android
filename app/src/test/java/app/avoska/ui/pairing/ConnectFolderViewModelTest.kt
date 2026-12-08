package app.avoska.ui.pairing

import androidx.lifecycle.viewModelScope
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.FolderOffer
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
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
    fun onlyTheAwaitedComputerCanOfferAFolder() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        var model: ConnectFolderViewModel? = null
        try {
            val engine = DemoSyncEngine(backgroundScope, autoAdvance = false)
            engine.addDevice(DemoData.SCANNED_DEVICE_ID)
            engine.connectPendingDevices()
            engine.addDevice(DemoData.THIS_DEVICE_ID.replaceFirstChar { 'Z' })
            val awaited = engine.status.value.awaitedDeviceId!!
            val restored = ConnectFolderViewModel(engine, awaited).also { model = it }
            assertFalse(restored.uiState.value.device!!.connected)
            assertTrue(engine.status.value.pendingOffers.isNotEmpty())
            assertTrue(restored.uiState.value.offers.isEmpty())
            assertEquals("Pixel 8", restored.uiState.value.phoneName)
            assertEquals(engine.status.value.thisDeviceId, restored.uiState.value.phoneId)

            engine.connectPendingDevices()
            val connected = restored.uiState.first { it.offers.isNotEmpty() }
            assertTrue(connected.device!!.connected)
            assertEquals(setOf(awaited), connected.offers.map { it.deviceId }.toSet())
        } finally {
            model?.viewModelScope?.cancel()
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
