package app.avoska.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** The local copy of a remote file. */
enum class LocalCopy { NONE, CURRENT, OUTDATED }

/** A file in the demo folder's global state. */
data class DemoFile(
    val ref: FileRef,
    val sizeBytes: Long,
    val modifiedMillis: Long,
    val kind: FileKind,
    val keep: Boolean,
    val local: LocalCopy,
) {
    val needsDownload: Boolean get() = keep && local != LocalCopy.CURRENT
}

/** A sync or single-file download: [queue] in order, complete files included. [id] identifies it, paused or not. */
/** [changesLeft]: changes from the phone the run sends before its [queue]. */
data class DemoRun(val kind: SyncKind, val queue: List<FileRef>, val paused: Boolean, val id: Long, val changesLeft: Int = 0)

data class DemoState(
    val thisDeviceId: String,
    val files: Map<FileRef, DemoFile>,
    val devices: List<Device>,
    val folders: List<SharedFolder>,
    val offers: List<FolderOffer>,
    val connecting: Boolean,
    val offline: Boolean,
    /** The run that downloads now, or is paused. */
    val active: DemoRun?,
    /** A paused sync set aside while a single-file download runs (flow 6). */
    val suspended: DemoRun?,
    /** Bytes received for incomplete files. Kept after Pause and Stop. */
    val partial: Map<FileRef, Long>,
    val failure: SyncFailure?,
    val freeBytes: Long,
    val indexedFolders: Set<String> = folders.mapTo(mutableSetOf()) { it.id },
    val folderConnections: Map<String, TimeMark> = emptyMap(),
    val removedFolders: Set<String> = emptySet(),
    /** Removed while Syncthing is stopped or starting, like the real engine's removal journal. */
    val removingFolders: Set<String> = emptySet(),
    val pendingDevices: List<PendingDevice> = emptyList(),
    val discoveryIds: List<String> = emptyList(),
    val pairingDevices: Set<String> = emptySet(),
    /** When a computer last confirmed each folder's list, while none of its computers is connected. */
    val listConfirmed: Map<String, Long> = emptyMap(),
    /** The current network's level and what waits on it, as the network levels decide; scenes set them. */
    val network: NetworkLevel? = NetworkLevel.WIFI,
    val networkWaits: Map<TransferClass, NetworkWait> = emptyMap(),
    /** Changes from the phone waiting to be sent, as a scene shows them. */
    val queuedChanges: Int = 0,
    /** The size of the new files among [queuedChanges]. */
    val queuedSendBytes: Long = 0,
    /** How many of [queuedChanges] failed. */
    val failedChanges: Int = 0,
)

/**
 * An in-memory engine with demo data. Nothing touches the network or disk. Time is simulated:
 * while [autoAdvance] is true, connections complete after a short delay and downloads advance by
 * [bytesPerTick] every [tickMillis]. Tests and debug scenes turn it off and drive the simulation
 * with [advance] and [connectPendingDevices].
 */
