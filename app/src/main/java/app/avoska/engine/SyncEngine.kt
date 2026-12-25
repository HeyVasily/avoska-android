package app.avoska.engine

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.TimeMark

/**
 * Everything the screens need from Syncthing. [RestSyncEngine] is the real one (gomobile bridge
 * plus REST); [DemoSyncEngine] implements it in memory for tests and debug screenshot scenes.
 *
 * [status] is small and changes often. File lists are queried per folder level, so no caller ever
 * holds the whole tree. Every file reference carries its folder ID.
 */
interface SyncEngine {
    val status: StateFlow<EngineStatus>

    /** The browse, direct entries in [dir], and local copies across this folder. */
    fun fileList(folderId: String, dir: String): Flow<FileList>

    /**
     * Like [fileList] for the whole of [folderId]: files and folders at any depth whose name matches
     * [query] ([NameSearch]), and the matching local copies.
     */
    fun searchFiles(folderId: String, query: String): Flow<FileList>

    /** The last known index state without reading or enumerating any files. */
    fun folderListing(folderId: String): Listing? = null

    /**
     * Selects or deselects a file, or everything under a folder. Deselecting also removes everything
     * local at or under [ref]: published copies, catalogue entries and partial downloads. Returns
     * false when the choice could not be saved; it then holds until the app stops.
     */
    fun setKeep(ref: FileRef, keep: Boolean): Boolean

    /**
     * Deselects exactly [paths] of [folderId] and removes everything local at or under them, as
     * [setKeep] does for one, with a single durable journal write for all of them, so a restart
     * finishes the whole removal. Returns false when the choice could not be saved.
     */
    fun removeLocal(folderId: String, paths: List<String>): Boolean

    /**
     * Flow 6: downloads this file or folder at once, on any network, without starting anything else
     * that is selected and without resuming a paused sync. Selects it only if the download can start.
     * Returns the ID of the transfer that will fetch it, which is a running sync's when the download
     * joins it, or null when it cannot: offline, connecting, no device connected, or nothing to download.
     */
    fun downloadNow(ref: FileRef): Long?

    /**
     * Whether transfer [id] still runs, is paused, or is about to start. It follows the transfer
     * at once, without the delay [status] may have.
     */
    fun transferPresent(id: Long): Flow<Boolean>
    fun downloadSpaceMissing(ref: FileRef): Long = 0

    /**
     * Flow 8: the local copy of a file in the catalogue, current or outdated, with the subtitle
     * files next to it that are on the device too. Null when there is none. Reads the disk.
     */
    fun openTarget(ref: FileRef): OpenTarget?

    // User-initiated transfer lifecycle.
    fun startSync(): Boolean

    /**
     * A Sync that may also carry [classes] on the current network once, whatever the levels say:
     * the permission ends with the Sync, on another network or with a change of the levels.
     */
    fun syncOnce(classes: Set<TransferClass>): Boolean = startSync()

    /**
     * Allows changes on the current network while the returned release is not called, whatever the
     * levels say: pairing and the first-run wait need the computers' lists. Never saved.
     */
    fun holdChanges(): () -> Unit = {}
    /** False when the pause could not be saved: the sync or download then goes on. */
    fun pauseSync(): Boolean

    /** Resumes a paused sync or download; does nothing while it cannot download. */
    fun resumeSync(): Boolean

    /** False when the Stop could not be saved: the sync or download then goes on. */
    fun stopSync(): Boolean

    /**
     * Pull to refresh: dials the computers that are not connected now, without a restart and
     * without touching a transfer, and reads the list of [folderId] (null: every folder) again.
     * Returns true once a computer of the folder confirmed its index on its current connection and
     * has been quiet for a moment, false offline, when Syncthing cannot start, or after a timeout.
     */
    suspend fun refreshList(folderId: String?): Boolean = false

    /** Offline mode: when true the engine does not connect and uses no network. */
    fun setOffline(offline: Boolean)

    /**
     * Whether the app is on screen. Outside a download job Syncthing runs only while it is, and
     * offline mode is off; it stops when the app leaves the screen.
     */
    fun setAppVisible(visible: Boolean)

    /**
     * Whether the built-in player is all of the app that is on screen: Syncthing then runs as if the
     * app had left the screen. The app stays open, so a return to it does not lift a Stop.
     */
    fun setPlayerOnly(only: Boolean) = Unit

    /**
     * Checks network options as Syncthing's start would. Null when they are valid, otherwise the
     * reason, in English, for display under the form.
     */
    fun validateNetwork(networkJson: String): String?

