package app.avoska.ui.pairing

import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AddDeviceViewModelTest {
    @Test
    fun anUntrustedDeviceIsAddedAsUntrusted() {
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false)
        val viewModel = AddDeviceViewModel(engine)
        viewModel.setUntrusted(true)
        viewModel.scan()
        assertTrue("scanning keeps the switch", viewModel.uiState.value.untrusted)
        assertEquals(DemoData.SCANNED_DEVICE_ID, viewModel.add())
        assertTrue(engine.status.value.devices.single { it.id == DemoData.SCANNED_DEVICE_ID }.untrusted)
    }
}
