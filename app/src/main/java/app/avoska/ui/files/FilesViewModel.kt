package app.avoska.ui.files

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.engine.Device
import app.avoska.Preferences
import app.avoska.SortOrder
import app.avoska.SyncNetwork
import app.avoska.engine.Connection
import app.avoska.engine.FileList
import app.avoska.engine.EngineStatus
import app.avoska.engine.Entry
import app.avoska.engine.EntryState
import app.avoska.engine.FileRef
import app.avoska.engine.FolderOffer
import app.avoska.engine.ListSource
import app.avoska.engine.OpenTarget
import app.avoska.engine.PasswordCheck
import app.avoska.engine.SyncEngine
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncNetworkBlock
import app.avoska.engine.TransferPause
import app.avoska.engine.isAtOrUnder
import app.avoska.open.MimeTypes
import app.avoska.open.OpenResult
import app.avoska.ui.common.FolderAge
import app.avoska.ui.common.folderAge
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Why Sync, or Resume, is disabled. */
enum class SyncBlock {
    CONNECTING, OFFLINE_MODE, NO_DEVICE, ENGINE_FAILED, NETWORK_OFF, NETWORK_NOT_ALLOWED, NOTHING_TO_DOWNLOAD, NOT_ENOUGH_SPACE,
}

sealed interface SyncBar {
    data class Idle(
        val pendingBytes: Long,
        val freeBytes: Long,
        val block: SyncBlock?,
        val failure: SyncFailure?,
        val spaceRequired: Long = pendingBytes,
        val networkBlock: SyncNetworkBlock? = null,
        val showSelectionHint: Boolean = false,
    ) : SyncBar
    data class Running(
        val doneBytes: Long,
        val totalBytes: Long,
        val fileNumber: Int,
        val fileCount: Int,
        val paused: Boolean,
        /** Set when paused and Resume cannot run now. */
        val resumeBlock: SyncBlock?,
        val pauseReason: TransferPause? = null,
        val kind: SyncKind = SyncKind.SYNC,
        val starting: Boolean = false,
        val waitingForDevice: Boolean = false,
        val networkBlock: SyncNetworkBlock? = null,
        /** Seconds left at the recent download rate, null while the rate is not known. */
        val secondsLeft: Long? = null,
        /** Changes from the phone this run is sending now; files download after them. */
        val changesLeft: Int = 0,
    ) : SyncBar {
        /** What the bar says: files and bytes only once the run has files to download. */
        val stage: RunStage get() = when {
            starting -> RunStage.STARTING
            changesLeft > 0 -> RunStage.SENDING_CHANGES
            fileCount == 0 -> RunStage.PREPARING
            else -> RunStage.DOWNLOADING
        }
    }
}

enum class RunStage { STARTING, SENDING_CHANGES, PREPARING, DOWNLOADING }

sealed interface FilesMessage {
    data object FileMissing : FilesMessage
    data object NoApp : FilesMessage
    data object DownloadUnavailable : FilesMessage
    data object SyncNotStarted : FilesMessage
    data object SyncNotChanged : FilesMessage
    data class DownloadNeedsSpace(val bytes: Long) : FilesMessage
    data object SelectionNotSaved : FilesMessage
    data object ChangeNotCancelled : FilesMessage
    data class ChangeRefused(val refusal: app.avoska.engine.ChangeRefusal) : FilesMessage
    /** A file whose change no computer has confirmed stays on the phone. */
    data object ChangePending : FilesMessage
    data object ChangesNotReset : FilesMessage
    data object SavedToDownloads : FilesMessage
    data object SaveFailed : FilesMessage
    class FolderAcceptFailed(val offer: FolderOffer) : FilesMessage
}

/** A change from the phone not yet confirmed; [copy] while an added file is copied in. */
data class PendingChangeRow(val change: app.avoska.engine.PhoneChange, val copy: app.avoska.engine.CopyProgress?)

/** The one line of a folded banner of changes: how many, and the state that matters most. */
data class ChangesSummary(val count: Int, val state: State, val failedCopies: Int = 0) {
    enum class State { COPY_FAILED, COPYING, WAITING, SENT }
}

internal fun changesSummary(rows: List<PendingChangeRow>): ChangesSummary {
    val failed = rows.count { it.copy?.failed == true }
    val state = when {
        failed > 0 -> ChangesSummary.State.COPY_FAILED
        rows.any { it.copy != null } -> ChangesSummary.State.COPYING
        rows.all { it.change.state == app.avoska.engine.PhoneChange.State.CONFIRMED } -> ChangesSummary.State.SENT
        else -> ChangesSummary.State.WAITING
    }
    return ChangesSummary(rows.size, state, failed)
}

/** A folder offer; one that [needsPassword] opens the Folder password screen before it is accepted. */
data class OfferItem(val offer: FolderOffer, val deviceName: String, val needsPassword: Boolean)

/** A device of the folder whose folder password Syncthing refused. */
data class PasswordProblem(val deviceId: String, val deviceName: String, val check: PasswordCheck)

data class IntroducerOffer(val deviceId: String, val deviceName: String, val saving: Boolean = false, val failed: Boolean = false)

data class ConnectionDetails(
    val connection: Connection,
    val devices: List<Device>,
    val canOpenDiscovery: Boolean,
) {
    val canRetry: Boolean get() = connection is Connection.Failed

    val advice: Int? get() = when (connection) {
        Connection.Connecting -> R.string.status_advice_connecting
        Connection.NoDevice -> if (devices.isEmpty()) R.string.status_advice_add else R.string.status_advice_connect
        Connection.Disabled -> R.string.status_advice_offline
        is Connection.Failed -> if (canOpenDiscovery) R.string.network_servers_unreadable else R.string.status_advice_retry
        is Connection.Online -> if (devices.any { !it.connected }) R.string.status_advice_connect else null
    }
}

