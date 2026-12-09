package app.avoska.ui.settings

import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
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
    fun failedFolderJournalWriteKeepsTheFolderAndExplainsThatNothingWasRemoved() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val engine = object : SyncEngine by demo {
            override fun removeFolder(folderId: String) = false
        }
        val model = SettingsViewModel(engine, AppSettings())
        try {
            val item = SettingsItem.Folder(DemoData.FOLDER_ID)
            model.openItem(item)
            model.askRemove()
            model.confirmRemove()
            assertEquals(item, model.sheet.value!!.item)
            assertEquals(R.string.remove_folder_not_saved, model.sheet.value!!.error)
            assertTrue(engine.status.value.folders.any { it.id == item.id })
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun settingsRequiresConfirmationUntilTheEngineOffersRetry() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val device = SettingsItem.Device(DemoData.HOME_PC_ID)
        val engine = object : SyncEngine by demo {
            override val status = MutableStateFlow(demo.status.value)
            var attempts = 0

            override suspend fun removeDevice(deviceId: String): Boolean {
                attempts++
                return deviceId in status.value.failedDeviceRemovals
            }
        }
        val model = SettingsViewModel(engine, AppSettings())
        try {
            model.openItem(device)
            model.confirmRemove()
            runCurrent()
            assertEquals(0, engine.attempts)
            model.askRemove()
            model.cancelRemove()
            assertFalse(model.sheet.value!!.confirming)
            model.askRemove()
            model.confirmRemove()
            runCurrent()
            assertEquals(device, model.sheet.value!!.item)
            assertEquals(R.string.remove_device_failed, model.sheet.value!!.error)

            model.retryDeviceRemoval()
            runCurrent()
            assertEquals(1, engine.attempts)
            model.askRemove()
            assertTrue(model.sheet.value!!.confirming)
            assertNull(model.sheet.value!!.error)

            model.openItem(device)
            engine.status.value = engine.status.value.copy(failedDeviceRemovals = setOf(device.id))
            model.retryDeviceRemoval()
            runCurrent()
            assertEquals(2, engine.attempts)
            assertNull(model.sheet.value)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
