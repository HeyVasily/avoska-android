package app.avoska.ui.files

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.Preferences
import app.avoska.SyncNetwork
import app.avoska.engine.Connection
import app.avoska.engine.Entry
import app.avoska.engine.EngineStatus
import app.avoska.engine.EntryState
import app.avoska.engine.FileRef
import app.avoska.engine.FolderOffer
import app.avoska.engine.OpenTarget
import app.avoska.engine.PasswordCheck
import app.avoska.engine.SyncEngine
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncNetworkBlock
import app.avoska.engine.TransferPause
import app.avoska.open.MimeTypes
import app.avoska.open.OpenResult
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    ) : SyncBar
}

sealed interface FilesMessage {
    data object FileMissing : FilesMessage
    data object NoApp : FilesMessage
    data object DownloadUnavailable : FilesMessage
    data object SyncNotStarted : FilesMessage
    data class DownloadNeedsSpace(val bytes: Long) : FilesMessage
    data object SelectionNotSaved : FilesMessage
    data object RemoveFailed : FilesMessage
}

/** A folder offer; one that [needsPassword] opens the Folder password screen before it is accepted. */
data class OfferItem(val offer: FolderOffer, val deviceName: String, val needsPassword: Boolean)

/** A device of the folder whose folder password Syncthing refused. */
data class PasswordProblem(val deviceId: String, val deviceName: String, val check: PasswordCheck)

data class FilesUiState(
    val title: String,
    val connection: Connection,
    val tab: FilesTab = FilesTab.ALL,
    val sort: SortOrder = SortOrder.NAME,
    /** Null until the first file list arrives, so "not loaded" never looks like "empty". */
    val rows: List<FileRow>? = null,
    val onDeviceBytes: Long? = null,
    val firstIndex: FirstIndex = FirstIndex.Waiting(),
    val bar: SyncBar,
    val canDownload: Boolean,
    /** Flow 2: folders offered later by any device. */
    val offers: List<OfferItem> = emptyList(),
    /** A device of this folder whose folder password does not work. */
    val passwordProblem: PasswordProblem? = null,
    val menu: FileRow? = null,
    val confirmRemove: FileRow? = null,
    val details: FileRow? = null,
    val message: FilesMessage? = null,
    /**
     * One-shot: the screen opens this file in another app at once from its current activity,
     * after calling [FilesViewModel.openConsumed]. The view model has already looked it up.
     */
    val open: OpenRequest? = null,
    /** Flow 8: no app can play this video; the dialog suggests VLC. */
    val noPlayer: NoPlayer? = null,
)

sealed interface FirstIndex {
    data class Waiting(val deviceName: String? = null) : FirstIndex
    data object Ready : FirstIndex
    data object Offline : FirstIndex
    data object Removed : FirstIndex
}

/** A file to open and what the engine found for it: null when no copy is on the device. */
data class OpenRequest(val ref: FileRef, val target: OpenTarget?)

/** [showAddress] once neither a store app nor a browser could open VLC's page. */
data class NoPlayer(val ref: FileRef, val showAddress: Boolean = false)

private data class LocalUi(
    val tab: FilesTab = FilesTab.ALL,
    val sort: SortOrder = SortOrder.NAME,
    val menu: FileRef? = null,
    val remove: FileRef? = null,
    val details: FileRef? = null,
    val message: FilesMessage? = null,
    val open: OpenRequest? = null,
    val noPlayer: NoPlayer? = null,
)

