package app.avoska.ui.pairing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.avoska.engine.AddDeviceResult
import app.avoska.engine.AutomaticFolderAcceptResult
import app.avoska.engine.Connection
import app.avoska.engine.Device
import app.avoska.engine.DeviceIds
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.ListSource
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class DeviceIdInputError { INVALID, MULTIPLE_IDS }

data class AddDeviceUiState(
    val input: String = "",
    val inputError: DeviceIdInputError? = null,
    val adding: Boolean = false,
    val addedId: String? = null,
    val refusal: AddDeviceResult? = null,
    /** Flow 1: the device stores folders encrypted; their folder password is asked when they are accepted. */
    val untrusted: Boolean = false,
    val nearbyIds: List<String> = emptyList(),
)

/** Flow 1, step 1: enter a device ID by scanning or pasting it. */
class AddDeviceViewModel(private val engine: SyncEngine) : ViewModel() {
    private val state = MutableStateFlow(AddDeviceUiState())
    val uiState: StateFlow<AddDeviceUiState> = state.asStateFlow()

    suspend fun watchNearbyDevices() {
        while (true) {
            val heard = engine.discoveryDeviceIds()
            val status = engine.status.value
            val known = status.devices.mapTo(mutableSetOf(status.thisDeviceId)) { it.id }
            val nearby = heard.asSequence().filterNot { it in known }.distinct().take(5).toList()
            state.update { it.copy(nearbyIds = nearby) }
            delay(2_000)
        }
    }

    fun onInput(text: String) = state.update { it.copy(input = text, inputError = null, refusal = null) }

    fun onScannedId(id: String) {
        onInput(id)
        add()
    }

    fun setUntrusted(untrusted: Boolean) = state.update { it.copy(untrusted = untrusted, refusal = null) }