internal fun EngineStatus.connectionDetails(prefs: Preferences) =
    ConnectionDetails(connection, devices, connection is Connection.Failed && prefs.networkUnreadable)

data class FilesUiState(
    val title: String,
    val connectionDetails: ConnectionDetails,
    /** How old the list is while no computer confirms it, otherwise when this folder was last synced. */
    val age: FolderAge? = null,
    val tab: FilesTab = FilesTab.ALL,
    val sort: SortOrder = SortOrder.NAME,
    val sortMenu: Boolean = false,
    val list: FilesList = FilesList.Getting(),
    val onDeviceBytes: Long? = null,
    val bar: SyncBar,
    val canDownload: Boolean,
    /** Flow 2: folders offered later by any device. */
    val offers: List<OfferItem> = emptyList(),
    val accepted: FolderOffer? = null,
    /** A device of this folder whose folder password does not work. */
    val passwordProblem: PasswordProblem? = null,
    val menu: FileRow? = null,
    val confirmRemove: FileRow? = null,
    /** An On device group whose Remove waits for confirmation: the requested files still on the device. */
    val confirmRemoveGroup: OnDeviceGroup? = null,
    /** The shared folder's label, the heading of its root files on the On device tab. */
    val folderLabel: String = title,
    val details: FileRow? = null,
    val message: FilesMessage? = null,
    val confirmDownload: Entry? = null,
    val tapDownload: TapDownload? = null,
    /**
     * One-shot: the screen opens this file in another app at once from its current activity,
     * after calling [FilesViewModel.openConsumed]. The view model has already looked it up.
     */
    val open: OpenRequest? = null,
    /** Flow 8: no app can play this video; the dialog suggests VLC. */
    val noPlayer: NoPlayer? = null,
    /** Flow 8: an app package to install; the dialog asks to allow Avoska to install apps. */
    val allowInstalls: AllowInstalls? = null,
    val introducerOffer: IntroducerOffer? = null,
    /** Matches of an open search with text; the screen shows them instead of [list]. */
    val search: SearchResults? = null,
    /** Delete…: the file or folder to delete from the phone and the computers, once confirmed. */
    val confirmDelete: FileRow? = null,
    /** Rename… or Move… of a file or folder on the phone. */
    val change: ChangeDialog? = null,
    /** Reset changes asks first: it drops the changes no computer has. */
    val confirmReset: Boolean = false,
    /** False when the queue of changes from the phone could not be read; Reset changes then shows. */
    val changesReadable: Boolean = true,
) {
    val connection: Connection get() = connectionDetails.connection
    val rows: List<FileRow>? get() = (list as? FilesList.Rows)?.entries
}

class TapDownload(val ref: FileRef)

/**
 * Rename… ([move] false) or Move… of [ref]: the new name, or the directory to move to, and why the
 * last attempt was refused.
 */
data class ChangeDialog(
    val ref: FileRef,
    val move: Boolean,
    val dir: String = ref.parent,
    val refusal: app.avoska.engine.ChangeRefusal? = null,
    /** The change is being queued: further taps wait for its answer. */
    val saving: Boolean = false,
)

/** Identity matters: a new Remove press is a new request even for the same files. */
class RemoveGroupRequest(val path: String, val refs: Set<FileRef>)

/** A file to open and what the engine found for it: null when no copy is on the device. */
data class OpenRequest(val ref: FileRef, val target: OpenTarget?, val chooseApp: Boolean = false)

/** [showAddress] once neither a store app nor a browser could open VLC's page. */
data class NoPlayer(val ref: FileRef, val showAddress: Boolean = false)

/** [request] opens again once the user allows installs; [inSettings] while the system screen is open. */
data class AllowInstalls(val request: OpenRequest, val inSettings: Boolean = false)

private data class LocalUi(
    val introducerAttempt: IntroducerOffer? = null,
    val accepted: FolderOffer? = null,
    val tab: FilesTab = FilesTab.ALL,
    /** Storage's size order for this screen; otherwise the saved order applies. */
    val sort: SortOrder? = null,
    val sortMenu: Boolean = false,
    val menu: FileRef? = null,
    val remove: FileRef? = null,
    /** The On device group to remove and the files it held when the user pressed Remove. */
    val removeGroup: RemoveGroupRequest? = null,
    val details: FileRef? = null,
    val message: FilesMessage? = null,
    val confirmDownload: Entry? = null,
    val tapDownload: TapDownload? = null,
    val open: OpenRequest? = null,
    val noPlayer: NoPlayer? = null,
    val allowInstalls: AllowInstalls? = null,
    val delete: FileRef? = null,
    val change: ChangeDialog? = null,
    val confirmReset: Boolean = false,
    /**
     * Keep choices shown before the listing has them. A saved one is dropped once the listing shows
     * it or no longer lists the file, or when a later Download now of it or a folder above it ran;
     * a failed one at once.
     */
    val keeps: Map<FileRef, KeepChoice> = emptyMap(),
)

/** Identity matters: a newer choice for the same file replaces an older one still being saved. */
private class KeepChoice(val keep: Boolean, val written: Boolean = false)

/**
 * Files at [dir] ("" is the root) of the shared folder [folderId], or with [searchOnly] the search
 * of every shared folder alone, opened from the folder list, with no folder of its own.
 */