/** Files at [dir] ("" is the root) of the shared folder [folderId]. */
class FilesViewModel(
    private val engine: SyncEngine,
    private val settings: AppSettings,
    private val folderId: String,
    private val dir: String,
) : ViewModel() {
    private val local = MutableStateFlow(LocalUi())
    private var pendingOpen: Job? = null
    /** The file [pendingOpen] opens. */
    private var pendingRef: FileRef? = null

    /** True while a tapped file is downloading and will open when the download ends. */
    internal val isOpenPending: Boolean get() = pendingOpen?.isActive == true

    /** The pending open, for tests to wait on. */
    @VisibleForTesting
    internal val openJob: Job? get() = pendingOpen

    private val onDeviceHere = engine.onDevice(folderId).map { list ->
        if (dir.isEmpty()) list else list.filter { it.ref.path.startsWith("$dir/") }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val firstIndex = engine.status
        .map { status -> (folderId in status.indexedFolders) to status.folderConnections[folderId] }
        .distinctUntilChanged()
        .flatMapLatest { (received, connectedSince) ->
            flow {
                val remaining = connectedSince?.let { 30.seconds - it.elapsedNow() }
                if (!received && (remaining == null || remaining.isPositive())) {
                    emit(false)
                    if (remaining == null) return@flow
                    delay(remaining)
                }
                emit(true)
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, folderId in engine.status.value.indexedFolders)

    private val initiallyPresent = engine.status.value.folders.any { it.id == folderId }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val folderSeen = engine.status
        .map { status -> status.folders.any { it.id == folderId } }
        .runningFold(initiallyPresent) { seen, present -> seen || present }
        .stateIn(viewModelScope, SharingStarted.Eagerly, initiallyPresent)

    val uiState: StateFlow<FilesUiState> =
        combine(
            engine.status,
            settings.preferences,
            engine.entries(folderId, dir).map<List<Entry>, List<Entry>?> { it }.onStart { emit(null) },
            onDeviceHere.onStart { emit(emptyList()) },
            combine(local, firstIndex, folderSeen, ::Triple),
        ) { status, prefs, entries, onDevice, (ui, indexReady, seen) ->
            build(status, prefs, entries, onDevice, ui, indexReady, seen)
        }
            .flowOn(Dispatchers.Default)
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
                FilesUiState(
                    title = if (dir.isEmpty()) {
                        engine.status.value.folders.firstOrNull { it.id == folderId }?.label.orEmpty()
                    } else {
                        dir.substringAfterLast('/')
                    },
                    connection = engine.status.value.connection,
                    bar = syncBar(engine.status.value, settings.preferences.value),
                    canDownload = engine.status.value.canDownload,
                ),
            )

    init {
        viewModelScope.launch {
            engine.status.map { it.removalFailed }.distinctUntilChanged().filter { it }.collect {
                local.update { it.copy(message = FilesMessage.RemoveFailed) }
            }
        }
    }

    fun selectTab(tab: FilesTab) = local.update { it.copy(tab = tab) }
    fun selectSort(sort: SortOrder) = local.update { it.copy(sort = sort) }

    fun toggleKeep(row: FileRow, keep: Boolean) {
        when {
            keep -> setKeep(row.entry.ref, true)
            row.entry.localBytes > 0 -> requestRemove(row.entry.ref)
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
        if (!engine.setKeep(ref, keep)) local.update { it.copy(message = FilesMessage.SelectionNotSaved) }
    }

    /**
     * Flows 6 and 8: a file on the device opens; otherwise it downloads and then opens, if this
     * screen is still shown. Folders are opened by the screen.
     */
    fun openFile(row: FileRow) {
        val entry = row.entry
        // An outdated copy opens as it is, without a download.
        val onDevice = entry.localBytes > 0
        val transfer = if (onDevice) null else engine.downloadNow(entry.ref) ?: run {
            downloadFailed(entry.ref)
            return
        }
        pendingOpen?.cancel()
        pendingRef = entry.ref
        pendingOpen = viewModelScope.launch {
            if (transfer != null) {
                // Ends when the file is on the device, or when the transfer that fetches it is gone
                // (finished, stopped, failed, or replaced). A paused transfer still counts: resuming
                // it opens the file.
                val state = engine.entries(folderId, entry.ref.parent).map { list -> list.firstOrNull { it.ref == entry.ref }?.state }
                val final = combine(state, engine.transferPresent(transfer), ::Pair).first { (s, present) ->
                    s == null || s == EntryState.OnDevice || !present
                }.first
                // The two flows arrive independently: a transfer that just ended may be seen before
                // the file it published. The engine marks the file before it ends the transfer, so a
                // fresh read shows it.
                if (final != EntryState.OnDevice && state.first() != EntryState.OnDevice) return@launch
            }
            // The lookup reads the catalogue and the disk; leaving the screen cancels it like the wait.
            val target = withContext(Dispatchers.IO) { engine.openTarget(entry.ref) }
            local.update { it.copy(open = OpenRequest(entry.ref, target)) }
        }
    }

    fun openConsumed() = local.update { it.copy(open = null) }

    /** What the screen's attempt to open [ref] came to. */
    fun opened(ref: FileRef, result: OpenResult) = local.update {
        when (result) {
            OpenResult.OPENED -> it
            OpenResult.MISSING -> it.copy(message = FilesMessage.FileMissing)
            OpenResult.NO_APP -> if (MimeTypes.isVideo(ref.path)) it.copy(noPlayer = NoPlayer(ref)) else it.copy(message = FilesMessage.NoApp)
        }
    }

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
        openConsumed()
    }

    fun showMenu(ref: FileRef) = local.update { it.copy(menu = ref) }
    fun dismissMenu() = local.update { it.copy(menu = null) }
    fun requestRemove(ref: FileRef) = local.update { it.copy(remove = ref) }

    fun onMenuAction(row: FileRow, action: MenuAction) {
        local.update { it.copy(menu = null) }
        when (action) {
            MenuAction.DOWNLOAD_NOW ->
                if (engine.downloadNow(row.entry.ref) == null) downloadFailed(row.entry.ref)
            MenuAction.OPEN -> openFile(row)
            MenuAction.REMOVE -> requestRemove(row.entry.ref)
            MenuAction.DETAILS -> local.update { it.copy(details = row.entry.ref) }
        }
    }

    fun confirmRemove() {
        local.value.remove?.let { setKeep(it, false) }
        local.update { it.copy(remove = null) }
    }

    fun dismissRemove() = local.update { it.copy(remove = null) }
    fun dismissDetails() = local.update { it.copy(details = null) }
    fun messageShown() = local.update { it.copy(message = null) }

    fun sync() {
        if (settings.preferences.value.syncNetwork != SyncNetwork.OFF && !engine.startSync()) {
            local.update { it.copy(message = FilesMessage.SyncNotStarted) }
        }
    }

    fun pause() = engine.pauseSync()
    fun resume() {
        if (uiState.value.bar.let { it is SyncBar.Running && it.resumeBlock == null } && !engine.resumeSync()) {
            local.update { it.copy(message = FilesMessage.SyncNotStarted) }
        }
    }

    fun stop() = engine.stopSync()
    fun turnOffOfflineMode() = settings.setOfflineMode(false)
    fun acceptOffer(offer: FolderOffer) = engine.acceptFolder(offer)
    fun ignoreOffer(offer: FolderOffer) = engine.ignoreFolder(offer)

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
        entries: List<Entry>?,
        onDevice: List<Entry>,
        ui: LocalUi,
        indexReady: Boolean,
        folderSeen: Boolean,
    ): FilesUiState {
        val folder = status.folders.firstOrNull { it.id == folderId }
        val label = folder?.label ?: folderId
        val peers = status.devices.filter { it.id in folder?.deviceIds.orEmpty() }
        val source = peers.firstOrNull { it.connected } ?: peers.firstOrNull()
        val firstIndex = when {
            folder == null && folderSeen -> FirstIndex.Removed
            status.connection == Connection.Disabled && folderId !in status.browsedFolders -> FirstIndex.Offline
            indexReady || folderId in status.indexedFolders -> FirstIndex.Ready
            else -> FirstIndex.Waiting(source?.let { it.name ?: it.id.substringBefore('-') })
        }
        // Rows only for the visible tab; menus and dialogs open from it.
        val shown = when {
            firstIndex == FirstIndex.Removed -> emptyList()
            ui.tab == FilesTab.ALL -> entries?.map { FileRow(it, location = null) }
            else -> onDevice.map { FileRow(it, location = locationOf(it, label)) }
        }
        val byRef = shown.orEmpty().associateBy { it.entry.ref }
        return FilesUiState(
            title = if (dir.isEmpty()) label else dir.substringAfterLast('/'),
            connection = status.connection,
            tab = ui.tab,
            sort = ui.sort,
            rows = shown?.let { sortRows(it, ui.sort) },
            firstIndex = firstIndex,
            onDeviceBytes = onDevice.sumOf { it.localBytes },
            bar = syncBar(status, prefs),
            canDownload = status.canDownload,
            offers = status.pendingOffers.map { offer ->
                val device = status.devices.firstOrNull { it.id == offer.deviceId }
                OfferItem(
                    offer,
                    deviceName = device?.name ?: offer.deviceId.substringBefore('-'),
                    needsPassword = offer.remoteEncrypted || device?.untrusted == true,
                )
            },
            passwordProblem = status.folders.firstOrNull { it.id == folderId }?.deviceIds.orEmpty()
                .firstNotNullOfOrNull { id -> status.devices.firstOrNull { it.id == id && it.password in PasswordCheck.PROBLEMS } }
                ?.let { PasswordProblem(it.id, it.name ?: it.id.substringBefore('-'), it.password!!) },
            menu = ui.menu?.let(byRef::get),
            confirmRemove = ui.remove?.let(byRef::get),
            details = ui.details?.let(byRef::get),
            message = ui.message,
            open = ui.open,
            noPlayer = ui.noPlayer,
        )
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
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
        )
    }
    val block = when {
        status.connection == Connection.Disabled -> SyncBlock.OFFLINE_MODE
        networkOff -> SyncBlock.NETWORK_OFF
        !status.syncNetworkAllowed -> SyncBlock.NETWORK_NOT_ALLOWED
        connectionBlock(status) != null -> connectionBlock(status)
        !status.hasPendingFiles -> SyncBlock.NOTHING_TO_DOWNLOAD
        status.spaceRequired > status.freeBytes -> SyncBlock.NOT_ENOUGH_SPACE
        else -> null
    }
    return SyncBar.Idle(
        status.pendingBytes, status.freeBytes, block, status.failure, status.spaceRequired, status.networkBlock,
        showSelectionHint = !status.hasSelectionOrCopies,
    )
}