    /**
     * Flow 1: adds a device by a validated ID and waits for it to connect. An [untrusted] device
     * gets only encrypted data, and folders shared with it take a folder password.
     * Waits for the session to determine whether the device can be added.
     */
    suspend fun addDevice(deviceId: String, untrusted: Boolean = false): AddDeviceResult
    /** Measures bytes covered by removal when collected and whenever its inputs change. */
    fun folderRemovalBytes(folderId: String): Flow<Long?> = flowOf(null)

    fun removeFolder(folderId: String): Boolean = false

    /** Changes made on the phone that no computer has confirmed yet, in the order they are sent. */
    val phoneChanges: StateFlow<List<PhoneChange>> get() = NO_PHONE_CHANGES

    /**
     * Renames or moves a file or a folder that is on the phone, on every computer too; [to] is
     * the new folder-relative path. Null when queued; a Sync then sends it. Otherwise why not.
     */
    fun renameFile(folderId: String, from: String, to: String): ChangeRefusal? = ChangeRefusal.UNAVAILABLE

    /** Deletes a file or a folder with its content that is on the phone, on every computer too. Null when queued. */
    fun deleteEverywhere(folderId: String, path: String): ChangeRefusal? = ChangeRefusal.UNAVAILABLE

    /**
     * Why [path] cannot be added now as a new file of [folderId], or null: its name, a file or
     * directory of that name ignoring case, or a queued change that uses it. Reads no disk.
     */
    fun newFileRefusal(folderId: String, path: String): ChangeRefusal? = ChangeRefusal.UNAVAILABLE

    /**
     * Adds [files] from another app as new files of [folderId]: queues each, then copies them
     * into the app one after another in the engine's scope, so leaving the screen does not stop
     * the copy, and asks for a Sync after each copy. Nothing is queued when any file is refused.
     */
    suspend fun addFiles(folderId: String, files: List<NewFile>): AddFilesResult {
        files.forEach { it.discard() }
        return AddFilesResult.Refused(files.map { ChangeRefusal.UNAVAILABLE })
    }

    /** Copies of added files in progress or failed, by change ID; a finished copy leaves the map. */
    val copies: StateFlow<Map<String, CopyProgress>> get() = NO_COPIES

    /**
     * Cancels a change that is not running and not confirmed; one that ran before only while the
     * index shows none of its result. False otherwise.
     */
    suspend fun cancelChange(id: String): Boolean = false

    /** False when the queue of changes could not be read: then no copy on the phone is removed. */
    val changeQueueReadable: StateFlow<Boolean> get() = READABLE

    /**
     * Sets an unreadable queue aside, dropping the changes no computer confirmed; files added on
     * the phone stay in the outbox. Afterwards copies can be removed again.
     */
    suspend fun resetChanges(): Boolean = false

    /**
     * True after the list of files to keep could not be read, until [confirmSelection]: the copies on
     * the phone are selected, and no partial download goes unless the user turns it off.
     */
    val selectionLost: StateFlow<Boolean> get() = NOT_LOST

    /** The user has chosen again what to keep. False when that could not be saved. */
    suspend fun confirmSelection(): Boolean = false

    suspend fun removeDevice(deviceId: String): Boolean = false

    suspend fun ignoreDevice(deviceId: String): Boolean

    suspend fun discoveryDeviceIds(): List<String>

    suspend fun setIntroducer(deviceId: String, enabled: Boolean): Boolean

    /** Gives a computer the user's [name] on this phone alone; an empty one returns the computer's own. */
    suspend fun renameDevice(deviceId: String, name: String): Boolean

    fun retryEngineStart()

    /** Accepts [offer]; [password] is the folder password, for an untrusted or encrypting device. */
    suspend fun acceptFolder(offer: FolderOffer, password: String? = null): Boolean

    /**
     * Accepts [offer] without a question if [automaticAcceptAllowed] still holds for Syncthing's
     * own state. Only for a computer the user is setting up, with the app on the screen.
     */
    suspend fun acceptFolderAutomatically(offer: FolderOffer): AutomaticFolderAcceptResult

    /** Submits the write in engine scope and returns its persistence result. */
    fun setFolderPassword(folderId: String, deviceId: String, password: String): Deferred<Boolean>

    /** Returns the in-flight write when the engine still owns it in this process. */
    fun activeFolderPasswordWrite(folderId: String, deviceId: String): Deferred<Boolean>? = null

    /**
     * The folder passwords, by folder and device ID, read from the running Syncthing for a backup;
     * null when it does not run or cannot be read. Never log or keep them.
     */
    suspend fun folderPasswords(): Map<String, Map<String, String>>?

