package app.avoska.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.avoska.engine.EngineStatus
import app.avoska.engine.PasswordCheck
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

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
    val connected: Boolean,
    /** The device's result. Not shown while accepting an offer. */
    val check: PasswordCheck?,
    /** What is typed. The stored password is never shown again: typing replaces it. */
    val password: String = "",
    val reveal: Boolean = false,
    /** Accepting an offer: Save accepts the folder with the password. */
    val forOffer: Boolean,
) {
    val canSave: Boolean get() = password.isNotEmpty() && folder != null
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
    private data class Form(val folderId: String, val password: String = "", val reveal: Boolean = false)

    private val form = MutableStateFlow(Form(folderId))

    val uiState: StateFlow<FolderPasswordUiState> = combine(engine.status, form, ::state)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), state(engine.status.value, form.value))

    private fun choices(status: EngineStatus): List<FolderChoice> = status.folders.filter { deviceId in it.deviceIds }
        .map { FolderChoice(it.id, it.label, deviceId in it.passwordDeviceIds) }

    private fun state(status: EngineStatus, f: Form): FolderPasswordUiState {
        val device = status.devices.firstOrNull { it.id == deviceId }
        val choices = if (forOffer) emptyList() else choices(status)
        val folder = if (forOffer) {
            status.pendingOffers.firstOrNull { it.folderId == f.folderId && it.deviceId == deviceId }
                ?.let { FolderChoice(it.folderId, it.label, hasPassword = false) }
                ?: FolderChoice(f.folderId, f.folderId, hasPassword = false)
        } else {
            choices.firstOrNull { it.id == f.folderId } ?: choices.singleOrNull()
        }
        return FolderPasswordUiState(
            deviceName = device?.name ?: deviceId.substringBefore('-'),
            folder = folder,
            choices = choices,
            connected = device?.connected == true,
            check = device?.password.takeUnless { forOffer },
            password = f.password,
            reveal = f.reveal,
            forOffer = forOffer,
        )
    }

    fun selectFolder(folderId: String) = form.update { it.copy(folderId = folderId) }

    fun onPassword(text: String) = form.update { it.copy(password = text) }

    fun toggleReveal() = form.update { it.copy(reveal = !it.reveal) }

    /** Saves the typed password for the chosen folder; returns false when either is missing. */
    fun save(): Boolean {
        val current = state(engine.status.value, form.value)
        val folder = current.folder ?: return false
        if (!current.canSave) return false
        if (forOffer) {
            val offer = engine.status.value.pendingOffers.firstOrNull { it.folderId == folder.id && it.deviceId == deviceId }
                ?: return false
            engine.acceptFolder(offer, current.password)
        } else {
            engine.setFolderPassword(folder.id, deviceId, current.password)
        }
        form.update { it.copy(folderId = folder.id, password = "", reveal = false) }
        return true
    }
}
