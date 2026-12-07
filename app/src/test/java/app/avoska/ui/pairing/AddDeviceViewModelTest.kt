package app.avoska.ui.pairing

import app.avoska.engine.AddDeviceResult
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class AddDeviceViewModelTest {
    @Test
    fun anUntrustedDeviceIsAddedAsUntrusted() = runBlocking {
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false)
        val viewModel = AddDeviceViewModel(engine)
        viewModel.setUntrusted(true)
        viewModel.scan()
        assertTrue("scanning keeps the switch", viewModel.uiState.value.untrusted)
        assertEquals(DemoData.SCANNED_DEVICE_ID, viewModel.add())
        assertTrue(engine.status.value.devices.single { it.id == DemoData.SCANNED_DEVICE_ID }.untrusted)
    }

    @Test
    fun offlineAndOwnIdRefusalsStayOnAddDevice() = runBlocking {
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false)
        val model = AddDeviceViewModel(engine)
        engine.setOffline(true)
        model.onInput(DemoData.SCANNED_DEVICE_ID)
        assertNull(model.add())
        assertEquals(AddDeviceResult.Offline, model.uiState.value.refusal)
        model.onInput(DemoData.THIS_DEVICE_ID)
        assertNull(model.add())
        assertEquals(AddDeviceResult.Offline, model.uiState.value.refusal)
        assertNull(engine.status.value.awaitedDeviceId)

        engine.setOffline(false)
        assertNull(model.add())
        assertEquals(AddDeviceResult.OwnId, model.uiState.value.refusal)
        assertNull(engine.status.value.awaitedDeviceId)
    }
}
