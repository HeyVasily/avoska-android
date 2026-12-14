package app.avoska.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.avoska.engine.Connection
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.FolderPasswordRestore
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class FolderChoice(val id: String, val label: String, val hasPassword: Boolean)

enum class PasswordFormOperation {
    EDITING, SAVING, SAVED, RETRY, RESTORING, READ_FAILED, UNAVAILABLE;

    val acceptsInput: Boolean get() = this == EDITING || this == SAVED || this == RETRY
}

data class FolderPasswordUiState(
    val deviceName: String,
    val folder: FolderChoice?,
    val choices: List<FolderChoice>,
    val connection: Connection,
    val password: String,
    val reveal: Boolean,
    val forOffer: Boolean,
    val operation: PasswordFormOperation,
    val accepted: FolderOffer?,
    /** An offer form has the computer's current offer, or its own submitted one, to accept. */
    val offerAvailable: Boolean = true,
) {
    val canEdit: Boolean get() = operation.acceptsInput && accepted == null
    val canEditPassword: Boolean get() = canEdit && folder != null
    val canSave: Boolean get() = canEditPassword && password.isNotEmpty() && offerAvailable
}

/** Saves an existing folder password or completes the setup of an encrypted offer. */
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
        val operation: PasswordFormOperation = PasswordFormOperation.EDITING,
        val offer: FolderOffer? = null,
        val accepted: FolderOffer? = null,
    )

    private val restoredId = savedState.get<ArrayList<String>>(SUBMISSION)?.let { fields ->
        val id = fields.getOrNull(0)?.takeIf { it.isNotEmpty() && (!forOffer || it == folderId) }
        val interrupted = when (fields.size) {
            3 -> fields[2] == SUBMITTING
            4 -> fields[3] in setOf("CHECKING", "CORRECTING")
            else -> false
        }
        id?.takeIf { interrupted && fields.getOrNull(1) == deviceId }
    }
    private val form = MutableStateFlow(
        Form(restoredId ?: folderId, operation = if (restoredId == null) PasswordFormOperation.EDITING else PasswordFormOperation.RESTORING),
    )

    val uiState: StateFlow<FolderPasswordUiState> = combine(engine.status, form, ::state)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), state(engine.status.value, form.value))

    init {
        if (restoredId != null) {
            rememberSubmission(restoredId)
            restore(restoredId)
        }
        if (!forOffer) viewModelScope.launch {
            engine.status.collect { status ->
                form.update { current ->
                    if (current.password.isNotEmpty() && !hasShare(status, current.folderId)) {
                        current.copy(password = "", reveal = false)
                    } else current
                }
            }
        }
    }

    private fun hasShare(status: EngineStatus, folderId: String): Boolean =
        status.folders.any { it.id == folderId && deviceId in it.deviceIds }

    private fun state(status: EngineStatus, f: Form): FolderPasswordUiState {
        val device = status.devices.firstOrNull { it.id == deviceId }
        val choices = status.folders.filter { deviceId in it.deviceIds }.map {
            FolderChoice(it.id, it.label, deviceId in it.passwordDeviceIds)
        }
        val selected = choices.firstOrNull { it.id == f.folderId }
        val offer = if (forOffer) f.offer ?: pendingOffer(status, f.folderId) else null
        val folder = if (forOffer) {
            selected ?: FolderChoice(f.folderId, offer?.label ?: f.folderId, hasPassword = false)
        } else if (f.folderId.isEmpty()) choices.singleOrNull() else selected
        return FolderPasswordUiState(
            device?.name ?: deviceId.substringBefore('-'), folder, if (forOffer) emptyList() else choices,
            status.connection, f.password.takeIf { folder != null }.orEmpty(), f.reveal, forOffer, f.operation, f.accepted,
            // Until the offers are read, Accept waits for the offer instead of finding none.
            offerAvailable = !forOffer || offer != null,
        )
    }

    private fun pendingOffer(status: EngineStatus, folderId: String): FolderOffer? =
        status.pendingOffers.firstOrNull { it.folderId == folderId && it.deviceId == deviceId }

    fun selectFolder(folderId: String): Boolean {
        if (!hasShare(engine.status.value, folderId)) return false
        form.update {
            if (it.operation.acceptsInput && it.folderId != folderId) {
                it.copy(folderId = folderId, password = "", reveal = false, operation = PasswordFormOperation.EDITING)
            } else it
        }
        return form.value.folderId == folderId
    }

    fun onPassword(folderId: String, text: String) = form.update {
        val folder = state(engine.status.value, it).folder
        if (!it.operation.acceptsInput || folder?.id != folderId) it else it.copy(
            folderId = folderId,
            password = text,
            operation = if (it.operation == PasswordFormOperation.SAVED) PasswordFormOperation.EDITING else it.operation,
        )
    }

    fun toggleReveal() = form.update { it.copy(reveal = !it.reveal) }

    fun save(): Boolean {
        val status = engine.status.value
        val before = form.value
        val current = state(status, before)
        val folder = current.folder ?: return false
        if (!current.canSave) return false
        // Only this form's own earlier submission stands in for a withdrawn offer.
        val offer = if (forOffer) before.offer ?: pendingOffer(status, folder.id) else null
        if (forOffer && offer == null) {
            form.update { it.copy(operation = PasswordFormOperation.UNAVAILABLE) }
            return false
        }
        rememberSubmission(folder.id)
        form.update { it.copy(folderId = folder.id, operation = PasswordFormOperation.SAVING, reveal = false, offer = offer) }
        val edit = if (offer == null) engine.setFolderPassword(folder.id, deviceId, current.password) else null
        viewModelScope.launch {
            if (offer != null) finishOffer(offer, engine.acceptFolder(offer, current.password))
            else finishEdit(checkNotNull(edit).await())
        }
        return true
    }

    fun retryRestore() {
        val current = form.value
        if (current.operation != PasswordFormOperation.READ_FAILED) return
        restore(current.folderId)
    }

    private fun restore(folderId: String) {
        form.update { it.copy(operation = PasswordFormOperation.RESTORING) }
        viewModelScope.launch {
            val edit = if (forOffer) null else engine.activeFolderPasswordWrite(folderId, deviceId)
            if (edit != null) {
                form.update { it.copy(operation = PasswordFormOperation.SAVING) }
                finishEdit(edit.await())
                return@launch
            }
            when (val restored = engine.restoreFolderPassword(folderId, deviceId, forOffer)) {
                is FolderPasswordRestore.Offer -> finishOffer(restored.offer, restored.configured)
                FolderPasswordRestore.Edit -> {
                    clearSubmission()
                    form.update { it.copy(operation = PasswordFormOperation.EDITING) }
                }
                FolderPasswordRestore.Unavailable -> {
                    clearSubmission()
                    form.update { it.copy(operation = PasswordFormOperation.UNAVAILABLE) }
                }
                FolderPasswordRestore.ReadFailed ->
                    form.update { it.copy(operation = PasswordFormOperation.READ_FAILED) }
            }
        }
    }

    private fun finishEdit(saved: Boolean) {
        clearSubmission()
        form.update {
            if (saved) it.copy(
                password = "", operation = PasswordFormOperation.SAVED,
            ) else it.copy(operation = PasswordFormOperation.RETRY)
        }
    }

    private fun finishOffer(offer: FolderOffer, saved: Boolean) {
        // A failed accept can have shared the folder. Its submission stays saved, so a restored form asks the engine.
        form.update {
            if (saved) it.copy(password = "", operation = PasswordFormOperation.SAVED, accepted = offer)
            else it.copy(operation = PasswordFormOperation.RETRY, offer = offer)
        }
    }

    fun consumeAccepted(): FolderOffer? {
        val accepted = form.value.accepted ?: return null
        clearSubmission()
        form.update { it.copy(accepted = null) }
        return accepted
    }

    private fun rememberSubmission(folderId: String) {
        savedState[SUBMISSION] = arrayListOf(folderId, deviceId, SUBMITTING)
    }

    private fun clearSubmission() {
        savedState.remove<ArrayList<String>>(SUBMISSION)
    }

    private companion object {
        const val SUBMISSION = "passwordSubmission"
        const val SUBMITTING = "SUBMITTING"
    }
}
