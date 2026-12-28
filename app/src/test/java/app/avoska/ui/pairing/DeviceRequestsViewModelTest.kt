package app.avoska.ui.pairing

import androidx.lifecycle.viewModelScope
import app.avoska.engine.AddDeviceResult
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.PendingDevice
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceRequestsViewModelTest {
    @Test
    fun failuresCanBeRepeatedAndOnlyAConfirmedAddIsPassedOn() = runTest {
        val request = PendingDevice(DemoData.SCANNED_DEVICE_ID, "Computer")
        val demo = DemoSyncEngine(backgroundScope, initial = DemoData.initialState().copy(pendingDevices = listOf(request)))
        val engine = object : SyncEngine by demo {
            var saves = false
            override suspend fun addDevice(deviceId: String, untrusted: Boolean): AddDeviceResult =
                if (saves) demo.addDevice(deviceId, untrusted) else AddDeviceResult.Failed
            override suspend fun ignoreDevice(deviceId: String): Boolean = saves && demo.ignoreDevice(deviceId)
        }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val model = DeviceRequestsViewModel(engine)
        try {
            model.respond(request, add = false)
            runCurrent()
            assertEquals(request, model.actions.value.failures[request.id])
            model.respond(request, add = true)
            runCurrent()
            assertEquals(request, model.actions.value.failures[request.id])
            assertNull(model.actions.value.addedId)

            engine.saves = true
            model.respond(request, add = true)
            runCurrent()
            assertEquals(request.id, model.actions.value.addedId)
            demo.connectPendingDevices()
            val device = model.status.value.devices.single { it.id == request.id }
            assertEquals(request.name, device.name)
            assertTrue(device.connected)
            assertEquals(DemoData.OFFERED_FOLDER_LABEL, model.status.value.pendingOffers.single { it.deviceId == request.id }.label)
            assertEquals(emptyList<PendingDevice>(), model.status.value.pendingDevices)
            model.consumeAdded()
            assertNull(model.actions.value.addedId)
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aRequestWhoseAnswerWasNotSavedKeepsItsPlace() {
        val (first, second, third) = listOf("AAA", "BBB", "CCC").map { PendingDevice(it, "Computer $it") }
        val listed = DemoData.initialState().copy(pendingDevices = listOf(first, second, third)).let { DemoSyncEngine(CoroutineScope(Job()), initial = it).status.value }
        val failed = DeviceRequestAction(failures = mapOf(first.id to first))
        assertEquals(listOf(first, second, third), shownRequests(listed, failed))
        // Syncthing saved the answer and its reply was lost.
        assertEquals(listOf(first, second, third), shownRequests(listed.copy(pendingDevices = listOf(second, third)), failed))
    }

    @Test
    fun ignoringRemovesTheRequest() = runTest {
        val request = PendingDevice(DemoData.SCANNED_DEVICE_ID, "Computer")
        val demo = DemoSyncEngine(backgroundScope, initial = DemoData.initialState().copy(pendingDevices = listOf(request)))
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val model = DeviceRequestsViewModel(demo)
        try {
            model.respond(request, add = false)
            runCurrent()
            assertEquals(emptyList<PendingDevice>(), model.status.value.pendingDevices)
            assertEquals(DeviceRequestAction(), model.actions.value)
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }
}
