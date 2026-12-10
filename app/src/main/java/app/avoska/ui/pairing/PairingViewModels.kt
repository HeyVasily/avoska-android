package app.avoska.ui.pairing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.avoska.engine.AddDeviceResult
import app.avoska.engine.DemoData
import app.avoska.engine.Device
import app.avoska.engine.DeviceIds
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.ListSource
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AddDeviceUiState(
    val input: String = "",
    val invalid: Boolean = false,
    val scannedDemo: Boolean = false,
    val adding: Boolean = false,
    val addedId: String? = null,
    val refusal: AddDeviceResult? = null,
    /** Flow 1: the device stores folders encrypted; their folder password is asked when they are accepted. */
    val untrusted: Boolean = false,
)

/** Flow 1, step 1: enter a device ID by scanning or pasting it. */
class AddDeviceViewModel(private val engine: SyncEngine) : ViewModel() {
    private val state = MutableStateFlow(AddDeviceUiState())
    val uiState: StateFlow<AddDeviceUiState> = state.asStateFlow()

    fun onInput(text: String) = state.update { it.copy(input = text, invalid = false, refusal = null) }

    /** There is no camera scanner yet: the demo fills in an example ID instead. */
    fun scan() = state.update { it.copy(input = DemoData.SCANNED_DEVICE_ID, invalid = false, scannedDemo = true, refusal = null) }

    fun setUntrusted(untrusted: Boolean) = state.update { it.copy(untrusted = untrusted, refusal = null) }

    fun scanMessageShown() = state.update { it.copy(scannedDemo = false) }

    fun add() {
        val submission = state.value
        if (submission.adding || submission.addedId != null) return
        val id = DeviceIds.normalize(submission.input)
        if (id == null) {
            state.update { it.copy(invalid = true) }
            return
        }
        state.update { it.copy(adding = true, refusal = null) }
        viewModelScope.launch {
            if (submission.refusal == AddDeviceResult.EngineUnavailable) engine.retryEngineStart()
            val result = engine.addDevice(id, submission.untrusted)
            state.update {
                it.copy(
                    adding = false,
                    addedId = id.takeIf { result == AddDeviceResult.Added },
                    refusal = result.takeUnless { it == AddDeviceResult.Added },
                )
            }
        }
    }

    fun consumeAdded(): String? = state.getAndUpdate { it.copy(addedId = null) }.addedId
}

data class ConnectFolderUiState(
    val device: Device?,
    val offers: List<FolderOffer>,
    val phoneName: String,
    val phoneId: String,
    val acceptance: OfferAcceptance = OfferAcceptance(),
    val devices: List<Device> = emptyList(),
    val removal: DeviceRemoval = DeviceRemoval(),
    val canUseAnotherId: Boolean = false,
)

data class DeviceRemoval(
    val running: Boolean = false,
    val failed: Boolean = false,
    val removed: Boolean = false,
)

data class OfferAcceptance(
    val accepting: Boolean = false,
    val failed: FolderOffer? = null,
    val accepted: FolderOffer? = null,
)

/** Flow 1, steps 2 and 3: wait for the device [deviceId], then accept a folder it offers. */
class ConnectFolderViewModel(
    private val engine: SyncEngine,
    private val deviceId: String,
) : ViewModel() {
    private val acceptance = MutableStateFlow(OfferAcceptance())
    private val removal = MutableStateFlow(DeviceRemoval())
    val uiState: StateFlow<ConnectFolderUiState> = combine(engine.status, acceptance, removal, ::stateFor)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), stateFor(engine.status.value, acceptance.value, removal.value))

    private fun stateFor(status: EngineStatus, attempt: OfferAcceptance, removal: DeviceRemoval) = ConnectFolderUiState(
        device = status.devices.firstOrNull { it.id == deviceId },
        offers = status.pendingOffers,
        devices = status.devices,
        phoneName = status.thisDeviceName,
        phoneId = status.thisDeviceId,
        acceptance = attempt,
        removal = removal,
        canUseAnotherId = canRemove(status, attempt, removal),
    )

    private fun canRemove(status: EngineStatus, attempt: OfferAcceptance, removal: DeviceRemoval): Boolean =
        status.listSource == ListSource.LIVE && !attempt.accepting && !removal.running && !removal.removed

    fun useAnotherId() {
        if (!canRemove(engine.status.value, acceptance.value, removal.value)) return
        removal.value = DeviceRemoval(running = true)
        viewModelScope.launch {
            val removed = engine.removeDevice(deviceId)
            removal.value = DeviceRemoval(failed = !removed, removed = removed)
        }
    }

    fun accept(offer: FolderOffer) {
        if (acceptance.value.accepting || removal.value.running || removal.value.removed) return
        acceptance.value = OfferAcceptance(accepting = true)
        viewModelScope.launch {
            if (!engine.acceptFolder(offer)) acceptance.value = OfferAcceptance(failed = offer)
        }
    }

    fun retryAcceptance() {
        acceptance.value.failed?.let(::accept)
    }

    fun ignore(offer: FolderOffer) {
        if (removal.value.running || removal.value.removed) return
        acceptance.update { attempt ->
            val failed = attempt.failed
            if (failed?.folderId == offer.folderId && failed.deviceId == offer.deviceId) attempt.copy(failed = null)
            else attempt
        }
        engine.ignoreFolder(offer)
    }
}