    fun add() {
        val submission = state.value
        if (submission.adding || submission.addedId != null) return
        val ids = DeviceIds.extract(submission.input)
        if (ids.isEmpty()) {
            state.update { it.copy(inputError = DeviceIdInputError.INVALID) }
            return
        }
        val phoneId = engine.status.value.thisDeviceId
        val waitsForPhoneId = phoneId.isEmpty() && ids.size == 2
        if (!waitsForPhoneId && (ids - phoneId).size > 1) {
            state.update { it.copy(inputError = DeviceIdInputError.MULTIPLE_IDS, refusal = null) }
            return
        }
        state.update { it.copy(adding = true, inputError = null, refusal = null) }
        viewModelScope.launch {
            if (submission.refusal == AddDeviceResult.EngineUnavailable) engine.retryEngineStart()
            val status = if (waitsForPhoneId) {
                engine.status.first { it.thisDeviceId.isNotEmpty() || it.connection != Connection.Connecting }
            } else engine.status.value
            // A bare own ID still goes through the engine's existing refusal path.
            val id = ids.singleOrNull() ?: (ids - status.thisDeviceId).singleOrNull()
            val inputError = DeviceIdInputError.MULTIPLE_IDS.takeIf { id == null && status.thisDeviceId.isNotEmpty() }
            val result = when {
                id != null -> engine.addDevice(id, submission.untrusted)
                inputError != null -> null
                status.connection == Connection.Disabled -> AddDeviceResult.Offline
                else -> AddDeviceResult.EngineUnavailable
            }
            state.update {
                it.copy(
                    adding = false,
                    inputError = inputError,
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
    private val firstLaunch: Boolean = true,
) : ViewModel() {
    private val acceptance = MutableStateFlow(OfferAcceptance())
    private val removal = MutableStateFlow(DeviceRemoval())
    private val rejectedAt = MutableStateFlow(-1L)
    private val ignoredOffers = mutableSetOf<Pair<String, String>>()
    val uiState: StateFlow<ConnectFolderUiState> = combine(engine.status, acceptance, removal, ::stateFor)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), stateFor(engine.status.value, acceptance.value, removal.value))

    init {
        viewModelScope.launch {
            engine.status.collect { status -> acceptance.update { it.withCurrentFailure(status) } }
        }
    }

    private fun OfferAcceptance.withCurrentFailure(status: EngineStatus): OfferAcceptance =
        if (failed != null && status.listSource == ListSource.LIVE && failed !in status.pendingOffers) copy(failed = null)
        else this

    private fun stateFor(status: EngineStatus, attempt: OfferAcceptance, removal: DeviceRemoval) = ConnectFolderUiState(
        device = status.devices.firstOrNull { it.id == deviceId },
        offers = if (firstLaunch) status.pendingOffers else status.pendingOffers.filter { offer ->
            offer.deviceId == deviceId && status.folders.none { it.id == offer.folderId && deviceId in it.deviceIds }
        },
        devices = status.devices,
        phoneName = status.thisDeviceName,
        phoneId = status.thisDeviceId,
        acceptance = attempt.withCurrentFailure(status),
        removal = removal,
        canUseAnotherId = canRemove(status, attempt, removal),
    )

    private fun canRemove(status: EngineStatus, attempt: OfferAcceptance, removal: DeviceRemoval): Boolean =
        status.listSource == ListSource.LIVE && !attempt.accepting && !removal.running && !removal.removed

    suspend fun autoAcceptWhileWaiting() {
        combine(engine.status, acceptance, removal, rejectedAt, ::automaticCandidate)
            .distinctUntilChanged().collectLatest { candidate ->
                if (candidate == null) return@collectLatest
                delay(1_000L)
                if (candidate == automaticCandidate(engine.status.value, acceptance.value, removal.value, rejectedAt.value)) {
                    startAccept(candidate.offer, automatic = true)
                }
            }
    }

    private data class AutomaticCandidate(val offer: FolderOffer, val rejectedAt: Long)

    private fun automaticCandidate(
        status: EngineStatus,
        attempt: OfferAcceptance,
        removal: DeviceRemoval,
        rejectedAt: Long,
    ): AutomaticCandidate? {
        if (status.offerRefresh <= rejectedAt) return null
        if (!canRemove(status, attempt, removal) || removal.failed || status.folders.isNotEmpty()) return null
        if (status.devices.none { it.id == deviceId && it.connected && !it.untrusted }) return null
        return status.pendingOffers.singleOrNull { it.deviceId == deviceId }?.takeIf {
            it != attempt.failed && !it.remoteEncrypted && !it.receiveEncrypted && it.folderId !in status.removedFolders &&
                (it.folderId to it.deviceId) !in ignoredOffers
        }?.let { AutomaticCandidate(it, rejectedAt) }
    }

    fun useAnotherId() {
        if (!canRemove(engine.status.value, acceptance.value, removal.value)) return
        removal.value = DeviceRemoval(running = true)
        viewModelScope.launch {
            val removed = engine.removeDevice(deviceId)
            removal.value = DeviceRemoval(failed = !removed, removed = removed)
        }
    }

    fun accept(offer: FolderOffer) = startAccept(offer, automatic = false)

    private fun startAccept(offer: FolderOffer, automatic: Boolean) {
        if (acceptance.value.accepting || removal.value.running || removal.value.removed) return
        acceptance.value = OfferAcceptance(accepting = true)
        viewModelScope.launch {
            val result = if (automatic) engine.acceptFolderAutomatically(offer)
            else if (engine.acceptFolder(offer)) AutomaticFolderAcceptResult.Accepted
            else AutomaticFolderAcceptResult.Failed
            acceptance.value = when (result) {
                AutomaticFolderAcceptResult.Accepted -> OfferAcceptance(accepting = firstLaunch)
                AutomaticFolderAcceptResult.Failed -> OfferAcceptance(failed = offer).withCurrentFailure(engine.status.value)
                is AutomaticFolderAcceptResult.OfferChanged -> {
                    rejectedAt.value = result.offerRefresh
                    OfferAcceptance()
                }
            }
        }
    }

    fun retryAcceptance() {
        acceptance.value.withCurrentFailure(engine.status.value).failed?.let(::accept)
    }

    fun ignore(offer: FolderOffer) {
        if (acceptance.value.accepting || removal.value.running || removal.value.removed) return
        ignoredOffers += offer.folderId to offer.deviceId
        acceptance.update { attempt ->
            val failed = attempt.failed
            if (failed?.folderId == offer.folderId && failed.deviceId == offer.deviceId) attempt.copy(failed = null)
            else attempt
        }
        engine.ignoreFolder(offer)
    }
}
