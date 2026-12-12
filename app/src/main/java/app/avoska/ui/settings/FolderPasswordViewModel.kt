package app.avoska.ui.settings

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

    private val form = MutableStateFlow(Form(folderId))

    val uiState: StateFlow<FolderPasswordUiState> = combine(engine.status, form, ::state)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), state(engine.status.value, form.value))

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
        // Once the offer is configured, a correction replaces its saved password.
        val configured = before.configuredOffer ?: if (current.forOffer && folder.hasPassword) {
            FolderOffer(folder.id, folder.label, deviceId)
        } else null
        val offer = configured ?: pendingOffer(status, folder.id) ?: before.acceptance.failed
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
        viewModelScope.launch {
            val saved = if (forOffer && configured == null) {
                engine.acceptFolder(checkNotNull(offer), current.password)
            } else {
                engine.setFolderPassword(folder.id, deviceId, current.password)
            }
            if (!saved) {
                form.update {
                    it.copy(
                        checking = false,
                        acceptance = OfferAcceptance(failed = offer.takeIf { forOffer && configured == null }),
                        saveFailed = !forOffer || configured != null,
                    )
                }
                return@launch
            }
            form.update { it.copy(password = "", configuredOffer = offer.takeIf { forOffer }) }
            val result = engine.awaitFolderPassword(folder.id, deviceId)
            form.update {
                it.copy(
                    checking = false, result = result,
                    acceptance = OfferAcceptance(accepted = offer.takeIf { forOffer && result == PasswordCheck.ACCEPTED }),
                )
            }
        }
        return true
    }

    fun consumeAccepted(): FolderOffer? {
        val accepted = form.value.acceptance.accepted
        form.update { it.copy(acceptance = it.acceptance.copy(accepted = null)) }
        return accepted
    }
}
