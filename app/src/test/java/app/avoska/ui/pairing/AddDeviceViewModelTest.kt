package app.avoska.ui.pairing

import androidx.lifecycle.viewModelScope
import app.avoska.engine.AddDeviceResult
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AddDeviceViewModelTest {
    @Test
    fun nearbyChoicesExcludeOwnAndKnownIdsAndFillWithoutAdding() = runTest {
        val engine = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val choices = listOf(DemoData.SCANNED_DEVICE_ID) + List(5) { "discovered-$it" }
        engine.showNearbyDevices(listOf(DemoData.THIS_DEVICE_ID, DemoData.HOME_PC_ID) + choices)
        val model = AddDeviceViewModel(engine)
        backgroundScope.launch { model.watchNearbyDevices() }
        runCurrent()
        assertEquals(choices.take(5), model.uiState.value.nearbyIds)
        model.onInput(model.uiState.value.nearbyIds.first())
        assertEquals(DemoData.SCANNED_DEVICE_ID, model.uiState.value.input)
        assertNull(model.consumeAdded())
    }

    @Test
    fun scanningAddsTheDeviceWithTheSelectedTrust() = runTest {
        val engine = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val model = AddDeviceViewModel(engine)
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            model.setUntrusted(true)
            model.onScannedId(DemoData.SCANNED_DEVICE_ID)
            runCurrent()
            assertEquals(DemoData.SCANNED_DEVICE_ID, model.consumeAdded())
            assertTrue(engine.status.value.devices.single { it.id == DemoData.SCANNED_DEVICE_ID }.untrusted)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun offlineAndOwnIdRefusalsStayOnAddDevice() = runTest {
        val engine = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val model = AddDeviceViewModel(engine)
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            engine.setOffline(true)
            model.onInput(DemoData.SCANNED_DEVICE_ID)
            model.add()
            runCurrent()
            assertNull(model.consumeAdded())
            assertEquals(AddDeviceResult.Offline, model.uiState.value.refusal)
            model.onInput(DemoData.THIS_DEVICE_ID)
            model.add()
            runCurrent()
            assertNull(model.consumeAdded())
            assertEquals(AddDeviceResult.Offline, model.uiState.value.refusal)

            engine.setOffline(false)
            model.add()
            runCurrent()
            assertNull(model.consumeAdded())
            assertEquals(AddDeviceResult.OwnId, model.uiState.value.refusal)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun addingASharedIdRetainsTheResultAcrossRecollectionAndConsumesItOnce() = runTest {
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val finish = CompletableDeferred<Unit>()
        var attempts = 0
        val engine = object : SyncEngine by demo {
            override suspend fun addDevice(deviceId: String, untrusted: Boolean): AddDeviceResult {
                attempts++
                finish.await()
                return demo.addDevice(deviceId, untrusted)
            }
        }
        val model = AddDeviceViewModel(engine)
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            model.onPaste("In Syncthing choose Add Remote Device and paste this ID\n${DemoData.SCANNED_DEVICE_ID}")
            model.add()
            assertTrue(model.uiState.first().adding)
            // The old collector is gone while the engine completes the write.
            finish.complete(Unit)
            runCurrent()
            assertFalse(model.uiState.first().adding)
            assertEquals(DemoData.SCANNED_DEVICE_ID, model.uiState.first().addedId)
            model.add()
            runCurrent()
            assertEquals(1, attempts)
            assertEquals(DemoData.SCANNED_DEVICE_ID, model.consumeAdded())
            assertNull(model.consumeAdded())
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun pastingTwoDifferentComputerIdsKeepsTheField() = checkPaste(
        "Old computer: ${DemoData.HOME_PC_ID}\nNew computer: ${DemoData.SCANNED_DEVICE_ID}",
        expectedId = null,
    )

    @Test
    fun pastingDashedAndSpacedComputerIdsKeepsTheField() = checkPaste(
        "Old computer: ${DemoData.SCANNED_DEVICE_ID}\nNew computer: ${DemoData.HOME_PC_ID.replace('-', ' ')}",
        expectedId = null,
    )

    @Test
    fun pastingTheSameComputerIdTwiceFillsItOnce() = checkPaste(
        "Device ID: ${DemoData.SCANNED_DEVICE_ID}\nAgain: ${DemoData.SCANNED_DEVICE_ID.lowercase().replace("-", "")}",
        expectedId = DemoData.SCANNED_DEVICE_ID,
    )

    @Test
    fun pastingThisPhoneAndOneComputerFillsTheComputerId() = checkPaste(
        "Phone: ${DemoData.THIS_DEVICE_ID}\nComputer: ${DemoData.SCANNED_DEVICE_ID}",
        expectedId = DemoData.SCANNED_DEVICE_ID,
    )

    @Test
    fun pastingTwoIdsWithUnknownPhoneIdShowsTheMessageImmediately() = checkPaste(
        "Phone: ${DemoData.THIS_DEVICE_ID}\nComputer: ${DemoData.SCANNED_DEVICE_ID}",
        expectedId = null,
        startsWithoutPhoneId = true,
    )

    @Test
    fun pastingWithoutARemoteIdKeepsTheField() {
        checkPaste("No device ID here", expectedId = null)
        checkPaste("${DemoData.THIS_DEVICE_ID.replace('-', ' ')}\nBONSGYY LTMRWAD", expectedId = null)
    }

    @Test
    fun pastingASpacedIdWithAHeadingFillsTheCanonicalId() = checkPaste(
        "Windows Backups\n${DemoData.SCANNED_DEVICE_ID.lowercase().replace('-', ' ')} ",
        expectedId = DemoData.SCANNED_DEVICE_ID,
    )

    private fun checkPaste(input: String, expectedId: String?, startsWithoutPhoneId: Boolean = false) = runTest {
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val running = demo.status.value
        val engine = object : SyncEngine by demo {
            override val status = MutableStateFlow(
                if (startsWithoutPhoneId) running.copy(thisDeviceId = "") else running,
            )
            override suspend fun addDevice(deviceId: String, untrusted: Boolean): AddDeviceResult =
                error("Paste must only fill the field")
        }
        val model = AddDeviceViewModel(engine)
        val previousInput = "Existing field text"
        model.onInput(previousInput)
        model.onPaste(input)
        assertEquals(expectedId ?: previousInput, model.uiState.value.input)
        assertNull(model.consumeAdded())
        assertFalse(model.uiState.value.adding)
        assertEquals(DeviceIdInputError.PASTE_ONE_ID.takeIf { expectedId == null }, model.uiState.value.inputError)
    }

    @Test
    fun addRejectsALabelledId() = checkAdd("Device ID: ${DemoData.SCANNED_DEVICE_ID}", expectedId = null)

    @Test
    fun addRejectsAnIdWithAMarkdownBullet() = checkAdd("- ${DemoData.SCANNED_DEVICE_ID}", expectedId = null)

    @Test
    fun addRejectsAnIdWithATrailingDash() = checkAdd("${DemoData.SCANNED_DEVICE_ID}-", expectedId = null)

    @Test
    fun addAcceptsASpacedId() = checkAdd(
        "  ${DemoData.SCANNED_DEVICE_ID.lowercase().replace('-', ' ')} ",
        expectedId = DemoData.SCANNED_DEVICE_ID,
    )

    @Test
    fun addAcceptsAnUnseparatedId() = checkAdd(
        DemoData.SCANNED_DEVICE_ID.replace("-", ""),
        expectedId = DemoData.SCANNED_DEVICE_ID,
    )

    private fun checkAdd(input: String, expectedId: String?) = runTest {
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val submitted = mutableListOf<String>()
        val engine = object : SyncEngine by demo {
            override suspend fun addDevice(deviceId: String, untrusted: Boolean): AddDeviceResult {
                submitted += deviceId
                return demo.addDevice(deviceId, untrusted)
            }
        }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val model = AddDeviceViewModel(engine)
        try {
            model.onInput(input)
            model.add()
            runCurrent()
            assertEquals(listOfNotNull(expectedId), submitted)
            assertEquals(expectedId, model.consumeAdded())
            assertFalse(model.uiState.value.adding)
            assertEquals(DeviceIdInputError.INVALID.takeIf { expectedId == null }, model.uiState.value.inputError)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun retryStartsTheEngineAgainBeforeSubmittingTheDevice() = runTest {
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        var restarted = false
        val engine = object : SyncEngine by demo {
            override fun retryEngineStart() { restarted = true }
            override suspend fun addDevice(deviceId: String, untrusted: Boolean) =
                if (restarted) demo.addDevice(deviceId, untrusted) else AddDeviceResult.EngineUnavailable
        }
        val model = AddDeviceViewModel(engine)
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            model.onInput(DemoData.SCANNED_DEVICE_ID)
            model.add()
            runCurrent()
            assertEquals(AddDeviceResult.EngineUnavailable, model.uiState.value.refusal)
            model.add()
            runCurrent()
            assertTrue(restarted)
            assertEquals(DemoData.SCANNED_DEVICE_ID, model.consumeAdded())
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
