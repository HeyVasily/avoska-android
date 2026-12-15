package app.avoska.ui.pairing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.DiagnosticText
import app.avoska.engine.AddDeviceResult
import app.avoska.engine.AutomaticFolderAcceptResult
import app.avoska.engine.Device
import app.avoska.engine.DeviceIds
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.ListSource
import app.avoska.engine.SyncEngine
import app.avoska.ui.UiLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class DeviceIdInputError { INVALID, PASTE_ONE_ID }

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

    fun onPaste(text: String) {
        if (state.value.adding) return
        val id = (DeviceIds.extract(text) - engine.status.value.thisDeviceId).singleOrNull()
        if (id == null) {
            state.update { it.copy(inputError = DeviceIdInputError.PASTE_ONE_ID, refusal = null) }
        } else {
            onInput(id)
        }
    }

    fun onScannedId(id: String) {
        onInput(id)
        add()
    }

    fun setUntrusted(untrusted: Boolean) = state.update { it.copy(untrusted = untrusted, refusal = null) }

    fun add() {
        val submission = state.value
        if (submission.adding || submission.addedId != null) return
        val id = DeviceIds.normalize(submission.input)
        if (id == null) {
            state.update { it.copy(inputError = DeviceIdInputError.INVALID, refusal = null) }
            return
        }
        state.update { it.copy(adding = true, inputError = null, refusal = null) }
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
        combine(engine.status, acceptance, removal, rejectedAt, ::automaticDecision)
            .distinctUntilChanged().collectLatest { decision ->
                decision.skipped?.let { DiagnosticLog.info("Folder from ${DiagnosticText.field(UiLog.shortId(deviceId))} not accepted automatically: $it") }
                val candidate = decision.candidate ?: return@collectLatest
                delay(1_000L)
                if (candidate == automaticCandidate(engine.status.value, acceptance.value, removal.value, rejectedAt.value)) {
                    startAccept(candidate.offer, automatic = true)
                }
            }
    }

    private data class AutomaticCandidate(val offer: FolderOffer, val rejectedAt: Long)

    /** The offer to accept automatically, or why the offers waiting on this screen are not accepted. */
    private data class AutomaticDecision(val candidate: AutomaticCandidate? = null, val skipped: String? = null)

    private fun automaticCandidate(
        status: EngineStatus,
        attempt: OfferAcceptance,
        removal: DeviceRemoval,
        rejectedAt: Long,
    ): AutomaticCandidate? = automaticDecision(status, attempt, removal, rejectedAt).candidate

    private fun automaticDecision(
        status: EngineStatus,
        attempt: OfferAcceptance,
        removal: DeviceRemoval,
        rejectedAt: Long,
    ): AutomaticDecision {
        if (status.pendingOffers.isEmpty()) return AutomaticDecision()
        val offers = status.pendingOffers.filter { it.deviceId == deviceId }
        val device = status.devices.firstOrNull { it.id == deviceId }
        val offer = offers.singleOrNull()
        val skipped = when {
            offers.isEmpty() -> "offers only from other computers"
            status.offerRefresh <= rejectedAt -> "the offer changed during the last attempt"
            status.listSource != ListSource.LIVE -> "configuration not loaded"
            attempt.accepting -> "an acceptance is running"
            removal.running || removal.removed -> "the computer is being removed"
            removal.failed -> "removing the computer failed"
            status.folders.isNotEmpty() -> "a folder is configured"
            device == null -> "the computer is not configured"
            !device.connected -> "the computer is not connected"
            device.untrusted -> "the computer is untrusted"
            offer == null -> "${offers.size} offers"
            offer == attempt.failed -> "the last attempt failed"
            offer.remoteEncrypted -> "the computer holds the folder encrypted"
            offer.receiveEncrypted -> "the computer would store the phone's copy encrypted"
            offer.folderId in status.removedFolders -> "the folder was removed before"
            (offer.folderId to offer.deviceId) in ignoredOffers -> "the offer was ignored"
            else -> null
        }
        return if (skipped != null || offer == null) AutomaticDecision(skipped = skipped)
        else AutomaticDecision(candidate = AutomaticCandidate(offer, rejectedAt))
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
