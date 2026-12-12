package app.avoska.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.avoska.engine.EngineStatus
import app.avoska.engine.PasswordCheck
import app.avoska.engine.SyncEngine
import app.avoska.engine.FolderOffer
import app.avoska.ui.pairing.OfferAcceptance
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A folder shared with the device; [hasPassword] when it is shared under a folder password. */
data class FolderChoice(val id: String, val label: String, val hasPassword: Boolean)

data class FolderPasswordUiState(
    val deviceName: String,
    /** The folder the password is for; null until the user picks one. */
    val folder: FolderChoice?,
    /**
     * The folders to pick from when opened from a device: Syncthing's result is per device, not
     * per folder, so the user chooses. Empty when accepting an offer.
     */
    val choices: List<FolderChoice>,
    /** The device’s result for the most recent submission. */
    val check: PasswordCheck?,
    /** What is typed. The stored password is never shown again: typing replaces it. */
    val password: String = "",
    val reveal: Boolean = false,
    /** Accepting an offer: Save accepts the folder with the password. */
    val forOffer: Boolean,
    val acceptance: OfferAcceptance = OfferAcceptance(),
    val offerUnavailable: Boolean = false,
    val saveFailed: Boolean = false,
    val checking: Boolean = false,
) {
    val canSave: Boolean get() = password.isNotEmpty() && folder != null && !checking && acceptance.accepted == null
}

/**
 * Flow 1 and flow 9, Folder password, for the device [deviceId]. With [forOffer], Save accepts
 * the device's offer of [folderId] with the password. Otherwise it replaces the password of the
 * chosen folder, [folderId] if not empty, and the screen follows Syncthing's check.
 */
