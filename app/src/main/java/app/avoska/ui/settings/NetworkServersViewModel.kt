package app.avoska.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import app.avoska.engine.NetworkValidation
import app.avoska.engine.ServerList
import app.avoska.engine.ServerProblem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

/** The form as typed: one server per line. */
data class NetworkServersDraft(
    val mode: NetworkMode,
    val discovery: String,
    val relays: String,
    val stun: String,
) {
    fun servers() = NetworkServers(mode, NetworkServers.lines(discovery), NetworkServers.lines(relays), NetworkServers.lines(stun))

    companion object {
        fun of(saved: NetworkServers) = NetworkServersDraft(
            saved.mode,
            saved.discovery.joinToString("\n"),
            saved.relays.joinToString("\n"),
            saved.stun.joinToString("\n"),
        )
    }
}

data class NetworkServersUiState(
    val draft: NetworkServersDraft,
    /** Problems found by the last Save, per list; cleared when that list is edited. */
    val problems: Map<ServerList, ServerProblem> = emptyMap(),
    /** Custom with no server at all: the screen asks to choose Off. */
    val emptyCustom: Boolean = false,
    /** Syncthing's own reason, in English, when it rejects what the app accepted. */
    val rejected: String? = null,
    /** The draft differs from what is saved. */
    val changed: Boolean = false,
    /** Saved servers wait for the running transfer to end. */
    val pending: Boolean = false,
    /** The saved choice could not be read; Syncthing does not start until one is saved. */
    val unreadable: Boolean = false,
)

/**
 * Flow 9, Discovery and relays. [validate] is the bridge's check (null when valid); [pending]
 * says whether saved servers still wait for a transfer to end.
 */
class NetworkServersViewModel(
    private val settings: AppSettings,
    private val validate: (String) -> String?,
    pending: Flow<Boolean>,
) : ViewModel() {
    private data class Form(
        val draft: NetworkServersDraft,
        val problems: Map<ServerList, ServerProblem> = emptyMap(),
        val emptyCustom: Boolean = false,
        val rejected: String? = null,
    )

    private val form = MutableStateFlow(Form(NetworkServersDraft.of(settings.preferences.value.networkServers)))

    val uiState: StateFlow<NetworkServersUiState> = combine(form, settings.preferences, pending) { f, prefs, p ->
        state(f, prefs.networkServers, p, prefs.networkUnreadable)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000L),
        state(form.value, settings.preferences.value.networkServers, false, settings.preferences.value.networkUnreadable),
    )

    private fun state(f: Form, saved: NetworkServers, pending: Boolean, unreadable: Boolean) = NetworkServersUiState(
        draft = f.draft,
        problems = f.problems,
        emptyCustom = f.emptyCustom,
        rejected = f.rejected,
        changed = unreadable || f.draft.servers().normalized() != saved.normalized(),
        pending = pending,
        unreadable = unreadable,
    )

    fun selectMode(mode: NetworkMode) = form.update { it.copy(draft = it.draft.copy(mode = mode), emptyCustom = false, rejected = null) }

    fun edit(list: ServerList, text: String) = form.update {
        val draft = when (list) {
            ServerList.DISCOVERY -> it.draft.copy(discovery = text)
            ServerList.RELAYS -> it.draft.copy(relays = text)
            ServerList.STUN -> it.draft.copy(stun = text)
        }
        it.copy(draft = draft, problems = it.problems - list, emptyCustom = false, rejected = null)
    }

    /** Saves the form if the app and the bridge both accept it. Returns whether it was saved. */
    fun save(): Boolean {
        val servers = form.value.draft.servers()
        val problems = NetworkValidation.check(servers)
        val emptyCustom = NetworkValidation.isEmptyCustom(servers)
        if (problems.isNotEmpty() || emptyCustom) {
            form.update { it.copy(problems = problems, emptyCustom = emptyCustom, rejected = null) }
            return false
        }
        validate(servers.toJson())?.let { reason ->
            form.update { it.copy(rejected = reason) }
            return false
        }
        settings.setNetworkServers(servers)
        form.update { Form(NetworkServersDraft.of(servers)) }
        return true
    }
}

/** Lists of a mode other than Custom are kept for a later switch back, but do not count as a change. */
private fun NetworkServers.normalized() = if (mode == NetworkMode.CUSTOM) this else NetworkServers(mode)