    /** Reads the local setup after any interrupted offer recovery, without submitting a password. */
    suspend fun restoreFolderPassword(folderId: String, deviceId: String, forOffer: Boolean): FolderPasswordRestore

    fun ignoreFolder(offer: FolderOffer)

    /** Undoes [ignoreFolder]: the computer offers the folder again when it next connects, which this brings about. */
    suspend fun stopIgnoringFolder(deviceId: String, folderId: String): Boolean = false
}

sealed interface FolderPasswordRestore {
    data object Edit : FolderPasswordRestore
    data class Offer(val offer: FolderOffer, val configured: Boolean) : FolderPasswordRestore
    data object Unavailable : FolderPasswordRestore
    data object ReadFailed : FolderPasswordRestore
}

sealed interface AutomaticFolderAcceptResult {
    data object Accepted : AutomaticFolderAcceptResult
    data object Failed : AutomaticFolderAcceptResult
    /** The next attempt needs an offer refresh newer than [offerRefresh]. */
    data class OfferChanged(val offerRefresh: Long) : AutomaticFolderAcceptResult
}

/**
 * A file to open; [name] is its indexed name, for the MIME type. [ref] finds the file again after an
 * update; null for a file outside the catalogue.
 */
data class OpenTarget(
    val file: java.io.File,
    val name: String,
    val subtitles: List<java.io.File> = emptyList(),
    val ref: FileRef? = null,
)

data class FileRef(val folderId: String, val path: String) {
    val name: String get() = path.substringAfterLast('/')

    /** The directory that contains this entry; "" for the folder root. */
    val parent: String get() = path.substringBeforeLast('/', missingDelimiterValue = "")
}

enum class FileKind { FOLDER, VIDEO, DOCUMENT }

/** What a row says about an entry. Folders aggregate the state of their content. */
sealed interface EntryState {
    data object NotSelected : EntryState
    data object SomeSelected : EntryState

    /** Selected, not on the device yet. [queued] is true while a sync or download will fetch it. */
    data class Waiting(val queued: Boolean) : EntryState
    data class Downloading(val doneBytes: Long, val totalBytes: Long) : EntryState
    data object OnDevice : EntryState
    data object Outdated : EntryState
}

data class Entry(
    val ref: FileRef,
    val kind: FileKind,
    /** Files: their size. Folders: the total size of their content (flow 3). */
    val sizeBytes: Long,
    val modifiedMillis: Long,
    /** The keep switch: for a folder, true when everything inside is selected. */
    val keep: Boolean,
    val state: EntryState,
    /** Bytes of local copies; what removing it would free. */
    val localBytes: Long,
    /** A published local copy exists, including an empty copy while an update downloads. */
    val hasLocalCopy: Boolean,
    val selectedBytes: Long = if (keep) sizeBytes else 0L,
    /** Folders: every path inside is one an ignore line can hold, so a change from the phone can name it. */
    val namesSafe: Boolean = true,
) {
    val name: String get() = ref.name
    val isFolder: Boolean get() = kind == FileKind.FOLDER
}

data class PendingDevice(val id: String, val name: String)

data class Device(
    val id: String,
    val name: String?,
    /** It has sent its cluster configuration on its current connection, so it has accepted the phone. */
    val connected: Boolean,
    /** Folders shared with it take a folder password. */
    val untrusted: Boolean = false,
    /** A reported password problem on a share with this device. */
    val password: PasswordCheck? = null,
    val introducer: Boolean = false,
    val introducedBy: String? = null,
    /** When Syncthing last saw the device connected; null if never. */
    val lastSeen: java.time.Instant? = null,
    /**
     * It answered in this session and closed the connection because it has not accepted the phone
     * ([ApprovalWatch]). False says nothing: a computer can also refuse without an answer.
     */
    val awaitingApproval: Boolean = false,
    /** The folders it offers that the user chose to ignore, while Syncthing's configuration is known. */
    val ignoredFolders: List<IgnoredFolder> = emptyList(),
)

data class IgnoredFolder(val id: String, val label: String)

