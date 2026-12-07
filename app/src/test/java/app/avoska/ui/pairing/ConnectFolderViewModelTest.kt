package app.avoska.ui.pairing

import androidx.lifecycle.viewModelScope
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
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
            assertEquals(engine.status.value.thisDeviceId.substringBefore('-'), restored.uiState.value.phoneShortId)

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
}
