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

data class FolderPasswordUiState(
    val deviceName: String,
    val folderLabel: String,
    val connected: Boolean,
    /** The result for this device; shown only once a password was saved here or a problem is known. */
    val check: PasswordCheck?,
    /** What is typed. The stored password is never shown again: typing replaces it. */
    val password: String = "",
    val reveal: Boolean = false,
    /** Accepting an offer: Save accepts the folder with the password. */
    val forOffer: Boolean,
)

/**
 * Flow 1 and flow 9, Folder password: the password of [folderId] for the untrusted device
 * [deviceId]. With [forOffer], Save accepts the device's offer of the folder; otherwise it
 * replaces the password, and the screen follows Syncthing's check.
 */
class FolderPasswordViewModel(
    private val engine: SyncEngine,
    private val folderId: String,
    private val deviceId: String,
    private val forOffer: Boolean,
) : ViewModel() {
    private data class Form(val password: String = "", val reveal: Boolean = false)

    private val form = MutableStateFlow(Form())

    val uiState: StateFlow<FolderPasswordUiState> = combine(engine.status, form, ::state)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), state(engine.status.value, form.value))

    private fun state(status: EngineStatus, f: Form): FolderPasswordUiState {
        val device = status.devices.firstOrNull { it.id == deviceId }
        val label = status.folders.firstOrNull { it.id == folderId }?.label
            ?: status.pendingOffers.firstOrNull { it.folderId == folderId && it.deviceId == deviceId }?.label
            ?: folderId
        return FolderPasswordUiState(
            deviceName = device?.name ?: deviceId.substringBefore('-'),
            folderLabel = label,
            connected = device?.connected == true,
            check = device?.password.takeUnless { forOffer },
            password = f.password,
            reveal = f.reveal,
            forOffer = forOffer,
        )
    }

    fun onPassword(text: String) = form.update { it.copy(password = text) }

    fun toggleReveal() = form.update { it.copy(reveal = !it.reveal) }

    /** Saves the typed password; returns false when there is none. */
    fun save(): Boolean {
        val password = form.value.password
        if (password.isEmpty()) return false
        if (forOffer) {
            val offer = engine.status.value.pendingOffers.firstOrNull { it.folderId == folderId && it.deviceId == deviceId }
                ?: return false
            engine.acceptFolder(offer, password)
        } else {
            engine.setFolderPassword(folderId, deviceId, password)
        }
        form.update { Form() }
        return true
    }
}