data class SharedFolder(
    val id: String,
    val label: String,
    val deviceCount: Int,
    val deviceIds: List<String> = emptyList(),
    /** Devices this folder is shared with under a folder password. */
    val passwordDeviceIds: Set<String> = emptySet(),
    /** Wall-clock time a finished run last left nothing selected to fetch here, with a peer connected. */
    val syncedAtMillis: Long? = null,
    /**
     * Wall-clock time a computer of this folder last confirmed its index, in this or an earlier
     * session: when it sent its cluster configuration or an index, and while it stayed connected.
     */
    val listConfirmedMillis: Long? = null,
    /**
     * A computer of this folder confirmed its index on its current connection, so the list is
     * current. Unlike [ListSource.LIVE], which says only that the phone's index was read.
     */
    val listCurrent: Boolean = false,
    /** Something in it is selected, on the phone, or queued from the phone. */
    val inUse: Boolean = false,
    /** Connected computers that do not share it with the phone any more, and those that paused it. */
    val notSharedBy: Set<String> = emptySet(),
    val pausedOn: Set<String> = emptySet(),
    /** Connected computers of which Syncthing has not said yet whether they do either. */
    val sharingUnknown: Set<String> = emptySet(),
) {
    /** A trusted computer shares it: an encrypted-only device never confirms a change. */
    val takesChanges: Boolean get() = deviceIds.any { it !in passwordDeviceIds }
}

/** A folder a connected device wants to share with this phone. */
data class FolderOffer(
    val folderId: String,
    val label: String,
    val deviceId: String,
    /** The device holds this folder encrypted: accepting it needs the folder password. */
    val remoteEncrypted: Boolean = false,
    /** The device would hold this phone's copy encrypted: it treats the phone as untrusted. */
    val receiveEncrypted: Boolean = false,
)

sealed interface Connection {
    data object Connecting : Connection
    data class Online(val connected: Int, val total: Int) : Connection
    /** Running, but no device is connected. */
    data object NoDevice : Connection
    /** Offline mode: the engine does not connect. */
    data object Disabled : Connection

    /** Syncthing could not start, or stopped by itself; [reason] is for logs, not for users. */
    data class Failed(val reason: String) : Connection
}

enum class SyncKind { SYNC, SINGLE_DOWNLOAD, UPDATE }

/** How Syncthing reaches the devices it is connected to, by its own `isLocal` classification. */
enum class PeerLinks {
    /** Syncthing is not running. */
    UNKNOWN,
    NONE,
    /** Some connected device has a local link. */
    LOCAL,
    /** Every connected device is reached over the internet or a relay. */
    INTERNET,
}

data class SyncStatus(
    val kind: SyncKind,
    val doneBytes: Long,
    val totalBytes: Long,
    val fileNumber: Int,
    val fileCount: Int,
    val paused: Boolean,
    val pauseReason: TransferPause? = null,
    val starting: Boolean = false,
    val waitingForDevice: Boolean = false,
    /** Identifies the transfer: unique per transfer, the same while it is paused and resumed. */
    val id: Long,
    /** Seconds left at the recent download rate, null while the rate is not known. */
    val secondsLeft: Long? = null,
    /** Files this transfer has finished; [fileNumber] is the one in progress. */
    val filesDone: Int = 0,
    /** Changes from the phone this transfer is sending now, the one in progress included. */
    val changesLeft: Int = 0,
) {
    val stage: RunStage get() = runStage(starting, changesLeft, fileCount)
}

/** What a running transfer shows: files and bytes only once it has files to download. */
enum class RunStage { STARTING, SENDING_CHANGES, PREPARING, DOWNLOADING }

fun runStage(starting: Boolean, changesLeft: Int, fileCount: Int): RunStage = when {
    starting -> RunStage.STARTING
    changesLeft > 0 -> RunStage.SENDING_CHANGES
    fileCount == 0 -> RunStage.PREPARING
    else -> RunStage.DOWNLOADING
}

/** Flow 7: why the last sync ended without finishing. */
enum class SyncFailure {
    CONNECTION_LOST,
    OUT_OF_SPACE,
    /** A connected computer did not send a file: missing there, still changing, or unreadable. */
    NOT_SENT,
    /** The phone's storage failed. */
    STORAGE,
    /** Syncthing did not give the list of a folder. */
    LIST_UNREAD,
    /** Android did not take the job. */
    REFUSED,
    OTHER,
}