class FolderPasswordViewModel(
    private val engine: SyncEngine,
    folderId: String,
    private val deviceId: String,
    private val forOffer: Boolean,
    private val savedState: SavedStateHandle = SavedStateHandle(),
) : ViewModel() {
    private data class Form(
        val folderId: String,
        val password: String = "",
        val reveal: Boolean = false,
        val acceptance: OfferAcceptance = OfferAcceptance(),
        val offerUnavailable: Boolean = false,
        val checking: Boolean = false,
        val saveFailed: Boolean = false,
        val result: PasswordCheck? = null,
        val configuredOffer: FolderOffer? = null,
    )

    private enum class Phase { CHECKING, CORRECTING }

    private val restored = savedState.get<ArrayList<String>>(SUBMISSION)?.let { (id, peer, label, phase) ->
        if (peer == deviceId && (folderId.isEmpty() || id == folderId)) {
            FolderOffer(id, label, peer) to Phase.valueOf(phase)
        } else null
    }
    private val form = MutableStateFlow(
        Form(
            folderId = restored?.first?.folderId ?: folderId,
            checking = restored?.second == Phase.CHECKING,
            configuredOffer = restored?.first?.takeIf { forOffer },
        ),
    )

    val uiState: StateFlow<FolderPasswordUiState> = combine(engine.status, form, ::state)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), state(engine.status.value, form.value))

    init {
        restored?.takeIf { it.second == Phase.CHECKING }?.first?.let { submission ->
            viewModelScope.launch { observePassword(submission) }
        }
    }

    private fun choices(status: EngineStatus): List<FolderChoice> = status.folders.filter { deviceId in it.deviceIds }
        .map { FolderChoice(it.id, it.label, deviceId in it.passwordDeviceIds) }

    private fun state(status: EngineStatus, f: Form): FolderPasswordUiState {
        val device = status.devices.firstOrNull { it.id == deviceId }
        val choices = if (forOffer) emptyList() else choices(status)
        val folder = if (forOffer) {
            val offer = f.configuredOffer ?: pendingOffer(status, f.folderId) ?: f.acceptance.failed
            val shared = choices(status).firstOrNull { it.id == f.folderId && it.hasPassword }
            shared ?: FolderChoice(f.folderId, offer?.label ?: f.folderId, hasPassword = false)
        } else {
            choices.firstOrNull { it.id == f.folderId } ?: choices.singleOrNull()
        }
        return FolderPasswordUiState(
            deviceName = device?.name ?: deviceId.substringBefore('-'),
            folder = folder,
            choices = choices,
            check = when {
                f.checking -> PasswordCheck.CHECKING
                f.result != null -> f.result
                f.saveFailed -> null
                forOffer && folder?.hasPassword != true -> null
                else -> device?.password
            },
            password = f.password,
            reveal = f.reveal,
            forOffer = forOffer,
            acceptance = f.acceptance,
            offerUnavailable = f.offerUnavailable,
            saveFailed = f.saveFailed,
            checking = f.checking,
        )
    }

    private fun pendingOffer(status: EngineStatus, folderId: String): FolderOffer? =
        status.pendingOffers.firstOrNull { it.folderId == folderId && it.deviceId == deviceId }

    fun selectFolder(folderId: String) = form.update {
        if (it.checking) it else it.copy(folderId = folderId, result = null, saveFailed = false)
    }

    fun onPassword(text: String) = form.update { it.copy(password = text) }

    fun toggleReveal() = form.update { it.copy(reveal = !it.reveal) }

    /** Submits the typed password when a folder and password are present. */
    fun save(): Boolean {
        val status = engine.status.value
        val before = form.value
        val current = state(status, before)
        val folder = current.folder ?: return false
        if (!current.canSave) return false
        // A published password can belong to a partially accepted offer. Only a successful
        // acceptance switches subsequent submissions to the password setter.
        val configured = before.configuredOffer
        val offer = configured ?: before.acceptance.failed ?: pendingOffer(status, folder.id)
            ?: FolderOffer(folder.id, folder.label, deviceId).takeIf { forOffer && folder.hasPassword }
        if (forOffer && offer == null) {
            form.update { it.copy(offerUnavailable = true) }
            return false
        }
        form.update {
            it.copy(
                folderId = folder.id, checking = true, reveal = false, result = null,
                acceptance = OfferAcceptance(), offerUnavailable = false, saveFailed = false,
            )
        }
        val accepting = forOffer && configured == null
        val write = if (accepting) null else engine.setFolderPassword(folder.id, deviceId, current.password)
        viewModelScope.launch {
            val saved = write?.await() ?: engine.acceptFolder(checkNotNull(offer), current.password)
            if (!saved) {
                form.update {
                    it.copy(
                        checking = false,
                        acceptance = OfferAcceptance(failed = offer.takeIf { accepting }),
                        saveFailed = !accepting,
                    )
                }
                return@launch
            }
            val submission = offer ?: FolderOffer(folder.id, folder.label, deviceId)
            rememberSubmission(submission, Phase.CHECKING)
            form.update { it.copy(password = "", configuredOffer = submission.takeIf { forOffer }) }
            observePassword(submission)
        }
        return true
    }

    private suspend fun observePassword(submission: FolderOffer) {
        val result = engine.awaitFolderPassword(submission.folderId, submission.deviceId)
        if (!forOffer) savedState.remove<ArrayList<String>>(SUBMISSION)
        else if (result != PasswordCheck.ACCEPTED) rememberSubmission(submission, Phase.CORRECTING)
        form.update {
            it.copy(
                checking = false, result = result,
                acceptance = OfferAcceptance(accepted = submission.takeIf { forOffer && result == PasswordCheck.ACCEPTED }),
            )
        }
    }

    private fun rememberSubmission(submission: FolderOffer, phase: Phase) {
        savedState[SUBMISSION] = arrayListOf(submission.folderId, submission.deviceId, submission.label, phase.name)
    }

    fun consumeAccepted(): FolderOffer? {
        val accepted = form.value.acceptance.accepted ?: return null
        savedState.remove<ArrayList<String>>(SUBMISSION)
        form.update { it.copy(acceptance = it.acceptance.copy(accepted = null)) }
        return accepted
    }

    private companion object {
        const val SUBMISSION = "passwordSubmission"
    }
}