class FilesViewModel(
    private val engine: SyncEngine,
    private val settings: AppSettings,
    internal val folderId: String,
    private val dir: String,
    private val isNetworkMetered: () -> Boolean? = { false },
    fromStorage: Boolean = false,
    stopTimeoutMillis: Long = STOP_TIMEOUT_MILLIS,
    internal val searchOnly: Boolean = false,
    /** Starts a copy of a file of the library to shared Downloads, beyond this screen; then reports whether it was saved. */
    private val saveToDownloads: (OpenTarget, (Boolean) -> Unit) -> Unit = { _, done -> done(false) },
) : ViewModel() {
    private val local = MutableStateFlow(
        when {
            dir.isNotEmpty() -> LocalUi()
            fromStorage -> LocalUi(tab = FilesTab.ON_DEVICE, sort = SortOrder.SIZE)
            // Without a network only the files on the device open.
            settings.preferences.value.offlineMode || isNetworkMetered() == null -> LocalUi(tab = FilesTab.ON_DEVICE)
            else -> LocalUi()
        },
    )
    /** Kept apart from the rest of the screen's state; its matches join it in [build]. */
    val search = FileSearch(engine).also { if (searchOnly) it.open() }
    private val offerRetries = mutableMapOf<Pair<String, String>, FilesMessage.FolderAcceptFailed>()
    private var pendingOpen: Job? = null
    /** The file [pendingOpen] opens. */
    private var pendingRef: FileRef? = null

    /** True while a tapped file is downloading and will open when the download ends. */
    internal val isOpenPending: Boolean get() = pendingOpen?.isActive == true

    /** The pending open, for tests to wait on. */
    @VisibleForTesting
    internal val openJob: Job? get() = pendingOpen

    @OptIn(ExperimentalCoroutinesApi::class)
    private val indexDeadline = engine.status
        .map { it.folderConnections[folderId] }
        .distinctUntilChanged()
        .flatMapLatest { since ->
            flow {
                emit(false)
                if (since != null) {
                    val remaining = firstIndexWait - since.elapsedNow()
                    if (remaining.isPositive()) delay(remaining)
                    emit(true)
                }
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * The last listing read. A restart of [uiState] after the screen was away begins with it, so a
     * parent folder coming back, also under the predictive back gesture, does not blink to "Getting
     * the file list".
     */
    private val lastListing = MutableStateFlow<FileList?>(null)

    val uiState: StateFlow<FilesUiState> =
        combine(
            engine.status,
            settings.preferences,
            combine(
                (if (searchOnly) flowOf(NO_FILES) else engine.fileList(folderId, dir)).onEach { lastListing.value = it }
                    .map<FileList, FileList?> { it }.onStart { emit(lastListing.value) },
                search.matches,
                ::Pair,
            ),
            local,
            // The unconfirmed changes; null while the queue cannot be read.
            combine(indexDeadline, engine.phoneChanges, engine.changeQueueReadable) { _, changes, readable -> changes.takeIf { readable } },
        ) { status, prefs, (listing, matches), _, queue ->
            // combine can still hold the state from before the last change, such as an expired request.
            val ui = local.value
            build(status, prefs, listing, ui, matches, queue).also { state ->
                // A saved choice is dropped once the listing shows it, or no longer lists the file.
                // Search results count as listed, so a result in another folder keeps its choice.
                if (listing != null) {
                    val found = matches?.folders.orEmpty().flatMap { it.list.entries + it.list.onDevice }
                    val listed = (listing.entries + listing.onDevice + found).associate { it.ref to it.keep }
                    val shown = ui.keeps.filter { (ref, choice) -> choice.written && listed[ref].let { it == null || it == choice.keep } }
                    if (shown.isNotEmpty()) local.update { it.copy(keeps = it.keeps - shown.filter { (ref, c) -> it.keeps[ref] === c }.keys) }
                }
                // A request whose files have all left the device expires, so it never reopens for others.
                val request = ui.removeGroup
                if (request != null && listing != null && state.confirmRemoveGroup == null) {
                    local.update { if (it.removeGroup === request) it.copy(removeGroup = null) else it }
                }
            }
        }
            .flowOn(Dispatchers.Default)
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(stopTimeoutMillis),
                build(engine.status.value, settings.preferences.value, null, local.value, queue = engine.phoneChanges.value.takeIf { engine.changeQueueReadable.value }),
            )

    init {
        // The screen collects only once its first frame is composed. Reading the listing from the
        // start lets it arrive while that frame fades in, rather than as a "Getting the file list" step.
        viewModelScope.launch { withTimeoutOrNull(FIRST_LISTING_WAIT_MILLIS) { uiState.first { lastListing.value != null } } }
    }

    /**
     * Changes from the phone at or under this directory that no computer has confirmed yet, with
     * the copy of an added file while it runs.
     */
    val changes: StateFlow<List<PendingChangeRow>> =
        combine(engine.phoneChanges, engine.copies) { queue, copies ->
            fun here(path: String) = dir.isEmpty() || path.isAtOrUnder(dir)
            val pending = queue.filter { change -> change.folderId == folderId && change.paths.any(::here) }
                .map { PendingChangeRow(it, copies[it.id]) }
            // A failed copy has left the queue; it shows first until it is dismissed.
            val queued = queue.mapTo(mutableSetOf()) { it.id }
            copies.filter { (id, copy) -> copy.failed && id !in queued && copy.folderId == folderId && here(copy.path) }
                .map { (id, copy) -> PendingChangeRow(app.avoska.engine.PhoneChange(id, copy.folderId, app.avoska.engine.PhoneChange.Kind.NEW, to = copy.path), copy) } + pending
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(stopTimeoutMillis), emptyList())

    private val expandedChanges = MutableStateFlow(false)

    /** The banner of [changes] lists every change; folded to one line by default, for this screen. */
    val changesExpanded: StateFlow<Boolean> = expandedChanges.asStateFlow()

    fun toggleChanges() = expandedChanges.update { !it }

    /** Cancels a change that has not run; one that ran stays when the index may show it. */
    fun cancelChange(id: String) {
        viewModelScope.launch {
            if (!engine.cancelChange(id)) local.update { it.copy(message = FilesMessage.ChangeNotCancelled) }
        }
    }

    fun answerIntroducerOffer(deviceId: String, accept: Boolean) {
        val offer = introducerOffer(engine.status.value, settings.preferences.value, local.value)
            ?.takeIf { it.deviceId == deviceId } ?: return
        if (offer.saving) return
        if (!accept) {
            settings.answerIntroducerOffer()
            return
        }
        local.update { it.copy(introducerAttempt = offer.copy(saving = true, failed = false)) }
        viewModelScope.launch {
            val saved = engine.setIntroducer(offer.deviceId, true)
            if (saved) settings.answerIntroducerOffer()
            local.update { it.copy(introducerAttempt = if (saved) null else offer.copy(failed = true)) }
        }
    }

    private fun introducerOffer(status: EngineStatus, prefs: Preferences, ui: LocalUi): IntroducerOffer? {
        if (prefs.introducerOfferAnswered || dir.isNotEmpty()) return null
        if (status.listSource != ListSource.LIVE) return null
        val folderPeers = status.folders.firstOrNull { it.id == folderId }?.deviceIds.orEmpty()
        ui.introducerAttempt?.let { attempt ->
            // The running config may already show Introducer after an unconfirmed save.
            if (attempt.deviceId in folderPeers && status.devices.any { it.id == attempt.deviceId && !it.untrusted }) return attempt
        }
        val shared = status.folders.flatMap { it.deviceIds }.toSet()
        val peer = status.devices.singleOrNull { !it.untrusted && it.id in shared } ?: return null
        if (peer.introducer || peer.id !in folderPeers) return null
        return IntroducerOffer(peer.id, peer.name ?: peer.id.substringBefore('-'))
    }

    fun selectTab(tab: FilesTab) = local.update { it.copy(tab = tab) }
    fun retryEngineStart() = engine.retryEngineStart()

    private val listRefresh = ListRefresh(engine, viewModelScope, folderId)

    /** True from a pull to refresh until a computer of the folder confirmed the list, or a timeout. */
    val refreshing: StateFlow<Boolean> = listRefresh.refreshing

    fun refresh() = listRefresh.start()

    fun selectSort(sort: SortOrder) {
        settings.setSortOrder(sort)
        local.update { it.copy(sort = null, sortMenu = false) }
    }

    fun showSortMenu() = local.update { it.copy(sortMenu = true) }
    fun dismissSortMenu() = local.update { it.copy(sortMenu = false) }

    fun toggleKeep(row: FileRow, keep: Boolean) {
        when {
            !keep && row.pending -> local.update { it.copy(message = FilesMessage.ChangePending) }
            keep -> setKeep(row.entry.ref, true)
            row.entry.hasLocalCopy -> requestRemove(row.entry.ref)
            // Flow 4: nothing on the device, at most a partial download, so no confirmation.
            else -> setKeep(row.entry.ref, false)
        }
    }

    private fun setKeep(ref: FileRef, keep: Boolean) {
        // Deselecting the tapped file ends its download, so it does not open later by itself.
        val pending = pendingRef
        if (!keep && pending != null && pending.folderId == ref.folderId &&
            (ref.path.isEmpty() || pending.path == ref.path || pending.path.startsWith(ref.path + "/"))) {
            cancelPendingOpen()
        }
        // Shown at once; the engine reads Syncthing's index for it, which can wait for a lock.
        val choice = KeepChoice(keep)
        local.update { it.copy(keeps = it.keeps + (ref to choice)) }
        queue {
            val saved = engine.setKeep(ref, keep)
            local.update { ui ->
                val mine = ui.keeps[ref] === choice
                ui.copy(
                    keeps = when {
                        !mine -> ui.keeps
                        saved -> ui.keeps + (ref to KeepChoice(keep, written = true))
                        else -> ui.keeps - ref
                    },
                    message = if (saved) ui.message else FilesMessage.SelectionNotSaved,
                )
            }
        }
    }

    /**
     * Runs [action] on [selectionWrites]. Once queued it runs even if this screen is left
     * meanwhile: the user already saw the choice. [action] never suspends, so it runs whole.
     */
    private fun queue(action: () -> Unit) {
        viewModelScope.launch(selectionWrites, start = CoroutineStart.ATOMIC) { action() }
    }

    /**
     * On [selectionWrites]: Download now selects what it fetches, so the listing shows the choice of
     * the saved choices it covers again. Those queued after it are still waiting and stay shown.
     */
    private fun downloadNow(ref: FileRef): Long? = engine.downloadNow(ref).also {
        local.update { ui ->
            ui.copy(keeps = ui.keeps.filter { (r, c) -> !c.written || r.folderId != ref.folderId || !r.path.isAtOrUnder(ref.path) })
        }
    }

    /** Waits until the selection writes and Download now requests made so far have ended. */
    @VisibleForTesting
    internal suspend fun awaitSelectionWrites() = withContext(selectionWrites) {}

    /**
     * Flows 6 and 8: a file on the device opens; otherwise it downloads and then opens, if this
     * screen is still shown. Folders are opened by the screen.
     */
    fun openFile(row: FileRow, metered: Boolean? = isNetworkMetered()) {
        val entry = row.entry
        if (local.value.tapDownload?.ref == entry.ref) return
        if (!entry.hasLocalCopy && metered != false) {
            local.update { it.copy(confirmDownload = entry) }
        } else {
            openFile(entry)
        }
    }

    fun confirmDownload(shown: Entry) {
        if (local.value.confirmDownload !== shown) return
        viewModelScope.launch {
            val current = engine.fileList(shown.ref.folderId, shown.ref.parent).first().entries
                .firstOrNull { it.ref == shown.ref && !it.isFolder }
            if (local.value.confirmDownload !== shown) return@launch
            if (current != null && !current.hasLocalCopy && current.sizeBytes != shown.sizeBytes) {
                local.update { it.copy(confirmDownload = current) }
            } else {
                dismissDownload()
                if (current != null) openFile(current)
            }
        }
    }

    fun dismissDownload() = local.update { it.copy(confirmDownload = null) }

    fun cancelTapDownload(download: TapDownload) {
        if (local.value.tapDownload === download) setKeep(download.ref, false)
    }

    private fun openFile(entry: Entry, chooseApp: Boolean = false) {
        // An outdated copy opens as it is. The download is requested in order with the selection
        // writes and, once queued, even if the screen is left: leaving ends only the open.
        val submitted = if (entry.hasLocalCopy) null
            else viewModelScope.async(selectionWrites, start = CoroutineStart.ATOMIC) { downloadNow(entry.ref) }
        cancelPendingOpen()
        pendingRef = entry.ref
        var download: TapDownload? = null
        pendingOpen = viewModelScope.launch {
            try {
                val transfer = submitted?.await()
                if (submitted != null && transfer == null) {
                    downloadFailed(entry.ref)
                    return@launch
                }
                if (transfer != null) {
                    download = TapDownload(entry.ref).also { tap -> local.update { it.copy(tapDownload = tap) } }
                    // A paused transfer can still finish when resumed.
                    val state = engine.fileList(entry.ref.folderId, entry.ref.parent)
                        .map { list -> list.entries.firstOrNull { it.ref == entry.ref }?.state }
                    val final = combine(state, engine.transferPresent(transfer), ::Pair).first { (s, present) ->
                        s == null || s == EntryState.OnDevice || !present
                    }.first
                    // The file list and transfer arrive independently. A fresh read sees a file
                    // published just before the transfer ended.
                    if (final != EntryState.OnDevice && state.first() != EntryState.OnDevice) return@launch
                }
                val target = withContext(Dispatchers.IO) { engine.openTarget(entry.ref) }
                local.update { it.copy(open = OpenRequest(entry.ref, target, chooseApp)) }
            } finally {
                download?.let { tap -> local.update { if (it.tapDownload === tap) it.copy(tapDownload = null) else it } }
            }
        }
    }

    fun openConsumed() = local.update { it.copy(open = null) }

    /** What the screen's attempt to open [request] came to. */
    fun opened(request: OpenRequest, result: OpenResult) = local.update {
        val ref = request.ref
        when (result) {
            OpenResult.OPENED -> it
            OpenResult.MISSING -> it.copy(message = FilesMessage.FileMissing)
            OpenResult.NO_APP -> if (MimeTypes.isVideo(ref.path)) it.copy(noPlayer = NoPlayer(ref)) else it.copy(message = FilesMessage.NoApp)
            OpenResult.INSTALL_NOT_ALLOWED -> it.copy(allowInstalls = AllowInstalls(request))
        }
    }

    /** The user went to the system screen that allows Avoska to install apps. */
    fun allowInstallsInSettings() = local.update { ui -> ui.copy(allowInstalls = ui.allowInstalls?.copy(inSettings = true)) }

    /** Back from that screen: opens the package again once installs are [allowed]. */
    fun allowInstallsReturned(allowed: Boolean) = local.update { ui ->
        val request = ui.allowInstalls?.request
        ui.copy(allowInstalls = null, open = if (allowed && request != null) request else ui.open)
    }

    fun dismissAllowInstalls() = local.update { it.copy(allowInstalls = null) }

    fun showNoPlayer(ref: FileRef) = local.update { it.copy(noPlayer = NoPlayer(ref)) }

    /** After "Get VLC": closes the dialog, or keeps it with the address when nothing could open it. */
    fun vlcPageOpened(opened: Boolean) = local.update { ui ->
        ui.copy(noPlayer = if (opened) null else ui.noPlayer?.copy(showAddress = true))
    }

    fun dismissNoPlayer() = local.update { it.copy(noPlayer = null) }

    /**
     * The user left the screen (navigated away or left the app; not a configuration change):
     * a download started by a tap no longer opens the file when it ends.
     */
    fun cancelPendingOpen() {
        pendingOpen?.cancel()
        pendingOpen = null
        pendingRef = null
        // A file found just before the user left is not opened on return.
        local.update { it.copy(open = null, tapDownload = null, confirmDownload = null) }
    }

    fun showMenu(ref: FileRef) = local.update { it.copy(menu = ref) }
    fun dismissMenu() = local.update { it.copy(menu = null) }
    fun requestRemove(ref: FileRef) = local.update { it.copy(remove = ref) }

    fun onMenuAction(row: FileRow, action: MenuAction) {
        local.update { it.copy(menu = null) }
        when (action) {
            MenuAction.DOWNLOAD_NOW -> queue {
                if (downloadNow(row.entry.ref) == null) downloadFailed(row.entry.ref)
            }
            MenuAction.OPEN -> openFile(row)
            MenuAction.OPEN_WITH -> openFile(row.entry, chooseApp = true)
            MenuAction.SAVE_TO_DOWNLOADS -> saveToDownloads(row.entry.ref)
            MenuAction.DELETE -> local.update { it.copy(delete = row.entry.ref) }
            MenuAction.RENAME -> local.update { it.copy(change = ChangeDialog(row.entry.ref, move = false)) }
            MenuAction.MOVE -> local.update { it.copy(change = ChangeDialog(row.entry.ref, move = true)) }
            MenuAction.DETAILS -> local.update { it.copy(details = row.entry.ref) }
        }
    }

    /** Copies the file's local copy, as it is, to shared Downloads and says how it went. */
    private fun saveToDownloads(ref: FileRef) {
        viewModelScope.launch {
            val target = withContext(Dispatchers.IO) { engine.openTarget(ref) }
            if (target == null) {
                local.update { it.copy(message = FilesMessage.FileMissing) }
                return@launch
            }
            saveToDownloads(target) { saved ->
                local.update { it.copy(message = if (saved) FilesMessage.SavedToDownloads else FilesMessage.SaveFailed) }
            }
        }
    }

    /** Delete…: queues the delete for the phone and every computer. */
    fun confirmDelete() {
        val ref = local.value.delete ?: return
        local.update { it.copy(delete = null) }
        viewModelScope.launch {
            val refusal = withContext(Dispatchers.IO) { engine.deleteEverywhere(ref.folderId, ref.path) }
            if (refusal != null) local.update { it.copy(message = FilesMessage.ChangeRefused(refusal)) }
        }
    }

    fun dismissDelete() = local.update { it.copy(delete = null) }

    /**
     * Rename… with [name], or Move… to the dialog's directory: queues the change, which the next
     * Sync sends; a refusal keeps the dialog open and says why.
     */
    fun confirmChange(name: String) {
        val shown = local.value.change ?: return
        // A second tap while the first one is being queued would only be refused.
        if (shown.saving) return
        if ('/' in name) {
            local.update { it.copy(change = shown.copy(refusal = app.avoska.engine.ChangeRefusal.INVALID_NAME)) }
            return
        }
        val to = if (shown.dir.isEmpty()) name else "${shown.dir}/$name"
        val dialog = shown.copy(saving = true, refusal = null)
        local.update { it.copy(change = dialog) }
        viewModelScope.launch {
            val refusal = if (to == dialog.ref.path) null
                else withContext(Dispatchers.IO) { engine.renameFile(dialog.ref.folderId, dialog.ref.path, to) }
            local.update {
                if (it.change != dialog) it
                else it.copy(change = if (refusal == null) null else dialog.copy(saving = false, refusal = refusal))
            }
        }
    }

    /** Move…: shows the directories of [dir], "" for the folder root. */
    fun moveIn(dir: String) = local.update { ui -> ui.copy(change = ui.change?.takeUnless { it.saving }?.copy(dir = dir, refusal = null) ?: ui.change) }

    fun dismissChange() = local.update { it.copy(change = null) }

    /** The directories in the Move… dialog's directory. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val moveDirs: StateFlow<List<String>> = local.map { ui -> ui.change?.takeIf { it.move }?.let { it.ref to it.dir } }
        .distinctUntilChanged()
        .flatMapLatest { target ->
            if (target == null) flow { emit(emptyList()) }
            else engine.fileList(target.first.folderId, target.second).map { list ->
                // A folder cannot move into itself.
                list.entries.filter { it.isFolder && it.ref != target.first }.map { it.name }.sortedWith(String.CASE_INSENSITIVE_ORDER)
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), emptyList())

    fun requestResetChanges() = local.update { it.copy(confirmReset = true) }
    fun dismissResetChanges() = local.update { it.copy(confirmReset = false) }

    /** Sets an unreadable queue of changes aside, so copies can be removed again. */
    fun confirmResetChanges() {
        local.update { it.copy(confirmReset = false) }
        viewModelScope.launch {
            if (!engine.resetChanges()) local.update { it.copy(message = FilesMessage.ChangesNotReset) }
        }
    }

    fun confirmRemove() {
        local.value.remove?.let { setKeep(it, false) }
        local.update { it.copy(remove = null) }
    }

    fun dismissRemove() = local.update { it.copy(remove = null) }

    fun requestRemoveGroup(group: OnDeviceGroup) = local.update {
        it.copy(removeGroup = RemoveGroupRequest(group.path, group.rows.mapTo(mutableSetOf()) { row -> row.entry.ref }))
    }

    /**
     * Removes exactly the [shown] files, as listed when the user confirmed, in one engine
     * operation away from the main thread.
     */
    fun confirmRemoveGroup(shown: OnDeviceGroup) {
        if (local.value.removeGroup?.path != shown.path) return
        local.update { it.copy(removeGroup = null) }
        if (shown.rows.any { it.pending }) {
            local.update { it.copy(message = FilesMessage.ChangePending) }
            return
        }
        val refs = shown.rows.map { it.entry.ref }
        // Deselecting the tapped file ends its download, so it does not open later by itself.
        if (pendingRef in refs) cancelPendingOpen()
        queue {
            val saved = engine.removeLocal(folderId, refs.map { it.path })
            if (!saved) local.update { it.copy(message = FilesMessage.SelectionNotSaved) }
        }
    }

    fun dismissRemoveGroup() = local.update { it.copy(removeGroup = null) }
    fun dismissDetails() = local.update { it.copy(details = null) }
    fun messageShown() = local.update { it.copy(message = null) }

    fun sync() {
        if (settings.preferences.value.syncNetwork != SyncNetwork.OFF && !engine.startSync()) {
            local.update { it.copy(message = FilesMessage.SyncNotStarted) }
        }
    }

    fun pause() = reportChange(engine.pauseSync())
    fun resume() {
        if (uiState.value.bar.let { it is SyncBar.Running && it.resumeBlock == null } && !engine.resumeSync()) {
            local.update { it.copy(message = FilesMessage.SyncNotStarted) }
        }
    }

    fun stop() = reportChange(engine.stopSync())

    private fun reportChange(saved: Boolean) {
        if (!saved) local.update { it.copy(message = FilesMessage.SyncNotChanged) }
    }
    fun turnOffOfflineMode() = settings.setOfflineMode(false)

    fun acceptOffer(offer: FolderOffer) {
        val failure = FilesMessage.FolderAcceptFailed(offer)
        val key = offer.offerKey
        offerRetries[key] = failure
        viewModelScope.launch {
            val accepted = engine.acceptFolder(offer)
            if (offerRetries[key] !== failure) return@launch
            if (accepted) {
                offerRetries.remove(key)
                local.update { it.copy(accepted = offer) }
            } else local.update { it.copy(message = failure) }
        }
    }

    fun consumeAccepted(): FolderOffer? = local.getAndUpdate { it.copy(accepted = null) }.accepted

    fun finishOfferRetry(failure: FilesMessage.FolderAcceptFailed, retry: Boolean) {
        val offer = failure.offer
        val key = offer.offerKey
        if (offerRetries[key] !== failure) return
        offerRetries.remove(key)
        if (retry) acceptOffer(offer)
    }

    fun ignoreOffer(offer: FolderOffer) {
        offerRetries.remove(offer.offerKey)
        engine.ignoreFolder(offer)
    }

    private fun downloadFailed(ref: FileRef) {
        val missing = engine.downloadSpaceMissing(ref)
        val message = when {
            missing > 0 -> FilesMessage.DownloadNeedsSpace(missing)
            engine.status.value.canDownload -> FilesMessage.SyncNotStarted
            else -> FilesMessage.DownloadUnavailable
        }
        local.update { it.copy(message = message) }
    }

    private fun build(
        status: EngineStatus,
        prefs: Preferences,
        listing: FileList?,
        ui: LocalUi,
        matches: SearchMatches? = null,
        queue: List<app.avoska.engine.PhoneChange>?,
    ): FilesUiState {
        val folder = status.folders.firstOrNull { it.id == folderId }
        val label = folder?.label ?: folderId
        val peers = status.devices.filter { it.id in folder?.deviceIds.orEmpty() }
        val source = peers.firstOrNull { it.connected } ?: peers.firstOrNull()
        val onDevice = listing?.onDevice?.let { files ->
            if (dir.isEmpty()) files else files.filter { it.ref.path.startsWith("$dir/") }
        }
        val sort = ui.sort ?: prefs.sortOrder
        fun shown(entry: Entry) = ui.keeps[entry.ref]?.let { entry.copy(keep = it.keep) } ?: entry
        // Search results can come from every folder: each row takes its own folder's rules.
        val takesChanges = status.folders.filter { it.takesChanges }.mapTo(mutableSetOf()) { it.id }
        // Paths of unconfirmed changes by folder; all of them while the queue cannot be read.
        val guarded = queue?.groupBy({ it.folderId }, { it.paths })
        fun row(entry: Entry, onDeviceTab: Boolean) = FileRow(
            shown(entry), onDeviceTab, changes = entry.ref.folderId in takesChanges,
            pending = guarded == null || guarded[entry.ref.folderId].orEmpty().any { paths -> paths.any { it.isAtOrUnder(entry.ref.path) } },
        )
        val rows = if (ui.tab == FilesTab.ALL) listing?.entries?.map { row(it, false) }
            else onDevice?.map { row(it, true) }
        val list = if (listing?.acceptFailed == true && ui.tab == FilesTab.ALL && status.listSource != ListSource.OFFLINE) {
            FilesList.Unavailable
        } else filesList(
            ui.tab, status.listSource, folder != null, listing?.listing, rows?.let { sortRows(it, sort) },
            status.folderConnections[folderId]?.elapsedNow(), !status.hasSelectionOrCopies,
            source?.let { it.name ?: it.id.substringBefore('-') },
            withoutSharingDevice = folder?.deviceCount == 0,
        ).let { found ->
            if (ui.tab != FilesTab.ON_DEVICE || found !is FilesList.Rows) return@let found
            val groups = groupOnDevice(found.entries, sort)
            found.copy(entries = groups.flatMap { it.rows }, groups = groups)
        }
        val search = matches?.let { found ->
            searchResults(found, ui.tab, sort, ::row) {
                when {
                    // This folder's own state says why, such as which computer is not connected.
                    !searchOnly && list !is FilesList.Rows -> list
                    status.listSource == ListSource.OFFLINE -> FilesList.Offline
                    found.folders.all { it.list.acceptFailed } -> FilesList.Unavailable
                    else -> FilesList.Getting()
                }
            }
        }
        // Row actions work on search results too; a row in both keeps the list's version.
        val byRef = search?.rows.orEmpty().associateBy { it.entry.ref } +
            (list as? FilesList.Rows)?.entries.orEmpty().associateBy { it.entry.ref }
        return FilesUiState(
            title = if (dir.isEmpty()) label else dir.substringAfterLast('/'),
            connectionDetails = status.connectionDetails(prefs),
            age = folderAge(folder),
            tab = ui.tab,
            sort = sort,
            sortMenu = ui.sortMenu,
            list = list,
            onDeviceBytes = onDevice?.takeUnless { searchOnly }?.sumOf { it.localBytes },
            bar = syncBar(status, prefs),
            canDownload = status.canDownload,
            offers = status.offerItems(),
            accepted = ui.accepted,
            introducerOffer = introducerOffer(status, prefs, ui),
            passwordProblem = status.folders.firstOrNull { it.id == folderId }?.deviceIds.orEmpty()
                .firstNotNullOfOrNull { id -> status.devices.firstOrNull { it.id == id && it.password != null } }
                ?.let { PasswordProblem(it.id, it.name ?: it.id.substringBefore('-'), it.password!!) },
            menu = ui.menu?.let(byRef::get),
            confirmRemove = ui.remove?.let(byRef::get),
            confirmRemoveGroup = ui.removeGroup?.let { request ->
                (list as? FilesList.Rows)?.groups?.firstOrNull { it.path == request.path }
                    ?.let { group -> group.copy(rows = group.rows.filter { it.entry.ref in request.refs }) }
                    ?.takeIf { it.rows.isNotEmpty() }
            },
            folderLabel = label,
            details = ui.details?.let(byRef::get),
            message = ui.message,
            confirmDownload = ui.confirmDownload,
            tapDownload = ui.tapDownload,
            open = ui.open,
            noPlayer = ui.noPlayer,
            allowInstalls = ui.allowInstalls,
            search = search,
            confirmDelete = ui.delete?.let(byRef::get),
            change = ui.change,
            confirmReset = ui.confirmReset,
            changesReadable = guarded != null,
        )
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
        const val FIRST_LISTING_WAIT_MILLIS = 2_000L
        /** The search screen's own listing: it has no folder. */
        val NO_FILES = FileList(null, emptyList(), emptyList())

        /**
         * Selection writes and Download now requests of every files screen, one at a time in the
         * order of the taps, so the last choice wins; off the main thread, as the engine reads
         * Syncthing's index for them.
         */
        @OptIn(ExperimentalCoroutinesApi::class)
        val selectionWrites = Dispatchers.IO.limitedParallelism(1)
    }
}

/** The reason nothing can download now, from the connection alone. */
private fun connectionBlock(status: EngineStatus): SyncBlock? = when (status.connection) {
    Connection.Disabled -> SyncBlock.OFFLINE_MODE
    Connection.Connecting -> SyncBlock.CONNECTING
    Connection.NoDevice -> SyncBlock.NO_DEVICE
    is Connection.Failed -> SyncBlock.ENGINE_FAILED
    is Connection.Online -> null
}

internal fun syncBar(status: EngineStatus, prefs: Preferences): SyncBar {
    val networkOff = prefs.syncNetwork == SyncNetwork.OFF
    status.sync?.takeUnless {
        it.kind == SyncKind.UPDATE && (it.starting ||
            (it.pauseReason == TransferPause.NETWORK && status.syncNetworkAllowed && !networkOff))
    }?.let { run ->
        val block = when {
            status.connection == Connection.Disabled -> SyncBlock.OFFLINE_MODE
            run.kind != SyncKind.SINGLE_DOWNLOAD && networkOff -> SyncBlock.NETWORK_OFF
            run.kind != SyncKind.SINGLE_DOWNLOAD && !status.syncNetworkAllowed -> SyncBlock.NETWORK_NOT_ALLOWED
            else -> null
        }
        return SyncBar.Running(
            doneBytes = run.doneBytes,
            totalBytes = run.totalBytes,
            fileNumber = run.fileNumber,
            fileCount = run.fileCount,
            paused = run.paused,
            resumeBlock = if (run.paused) block else null,
            pauseReason = run.pauseReason,
            kind = run.kind,
            starting = run.starting,
            waitingForDevice = run.waitingForDevice,
            networkBlock = status.networkBlock,
            secondsLeft = run.secondsLeft.takeUnless { run.paused || run.starting || run.waitingForDevice },
            changesLeft = run.changesLeft,
        )
    }
    val block = when {
        status.connection == Connection.Disabled -> SyncBlock.OFFLINE_MODE
        networkOff -> SyncBlock.NETWORK_OFF
        !status.syncNetworkAllowed -> SyncBlock.NETWORK_NOT_ALLOWED
        connectionBlock(status) != null -> connectionBlock(status)
        !status.hasPendingFiles && status.queuedChanges == 0 -> SyncBlock.NOTHING_TO_DOWNLOAD
        status.spaceRequired > status.freeBytes -> SyncBlock.NOT_ENOUGH_SPACE
        else -> null
    }
    return SyncBar.Idle(
        status.pendingBytes, status.freeBytes, block, status.failure, status.spaceRequired, status.networkBlock,
        showSelectionHint = !status.hasSelectionOrCopies,
    )
}

internal val FolderOffer.offerKey: Pair<String, String> get() = folderId to deviceId

internal fun EngineStatus.offerItems(): List<OfferItem> = pendingOffers.map { offer ->
    val device = devices.firstOrNull { it.id == offer.deviceId }
    OfferItem(
        offer,
        deviceName = device?.name ?: offer.deviceId.substringBefore('-'),
        needsPassword = offer.remoteEncrypted || device?.untrusted == true,
    )
}
