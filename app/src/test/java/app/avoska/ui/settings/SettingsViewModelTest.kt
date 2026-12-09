package app.avoska.ui.settings

import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    @Test
    fun settingsRequiresConfirmationAndKeepsAFailedDeviceRemovalOpen() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val engine = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val model = SettingsViewModel(engine, AppSettings())
        try {
            val folder = SettingsItem.Folder(DemoData.FOLDER_ID)
            model.openItem(folder)
            model.confirmRemove()
            assertTrue(engine.status.value.folders.any { it.id == folder.id })
            model.askRemove()
            model.cancelRemove()
            assertFalse(model.sheet.value!!.confirming)
            model.askRemove()
            model.confirmRemove()
            assertFalse(engine.status.value.folders.any { it.id == folder.id })
            assertNull(model.sheet.value)

            val device = SettingsItem.Device(DemoData.HOME_PC_ID)
            engine.setOffline(true)
            model.openItem(device)
            model.askRemove()
            model.confirmRemove()
            runCurrent()
            assertEquals(device, model.sheet.value!!.item)
            assertEquals(R.string.remove_device_failed, model.sheet.value!!.error)
            engine.setOffline(false)
            model.askRemove()
            model.confirmRemove()
            runCurrent()
            assertNull(model.sheet.value)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