class DemoSyncEngine(
    private val scope: CoroutineScope,
    initial: DemoState = DemoData.initialState(),
    autoAdvance: Boolean = true,
    private val tickMillis: Long = 200L,
    private val bytesPerTick: Long = 120L * MB,
    private val clock: TimeSource = TimeSource.Monotonic,
) : SyncEngine {
    private val lock = Any()
    private val state = MutableStateFlow(initial)
    private val mutableStatus = MutableStateFlow(initial.toStatus())
    override val status: StateFlow<EngineStatus> = mutableStatus.asStateFlow()
    private var ticker: Job? = null
    private var lastRunId = 0L

    @Volatile
    var autoAdvance: Boolean = autoAdvance
        set(value) {
            field = value
            if (value) startTicker()
        }

    init {
        if (initial.connecting) scheduleConnect(CONNECT_DELAY_MILLIS)
    }

    private fun DemoState.listing(folderId: String): Listing? = when {
        folders.none { it.id == folderId } -> null
        folderId in indexedFolders || files.keys.any { it.folderId == folderId } -> Listing.INDEXED
        else -> Listing.UNCONFIRMED
    }

    override fun folderListing(folderId: String): Listing? = state.value.listing(folderId)

    override fun fileList(folderId: String, dir: String): Flow<FileList> =
        state.map { s ->
            val entries = s.entriesAt(folderId, dir)
            val local = s.files.values
                .filter { it.ref.folderId == folderId && it.local != LocalCopy.NONE }
                .map { s.fileEntry(it) }
            FileList(s.listing(folderId), entries, local)
        }.distinctUntilChanged().flowOn(Dispatchers.Default)

    override fun searchFiles(folderId: String, query: String): Flow<FileList> {
        val search = NameSearch(query)
        return state.map { s ->
            val inFolder = s.files.values.filter { it.ref.folderId == folderId }
            val folders = inFolder.flatMap { f -> f.ref.path.split('/').dropLast(1).runningReduce { a, b -> "$a/$b" } }
                .distinct().filter(search::matches)
                .map { path -> s.folderEntry(FileRef(folderId, path), inFolder.filter { it.ref.path.startsWith("$path/") }) }
            val files = inFolder.filter { search.matches(it.ref.path) }
            FileList(s.listing(folderId), files.map { s.fileEntry(it) } + folders, files.filter { it.local != LocalCopy.NONE }.map { s.fileEntry(it) })
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }

    override fun setKeep(ref: FileRef, keep: Boolean): Boolean {
        mutate { s -> keepChanged(s, ref, keep) }
        return true
    }

    override fun removeLocal(folderId: String, paths: List<String>): Boolean {
        mutate { s -> paths.fold(s) { state, path -> keepChanged(state, FileRef(folderId, path), keep = false) } }
        return true
    }

    private fun keepChanged(s: DemoState, ref: FileRef, keep: Boolean): DemoState {
        val affected = s.filesUnder(ref).map { it.ref }.toSet()
        return if (keep) {
            s.copy(files = s.files.mapAffected(affected) { it.copy(keep = true) })
        } else {
            val freed = affected.sumOf { r ->
                val f = s.files.getValue(r)
                (if (f.local != LocalCopy.NONE) f.sizeBytes else 0L) + (s.partial[r] ?: 0L)
            }
            s.copy(
                files = s.files.mapAffected(affected) { it.copy(keep = false, local = LocalCopy.NONE) },
                partial = s.partial - affected,
                active = s.active?.without(affected),
                suspended = s.suspended?.without(affected),
                freeBytes = s.freeBytes + freed,
            ).finishRunsWithoutWork()
        }
    }

    /** The demo never starts Syncthing, so any well-formed choice is accepted. */
    override fun validateNetwork(networkJson: String): String? = null

    /** The demo has no files on disk. */
    override fun openTarget(ref: FileRef): OpenTarget? = null

    override fun downloadNow(ref: FileRef): Long? {
        var started: Long? = null
        mutate { s ->
            val targets = s.filesUnder(ref).filter { it.local != LocalCopy.CURRENT }.map { it.ref }
            if (!s.canDownload || targets.isEmpty()) return@mutate s
            val selected = s.copy(files = s.files.mapAffected(targets.toSet()) { it.copy(keep = true) }, failure = null)
            val active = s.active
            when {
                // A running sync fetches these first; nothing else is added.
                active != null && !active.paused -> {
                    started = active.id
                    selected.copy(active = active.copy(queue = targets + (active.queue - targets.toSet())))
                }
                // A paused run is set aside until this download ends. There is only one set-aside
                // run: a paused download replaced here rejoins it, so its files keep waiting. That
                // download ends as a transfer either way: its files wait under the set-aside run's
                // ID, or under a new one when nothing was set aside. A paused sync keeps its ID.
                active != null -> selected.copy(
                    active = DemoRun(SyncKind.SINGLE_DOWNLOAD, targets, paused = false, id = ++lastRunId).also { started = it.id },
                    suspended = (
                        s.suspended?.absorb(active)
                            ?: if (active.kind == SyncKind.SYNC) active else active.copy(id = ++lastRunId)
                        ).without(targets.toSet()),
                ).finishRunsWithoutWork()
                else -> selected.copy(
                    active = DemoRun(SyncKind.SINGLE_DOWNLOAD, targets, paused = false, id = ++lastRunId).also { started = it.id },
                    suspended = s.suspended?.without(targets.toSet()),
                ).finishRunsWithoutWork()
            }
        }
        if (started != null) startTicker()
        return started
    }

    override fun transferPresent(id: Long): Flow<Boolean> =
        state.map { s -> s.active?.id == id || s.suspended?.id == id }.distinctUntilChanged()

    override fun startSync(): Boolean {
        var started = false
        mutate { s ->
            val queue = s.files.values.filter { it.needsDownload }.map { it.ref }
            if (!s.canDownload || s.active != null || s.suspended != null || queue.isEmpty()) return@mutate s
            started = true
            s.copy(active = DemoRun(SyncKind.SYNC, queue, paused = false, id = ++lastRunId), failure = null)
        }
        if (started) startTicker()
        return started
    }

    override fun pauseSync(): Boolean {
        mutate { s -> s.copy(active = s.active?.copy(paused = true)) }
        return true
    }

    override fun resumeSync(): Boolean {
        var resumed = false
        mutate { s ->
            if (!s.canDownload) return@mutate s
            val run = s.active ?: s.suspended ?: return@mutate s
            resumed = true
            s.copy(active = run.copy(paused = false), suspended = if (s.active == null) null else s.suspended)
        }
        if (resumed) startTicker()
        return resumed
    }

    override fun stopSync(): Boolean {
        mutate { s -> if (s.active != null) s.copy(active = null) else s.copy(suspended = null) }
        return true
    }

    override fun setOffline(offline: Boolean) {
        mutate { s ->
            when {
                offline -> s.copy(offline = true, connecting = false, active = s.active?.copy(paused = true))
                s.offline -> s.copy(offline = false, connecting = true)
                else -> s
            }
        }
        if (!offline && state.value.connecting) scheduleConnect(CONNECT_DELAY_MILLIS)
    }

    /** The demo has no Syncthing to start or stop. */
    override fun setAppVisible(visible: Boolean) = Unit

    override suspend fun addDevice(deviceId: String, untrusted: Boolean): AddDeviceResult {
        val result = synchronized(lock) {
            val current = state.value
            if (current.offline) return@synchronized AddDeviceResult.Offline
            val existing = current.devices.firstOrNull { it.id == deviceId }
            checkNewDevice(deviceId, untrusted, current.thisDeviceId, existing?.untrusted)?.let { return@synchronized it }
            mutate { s ->
                s.copy(
                    pendingDevices = s.pendingDevices.filterNot { it.id == deviceId },
                    pairingDevices = if (existing == null) s.pairingDevices + deviceId else s.pairingDevices,
                    devices = if (existing != null) s.devices
                        else s.devices + Device(deviceId, s.pendingDevices.find { it.id == deviceId }?.name, connected = false, untrusted = untrusted),
                )
            }
            AddDeviceResult.Added
        }
        if (result == AddDeviceResult.Added) scheduleConnect(PAIRING_DELAY_MILLIS)
        return result
    }

    fun showNearbyDevices(ids: List<String>) = mutate { it.copy(discoveryIds = ids) }

    override suspend fun discoveryDeviceIds(): List<String> = state.value.let { if (it.offline) emptyList() else it.discoveryIds }

    override suspend fun ignoreDevice(deviceId: String): Boolean = synchronized(lock) {
        if (state.value.offline) return@synchronized false
        mutate { s -> s.copy(pendingDevices = s.pendingDevices.filterNot { it.id == deviceId }) }
        true
    }

    override suspend fun renameDevice(deviceId: String, name: String): Boolean = synchronized(lock) {
        if (state.value.offline || state.value.devices.none { it.id == deviceId }) return@synchronized false
        val saved = computerName(name).ifEmpty { DemoData.initialState().devices.find { it.id == deviceId }?.name }
        mutate { s -> s.copy(devices = s.devices.map { if (it.id == deviceId) it.copy(name = saved) else it }) }
        true
    }

    override suspend fun setIntroducer(deviceId: String, enabled: Boolean): Boolean = synchronized(lock) {
        val device = state.value.devices.firstOrNull { it.id == deviceId }
        if (state.value.offline || device == null || (enabled && device.untrusted)) return@synchronized false
        mutate { s ->
            s.copy(devices = s.devices.map { if (it.id == deviceId) it.copy(introducer = enabled) else it })
        }
        true
    }

    override fun retryEngineStart() = Unit

    override suspend fun acceptFolderAutomatically(offer: FolderOffer): AutomaticFolderAcceptResult = synchronized(lock) {
        val s = state.value
        val folder = s.folders.firstOrNull { it.id == offer.folderId }
        val device = s.devices.firstOrNull { it.id == offer.deviceId && it.connected }
        if (s.offline || device == null || offer !in s.offers ||
            askedBecause(offer, device.untrusted, s.removedFolders, folder?.let { s.inUse(it.id) }, s.folders.size) != null
        ) {
            val observed = mutableStatus.value
            // The demo can publish its fresh observation immediately while holding the lock.
            mutableStatus.value = observed.copy(offerRefresh = observed.offerRefresh + 1)
            return@synchronized AutomaticFolderAcceptResult.OfferChanged(observed.offerRefresh)
        }
        applyFolderAccept(offer, password = null)
        AutomaticFolderAcceptResult.Accepted
    }

    override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean {
        applyFolderAccept(offer, password)
        return true
    }

    private fun applyFolderAccept(offer: FolderOffer, password: String?) {
        mutate { s ->
            // Like the real engine, an accept leaves a configured share as it is.
            if (s.folders.any { it.id == offer.folderId && offer.deviceId in it.deviceIds }) {
                return@mutate s.copy(offers = s.offers - offer)
            }
            val folders = if (s.folders.any { it.id == offer.folderId }) {
                s.folders.map {
                    if (it.id != offer.folderId) it
                    else it.copy(deviceCount = it.deviceCount + 1, deviceIds = it.deviceIds + offer.deviceId)
                }
            } else {
                s.folders + SharedFolder(offer.folderId, offer.label, deviceCount = 1, deviceIds = listOf(offer.deviceId))
            }
            val accepted = s.copy(offers = s.offers - offer, folders = folders)
            if (password == null) accepted else accepted.withPassword(offer.folderId, offer.deviceId)
        }
    }

    override fun setFolderPassword(folderId: String, deviceId: String, password: String): Deferred<Boolean> {
        var shared = false
        mutate {
            shared = it.folders.any { folder -> folder.id == folderId && deviceId in folder.deviceIds }
            if (shared) it.withPassword(folderId, deviceId) else it
        }
        return CompletableDeferred(shared)
    }

    override suspend fun folderPasswords(): Map<String, Map<String, String>>? = status.value
        .takeUnless { it.connection == Connection.Disabled }
        ?.folders?.filter { it.passwordDeviceIds.isNotEmpty() }
        ?.associate { f -> f.id to f.passwordDeviceIds.associateWith { "demo" } }

    /** Like the real engine, a saved password leaves the device's trust as it is. */
    private fun DemoState.withPassword(folderId: String, deviceId: String) = copy(
        folders = folders.map { if (it.id == folderId) it.copy(passwordDeviceIds = it.passwordDeviceIds + deviceId) else it },
    )

    override suspend fun restoreFolderPassword(folderId: String, deviceId: String, forOffer: Boolean): FolderPasswordRestore {
        val state = status.value
        if (state.connection == Connection.Disabled) return FolderPasswordRestore.ReadFailed
        val folder = state.folders.firstOrNull { it.id == folderId && deviceId in it.deviceIds }
        if (!forOffer) return folder?.let { FolderPasswordRestore.Edit }
            ?: FolderPasswordRestore.Unavailable
        val pending = state.pendingOffers.firstOrNull { it.folderId == folderId && it.deviceId == deviceId }
        val offer = pending ?: folder?.let { FolderOffer(it.id, it.label, deviceId) }
        return if (offer == null) FolderPasswordRestore.Unavailable
        else FolderPasswordRestore.Offer(offer, configured = folder != null)
    }

    /** Debug scenes: reports a password problem on one of the device's shares. */
    fun showPasswordProblem(deviceId: String, problem: PasswordCheck) = mutate { s ->
        s.copy(devices = s.devices.map { if (it.id == deviceId) it.copy(password = problem) else it })
    }

    override fun ignoreFolder(offer: FolderOffer) = mutate { s ->
        s.copy(offers = s.offers - offer, devices = s.devices.map {
            if (it.id != offer.deviceId) it
            else it.copy(ignoredFolders = it.ignoredFolders.filter { f -> f.id != offer.folderId } + IgnoredFolder(offer.folderId, offer.label))
        })
    }

    override suspend fun stopIgnoringFolder(deviceId: String, folderId: String): Boolean = synchronized(lock) {
        val ignored = state.value.devices.firstOrNull { it.id == deviceId }?.ignoredFolders?.firstOrNull { it.id == folderId }
        if (state.value.offline || ignored == null) return@synchronized false
        mutate { s ->
            s.copy(
                offers = s.offers + FolderOffer(folderId, ignored.label, deviceId),
                devices = s.devices.map { if (it.id == deviceId) it.copy(ignoredFolders = it.ignoredFolders - ignored) else it },
            )
        }
        true
    }

    /** Simulation: finishes connecting, and new devices connect and offer a folder. */
    fun connectPendingDevices() = mutate { s ->
        val newDevices = s.devices.filter { it.id in s.pairingDevices && !s.offline }
        val offers = newDevices
            .map { FolderOffer(DemoData.OFFERED_FOLDER_ID, DemoData.OFFERED_FOLDER_LABEL, it.id, remoteEncrypted = it.untrusted) }
            .filter { offer -> s.folders.none { it.id == offer.folderId } && offer !in s.offers }
        s.copy(
            connecting = false,
            removingFolders = if (s.offline) s.removingFolders else emptySet(),
            devices = s.devices.map {
                if (it in newDevices) it.copy(name = it.name ?: DemoData.NEW_DEVICE_NAME, connected = true) else it
            },
            pairingDevices = s.pairingDevices - newDevices.map { it.id }.toSet(),
            offers = s.offers + offers,
        )
    }

    /** Simulation: changes a connection while leaving pending offers available. */
    /** Says a computer last confirmed [folderId]'s list at [millis], wall-clock time. */
    fun confirmList(folderId: String, millis: Long) = mutate { s -> s.copy(listConfirmed = s.listConfirmed + (folderId to millis)) }

    /** Waits for a computer of the folder to connect, as the real engine waits for its index. */
    override suspend fun refreshList(folderId: String?): Boolean = withTimeoutOrNull(REFRESH_TIMEOUT_MILLIS) {
        status.first { s -> s.folders.any { (folderId == null || it.id == folderId) && it.listCurrent } }
        true
    } ?: false

    fun setDeviceConnected(deviceId: String, connected: Boolean) = mutate { s ->
        s.copy(devices = s.devices.map { if (it.id == deviceId) it.copy(connected = connected) else it })
    }

    /** Simulation: starts over from [initial], as a new engine would (debug store scenes). */
    fun reset(initial: DemoState) = mutate { initial }

    /** Shows [level] as the current network, with [waits] for the classes the levels keep off it. */
    fun showNetwork(
        level: NetworkLevel?,
        waits: Map<TransferClass, NetworkWait>,
        queuedChanges: Int = 0,
        failure: SyncFailure? = null,
        queuedSendBytes: Long = 0,
    ) = mutate {
        it.copy(network = level, networkWaits = waits, queuedChanges = queuedChanges, failure = failure, queuedSendBytes = queuedSendBytes)
    }

    /** Simulation: an index arrives, with any entries supplied by the peer. */
    fun receiveIndex(folderId: String, files: List<DemoFile> = emptyList()) = mutate { s ->
        check(s.folders.any { it.id == folderId })
        check(files.all { it.ref.folderId == folderId })
        s.copy(indexedFolders = s.indexedFolders + folderId, files = s.files + files.associateBy { it.ref })
    }

    override fun folderRemovalBytes(folderId: String): Flow<Long?> = state.map { snapshot ->
        val active = snapshot.active?.takeUnless { it.paused }?.let(snapshot::currentOf)
        if (active?.ref?.folderId == folderId || snapshot.folders.none { it.id == folderId }) {
            null
        } else {
            val published = snapshot.files.values.filter { it.ref.folderId == folderId && it.local != LocalCopy.NONE }
            published.sumOf { it.sizeBytes } + snapshot.partial.filterKeys { it.folderId == folderId }.values.sum()
        }
    }.distinctUntilChanged()

    override fun removeFolder(folderId: String): Boolean {
        mutate { s ->
            val freed = s.files.values.filter { it.ref.folderId == folderId && it.local != LocalCopy.NONE }.sumOf { it.sizeBytes }
            s.copy(
                folders = s.folders.filterNot { it.id == folderId },
                removedFolders = s.removedFolders + folderId,
                removingFolders = if (s.offline || s.connecting) s.removingFolders + folderId else s.removingFolders,
                indexedFolders = s.indexedFolders - folderId,
                folderConnections = s.folderConnections - folderId,
                files = s.files.filterKeys { it.folderId != folderId },
                partial = s.partial.filterKeys { it.folderId != folderId },
                offers = s.offers.filterNot { it.folderId == folderId },
                freeBytes = s.freeBytes + freed + s.partial.filterKeys { it.folderId == folderId }.values.sum(),
            ).finishRunsWithoutWork()
        }
        return true
    }

    override suspend fun removeDevice(deviceId: String): Boolean = synchronized(lock) {
        if (state.value.offline) return@synchronized false
        mutate { s ->
            s.copy(
                devices = s.devices.filterNot { it.id == deviceId },
                pairingDevices = s.pairingDevices - deviceId,
                offers = s.offers.filterNot { it.deviceId == deviceId },
                folders = s.folders.map { folder ->
                    val ids = folder.deviceIds - deviceId
                    folder.copy(deviceIds = ids, deviceCount = ids.size, passwordDeviceIds = folder.passwordDeviceIds - deviceId)
                },
            )
        }
        true
    }

    // Changes from the phone: queued for the screens; the demo never sends them, [sendChanges] only shows it.
    private val changes = MutableStateFlow<List<PhoneChange>>(emptyList())
    private val copying = MutableStateFlow<Map<String, CopyProgress>>(emptyMap())
    private var changeIds = 0
    override val phoneChanges: StateFlow<List<PhoneChange>> = changes.asStateFlow()
    override val copies: StateFlow<Map<String, CopyProgress>> = copying.asStateFlow()

    private fun queue(change: PhoneChange): ChangeRefusal? = synchronized(lock) {
        if (change.paths.any { path -> changes.value.any { path in it.paths } }) return ChangeRefusal.PENDING_CHANGE
        change.to?.let { PhoneChanges.destinationProblem(it) }?.let { return it }
        changes.value = changes.value + change.copy(id = "demo-${++changeIds}")
        null
    }

    override fun renameFile(folderId: String, from: String, to: String): ChangeRefusal? =
        queue(PhoneChange("", folderId, PhoneChange.Kind.RENAME, from = from, to = to, directory = isDirectory(folderId, from)))

    override fun deleteEverywhere(folderId: String, path: String): ChangeRefusal? =
        queue(PhoneChange("", folderId, PhoneChange.Kind.DELETE, from = path, directory = isDirectory(folderId, path)))

    private fun isDirectory(folderId: String, path: String) =
        state.value.files.keys.any { it.folderId == folderId && it.path.startsWith("$path/") }

    override fun newFileRefusal(folderId: String, path: String): ChangeRefusal? =
        PhoneChanges.destinationProblem(path)
            ?: ChangeRefusal.NAME_TAKEN.takeIf { changes.value.any { it.folderId == folderId && it.to == path } }

    /** Queues [files]; their copies hold still at 40 percent. */
    override suspend fun addFiles(folderId: String, files: List<NewFile>): AddFilesResult {
        // The demo copies nothing: whatever was opened for it is closed at once.
        files.forEach { it.discard() }
        val refusals = files.map { newFileRefusal(folderId, it.path) }
        if (refusals.any { it != null }) return AddFilesResult.Refused(refusals)
        val ids = files.map { file ->
            queue(PhoneChange("", folderId, PhoneChange.Kind.NEW, to = file.path, state = PhoneChange.State.COPYING))
            val id = changes.value.last().id
            copying.value = copying.value + (id to CopyProgress((file.size ?: 0) * 2 / 5, file.size))
            id
        }
        return AddFilesResult.Queued(ids)
    }

    override suspend fun cancelChange(id: String): Boolean {
        changes.value = changes.value.filterNot { it.id == id }
        copying.value = copying.value - id
        return true
    }

    /** Simulation: the copy of the added file [id] failed; it leaves the queue and stays listed until dismissed. */
    fun failCopy(id: String) {
        val change = changes.value.firstOrNull { it.id == id } ?: return
        changes.value = changes.value - change
        copying.value = copying.value + (id to CopyProgress(0, change.size, failed = true, folderId = change.folderId, path = change.to.orEmpty()))
    }

    /** Simulation: every queued change of [path] failed with [problem] and waits for another try. */
    fun failChange(path: String, problem: ChangeProblem) {
        changes.value = changes.value.map { if (path in it.paths) it.copy(failures = 1, problem = problem) else it }
        mutate { it.copy(queuedChanges = changes.value.size, failedChanges = changes.value.count { change -> change.failures > 0 }) }
    }

    /** Simulation: a Sync that is sending the queued changes from the phone, before any download. */
    fun sendChanges() = mutate { s ->
        s.copy(active = DemoRun(SyncKind.SYNC, emptyList(), paused = false, id = ++lastRunId, changesLeft = changes.value.size))
    }

    /** Simulation: the running download receives [bytes]. */
    fun advance(bytes: Long) = mutate { s ->
        val run = s.active?.takeUnless { it.paused } ?: return@mutate s
        val current = s.currentOf(run) ?: return@mutate s.copy(active = null)
        val before = s.partial[current.ref] ?: 0L
        val received = minOf(before + bytes, current.sizeBytes)
        // An outdated copy is replaced in place, so only new files use up free space.
        val used = if (current.local == LocalCopy.NONE) received - before else 0L
        val next = if (received >= current.sizeBytes) {
            s.copy(
                files = s.files + (current.ref to current.copy(local = LocalCopy.CURRENT)),
                partial = s.partial - current.ref,
            )
        } else {
            s.copy(partial = s.partial + (current.ref to received))
        }
        next.copy(freeBytes = s.freeBytes - used).finishRunsWithoutWork()
    }

    private val lost = MutableStateFlow(false)
    override val selectionLost: StateFlow<Boolean> = lost.asStateFlow()

    fun loseSelection() { lost.value = true }

    override suspend fun confirmSelection(): Boolean {
        lost.value = false
        return true
    }

    private fun mutate(transform: (DemoState) -> DemoState) {
        synchronized(lock) {
            val current = state.value
            val updated = transform(current)
            val connected = if (updated.offline) emptySet()
                else updated.devices.filter { it.connected }.mapTo(mutableSetOf()) { it.id }
            val next = updated.copy(folderConnections = connectedFolderTimes(
                updated.folders.associate { it.id to it.deviceIds }, connected, current.folderConnections, clock.markNow(),
            ))
            if (next != current) {
                state.value = next
                mutableStatus.value = next.toStatus().copy(offerRefresh = mutableStatus.value.offerRefresh)
            }
        }
    }

    private fun startTicker(): Unit = synchronized(lock) {
        if (!autoAdvance || ticker?.isActive == true) return
        ticker = scope.launch {
            while (autoAdvance && state.value.active?.paused == false) {
                delay(tickMillis)
                advance(bytesPerTick)
            }
        }
    }

    private fun scheduleConnect(delayMillis: Long) {
        if (!autoAdvance) return
        scope.launch {
            delay(delayMillis)
            if (autoAdvance) connectPendingDevices()
        }
    }

    private companion object {
        const val CONNECT_DELAY_MILLIS = 1_500L
        const val REFRESH_TIMEOUT_MILLIS = 30_000L
        const val PAIRING_DELAY_MILLIS = 3_000L
    }
}

private fun DemoState.inUse(folderId: String): Boolean =
    files.values.any { it.ref.folderId == folderId && (it.keep || it.local != LocalCopy.NONE) }

private val DemoState.canDownload: Boolean
    get() = !offline && !connecting && devices.any { it.connected }

private fun DemoState.filesUnder(ref: FileRef): List<DemoFile> {
    val prefix = "${ref.path}/"
    return files.values.filter { it.ref.folderId == ref.folderId && (it.ref.path == ref.path || it.ref.path.startsWith(prefix)) }
}

private fun Map<FileRef, DemoFile>.mapAffected(affected: Set<FileRef>, change: (DemoFile) -> DemoFile) =
    mapValues { (ref, file) -> if (ref in affected) change(file) else file }

/** This set-aside run with the files of [other] added at the end. */
private fun DemoRun.absorb(other: DemoRun): DemoRun = copy(queue = queue + (other.queue - queue.toSet()))

private fun DemoRun.without(refs: Set<FileRef>): DemoRun? = copy(queue = queue - refs).takeIf { it.queue.isNotEmpty() }

private fun DemoState.currentOf(run: DemoRun): DemoFile? = run.queue.firstNotNullOfOrNull { ref -> files[ref]?.takeIf { it.needsDownload } }

/** Ends runs with nothing left to download; a run that ends marks the folders it covered synced. */
private fun DemoState.finishRunsWithoutWork(): DemoState {
    val ended = active?.takeIf { currentOf(it) == null }
    val now = System.currentTimeMillis()
    val synced = ended?.queue.orEmpty().mapTo(mutableSetOf()) { it.folderId }
    return copy(
        active = active?.takeIf { it !== ended },
        suspended = suspended?.takeIf { currentOf(it) != null },
        folders = folders.map { if (it.id in synced) it.copy(syncedAtMillis = now) else it },
    )
}

private fun DemoState.received(file: DemoFile): Long =
    if (file.local == LocalCopy.CURRENT) file.sizeBytes else partial[file.ref] ?: 0L

/** The rate the demo shows its time left at, as over a home Wi-Fi network. */
private const val DEMO_BYTES_PER_SECOND = 12L * MB

/** The run shown to the user: the active one, or the paused sync set aside. */
private val DemoState.shownRun: DemoRun? get() = active ?: suspended

private fun DemoState.toStatus(): EngineStatus {
    val connected = if (offline) 0 else devices.count { it.connected }
    return EngineStatus(
        thisDeviceId = thisDeviceId,
        thisDeviceName = "Pixel 8",
        listSource = when {
            offline -> ListSource.OFFLINE
            connecting -> ListSource.STARTING
            else -> ListSource.LIVE
        },
        folderConnections = folderConnections,
        removedFolders = removedFolders,
        removingFolders = removingFolders,
        hasSelectionOrCopies = files.values.any { it.keep || it.local != LocalCopy.NONE },
        connection = when {
            offline -> Connection.Disabled
            connecting -> Connection.Connecting
            connected == 0 -> Connection.NoDevice
            else -> Connection.Online(connected, devices.size)
        },
        devices = if (offline) devices.map { it.copy(connected = false) } else devices,
        folders = folders.map { folder ->
            val current = !offline && !connecting && devices.any { it.connected && it.id in folder.deviceIds }
            folder.copy(listCurrent = current, listConfirmedMillis = listConfirmed[folder.id], inUse = inUse(folder.id))
        },
        pendingOffers = offers,
        pendingDevices = if (offline) emptyList() else pendingDevices,
        sync = shownRun?.let { run ->
            val queued = run.queue.mapNotNull { files[it] }
            val current = currentOf(run)
            val done = queued.sumOf { received(it) }
            val total = queued.sumOf { it.sizeBytes }
            SyncStatus(
                kind = run.kind,
                doneBytes = done,
                totalBytes = total,
                fileNumber = (queued.indexOf(current) + 1).coerceAtLeast(1),
                fileCount = queued.size,
                paused = run.paused || active == null,
                id = run.id,
                secondsLeft = (total - done) / DEMO_BYTES_PER_SECOND,
                changesLeft = run.changesLeft,
            )
        },
        failure = failure,
        pendingBytes = files.values.filter { it.needsDownload }.sumOf { it.sizeBytes - (partial[it.ref] ?: 0L) },
        onDeviceBytes = files.values.filter { it.local != LocalCopy.NONE }.sumOf { it.sizeBytes },
        freeBytes = freeBytes,
        networkWaits = networkWaits,
        network = network,
        queuedChanges = queuedChanges,
        failedChanges = failedChanges,
        waitingChanges = if (TransferClass.CHANGES in networkWaits) queuedChanges else 0,
        waitingSendBytes = if (TransferClass.CHANGES in networkWaits) queuedSendBytes else 0,
        waitingBytes = files.values.filter { it.needsDownload }
            .filter { classOf(it.sizeBytes, SyncLevels.DEFAULT_LARGE_BYTES) in networkWaits }.sumOf { it.sizeBytes },
    )
}

private fun DemoState.fileState(f: DemoFile): EntryState {
    val run = shownRun
    // Queued in the visible run or in the paused sync set aside behind it.
    val queued = f.needsDownload && listOfNotNull(active, suspended).any { f.ref in it.queue }
    return when {
        !f.keep -> EntryState.NotSelected
        run != null && currentOf(run)?.ref == f.ref -> EntryState.Downloading(received(f), f.sizeBytes)
        queued -> EntryState.Waiting(queued = true)
        f.local == LocalCopy.CURRENT -> EntryState.OnDevice
        f.local == LocalCopy.OUTDATED -> EntryState.Outdated
        else -> EntryState.Waiting(queued = false)
    }
}

private fun DemoState.fileEntry(f: DemoFile) = Entry(
    ref = f.ref,
    kind = f.kind,
    sizeBytes = f.sizeBytes,
    modifiedMillis = f.modifiedMillis,
    keep = f.keep,
    state = fileState(f),
    localBytes = if (f.local != LocalCopy.NONE) f.sizeBytes else 0L,
    hasLocalCopy = f.local != LocalCopy.NONE,
)

private fun DemoState.entriesAt(folderId: String, dir: String): List<Entry> {
    val prefix = if (dir.isEmpty()) "" else "$dir/"
    val inside = files.values.filter { it.ref.folderId == folderId && it.ref.path.startsWith(prefix) }
    val (direct, nested) = inside.partition { '/' !in it.ref.path.removePrefix(prefix) }
    val subfolders = nested.groupBy { prefix + it.ref.path.removePrefix(prefix).substringBefore('/') }
    return direct.map { fileEntry(it) } + subfolders.map { (path, content) -> folderEntry(FileRef(folderId, path), content) }
}

private fun DemoState.folderEntry(ref: FileRef, content: List<DemoFile>): Entry {
    val states = content.map { fileState(it) }
    val kept = content.count { it.keep }
    val downloading = states.any { it is EntryState.Downloading }
    val run = shownRun
    val state = when {
        kept == 0 -> EntryState.NotSelected
        downloading -> {
            val queued = content.filter { run != null && it.ref in run.queue }
            EntryState.Downloading(queued.sumOf { received(it) }, queued.sumOf { it.sizeBytes })
        }
        kept < content.size -> EntryState.SomeSelected
        states.any { it is EntryState.Waiting } -> EntryState.Waiting(states.any { it == EntryState.Waiting(true) })
        states.any { it == EntryState.Outdated } -> EntryState.Outdated
        else -> EntryState.OnDevice
    }
    return Entry(
        ref = ref,
        kind = FileKind.FOLDER,
        sizeBytes = content.sumOf { it.sizeBytes },
        selectedBytes = content.filter { it.keep }.sumOf { it.sizeBytes },
        modifiedMillis = content.maxOf { it.modifiedMillis },
        keep = kept == content.size,
        state = state,
        localBytes = content.filter { it.local != LocalCopy.NONE }.sumOf { it.sizeBytes },
        hasLocalCopy = content.any { it.local != LocalCopy.NONE },
    )
}