data class EngineStatus(
    val thisDeviceId: String,
    val connection: Connection,
    val devices: List<Device>,
    val folders: List<SharedFolder>,
    val pendingOffers: List<FolderOffer>,
    /** The running or paused sync or single-file download, if any. */
    val sync: SyncStatus?,
    val failure: SyncFailure?,
    /** Bytes still to download for everything selected, in all folders. */
    val pendingBytes: Long,
    /** Bytes of local copies, current or outdated, in all folders. */
    val onDeviceBytes: Long,
    val freeBytes: Long,
    val spaceRequired: Long = pendingBytes,
    val hasPendingFiles: Boolean = pendingBytes > 0,
    /** Per class that cannot transfer on this network now, what it waits for ([Decision.waits]). */
    val networkWaits: Map<TransferClass, NetworkWait> = emptyMap(),
    /** A deselected copy could not be deleted; it is retried at the next start. */
    val removalFailed: Boolean = false,
    /** Saved network servers wait for the running transfer to end before Syncthing restarts with them. */
    val networkPending: Boolean = false,
    val thisDeviceName: String = "",
    val listSource: ListSource = ListSource.STARTING,
    /** Start of the current uninterrupted connection to at least one peer of each folder. */
    val folderConnections: Map<String, TimeMark> = emptyMap(),
    val hasSelectionOrCopies: Boolean = hasPendingFiles || onDeviceBytes > 0,
    /**
     * The selection and the copies on the phone are read. Until then, shortly after the app opens,
     * nothing here counts them, and no screen may say that there are none: a folder counts as in use.
     */
    val libraryRead: Boolean = true,
    /** Every folder the user ever removed: a new offer of one needs an explicit accept. */
    val removedFolders: Set<String> = emptySet(),
    /** Folders being removed now, until Syncthing's configuration no longer has them. */
    val removingFolders: Set<String> = emptySet(),
    /** Advances on a fresh offer observation even if the observed list is identical. */
    val offerRefresh: Long = 0,
    val pendingDevices: List<PendingDevice> = emptyList(),
    /** Wall-clock time of the last finished sync; a change means another one finished. */
    val lastSyncMillis: Long? = null,
    /** [pendingOffers] is this session's read of Syncthing's pending folders, not an empty start. */
    val offersRead: Boolean = listSource == ListSource.LIVE,
    /** Changes from the phone waiting to be sent: a Sync sends them even with nothing to download. */
    val queuedChanges: Int = 0,
    /** Of [queuedChanges], those whose last attempt failed. */
    val failedChanges: Int = 0,
    /** Bytes of the selected files whose class waits for its network ([networkWaits]). */
    val waitingBytes: Long = 0,
    /** Of [queuedChanges], those whose class waits for its network: all of them, or large new files. */
    val waitingChanges: Int = 0,
    /** Bytes of the new files among [waitingChanges]. */
    val waitingSendBytes: Long = 0,
    /** The level the default network needs, null without one: what a one-time permission covers. */
    val network: NetworkLevel? = null,
    /** The default network is Wi-Fi: a metered one is another phone's hotspot or limited, not mobile data. */
    val onWifi: Boolean = false,
    /** The session is young: computers that are not connected yet can still be connecting. */
    val settling: Boolean = false,
) {
    val canDownload: Boolean get() = connection is Connection.Online

    /** What changes wait for, or null when a Sync may run on this network. */
    val changesWait: NetworkWait? get() = networkWaits[TransferClass.CHANGES]
}


enum class ListSource { OFFLINE, FAILED, LIVE, STARTING }
enum class Listing { INDEXED, UNCONFIRMED }

data class FileList(
    val listing: Listing?,
    val entries: List<Entry>,
    val onDevice: List<Entry>,
    val acceptFailed: Boolean = false,
)

internal fun listingForBrowse(receipt: Boolean, tree: List<RemoteEntry>?): Listing? = when {
    tree == null -> null
    receipt || tree.isNotEmpty() -> Listing.INDEXED
    else -> Listing.UNCONFIRMED
}

private val NO_PHONE_CHANGES: StateFlow<List<PhoneChange>> = kotlinx.coroutines.flow.MutableStateFlow(emptyList())
private val NO_COPIES: StateFlow<Map<String, CopyProgress>> = kotlinx.coroutines.flow.MutableStateFlow(emptyMap())
private val NOT_LOST: StateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(false)
private val READABLE: StateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(true)

/**
 * A file another app shares: its folder-relative [path], its size when known, and its content.
 * [discard] is called once the copy has ended or will not run, so a stream opened in advance is
 * closed.
 */
class NewFile(path: String, val size: Long?, val discard: () -> Unit = {}, val open: () -> java.io.InputStream) {
    val path = PhoneChanges.composed(path)
}

sealed interface AddFilesResult {
    /** The change ID of each file, in order. */
    data class Queued(val ids: List<String>) : AddFilesResult

    /** Why each file was refused, null for one that could be added; nothing was queued. */
    data class Refused(val refusals: List<ChangeRefusal?>) : AddFilesResult
}

/**
 * The copy of an added file to [path] of [folderId]: [totalBytes] is null when the source did not
 * say. A failed copy stays until it is dismissed with cancelChange, so Files can say so.
 */
data class CopyProgress(
    val doneBytes: Long,
    val totalBytes: Long?,
    val failed: Boolean = false,
    val folderId: String = "",
    val path: String = "",
)
