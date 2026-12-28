package app.avoska.engine

import android.util.Log
import app.avoska.backup.IdentityStore
import app.avoska.backup.PendingRestore
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.DiagnosticText
import app.avoska.diagnostics.LogNotice
import app.avoska.open.MimeTypes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The real engine: Syncthing in this process (through [process]), driven over its REST API.
 *
 * The folder ignore is `*`. A visible app browses the index and transfer hosts keep
 * the same session running while the bridge downloads selected files into the library.
 */
internal class RestSyncEngine(
    private val scope: CoroutineScope,
    private val process: SyncthingProcess,
    /** Syncthing's home: config, keys and database. */
    private val home: File,
    /** Where shared folders are stored, one directory per folder. */
    private val dataRoot: File,
    private val selection: SelectionStore,
    private val cache: StatusCache,
    private val catalogue: Catalogue,
    /** What may transfer on the current network, as it changes. */
    private val decisions: StateFlow<Decision> = MutableStateFlow(Decision.ANYWHERE),
    /**
     * The decision for a run of a kind (null: the visible app's session) from the current levels,
     * network, links and one-time permissions, read at the moment of each call.
     */
    private val decide: (SyncKind?) -> Decision = { decisions.value },
    /** Allows [classes] once on the current network, for the Sync that starts next. Empty: none. */
    private val allowOnce: (Set<TransferClass>) -> Unit = {},
    /** Allows changes on the current network until the returned release; see [SyncEngine.holdChanges]. */
    private val changesHold: () -> () -> Unit = { {} },
    transferHost: TransferHost,
    userHolds: UserHolds = UserHoldInMemory(),
    /** The bridge's network options as saved; a session starts with them once no transfer holds it. */
    private val network: StateFlow<String> = MutableStateFlow(""),
    private val trace: EngineTrace = EngineTrace.NONE,
    private val deviceName: String,
    private val restApi: (SyncthingSession) -> RestApi = { RestApi(it) },
    /** Receives the data that transfers used since the previous reading. */
    private val dataUsed: (DataUsed) -> Unit = {},
    /** The engine publishes here how Syncthing reaches its connected devices. */
    private val peerLinks: MutableStateFlow<PeerLinks> = MutableStateFlow(PeerLinks.UNKNOWN),
    /**
     * The engine publishes here what its last probe heard before a run, while no session ran;
     * cleared when a session starts, whose links then tell.
     */
    private val localFound: MutableStateFlow<LocalFound?> = MutableStateFlow(null),
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    /** The queue of changes from the phone and its outbox, beside the library. */
    private val changes: PhoneChanges = PhoneChanges(File(home.parentFile, "changes.json"), File(home.parentFile, "outbox")),
    /**
     * A restore: its identity goes in before Syncthing starts, and a refresh adds its computers and
     * folders once its local part is applied.
     */
    private val pendingRestore: PendingRestore? = null,
    /** The identity of a restore was not valid, so the phone keeps its own. */
    private val identityRefused: () -> Unit = {},
    /** Whether Android says that the storage is low. */
    private val storageLow: () -> Boolean = { false },
    /** Receives what computers ask of the user at the end of each run, before its Syncthing stops. */
    private val requestsRead: suspend (OpenRequests) -> Unit = {},
) : SyncEngine {
    private data class Live(
        val running: Boolean = false,
        /** Set once the first connections had time to come up, so "no device" is not shown too early. */
        val settled: Boolean = false,
        val failure: String? = null,
        val deviceId: String,
        val config: ConfigSnapshot? = null,
        val listed: Boolean? = null,
        val failedAccepts: Set<String> = emptySet(),
        val indexedFolders: Set<String> = emptySet(),
        val folderConnections: Map<String, TimeMark> = emptyMap(),
        /** Computers with a connection when last asked, also one that they are about to refuse; see [confirmed]. */
        val connected: Set<String> = emptySet(),
        /** Null until Syncthing's device statistics are first read; then only they count. */
        val lastSeen: Map<String, Instant>? = null,
        val pendingDevices: List<PendingDevice> = emptyList(),
        /** The names computers gave themselves when they connected, by ID. */
        val ownNames: Map<String, String> = emptyMap(),
        val locallyDiscovered: Set<String> = emptySet(),
        val offers: List<FolderOffer> = emptyList(),
        /** [offers] holds this session's read of Syncthing's pending folders. */
        val offersRead: Boolean = false,
        val offerRefresh: Long = 0,
        /** Folder password results of this session. */
        val removing: Set<String> = emptySet(),
        /** Ignore index events through this ID for folders deleted in this session. */
        val removedThisSession: Map<String, Long> = emptyMap(),
        val encryption: EncryptionWatch = EncryptionWatch(),
        /** Wall-clock time each folder was last synced, by folder ID. */
        val syncedAt: Map<String, Long> = emptyMap(),
        val lastSync: Long? = null,
        /** Last index exchange of each connected device ([indexActivityAfterEvents], [monotonicMillis]). */
        val indexActivity: Map<String, Long> = emptyMap(),
        /** Wall-clock time a computer last confirmed each folder's index ([listConfirmations]). */
        val listConfirmed: Map<String, Long> = emptyMap(),
        /** Direct addresses each computer last connected on ([knownAddresses]), dialed first at the next start. */
        val knownAddresses: Map<String, List<String>> = emptyMap(),
        val approval: ApprovalWatch = ApprovalWatch(),
        /** Syncthing dropped events, so one about a lost connection may never come: its next answer counts instead. */
        val eventsMissed: Boolean = false,
        val remoteFolders: RemoteFolders = RemoteFolders(),
    ) {
        /**
         * With Syncthing's answer that only [answer] are connected, asked for in the state [asked]:
         * after lost events a computer that is gone counts as disconnected. Events since then are
         * newer than the answer; each brings another one, which decides.
         */
        fun afterMissedEvents(asked: Live, answer: Set<String>): Live {
            if (!asked.eventsMissed || encryption.connected != asked.encryption.connected || indexActivity != asked.indexActivity) return this
            val gone = (encryption.connected + indexActivity.keys - answer).map { SyncthingEvent("DeviceDisconnected", it) }
            return copy(
                eventsMissed = false,
                indexActivity = indexActivityAfterEvents(indexActivity, gone, 0),
                encryption = encryption.reduce(gone),
                remoteFolders = remoteFolders.reduce(gone),
            )
        }

        /**
         * Connected computers that sent their cluster configuration. Syncthing also reports, for about
         * a second at each dial, a connection to a computer that has not accepted the phone. Events
         * count too: the next answer can wait for a long list to be read.
         */
        val confirmed: Set<String> get() = if (running) (connected + encryption.connected) intersect indexActivity.keys else emptySet()
    }

    /** One folder's global tree and local copies, as last read. */
    private data class FolderData(
        val tree: List<RemoteEntry>,
        val local: Map<String, LocalCopy>,
        val held: Map<String, FileIdentity>,
        /** Selected files to download, whichever run fetches them. */
        val pending: List<RemoteEntry>,
        val staged: Long?,
        /** Null for data read from the catalogue alone. */
        val listing: Listing? = null,
    )

    private val cached = cache.load()
    private var lastCached = cached
    private var appVisible = false
    private var playerOnly = false
    /** A screen that shows more than a video is on the display: the app's own session runs. */
    private val visible = MutableStateFlow(false)
    /** The screens left while no run held the session, and none took it since. */
    @Volatile private var leftWithoutRun = false
    private val offline = MutableStateFlow(false)
    private val restart = MutableStateFlow(0)
    private val sessionIdle = MutableStateFlow(true)

    /**
     * True while no session runs nor is being started or stopped: Syncthing's start is not seen by
     * the bridge until it ends. Tests that run a Syncthing of their own wait for it.
     */
    internal val noSession: StateFlow<Boolean> get() = sessionIdle

    /** The selection and the catalogue are read, off the main thread, and [folders] shows the copies. */
    private val cataloguePublished = MutableStateFlow(false)
    private val live = MutableStateFlow(Live(
        deviceId = cached?.thisDeviceId.orEmpty(),
        indexedFolders = cached?.indexedFolders.orEmpty(),
        syncedAt = cached?.folders.orEmpty().mapNotNull { f -> f.syncedAtMillis?.let { f.id to it } }.toMap(),
        lastSync = cached?.lastSyncMillis,
        listConfirmed = cached?.folders.orEmpty().mapNotNull { f -> f.listConfirmedMillis?.let { f.id to it } }.toMap(),
        knownAddresses = cached?.knownAddresses.orEmpty(),
    ))
    private val folders = MutableStateFlow<Map<String, FolderData>>(emptyMap())

    /** A folder's list as this session last read it whole; [againAt]: an event asks for the next read no earlier. */
    private class FolderList(val index: RemoteIndex, val againAt: Long)

    /**
     * The lists of this session, under [catalogueLock]. A failed read drops the folder's, so the next
     * one reads it whole.
     */
    private val lists = HashMap<String, FolderList>()
    private var memoryShortUntil = Long.MIN_VALUE

    /** Folders whose index may have changed since their list was read. */
    private val stale: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val sessionHolds = SessionHolds(decide) { localFound.value }
    /** Counts session starts, so a probe that a start interrupted leaves no result. */
    private val sessionStarts = AtomicInteger()
    private val holds = sessionHolds.holds
    private val ready = MutableStateFlow(false)

    /** Folders whose last read in this session succeeded; only these can count as synced. */
    @Volatile private var verified: Set<String> = emptySet()
    private val catalogueLock = Mutex()
    private val localRemovalRevision = MutableStateFlow(0L)
    private val removals = Removals(selection, catalogue, process, { message, error -> Log.w(TAG, message, error) }, changes::guarded)

    /** The ID of the change the bridge runs, under [catalogueLock]; a running change cannot be cancelled. */
    private var runningChange: String? = null
    private val removalFailed = MutableStateFlow(false)
    private val usage = DataUsageCounter()

    /** Journalled roots whose last removal failed; the warning stays while any is left. */
    private val failedRemovals = mutableSetOf<Pair<String, String>>()

    private fun removalDone(folderId: String, root: String, complete: Boolean) = synchronized(failedRemovals) {
        // A removal at a root covers the roots under it, which the journal merged into it.
        if (complete) failedRemovals.removeAll { (f, r) -> f == folderId && r.isAtOrUnder(root) } else failedRemovals += folderId to root
        removalFailed.value = failedRemovals.isNotEmpty()
    }

    /**
     * Deselected files whose removal could not be journalled, each with its request, until their
     * cleanup: a cleanup that began earlier does not end a newer request.
     */
    private val unsavedRemovals = ConcurrentHashMap<FileRef, Any>()

    /** The network options of the session; it follows [network] only while no transfer holds Syncthing. */
    private val appliedNetwork = MutableStateFlow(network.value)

    /** The options of the session that is running, if any. */
    private val sessionNetwork = MutableStateFlow<String?>(null)

    /** The session chosen by the run that took the first hold; null without a hold. */
    private val held = sessionHolds.held

    /** Holds and the applied options change together, so a new hold never meets a pending restart. */
    private val holdLock = sessionHolds.lock
    private var reconnectPending = false

    /** The value of [restart] when the present session, or the time without one, began. */
    @Volatile private var sessionRestart = 0

    /** The running session is about to end: the next one reads what was written until now. */
    private fun restarting() = sessionRestart != restart.value

    /**
     * This session tried to write a folder password. Syncthing gives a new one to a computer's first
     * connection only and downloads through the others, which fail without it until the next session.
     */
    @Volatile private var passwordWritten = false

    /**
     * After a completed save, accept or recovery. Not after a failed one: Syncthing can hold the
     * password without having it on disk, where the next session would not find it.
     */
    private fun restartForPassword() {
        if (passwordWritten) restartWhenIdle()
    }

    /**
     * A new session once no transfer holds this one. Ask after the write: one restart serves all
     * writes made before the next session begins.
     */
    private fun restartWhenIdle() = synchronized(holdLock) {
        if (!restarting()) reconnectPending = true
        reconnectIfIdle()
    }

    private fun reconnectIfIdle() {
        if (reconnectPending && holds.value == 0) {
            reconnectPending = false
            restart.update { it + 1 }
        }
    }

    private fun applyNetwork() = synchronized(holdLock) {
        appliedNetwork.value = appliedOptions(network.value, holds.value, appliedNetwork.value)
    }

    /**
     * Serializes everything that reads, changes and writes back Syncthing's config or ignores:
     * pairing commands and the finishing of interrupted accepts. Without it two accepts of the
     * same folder could read the same device list and the second would drop the first's device.
     */
    private val configLock = Mutex()
    private val passwordWrites = mutableMapOf<Pair<String, String>, Deferred<Boolean>>()

    /** The running session's API, or null between sessions. */
    private val api = MutableStateFlow<RestApi?>(null)
    @Volatile private var refreshRequests: Channel<Set<String>?>? = null

    val transfers: Transfers = Transfers(
        transferBackend(), transferHost, userHolds, trace = trace, nowMillis = monotonicMillis, offerPending = ::offerUpdates,
    )

    private val availability = combine(offline, decisions, removalFailed, network, appliedNetwork) { o, d, r, wanted, applied ->
        Availability(o, d, r, wanted != applied)
    }.combine(changes.changes) { a, queue -> a.copy(queued = queue.filter { it.state == PhoneChange.State.QUEUED }) }
        .combine(cataloguePublished) { a, published -> a.copy(libraryRead = published) }
    override val status: StateFlow<EngineStatus> =
        combine(live, folders, selection.rulesOnceRead, transfers.state, availability, ::buildStatus)
            .flowOn(Dispatchers.Default)
            .stateIn(scope, SharingStarted.Eagerly, buildStatus(
                live.value, folders.value, emptyMap(), transfers.state.value,
                Availability(offline.value, decisions.value, removalFailed.value, false),
            ))

    private data class Availability(
        val offline: Boolean,
        val decision: Decision,
        val removalFailed: Boolean,
        val networkPending: Boolean,
        val queued: List<PhoneChange> = emptyList(),
        val libraryRead: Boolean = false,
    )

    init {
        scope.launch(Dispatchers.IO) {
            catalogueLock.withLock {
                live.update { it.copy(removing = it.removing + selection.folderRemovals()) }
                for (id in selection.folderRemovals()) {
                    removalDone(id, "", removals.removeFolderData(id))
                }
                runCatching { catalogue.recoverMoves(selection) }
                    .onFailure { Log.w(TAG, "replay catalogue journal", it) }
                // Deselects that a stop interrupted finish before anything lists the library.
                val known = cached?.folders.orEmpty().map { it.id } + selection.rules.value.keys
                runCatching { removals.recover(known.distinct() - selection.folderRemovals()) }
                    .onSuccess { swept ->
                        synchronized(failedRemovals) {
                            selection.removals().forEach { (folderId, roots) -> roots.forEach { failedRemovals += folderId to it } }
                            removalFailed.value = !swept || failedRemovals.isNotEmpty()
                        }
                    }
                    .onFailure { Log.w(TAG, "finish interrupted removals", it) }
                if (selection.lost.value) {
                    DiagnosticLog.info("The list of files to keep on this phone could not be read; copies and partial downloads stay")
                    selection.keepHeld(catalogue.held())
                }
                // Then changes a computer confirmed whose library update a stop interrupted.
                if (!changes.intact) DiagnosticLog.info("The queue of changes from the phone could not be read; nothing in the library is removed")
                // A copy a stop interrupted cannot go on: its source was another app's grant.
                for (entry in changes.changes.value.filter { it.state == PhoneChange.State.COPYING }) {
                    if (changes.remove(entry.id)) changes.partFile(entry.id).delete()
                    DiagnosticLog.info("A file added on the phone was not copied before the app stopped; it is not added")
                }
                for (entry in changes.changes.value.filter { it.state == PhoneChange.State.CONFIRMED }) {
                    runCatching { finishConfirmed(entry) }.onFailure { Log.w(TAG, "finish a confirmed change", it) }
                }
                changes.orphans().takeIf { it.isNotEmpty() }?.let {
                    DiagnosticLog.info("Files added on the phone without a queue entry are kept: ${it.size}")
                }
            }
            folders.value = buildFolders(live.value).associate { folder -> folder.id to catalogueData(folder.id) }
            cataloguePublished.value = true
            // A change of network servers or an explicit retry starts a new session.
            // Without a hold the visible app runs the decision's session: local-only where the
            // levels do not allow changes on this network (Q98: the stored list shows meanwhile).
            val visibleMode = decisions.map { it.session }.distinctUntilChanged()
            combine(visible, offline, holds, appliedNetwork, combine(held, visibleMode, ::Pair)) { _, _, _, a, _ ->
                // Read together: a new hold with the mode from before it would start a normal
                // session, which reaches out over mobile data, and then restart it local-only.
                val (count, mode) = sessionHolds.current()
                // The present values, in this order: combine can pair the app's opening with the
                // value that offline had before it, which would start a session while offline.
                val open = visible.value
                trace.decideSession(open, offline.value, count, sessionNetworkOptions(a, mode, decide(null).session))
            }
                .combine(restart) { options, attempt -> options to attempt }
                .distinctUntilChanged().collectLatest { (options, attempt) ->
                    // collectLatest starts this only once the previous session has fully stopped, so
                    // here, and only here, no Syncthing runs or starts: also when none is to start.
                    passwordWritten = false
                    sessionRestart = attempt
                    // None is to start: the failure of the last one says nothing about the next.
                    if (options == null) live.update { it.copy(failure = null) }
                    if (installPendingIdentity() && options != null) {
                        sessionIdle.value = false
                        try {
                            runSession(options)
                        } finally {
                            // After runSession's own cleanup, which stops Syncthing.
                            sessionIdle.value = true
                        }
                    }
                }
        }
        scope.launch { network.collect { applyNetwork() } }
        if (trace !== EngineTrace.NONE) scope.launch { transfers.state.collect(trace::transfer) }
        scope.launch {
            var previous = emptySet<String>()
            live.map { it.confirmed }.distinctUntilChanged().collect { connected ->
                (connected - previous).forEach { id ->
                    val short = DiagnosticText.shortId(id)
                    DiagnosticLog.info("Computer ${DiagnosticText.field(short)} connected", LogNotice(LogNotice.Kind.CONNECTED, device = short))
                }
                (previous - connected).forEach { id ->
                    val short = DiagnosticText.shortId(id)
                    DiagnosticLog.info("Computer ${DiagnosticText.field(short)} disconnected", LogNotice(LogNotice.Kind.DISCONNECTED, device = short))
                }
                previous = connected
            }
        }
        scope.launch { peerLinks.collect { DiagnosticLog.info("Peer links: $it", LogNotice.REPORT_ONLY) } }
        // When each computer's cluster configuration arrived on its connection: a run waits for it.
        scope.launch {
            var previous = emptySet<String>()
            live.map { it.indexActivity.keys }.distinctUntilChanged().collect { sent ->
                (sent - previous).forEach { DiagnosticLog.info("Computer ${DiagnosticText.field(DiagnosticText.shortId(it))} sent its cluster configuration", LogNotice.REPORT_ONLY) }
                previous = sent
            }
        }
        scope.launch { decisions.collect { transfers.wake(); offerUpdates() } }
    }

    override fun setAppVisible(visible: Boolean) {
        val opened = visible && !appVisible
        appVisible = visible
        followScreens()
        if (opened) {
            transfers.appOpened()
            offerUpdates()
        }
    }

    override fun setPlayerOnly(only: Boolean) {
        playerOnly = only
        followScreens()
    }

    private fun followScreens() = synchronized(sessionHolds.lock) {
        val shows = appVisible && !playerOnly
        if (shows == visible.value) return@synchronized
        leftWithoutRun = !shows && sessionHolds.holds.value == 0
        visible.value = shows
    }

    override fun setOffline(offline: Boolean) {
        this.offline.value = offline
        transfers.wake()
        if (!offline) offerUpdates()
    }

    override fun folderListing(folderId: String): Listing? = folders.value[folderId]?.listing

    override fun fileList(folderId: String, dir: String): Flow<FileList> = flow {
        cataloguePublished.first { it }
        val acceptFailed = live.map { folderId in it.failedAccepts }.distinctUntilChanged()
        emitAll(combine(folders.map { it[folderId] }, selection.rules.map { it[folderId].orEmpty() }, transfers.state, acceptFailed) { data, rules, state, failed ->
            val view = data?.let { folderView(folderId, it, rules, state) }
            FileList(data?.listing, view?.entriesAt(dir).orEmpty(), view?.onDevice().orEmpty(), failed)
        })
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    override fun searchFiles(folderId: String, query: String): Flow<FileList> = flow {
        cataloguePublished.first { it }
        val search = NameSearch(query)
        // Names are matched again only when the tree changes, not on every transfer update.
        var searched: List<RemoteEntry>? = null
        var matched = emptySet<String>()
        var listed = emptySet<String>()
        val acceptFailed = live.map { folderId in it.failedAccepts }.distinctUntilChanged()
        // Only this folder's transfers, so another folder's download does not rebuild this view.
        val transfersHere = transfers.state.map { s ->
            TransferState(queued = s.queued.filterTo(hashSetOf()) { it.folderId == folderId }, progress = s.progress.filterKeys { it.folderId == folderId })
        }.distinctUntilChanged()
        emitAll(combine(folders.map { it[folderId] }, selection.rules.map { it[folderId].orEmpty() }, transfersHere, acceptFailed) { data, rules, state, failed ->
            val tree = data?.tree
            if (tree !== searched) {
                searched = tree
                listed = tree.orEmpty().mapTo(hashSetOf()) { it.path }
                matched = tree.orEmpty().filter { search.matches(it.path) }.mapTo(hashSetOf()) { it.path }
            }
            val view = data?.let { folderView(folderId, it, rules, state) }
            // Only copies the tree does not list need their names matched here.
            val onDevice = view?.onDevice().orEmpty().filter { it.ref.path in matched || (it.ref.path !in listed && search.matches(it.ref.path)) }
            FileList(data?.listing, view?.entriesIn(matched).orEmpty(), onDevice, failed)
        })
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    private fun folderView(id: String, data: FolderData, rules: Map<String, Boolean>, state: TransferState) =
        FolderView(
            id, data.tree, rules, data.local, data.held,
            data.pending.map { it.path }.toSet() + state.queued.filter { it.folderId == id }.map { it.path },
            state.progress.filterKeys { it.folderId == id }.mapKeys { it.key.path },
        )

    private fun catalogueData(folderId: String): FolderData {
        val held = catalogue.entries(folderId)
        return FolderData(
            held.values.map { RemoteEntry(it.name, false, it.size, it.modifiedMillis) },
            held.mapValues { LocalCopy.CURRENT }, held, emptyList(), readStagedBytes(folderId),
        )
    }

    private fun readStagedBytes(folderId: String): Long? = try {
        process.stagedBytes(catalogue.targetDirectory(folderId))
    } catch (e: Exception) {
        Log.w(TAG, "read staged bytes for $folderId", e)
        null
    }

    private fun visibleFolder(id: String): Boolean =
        id !in selection.folderRemovals() && buildFolders(live.value).any { it.id == id }

    /** Whether a background run has something to do: files selected for the phone, or a change to send. */
    internal fun hasBackgroundWork(): Boolean =
        selection.rules.value.values.any { rules -> rules.values.any { it } } ||
            changes.changes.value.any(::automatic)

    /** Whether an automatic run has a deletion to send. */
    val deletionWaits: Flow<Boolean> = combine(changes.changes, live) { _, _ -> deletionWaitsNow() }.distinctUntilChanged()

    fun deletionWaitsNow(): Boolean = changes.changes.value.any { it.kind == PhoneChange.Kind.DELETE && automatic(it) }

    /** An automatic run sends [change] to the folder's computers; one that failed too often waits for a Sync by the user. */
    private fun automatic(change: PhoneChange) = change.state == PhoneChange.State.QUEUED &&
        change.failures < Transfers.MAX_CHANGE_FAILURES && changesAllowed(change.folderId)

    override fun setKeep(ref: FileRef, keep: Boolean): Boolean {
        if (!visibleFolder(ref.folderId)) return false
        // A file whose change no computer has confirmed yet stays on the phone.
        if (!keep && guardedUnder(ref.folderId, listOf(ref.path))) return false
        if (keep) {
            val entry = indexEntry(ref)
            selection.select(
                ref.folderId, ref.path,
                entry?.identity?.takeIf { entry.state == IndexState.FILE } ?: catalogue.entries(ref.folderId)[ref.path],
                directory = entry?.state == IndexState.OTHER,
            )
            transfers.selected()
            refreshRequests?.trySend(setOf(ref.folderId))
            return selection.saved
        }
        val cancellation = try {
            cancellationFor(ref)
        } catch (e: Exception) {
            // Without the index the deselect cannot be sure to win over a pending move.
            Log.w(TAG, "deselect: index read", e)
            return false
        }
        // The journal, with the cancellation, is the commit point; without it the copies are removed
        // all the same, and only a crash before the removal ends could leave them on the device, unselected.
        val journalled = selection.beginRemoval(ref.folderId, ref.path, cancellation)
        if (!journalled) {
            unsavedRemovals[ref] = Any()
            selection.set(ref.folderId, ref.path, false, cancellation)
        }
        removeDeselected(ref.folderId, listOf(ref.path))
        return journalled || selection.saved
    }

    private fun cancellationFor(ref: FileRef): Cancellation? = cancellationsFor(ref.folderId, listOf(ref.path)).single()

    /**
     * What a deselect of each of [paths] cancels: a pending move of its indexed content into it.
     * Without a running Syncthing, also one that stops meanwhile, the next folder read resolves
     * them. Throws when the running Syncthing cannot read its index.
     */
    private fun cancellationsFor(folderId: String, paths: List<String>): List<Cancellation?> {
        val unresolved = paths.map { Cancellation(it) }
        val entries = indexReads { process.globalFiles(folderId, paths).associateBy { it.name } } ?: return unresolved
        val contents = paths.mapNotNull { path -> entries[path]?.takeIf { it.state == IndexState.FILE }?.identity }
        val held = if (contents.isEmpty()) emptyMap() else catalogue.entries(folderId)
        val candidates = held.filter { (path, copy) -> path !in entries && contents.any(copy::sameContent) }.keys
        val indexed = if (candidates.isEmpty()) emptyMap()
            else indexReads { process.globalFiles(folderId, candidates.toList()).associateBy { it.name } } ?: return unresolved
        return paths.map { Cancellation.resolve(it, entries[it], held, entries + indexed) }
    }

    /** The index entry of [ref], or null without a running Syncthing or when its read fails. */
    private fun indexEntry(ref: FileRef): IndexedFile? = runCatching {
        indexReads { process.globalFiles(ref.folderId, listOf(ref.path)).firstOrNull { it.name == ref.path } }
    }.onFailure { Log.w(TAG, "select: index read", it) }.getOrNull()

    /**
     * [read] while Syncthing runs; null when it does not run, also when it stopped during the
     * read. Rethrows the failure of a read while it still runs.
     */
    private fun <T> indexReads(read: () -> T): T? {
        if (!process.isRunning()) return null
        return try {
            read()
        } catch (e: Exception) {
            if (process.isRunning()) throw e
            null
        }
    }

    override fun removeLocal(folderId: String, paths: List<String>): Boolean {
        if (!visibleFolder(folderId)) return false
        val distinct = paths.distinct()
        if (guardedUnder(folderId, distinct)) return false
        val cancellations = try {
            cancellationsFor(folderId, distinct)
        } catch (e: Exception) {
            Log.w(TAG, "remove: index read", e)
            return false
        }
        // Only a committed journal lets a restart finish every file, so nothing happens without it.
        if (!selection.beginRemovals(folderId, distinct, cancellations.filterNotNull())) return false
        removeDeselected(folderId, distinct)
        return true
    }

    /** Hides the deselected [paths] at once and removes their local data in the background. */
    private fun removeDeselected(folderId: String, paths: List<String>) {
        if (paths.isEmpty()) return
        val roots = paths.toSet()
        val kept = removals.keptNow(folderId)
        val removed = { path: String -> path.isAtOrUnderAny(roots) && !kept(path) }
        folders.update { current ->
            val data = current[folderId] ?: return@update current
            current + (folderId to data.copy(
                held = data.held.filterKeys { !removed(it) },
                local = data.local.filterKeys { !removed(it) },
            ))
        }
        transfers.selectionChanged()
        scope.launch(Dispatchers.IO) {
            val done = catalogueLock.withLock {
                if (folderId in selection.folderRemovals()) return@launch
                val unsaved = unsavedRemovals.filterKeys { it.folderId == folderId && it.path in roots }
                removals.finishAll(folderId, paths).also { done ->
                    unsaved.forEach { (ref, request) -> if (ref.path in done) unsavedRemovals.remove(ref, request) }
                    localRemovalRevision.update { it + 1 }
                }
            }
            // A root that failed earlier keeps the warning until its own removal succeeds.
            for (root in paths) removalDone(folderId, root, root in done)
            val requests = refreshRequests
            if (requests != null) {
                requests.trySend(setOf(folderId))
            } else {
                catalogueLock.withLock {
                    val held = catalogue.entries(folderId)
                    folders.update { current ->
                        val data = current[folderId] ?: return@update current
                        current + (folderId to if (data.listing == null) catalogueData(folderId)
                            else data.copy(held = held, local = data.local.filterKeys { it in held }))
                    }
                }
            }
        }
    }

    override fun validateNetwork(networkJson: String): String? = process.validateNetwork(networkJson)

    override fun downloadNow(ref: FileRef): Long? =
        if (visibleFolder(ref.folderId)) transfers.submit(TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ref))) else null
    override fun transferPresent(id: Long): Flow<Boolean> =
        combine(transfers.state, transfers.syncWaitingForNetwork) { state, waiting ->
            state.has(id) || waiting?.id == id
        }.distinctUntilChanged()
    override fun downloadSpaceMissing(ref: FileRef): Long {
        val snapshot = folders.value
        val files = plannedFiles(TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ref)), snapshot)
        return (neededBytes(files, snapshot) - freeSpace()).coerceAtLeast(0)
    }
    override fun openTarget(ref: FileRef): OpenTarget? {
        if (!visibleFolder(ref.folderId)) return null
        // Hidden at once when they were deselected, while their copies wait for the cleanup.
        val removing = selection.removals()[ref.folderId].orEmpty() +
            unsavedRemovals.keys.filter { it.folderId == ref.folderId }.map { it.path }
        val kept = removals.keptNow(ref.folderId)
        val removed = { path: String -> path.isAtOrUnderAny(removing) && !kept(path) }
        if (removed(ref.path)) return null
        val (file, subtitles) = catalogue.copyWithSiblings(ref) { path ->
            path.parentPath() == ref.parent && MimeTypes.isSubtitleFor(ref.name, path.substringAfterLast('/')) && !removed(path)
        } ?: return null
        return OpenTarget(file, ref.name, subtitles, ref)
    }

    override fun startSync(): Boolean = transfers.request(TransferRequest(SyncKind.SYNC))

    override fun holdChanges(): () -> Unit = changesHold()

    override fun syncOnce(classes: Set<TransferClass>): Boolean {
        allowOnce(classes)
        return startSync().also { if (!it) allowOnce(emptySet()) }
    }
    override fun pauseSync(): Boolean = transfers.pause()
    override fun resumeSync(): Boolean = transfers.resume()
    override fun stopSync(): Boolean = transfers.stop()

    override fun folderRemovalBytes(folderId: String): Flow<Long?> = flow {
        cataloguePublished.first { it }
        emitAll(
            combine(
                status.map { Triple(it.folders.firstOrNull { f -> f.id == folderId }, it.listSource, it.connection) }
                    .distinctUntilChanged(),
                folders.map { data -> data[folderId]?.let { it.held to it.staged } }.distinctUntilChanged(),
                transfers.state.map { state -> state.active.any { it.folderId == folderId } }.distinctUntilChanged(),
                localRemovalRevision,
            ) { _, _, _, _ -> measureFolderRemovalBytes(folderId) },
        )
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    private data class StagingSnapshot(val bytes: Long, val parts: List<StagedFile>)

    private suspend fun measureFolderRemovalBytes(folderId: String): Long? {
        fun transferring() = transfers.state.value.active.any { it.folderId == folderId }
        if (transferring()) return null
        return catalogueLock.withLock {
            if (transferring()) return@withLock null
            val target = catalogue.targetDirectory(folderId)
            fun staged() = StagingSnapshot(process.stagedBytes(target), process.stagedFiles(target))
            try {
                val before = staged()
                if (before.parts.any { it.busy }) return@withLock null
                val published = catalogue.libraryBytes(folderId)
                // The native downloader can move a part to the library outside catalogueLock.
                if (before != staged() || transferring()) null else published + before.bytes
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "measure folder removal for $folderId", e)
                null
            }
        }
    }

    override fun removeFolder(folderId: String): Boolean {
        if (!visibleFolder(folderId)) return false
        // The user cancels or waits for the folder's changes first.
        if (changes.guarded(folderId)?.isEmpty() != true) return false
        if (!selection.beginFolderRemoval(folderId)) return false
        live.update { it.copy(removing = it.removing + folderId) }
        folders.update { it - folderId }
        transfers.selectionChanged()
        scope.launch(Dispatchers.IO) {
            val reconnect = configLock.withLock {
                removeJournalledFolder(folderId, api.value.takeUnless { offline.value })
            }
            if (reconnect) restartWhenIdle()
        }
        return true
    }

    /** Called under configLock. A false result leaves the durable intent for the next session. */
    private suspend fun removeJournalledFolder(id: String, rest: RestApi?): Boolean {
        if (id !in selection.folderRemovals()) return false
        try {
            check(withTimeoutOrNull(30_000) {
                transfers.state.first { state -> state.active.none { it.folderId == id } }
            } != null) { "Folder download did not stop" }
            catalogueLock.withLock {
                check(removals.removeFolderData(id)) { "Could not delete local folder data" }
                folders.update { it - id }
                lists.remove(id)
            }
            if (rest == null) {
                removalDone(id, "", true)
                return false
            }
            finishFolderRemoval(rest, File(dataRoot, folderDirName(id)), selection, id) {
                val config = live.value.config ?: readConfig(rest)
                live.update {
                    it.copy(
                        config = config.copy(folders = config.folders.filterNot { f -> f.id == id }),
                        indexedFolders = it.indexedFolders - id,
                        removedThisSession = it.removedThisSession + (id to Long.MAX_VALUE),
                        folderConnections = it.folderConnections - id,
                        failedAccepts = it.failedAccepts - id,
                    )
                }
                saveCache()
            }
            live.update { it.copy(removing = it.removing - id) }
            removalDone(id, "", true)
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "remove folder ${id}", e)
            removalDone(id, "", false)
            return false
        }
    }

    private suspend fun recoverFolderRemovals(rest: RestApi): Boolean =
        selection.folderRemovals().fold(false) { changed, id -> removeJournalledFolder(id, rest) || changed }

    override suspend fun removeDevice(deviceId: String): Boolean {
        val rest = api.value?.takeUnless { offline.value } ?: return false
        return withContext(Dispatchers.IO) {
            configLock.withLock {
                if (offline.value || rest !== api.value) return@withLock false
                val removed = try {
                    rest.delete("rest", "config", "devices", deviceId)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "remove device", e)
                    DiagnosticLog.error("removing a computer", e)
                    false
                }

                val config = readAfterDeviceChange(rest) ?: if (removed) {
                    live.value.config?.let { previous ->
                        previous.copy(
                            devices = previous.devices.filterNot { it.id == deviceId },
                            folders = previous.folders.map {
                                it.copy(deviceIds = it.deviceIds - deviceId, passwordDevices = it.passwordDevices - deviceId)
                            },
                        )
                    }
                } else null
                live.update {
                    it.copy(
                        config = config ?: it.config,
                        offers = if (removed || config?.devices?.none { device -> device.id == deviceId } == true) {
                            it.offers.filterNot { offer -> offer.deviceId == deviceId }
                        } else it.offers,
                    )
                }
                if (removed) saveCache()
                refreshRequests?.trySend(null)
                removed
            }
        }
    }

    override suspend fun discoveryDeviceIds(): List<String> = withContext(Dispatchers.IO) {
        val rest = api.value?.takeUnless { offline.value } ?: return@withContext emptyList()
        try {
            val ids = parseDiscoveryDeviceIds(rest.get("rest", "system", "discovery"))
            // The cache also has global lookups. DeviceDiscovered marks local announcements.
            val local = live.value.locallyDiscovered
            ids.filter { it in local }.takeIf { rest === api.value && !offline.value }.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "read discovery", e)
            emptyList()
        }
    }

    override suspend fun ignoreDevice(deviceId: String): Boolean = writeDeviceSetting("ignore device") { rest ->
        val config = rest.get("rest", "config").jsonObject
        val pending = rest.get("rest", "cluster", "pending", "devices").jsonObject
        val updated = ignoreDeviceConfig(config, pending, deviceId) ?: return@writeDeviceSetting false
        rest.put("rest", "config", body = updated)
        live.update { it.copy(pendingDevices = it.pendingDevices.filterNot { device -> device.id == deviceId }) }
        true
    }

    override suspend fun setIntroducer(deviceId: String, enabled: Boolean): Boolean = writeDeviceSetting("set introducer") { rest ->
        val device = readConfig(rest).devices.firstOrNull { it.id == deviceId }
        if (device == null || (enabled && device.untrusted) || live.value.deviceId == deviceId) return@writeDeviceSetting false
        val patch = JsonObject(mapOf("introducer" to JsonPrimitive(enabled)))
        rest.patch("rest", "config", "devices", deviceId, body = patch)
        live.update { current ->
            current.copy(config = current.config?.let { config ->
                config.copy(devices = config.devices.map { if (it.id == deviceId) it.copy(introducer = enabled) else it })
            })
        }
        true
    }

    override suspend fun renameDevice(deviceId: String, name: String): Boolean = writeDeviceSetting("rename device") { rest ->
        if (deviceId == live.value.deviceId || readConfig(rest).devices.none { it.id == deviceId }) return@writeDeviceSetting false
        // Syncthing itself fills an empty name, but only at the next connection.
        val saved = computerName(name).ifEmpty { live.value.ownNames[deviceId].orEmpty() }
        rest.patch("rest", "config", "devices", deviceId, body = JsonObject(mapOf("name" to JsonPrimitive(saved))))
        live.update { current ->
            current.copy(config = current.config?.let { config ->
                config.copy(devices = config.devices.map { if (it.id == deviceId) it.copy(name = saved) else it })
            })
        }
        true
    }

    /** A failed read tells nothing, so what was notified stays as it is. */
    private suspend fun readRequests(rest: RestApi) = try {
        requestsRead(withContext(Dispatchers.IO) {
            openRequests(
                readConfig(rest),
                parsePendingDevices(rest.get("rest", "cluster", "pending", "devices")),
                parsePendingFolders(rest.get("rest", "cluster", "pending", "folders")),
                selection.removedFolders(),
            )
        })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "read requests", e)
        DiagnosticLog.error("reading requests", e)
    }

    private suspend fun writeDeviceSetting(action: String, write: (RestApi) -> Boolean): Boolean {
        val rest = api.value?.takeUnless { offline.value } ?: return false
        return withContext(Dispatchers.IO) {
            configLock.withLock {
                if (offline.value || rest !== api.value) return@withLock false
                try {
                    write(rest)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, action, e)
                    false
                } finally {
                    refreshRequests?.trySend(null)
                }
            }
        }
    }

    private fun readAfterDeviceChange(rest: RestApi): ConfigSnapshot? = try {
        readConfig(rest)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "refresh after device change", e)
        null
    }

    private suspend fun awaitConfigSession() = combine(api, offline, live) { rest, disabled, state ->
        Triple(rest.takeIf { state.listed != null }, disabled, state.failure != null)
    }.first { (rest, disabled, failed) -> rest != null || disabled || failed }

    override suspend fun addDevice(deviceId: String, untrusted: Boolean): AddDeviceResult = withContext(Dispatchers.IO) {
        addWhenReady(deviceId, untrusted)
    }

    override fun retryEngineStart() {
        if (live.value.failure != null) {
            live.update { it.copy(failure = null, listed = null) }
            restart.update { it + 1 }
        }
    }

    private suspend fun addWhenReady(deviceId: String, untrusted: Boolean): AddDeviceResult {
        while (true) {
            val (rest, disabled, failed) = awaitConfigSession()
            if (disabled) return AddDeviceResult.Offline
            if (failed) return AddDeviceResult.EngineUnavailable
            val result = configLock.withLock {
                if (offline.value) return@withLock AddDeviceResult.Offline
                if (rest !== api.value) return@withLock null
                checkNotNull(rest)
                val result = try {
                    addDevice(deviceConfig(rest), deviceId, untrusted, live.value.deviceId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "add device", e)
                    DiagnosticLog.error("adding a computer", e)
                    AddDeviceResult.Failed
                }
                if (result == AddDeviceResult.Added || result == AddDeviceResult.Failed) {
                    readAfterDeviceChange(rest)?.let { config -> live.update { it.copy(config = config) } }
                    if (result == AddDeviceResult.Added) saveCache()
                    refreshRequests?.trySend(null)
                }
                result
            }
            if (result != null) return result
        }
    }

    private fun readConfig(rest: RestApi): ConfigSnapshot {
        val config = parseConfig(rest.get("rest", "config"))
        val removing = selection.folderRemovals()
        return config.copy(folders = config.folders.filterNot { it.id in removing })
    }

    private fun deviceConfig(rest: RestApi): DeviceConfig = object : DeviceConfig {
        override fun read() = readConfig(rest)

        override fun add(id: String, untrusted: Boolean) {
            val defaults = newDeviceConfig(rest.get("rest", "config", "defaults", "device"), id)
            val device = JsonObject(defaults + ("untrusted" to JsonPrimitive(untrusted)))
            rest.put("rest", "config", "devices", id, body = device)
        }

        // Syncthing saves the current config even for this empty patch.
        override fun persist(id: String) { rest.patch("rest", "config", "devices", id, body = JsonObject(emptyMap())) }
    }

    /**
     * Adds the folder as receive-only, paused until its ignores are `*`, so
     * that accepting it downloads nothing (the harness order: paused, ignores, unpause). If the
     * folder already exists (offered by another device too), the offering device is added to it.
     */
    override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean =
        acceptFolder(offer, password, automatic = false) == AutomaticFolderAcceptResult.Accepted

    override suspend fun acceptFolderAutomatically(offer: FolderOffer): AutomaticFolderAcceptResult =
        acceptFolder(offer, password = null, automatic = true)

    private suspend fun acceptFolder(offer: FolderOffer, password: String?, automatic: Boolean): AutomaticFolderAcceptResult {
        while (true) {
            // An automatic accept does not wait: the next session's refresh offers the folder again.
            val session = if (automatic) api.value else awaitConfigSession().first
            withContext(Dispatchers.IO) { acceptFolder(session, offer, password, automatic) }?.let { return it }
        }
    }

    /** Null when [session] ended before the accept began. */
    private suspend fun acceptFolder(
        session: RestApi?, offer: FolderOffer, password: String?, automatic: Boolean,
    ): AutomaticFolderAcceptResult? {
        var reconnect = false
        val result = configLock.withLock {
            val changed = AutomaticFolderAcceptResult.OfferChanged(live.value.offerRefresh)
            val unavailable = if (automatic) changed else AutomaticFolderAcceptResult.Failed
            val current = session ?: return@withLock unavailable
            if (offline.value) return@withLock unavailable
            if (current !== api.value) return@withLock null
            try {
                reconnect = recoverFolderRemovals(current)
                if (offer.folderId in selection.folderRemovals()) return@withLock unavailable
                val before = readConfig(current)
                if (automatic && !stillEligible(current, before, offer)) return@withLock changed
                val share = before.folders.firstOrNull { it.id == offer.folderId && offer.deviceId in it.deviceIds }
                if (!automatic && share == null) {
                    val pending = parsePendingFolders(current.get("rest", "cluster", "pending", "folders"))
                    if (!newShareAllowed(before, pending, offer, password)) {
                        Log.w(TAG, "folder ${offer.folderId}: the offer changed before the accept")
                        return@withLock AutomaticFolderAcceptResult.Failed
                    }
                }
                if (live.value.removedThisSession[offer.folderId] == Long.MAX_VALUE) {
                    // The watcher may still be delivering an old batch. Take the boundary from
                    // Syncthing's buffer before creating the new folder.
                    val boundary = current.latestEventId()
                    live.update { it.copy(removedThisSession = it.removedThisSession + (offer.folderId to boundary)) }
                }
                if (share == null && !password.isNullOrEmpty()) passwordWritten = true
                if (share == null) addFolderShare(current, offer, dataRoot, password) { readConfig(current) }
                else acceptExistingShare(current, before, share, acceptInterrupted(share, offer.deviceId))
                // The accept is done, whether or not the read below succeeds.
                restartForPassword()
                val config = readConfig(current)
                val accepted = config.folders.any {
                    it.id == offer.folderId && offer.deviceId in it.deviceIds && (share != null || !it.paused)
                }
                if (accepted) {
                    live.update { it.copy(config = config) }
                    saveCache()
                }
                if (accepted) AutomaticFolderAcceptResult.Accepted else AutomaticFolderAcceptResult.Failed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "accept folder failed", e)
                DiagnosticLog.error("accepting a folder", e, LogNotice.reason(e)?.let {
                    LogNotice(LogNotice.Kind.FOLDER_NOT_ADDED, reason = it, folder = offer.folderId, device = DiagnosticText.shortId(offer.deviceId))
                })
                AutomaticFolderAcceptResult.Failed
            } finally {
                refreshRequests?.trySend(null)
            }
        }
        if (reconnect) restartWhenIdle()
        return result
    }

    private fun stillEligible(api: RestApi, config: ConfigSnapshot, offer: FolderOffer): Boolean {
        // A connection to a computer that is about to refuse the phone does not count.
        val connected = parseConnectedDevices(api.get("rest", "system", "connections")) intersect live.value.indexActivity.keys
        val pending = parsePendingFolders(api.get("rest", "cluster", "pending", "folders"))
        return automaticAcceptAllowed(config, pending, connected, offer, selection.removedFolders(), dataRoot) { id ->
            inUse(id, selection.rules.value[id].orEmpty(), catalogue.entries(id).isNotEmpty())
        }
    }

    /** Something in the folder is selected, on the phone, or queued from the phone. */
    private fun inUse(folderId: String, rules: Map<String, Boolean>, hasCopies: Boolean): Boolean =
        hasCopies || true in rules.values || changes.guarded(folderId)?.isEmpty() != true

    override fun setFolderPassword(folderId: String, deviceId: String, password: String): Deferred<Boolean> {
        val key = folderId to deviceId
        val write = scope.async(start = CoroutineStart.LAZY) {
            runCommand("set folder password") { api ->
                if (!writeFolderDevice(api, folderId, deviceId, password, requireExistingShare = true) { passwordWritten = true }) {
                    api.patch("rest", "config", "folders", folderId, body = JsonObject(emptyMap()))
                }
            }.also { saved -> if (saved) restartForPassword() }
        }
        synchronized(passwordWrites) { passwordWrites[key] = write }
        write.invokeOnCompletion {
            synchronized(passwordWrites) { if (passwordWrites[key] === write) passwordWrites.remove(key) }
        }
        write.start()
        return write
    }

    override suspend fun folderPasswords(): Map<String, Map<String, String>>? = withContext(Dispatchers.IO) {
        val rest = api.value?.takeUnless { offline.value } ?: return@withContext null
        configLock.withLock {
            try {
                parseFolderPasswords(rest.get("rest", "config")) - selection.folderRemovals()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "read folder passwords: ${DiagnosticText.reason(e)}")
                null
            }
        }
    }

    override fun activeFolderPasswordWrite(folderId: String, deviceId: String): Deferred<Boolean>? =
        synchronized(passwordWrites) { passwordWrites[folderId to deviceId] }

    override suspend fun restoreFolderPassword(folderId: String, deviceId: String, forOffer: Boolean): FolderPasswordRestore =
        withContext(Dispatchers.IO) {
            // The first refresh finishes its recovery pass under configLock before setting ready.
            val (rest, blocked) = combine(api, ready, offline, live) { current, recovered, disabled, state ->
                current.takeIf { recovered } to (disabled || state.failure != null || !recovered && state.listed == false)
            }.first { (current, unavailable) -> current != null || unavailable }
            if (rest == null || blocked) return@withContext FolderPasswordRestore.ReadFailed
            configLock.withLock {
                if (rest !== api.value || !ready.value || offline.value) return@withLock FolderPasswordRestore.ReadFailed
                try {
                    val config = readConfig(rest)
                    live.update { it.copy(config = config) }
                    val share = config.folders.firstOrNull {
                        it.id == folderId && deviceId in it.deviceIds && it.id !in selection.folderRemovals()
                    }
                    if (!forOffer) {
                        return@withLock share?.let { FolderPasswordRestore.Edit }
                            ?: FolderPasswordRestore.Unavailable
                    }
                    // The same rule as an accept: a configured share is done unless its own accept was interrupted.
                    val complete = share != null && !acceptInterrupted(share, deviceId)
                    val offer = share?.let { FolderOffer(it.id, it.label, deviceId) }
                        ?: parsePendingFolders(rest.get("rest", "cluster", "pending", "folders"))
                            .firstOrNull { it.folderId == folderId && it.deviceId == deviceId }
                    if (offer == null) FolderPasswordRestore.Unavailable else FolderPasswordRestore.Offer(offer, complete)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "read folder password setup", e)
                    FolderPasswordRestore.ReadFailed
                }
            }
        }

    override fun ignoreFolder(offer: FolderOffer) = command("ignore folder") { api ->
        val device = api.get("rest", "config", "devices", offer.deviceId)
        api.patch("rest", "config", "devices", offer.deviceId, body = ignoreFolderPatch(device, offer, Instant.now()))
        refreshRequests?.trySend(null)
    }

    /** A computer names its folders once per connection, and Syncthing keeps no list of ignored ones: hence a new session. */
    override suspend fun stopIgnoringFolder(deviceId: String, folderId: String): Boolean = writeDeviceSetting("stop ignoring a folder") { rest ->
        val patch = stopIgnoringFolderPatch(rest.get("rest", "config", "devices", deviceId), folderId)
        if (patch != null) rest.patch("rest", "config", "devices", deviceId, body = patch)
        live.update { current ->
            current.copy(config = current.config?.let { config ->
                config.copy(devices = config.devices.map { d ->
                    if (d.id == deviceId) d.copy(ignoredFolders = d.ignoredFolders.filter { it.id != folderId }) else d
                })
            })
        }
        true
    }.also { saved -> if (saved) restartWhenIdle() }

    /**
     * Runs a pairing command in the current Syncthing session, or queues it until the next one
     * (Syncthing still starting, or offline mode): commands are never dropped silently. A command
     * cut off by the session's end runs again in the next one; the commands are idempotent, and they
     * run one at a time ([configLock]), each reading the config afresh. One fails when Syncthing
     * did not start or stopped by itself: nothing starts it again until the user does. Queued
     * commands are lost if the process dies first.
     */
    private fun command(name: String, block: (RestApi) -> Unit) {
        scope.launch { runCommand(name, block) }
    }

    private suspend fun runCommand(name: String, block: (RestApi) -> Unit): Boolean = withContext(Dispatchers.IO) {
        var ended: RestApi? = null
        while (true) {
            if (api.value == null) Log.i(TAG, "$name: waiting for Syncthing to run")
            val (current, _) = combine(api, offline, live) { rest, disabled, state ->
                rest.takeIf { it !== ended } to (!disabled && state.failure != null)
            }.first { (rest, failed) -> rest != null || failed }
            if (current == null) {
                Log.w(TAG, "$name failed: Syncthing does not run")
                DiagnosticLog.info("Error: $name: Syncthing does not run")
                return@withContext false
            }
            try {
                configLock.withLock { block(current) }
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (api.value === current && process.isRunning()) {
                    Log.w(TAG, "$name failed", e)
                    return@withContext false
                }
                Log.i(TAG, "$name: session ended, retrying in the next one")
                ended = current
            } finally {
                refreshRequests?.trySend(null)
            }
        }
        true
    }

    /** Between sessions: gives Syncthing the identity of a restore. False when it must not start without it. */
    private fun installPendingIdentity(): Boolean {
        val restore = pendingRestore ?: return true
        return try {
            IdentityStore(home, restore).installPending(process) { id ->
                if (id == null) {
                    DiagnosticLog.info("The device ID in the backup is not valid; the phone keeps its own")
                    identityRefused()
                } else {
                    DiagnosticLog.info("The device ID from the backup is installed")
                    live.update { it.withOwnId(id) }
                    if (!saveCache()) throw IOException("the status was not saved")
                }
                live.update { it.copy(failure = null) }
            }
            true
        } catch (e: Exception) {
            // Neither the log nor the status says more: the record holds a private key.
            Log.e(TAG, "the device ID was not installed: ${DiagnosticText.reason(e)}")
            DiagnosticLog.error("installing the device ID", e)
            live.update { it.copy(running = false, failure = "the device ID was not installed") }
            false
        }
    }

    /** The phone under another [id]: the previous one is nobody's computer. */
    private fun Live.withOwnId(id: String): Live {
        val others = setOf(deviceId, id)
        return copy(deviceId = id, config = config?.let { c ->
            c.copy(
                devices = c.devices.filterNot { it.id in others },
                folders = c.folders.map { it.copy(deviceIds = it.deviceIds - others, passwordDevices = it.passwordDevices - others) },
            )
        })
    }

    /** One Syncthing run, from start until the coroutine is cancelled (app hidden or offline mode). */
    private suspend fun runSession(networkJson: String) {
        val t0 = System.nanoTime()
        ready.value = false
        sessionNetwork.value = networkJson
        live.update { it.copy(failure = null, listed = null, encryption = EncryptionWatch(), approval = ApprovalWatch(), eventsMissed = false, removedThisSession = emptyMap()) }
        sessionStarts.incrementAndGet()
        localFound.value = null
        val session = try {
            process.start(home, networkJson, deviceName)
        } catch (e: Exception) {
            Log.e(TAG, "Syncthing did not start", e)
            DiagnosticLog.error("engine start", e)
            live.update { it.copy(running = false, failure = e.message ?: e.toString()) }
            return
        }
        Log.i(TAG, "Syncthing started: device ${session.deviceId.take(7)}, REST ${session.apiAddress}, ${millisSince(t0)} ms")
        announceKnown()
        trace.started(session.deviceId, session::apiAddress)
        val rest = restApi(session)
        val requests = Channel<Set<String>?>(Channel.UNLIMITED)
        live.update {
            it.copy(running = true, settled = false, failure = null, deviceId = session.deviceId,
                pendingDevices = emptyList(), locallyDiscovered = emptySet(), offers = emptyList(), offersRead = false,
                indexActivity = emptyMap())
        }
        verified = emptySet()
        catalogueLock.withLock { lists.clear() }
        restoreFailureLogged = false
        refreshRequests = requests
        api.value = rest
        try {
            coroutineScope {
                launch {
                    delay(SETTLE_MILLIS)
                    live.update { it.copy(settled = true) }
                }
                launch { watchEvents(rest, requests) }
                // While a transfer holds the session, count its data now and then; release counts the rest.
                launch {
                    holds.map { it > 0 }.distinctUntilChanged().collectLatest { held ->
                        while (held) {
                            delay(DATA_USAGE_MILLIS)
                            countDataUsed(rest)
                        }
                    }
                }
                requests.send(null)
                var later: Job? = null
                for (first in requests) {
                    // Events come in bursts; one refresh covers a burst. null means everything.
                    delay(REFRESH_DELAY_MILLIS)
                    var changed: Set<String>? = first
                    while (true) {
                        val received = requests.tryReceive()
                        if (!received.isSuccess) break
                        val next = received.getOrNull()
                        changed = if (changed == null || next == null) null else changed + next
                    }
                    if (!refresh(rest, changed)) {
                        delay(RETRY_MILLIS)
                        requests.trySend(if (live.value.listed == true) changed else emptySet())
                    } else if (live.value.let { l -> l.remoteFolders.askAgain(l.config?.folders.orEmpty().associate { it.id to it.deviceIds }) }) {
                        launch {
                            delay(RETRY_MILLIS)
                            requests.trySend(emptySet())
                        }
                    }
                    later?.cancel()
                    nextListRead()?.let { millis ->
                        later = launch {
                            delay(millis)
                            requests.trySend(emptySet())
                        }
                    }
                }
                // The channel closes only when Syncthing stopped by itself.
                coroutineContext.cancelChildren()
            }
        } finally {
            ready.value = false
            sessionNetwork.value = null
            withContext(NonCancellable + Dispatchers.IO) {
                if (offline.value) holds.first { it == 0 }
                refreshRequests = null
                configLock.withLock { api.value = null }
                val t1 = System.nanoTime()
                try {
                    if (process.isRunning()) catalogueLock.withLock {
                        val known = live.value.config?.folders.orEmpty().filterNot { it.id in selection.folderRemovals() }
                        val updates = known.mapNotNull { folder -> readFolder(folder, cleanup = true)?.let { folder.id to it } }
                        // One line for all of them, without their names.
                        catalogue.takeRemoved().takeIf { it > 0 }?.let {
                            DiagnosticLog.info("Deleted or renamed on a computer, so removed from this phone: $it ${if (it == 1) "file" else "files"}")
                        }
                        folders.update { (it + updates) - selection.folderRemovals() }
                        lists.clear()
                        for (folder in known) {
                            removals.sweep(folder.id) { names ->
                                process.globalFiles(folder.id, names).filter { it.state == IndexState.DELETED }.map { it.name }.toSet()
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "reconcile before stop", e)
                }
                // A choice made just before is in no refresh yet; an automatic run then carries it. Not after a
                // run: one that failed, such as on a full phone, would start the next at once.
                if (leftWithoutRun) offerUpdates()
                forgetFailedAddresses(rest)
                confirmLists(emptySet())
                val apiAddress = session.apiAddress
                process.stop()
                Log.i(TAG, "Syncthing stopped in ${millisSince(t1)} ms")
                // Only after a change whose end failed: the bridge tried already, and the log says if it could not.
                bringMovedFilesBack(process, home)
                trace.stopped(apiAddress)
                live.update {
                    it.copy(running = false, listed = null, connected = emptySet(), offers = emptyList(), offersRead = false,
                        folderConnections = emptyMap(), indexActivity = emptyMap(), approval = ApprovalWatch(),
                        remoteFolders = RemoteFolders(),
                        encryption = it.encryption.copy(connected = emptySet()))
                }
                peerLinks.value = PeerLinks.UNKNOWN
            }
        }
    }

    private suspend fun watchEvents(rest: RestApi, requests: Channel<Set<String>?>) {
        var since = 0L
        while (true) {
            try {
                val batch = withContext(Dispatchers.IO) { parseEvents(rest.events(since), since) }
                since = batch.lastId
                val confirming = live.value.indexActivity.keys
                if (batch.peerEvents.isNotEmpty() || batch.remoteIndexes.isNotEmpty()) {
                    val now = TimeSource.Monotonic.markNow()
                    val received = monotonicMillis()
                    live.update { current ->
                        current.copy(
                            indexActivity = indexActivityAfterEvents(current.indexActivity, batch.peerEvents, received),
                            encryption = current.encryption.reduce(batch.peerEvents),
                            approval = current.approval.reduce(batch.peerEvents),
                            remoteFolders = current.remoteFolders.reduce(batch.peerEvents),
                            ownNames = current.ownNames + batch.peerEvents.mapNotNull { event ->
                                event.device?.let { id -> event.deviceName?.let { id to computerName(it) } }
                            },
                            indexedFolders = current.indexedFolders + batch.remoteIndexes.filter { (folder, eventId) ->
                                folder !in current.removing && eventId > (current.removedThisSession[folder] ?: 0L)
                            }.keys,
                            folderConnections = folderTimesAfterEvents(
                                current.config?.folders.orEmpty().associate { it.id to it.deviceIds },
                                current.encryption.connected,
                                current.folderConnections,
                                batch.peerEvents,
                                now,
                            ),
                        )
                    }
                }
                // Also after a quiet long poll: a computer still connected keeps the list current.
                confirmLists(confirming)
                if (batch.discoveredDevices.isNotEmpty()) {
                    live.update { it.copy(locallyDiscovered = it.locallyDiscovered + batch.discoveredDevices) }
                }
                stale += batch.changedFolders
                if (batch.missed) live.update { it.copy(eventsMissed = true) }
                // An event that never came could be about anything.
                if (batch.missed || batch.configChanged) requests.send(null) else if (batch.count > 0) requests.send(emptySet())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!process.isRunning()) {
                    val reason = process.failure().ifEmpty { "Syncthing stopped" }
                    Log.e(TAG, "Syncthing stopped by itself: $reason")
                    DiagnosticLog.info("Error: Syncthing stopped unexpectedly")
                    live.update { it.copy(failure = reason) }
                    requests.close()
                    return
                }
                Log.w(TAG, "events: ${e.message}")
                DiagnosticLog.error("engine events", e)
                delay(RETRY_MILLIS)
            }
        }
    }

    /** Asks Syncthing which connected computers do not share a folder or have paused it; [folders] by ID, each with its computers. */
    private fun readRemoteFolders(rest: RestApi, folders: Map<String, List<String>>) {
        for (question in live.value.remoteFolders.questions(folders)) {
            val answers = question.folders.mapNotNull { folder ->
                try {
                    val query = mapOf("folder" to folder, "device" to question.device)
                    folder to parseRemoteFolder(rest.get("rest", "db", "completion", query = query))
                } catch (e: IOException) {
                    // The folder does not run yet, or the computer left: asked again, see RemoteFolders.askAgain.
                    Log.w(TAG, "read remote folder: ${DiagnosticText.reason(e)}")
                    null
                }
            }
            live.update { it.copy(remoteFolders = it.remoteFolders.with(question, answers.toMap())) }
        }
    }

    /**
     * Reads devices, connections and offers, then brings the folders up to date whose index changed
     * and the [changed] ones, whose selection or copies did. Null: all, and the index of each is
     * compared now, whether an event about it came or not.
     */
    private suspend fun refresh(rest: RestApi, changed: Set<String>?): Boolean = withContext(Dispatchers.IO) {
        var reconnect = false
        if (changed == null) verified = emptySet()
        try {
            val complete = configLock.withLock {
                if (live.value.listed == null) reconnect = recoverFolderRemovals(rest)
                if (restorePending(rest)) reconnect = true
                val config = readConfig(rest)
                val asked = live.value
                val connectionsJson = rest.get("rest", "system", "connections")
                val connections = parseConnections(connectionsJson)
                val connected = connections.keys
                peerLinks.value = peerLinksOf(connections)
                // Read when a computer connects, or is connected without a remembered address.
                val addresses = live.value.let { l -> connected.any { it !in l.connected || it !in l.knownAddresses } }
                    .takeIf { it }?.let { readKnownAddresses(rest, connectionsJson) }.orEmpty()
                val offers = parsePendingFolders(rest.get("rest", "cluster", "pending", "folders"))
                val pendingDevices = parsePendingDevices(rest.get("rest", "cluster", "pending", "devices"))
                // Last seen only informs pairing, so a failed read keeps the previous values.
                val lastSeen = runCatching { parseLastSeen(rest.get("rest", "stats", "device")) }
                    .onFailure { if (it is CancellationException) throw it else Log.w(TAG, "read device stats", it) }
                    .getOrNull()
                val now = TimeSource.Monotonic.markNow()
                val folderPeers = config.folders.associate { it.id to it.deviceIds }
                // Remembered addresses of absent computers lose those whose dial failed since, also when the process is killed later.
                val failed = if (lastSeen != null && live.value.knownAddresses.keys.any { it !in connected }) failedDials(rest) else null
                live.update { latest ->
                    val current = latest.afterMissedEvents(asked, connected)
                    current.copy(
                        config = config,
                        connected = connected,
                        lastSeen = lastSeen ?: current.lastSeen,
                        offers = offers,
                        offersRead = true,
                        pendingDevices = pendingDevices,
                        folderConnections = connectedFolderTimes(folderPeers, current.encryption.connected, current.folderConnections, now),
                        indexedFolders = current.indexedFolders intersect (folderPeers.keys + current.removing),
                        syncedAt = current.syncedAt.filterKeys { it in folderPeers },
                        listConfirmed = current.listConfirmed.filterKeys { it in folderPeers },
                        knownAddresses = (current.knownAddresses + addresses).filterKeys { id -> config.devices.any { it.id == id } }
                            .let { known -> if (failed != null && lastSeen != null) withoutFailedDials(known, failed, lastSeen) else known },
                    )
                }
                saveCache()
                readRemoteFolders(rest, folderPeers)
                val failedAccepts = resumeInterruptedAccepts(rest, config)
                live.update { it.copy(failedAccepts = failedAccepts) }
                val known = config.folders.associateBy { it.id }
                val firstPass = live.value.listed != true
                val complete = catalogueLock.withLock {
                    val current = folders.value
                    val removing = selection.folderRemovals()
                    val requested = known.values.filter {
                        it.id !in removing && (firstPass || changed == null || it.id in changed || current[it.id]?.listing == null || readDue(it.id))
                    }
                    lists.keys.retainAll(known.keys)
                    // A list whose next read waits is not the current one.
                    val waiting = if (changed == null) emptySet() else stale.filterNotTo(hashSetOf(), ::readDue)
                    val updates = requested.mapNotNull { f -> readFolder(f, now = changed == null)?.let { f.id to it } }.toMap()
                    verified = verified - requested.map { it.id }.toSet() + updates.keys - waiting
                    folders.update { data -> (data.filterKeys { it in known } + updates) - selection.folderRemovals() }
                    requested.size == updates.size
                }
                val refreshed = complete && failedAccepts.isEmpty()
                live.update {
                    it.copy(
                        listed = if (firstPass) complete else it.listed,
                        offerRefresh = if (refreshed) it.offerRefresh + 1 else it.offerRefresh,
                    )
                }
                ready.value = true
                refreshed
            }
            offerUpdates()
            complete
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // IO, or a response the parsers did not expect: never crash the app over a refresh.
            live.update { current -> if (current.listed == null) current.copy(listed = false) else current }
            Log.w(TAG, "refresh: $e")
            DiagnosticLog.error("refresh", e)
            false
        } finally {
            if (reconnect) restartWhenIdle()
        }
    }

    /**
     * Adds the computers and folders of a pending restore whose identity is installed and whose local
     * part is applied, then clears it. A failure keeps it for the next refresh. True once it restored folder passwords.
     * Called with configLock held.
     */
    private fun restorePending(rest: RestApi): Boolean {
        val pending = pendingRestore ?: return false
        try {
            val result = restorePending(rest, pending, live.value.deviceId, dataRoot, selection.folderRemovals()) ?: return false
            restoreFailureLogged = false
            Log.i(TAG, "restore: added ${result.computers} computers and ${result.folders} folders")
            DiagnosticLog.info("Restored ${result.computers} computers and ${result.folders} folders")
            return result.passwords
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Syncthing's answer can quote what it was sent, a folder password included.
            Log.w(TAG, "restore: ${DiagnosticText.reason(e)}")
            // Refreshes retry it; the event log gets the first failure of each session.
            if (!restoreFailureLogged) DiagnosticLog.error("restoring computers and folders", e)
            restoreFailureLogged = true
            return false
        }
    }

    /** Under configLock; reset when a session starts. */
    private var restoreFailureLogged = false

    /** Takes up a restore that was just saved: its identity in a new session, the rest in a refresh. */
    internal fun restoreSaved() {
        if (pendingRestore?.read()?.secrets?.identity != null) restartWhenIdle() else refreshRequests?.trySend(null)
    }

    /** Adds the growth of Syncthing's connection byte counters since the last reading. */
    private suspend fun countDataUsed(rest: RestApi) = withContext(Dispatchers.IO) {
        try {
            usage.count({ parsePeerConnections(rest.get("rest", "system", "connections")) }, dataUsed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "data used: $e")
        }
    }

    /** Finishes interrupted accepts and reports which folders need another recovery attempt. */
    private fun resumeInterruptedAccepts(rest: RestApi, config: ConfigSnapshot): Set<String> = buildSet {
        config.folders.filter { it.id !in selection.folderRemovals() && needsAcceptRecovery(it, dataRoot) }.forEach { f ->
            Log.i(TAG, "folder ${f.id}: finishing an interrupted accept")
            try {
                finishFolderAccept(rest, config, f)
                restartForPassword()
            } catch (e: IOException) {
                add(f.id)
                Log.w(TAG, "folder ${f.id}: could not finish the accept: ${e.message}")
            }
        }
    }

    private fun acceptInterrupted(folder: ConfigFolder, deviceId: String): Boolean =
        isManagedFolder(folder, dataRoot) && isAcceptInterrupted(folder, deviceId)

    /** An event about [id]'s index came, and its list may be read again. */
    private fun readDue(id: String) = id in stale && lists[id]?.let { it.againAt <= monotonicMillis() } != false

    /** Milliseconds until the next list that waits for its read, or null when none waits. */
    private suspend fun nextListRead(): Long? = catalogueLock.withLock {
        lists.filterKeys { it in stale }.values.minOfOrNull { it.againAt }?.let { (it - monotonicMillis()).coerceAtLeast(1) }
    }

    /** The list of [id] at the present state of the index, read only when that changed. Throws when it cannot be read whole. */
    private fun currentList(id: String): RemoteIndex {
        // An event from now on marks the folder again.
        stale -= id
        val index = process.readIndex(id, lists[id]?.index?.revision)?.also { trace.folderTreeRead(it.entries.size) }
            ?: lists.getValue(id).index
        lists[id] = FolderList(index, againAt = 0)
        return index
    }

    /** Asks for the list of [id] at the next refresh, without the wait of an event. Called with catalogueLock held. */
    private fun readSoon(id: String) {
        stale += id
        lists[id]?.let { lists[id] = FolderList(it.index, againAt = 0) }
    }

    /**
     * Brings [folder] up to date with its index, the catalogue and the selection. Called with
     * catalogueLock held. A list that is not whole changes nothing: the held copies and what the
     * screen shows stay. Without [now], an index that no event is about is not asked, and an event
     * waits after a slow read ([listWait]).
     */
    private fun readFolder(folder: ConfigFolder, now: Boolean = false, cleanup: Boolean = false): FolderData? = try {
        val id = folder.id
        if (!cleanup && monotonicMillis() < memoryShortUntil) return null
        val start = monotonicMillis()
        trace.folderReadStarted()
        val indexReceived = id in live.value.indexedFolders
        val known = lists[id]
        // The end of a session reads no list only to end: one without a copy to delete does not need it.
        val read = if (cleanup) false else known == null || now || readDue(id)
        val inLibrary = catalogue.libraryNames(id)
        fun usable(index: RemoteIndex) = index.entries.filter { inLibrary(it.path) }.let { if (it.size == index.entries.size) index.entries else it }
        var tree = usable(if (read) currentList(id) else known?.index ?: RemoteIndex("", emptyList()))
        val active = transfers.state.value.active.filter { it.folderId == id }.map { it.path }.toSet()
        val result = reconcileFolder(id, tree, active, catalogue, selection, cleanup, changes.guarded(id),
            current = { usable(currentList(id)).also { tree = it } }) { names -> process.globalFiles(id, names) }
        trace.reconciled(id, result.moves.size, result.pending.size)
        val current = catalogue.entries(id)
        // Of the names in the list only those the phone knows matter here.
        val listed = if (current.isEmpty() && result.tombstones.isEmpty()) emptySet()
            else tree.mapNotNullTo(hashSetOf()) { entry -> entry.path.takeIf { it in current || it in result.tombstones } }
        val added = current.values.filter { it.name !in listed && it.name !in result.tombstones }
        val visibleTree = if (added.isEmpty() && result.tombstones.none { it in listed }) tree
            else tree.filterNot { it.path in result.tombstones } + added.map { RemoteEntry(it.name, false, it.size, it.modifiedMillis) }
        if (read) lists[id]?.let { lists[id] = FolderList(it.index, monotonicMillis().let { end -> end + listWait(end - start) }) }
        // Without a list of this session there is none to show.
        if (lists[id] == null) null
        else FolderData(visibleTree, result.local.filterKeys { it in current }, current, result.pending,
            readStagedBytes(id), listing = listingForBrowse(indexReceived, tree))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        listFailed(folder.id, e)
    } catch (e: OutOfMemoryError) {
        // What the read held is free again: the app goes on with the list it shows.
        memoryShortUntil = monotonicMillis() + MEMORY_WAIT_MILLIS
        listFailed(folder.id, e)
    } finally {
        trace.folderReadEnded()
    }

    private fun listFailed(id: String, error: Throwable): FolderData? {
        lists.remove(id)
        stale += id
        Log.w(TAG, "folder $id: $error")
        DiagnosticLog.error("folder index read", error as? Exception ?: IOException("out of memory"))
        return null
    }

    /**
     * Offers selected work to an automatic run while a computer that shares its folder is
     * connected; a connection refreshes the list and offers it then, so no run holds Syncthing
     * waiting for one. [reachableBefore] counts for a run whose end stopped Syncthing.
     */
    private fun offerUpdates(reachableBefore: Set<String> = emptySet()) {
        val reachable = reachableFolders() + reachableBefore
        if (!offline.value && reachable.isNotEmpty()) {
            // Only what a run could carry on this network now: a large file waiting for Wi-Fi is no work.
            val decision = decide(SyncKind.UPDATE)
            val queued = changes.changes.value.filter { automatic(it) && classOf(it, decision.largeBytes) in decision.classes }
                .map { it.folderId }
            // For a waiting deletion the run would start on low storage, and download nothing.
            val downloads = !(deletionWaitsNow() && storageLow())
            transfers.offerUpdates(
                folders.value.filter { (id, data) ->
                    downloads && id in reachable && data.pending.any { decision.classOf(it.sizeBytes) in decision.classes }
                }.keys + queued.filter { it in reachable },
            )
        }
    }

    /** Connected devices: as last listed, and as events report them while a list is being read. */
    private fun connectedDevices(): Set<String> = live.value.let { it.connected + it.encryption.connected }

    private fun reachableFolders(): Set<String> {
        val connected = connectedDevices()
        return live.value.config?.folders.orEmpty().filter { it.deviceIds.any(connected::contains) }.map { it.id }.toSet()
    }

    /**
     * The folders a connected computer confirmed its list of, on its current connection. A computer
     * that still holds dead connections of this phone accepts a new one without sending its list.
     */
    private fun confirmedFolders(): Set<String> = live.value.let { l ->
        l.config?.folders.orEmpty().filter { folder -> folder.deviceIds.any { it in l.indexActivity } }.map { it.id }.toSet()
    }

    private fun plannedFiles(request: TransferRequest, data: Map<String, FolderData>): List<TransferFile> =
        data.flatMap { (id, folder) ->
            val paths = when (request.kind) {
                SyncKind.SYNC, SyncKind.UPDATE -> folder.pending
                SyncKind.SINGLE_DOWNLOAD -> folder.tree.filter { file ->
                    !file.isDirectory && folder.local[file.path] != LocalCopy.CURRENT &&
                        request.refs.any { it.folderId == id && under(file.path, it.path) }
                }
            }
            paths.map { TransferFile(FileRef(id, it.path), it.sizeBytes) }
        }

    private fun neededBytes(files: List<TransferFile>, data: Map<String, FolderData>): Long =
        files.groupBy { it.ref.folderId }.entries.sumOf { (id, list) ->
            (list.sumOf { it.size } - (data[id]?.staged ?: 0L)).coerceAtLeast(0L)
        }

    private fun freeSpace(): Long = dataRoot.parentFile?.usableSpace ?: 0L

    internal suspend fun startDownload(
        folderId: String,
        names: List<String>,
        canStart: () -> Boolean = { true },
    ): String? = withContext(Dispatchers.IO) {
        catalogueLock.withLock {
            check(folderId !in selection.folderRemovals()) { "Folder is being removed" }
            val target = catalogue.targetDirectory(folderId)
            trace.requested(names)
            if (canStart()) process.startDownload(folderId, names, target) else null
        }
    }

    private fun transferBackend() = object : TransferBackend {
        // Connections are not read for the held run: they reset when its session starts.
        override fun gate(request: TransferRequest): TransferPause? =
            sessionHolds.gate(request.kind, offline.value)

        override fun freeBytes() = freeSpace()
        /** An automatic run starts on low storage only for a deletion, which frees some. */
        override fun mayDownload(request: TransferRequest) = request.kind != SyncKind.UPDATE || !storageLow()
        // Called under the transfers' lock: no index read, a folder read resolves the content.
        override fun select(ref: FileRef) {
            selection.select(ref.folderId, ref.path, content = null)
            transfers.selected()
            refreshRequests?.trySend(setOf(ref.folderId))
        }
        override fun isKept(ref: FileRef) = SelectionStore.isKept(selection.rules.value[ref.folderId].orEmpty(), ref.path)
        override fun connected() = connectedDevices().isNotEmpty()
        override fun reachable(): Set<String> = reachableFolders()
        override fun indexesCurrent(): Boolean = indexesQuiet(live.value.indexActivity, monotonicMillis())
        override fun listConfirmed(): Boolean = live.value.indexActivity.isNotEmpty()
        override fun alive() = process.isRunning()
        override fun report(error: Exception) {
            Log.w(TAG, "transfer operation", error)
            DiagnosticLog.error("transfer", error)
        }
        override fun estimate(request: TransferRequest): Long {
            val data = folders.value
            return if (ready.value) neededBytes(plannedFiles(request, data), data) else 0L
        }

        override suspend fun probe(request: TransferRequest) {
            if (request.kind == SyncKind.SINGLE_DOWNLOAD || offline.value) return
            // A session's own links tell while it runs, and the probe needs Syncthing's port.
            if (!sessionIdle.value || holds.value > 0 || visible.value) return
            val key = decide(request.kind).networkKey
            val l = live.value
            val ids = (l.config?.devices?.map { it.id } ?: cached?.devices.orEmpty().map { it.id }).filter { it != l.deviceId }
            if (key == null || ids.isEmpty()) {
                localFound.value = null
                return
            }
            val t0 = monotonicMillis()
            val starts = sessionStarts.get()
            val heard = withContext(Dispatchers.IO) {
                try {
                    process.probeLocal(ids, PROBE_MILLIS)
                } catch (e: Exception) {
                    // A session started meanwhile, or the port is taken: the run goes on per levels.
                    DiagnosticLog.info("Local probe: ${e.message ?: e}", LogNotice.REPORT_ONLY)
                    null
                }
            } ?: return
            // A session that started meanwhile stopped the probe: what it heard so far is stale.
            if (sessionStarts.get() != starts) return
            val subnets = heard.values.flatten().distinct()
            localFound.value = if (subnets.isEmpty()) null else LocalFound(key, subnets)
            DiagnosticLog.info("Local probe: ${heard.size} of ${ids.size} computers in ${monotonicMillis() - t0} ms", LogNotice.REPORT_ONLY)
        }

        override fun passes(request: TransferRequest): List<Pass> =
            if (request.kind == SyncKind.SINGLE_DOWNLOAD) listOf(Pass(SessionMode.INTERNET, TransferClass.entries.toSet()))
            else requestPasses(decide(request.kind).passes, request)

        override fun allowed(request: TransferRequest, mode: SessionMode): Set<TransferClass> =
            if (request.kind == SyncKind.SINGLE_DOWNLOAD) TransferClass.entries.toSet()
            else (if (mode == SessionMode.LOCAL) TransferClass.entries.toSet() else decide(request.kind).internet) intersect request.classes

        override fun classOf(size: Long): TransferClass = decide(null).classOf(size)

        override fun allConfirmed(): Boolean {
            val ids = live.value.config?.folders.orEmpty().map { it.id }
            val confirmed = confirmedFolders()
            return ids.isNotEmpty() && ids.all { it in confirmed && it in verified }
        }

        override suspend fun acquire(request: TransferRequest, mode: SessionMode, taken: () -> Unit) {
            sessionHolds.take(request.kind, mode) {
                leftWithoutRun = false
                taken()
            }
            // Ready only counts for a session with the applied options and mode: one about to
            // restart is not used. The present values, ready last: combine can pair the ready of
            // the previous session with the next one. The hold keeps new restarts away.
            combine(ready, live, offline, sessionNetwork, appliedNetwork) { _, session, disabled, _, applied ->
                (!restarting() && sessionNetwork.value == sessionNetworkOptions(applied, held.value, decide(null).session) &&
                    ready.value) || session.failure != null || disabled
            }.first { it }
            check(ready.value) { "Syncthing could not start" }
        }

        override suspend fun release() {
            api.value?.let {
                readRequests(it)
                countDataUsed(it)
            }
            sessionHolds.drop {
                applyNetwork()
                reconnectIfIdle()
            }
            combine(live, visible, offline) { session, foreground, disabled ->
                !session.running || (foreground && !disabled)
            }.first { it }
        }

        override suspend fun plan(request: TransferRequest): TransferPlan = withContext(Dispatchers.IO) {
            if (request.kind == SyncKind.SINGLE_DOWNLOAD && request.refs.none { visibleFolder(it.folderId) }) {
                return@withContext TransferPlan(emptyList(), complete = true)
            }
            val rest = checkNotNull(api.value) { "Syncthing stopped" }
            val complete = refresh(rest, null)
            TransferPlan(plannedFiles(request, folders.value), complete)
        }

        override suspend fun stagedBytes(folderId: String): Long = withContext(Dispatchers.IO) {
            process.stagedBytes(catalogue.targetDirectory(folderId))
        }

        override suspend fun start(folderId: String, names: List<String>, canStart: () -> Boolean): String? =
            startDownload(folderId, names, canStart)

        override suspend fun progress(id: String): TransferProgress = withContext(Dispatchers.IO) { process.downloadProgress(id) }
        override suspend fun cancel(id: String) = withContext(Dispatchers.IO) { process.cancelDownload(id) }

        override suspend fun complete(folderId: String, file: TransferFileProgress): Boolean = withContext(Dispatchers.IO) {
            catalogueLock.withLock {
                if (!removals.isKept(folderId, file.name)) {
                    // Deselected while its batch was finishing: the copy goes, as the deselect asked.
                    catalogue.remove(folderId, file.name, selection) { removals.isKept(folderId, it) }
                    Log.i(TAG, "Download published after a deselect and removed")
                    trace.removedAfterDeselect(file.name)
                    return@withLock false
                }
                val identity = FileIdentity(file.name, file.bytesTotal, file.modTime, file.version, file.blocksHash)
                catalogue.put(folderId, identity)
                // On the device from now on, not only after the next refresh: otherwise the file reads
                // as waiting between the end of its transfer and that refresh.
                folders.update { current ->
                    val data = current[folderId] ?: return@update current
                    current + (folderId to data.copy(local = data.local + (file.name to LocalCopy.CURRENT), held = data.held + (file.name to identity)))
                }
                DiagnosticLog.info(
                    "Download published: ${DiagnosticText.file(file.name, file.bytesTotal)}, " +
                        "blocks reused=${file.blocksReused}, fetched=${file.blocksFetched}",
                    LogNotice(
                        LogNotice.Kind.DOWNLOADED,
                        if (MimeTypes.isVideo(file.name)) LogNotice.Subject.VIDEO else LogNotice.Subject.DOCUMENT,
                        amount = file.bytesTotal,
                    ),
                )
                trace.published(file.name, file.blocksReused, file.blocksFetched)
                true
            }
        }

        override suspend fun discardUnkept(folderId: String) = withContext(Dispatchers.IO) {
            catalogueLock.withLock { removals.discardUnkept(folderId) }
        }

        override suspend fun saveCompleted() = withContext(Dispatchers.IO) { catalogueLock.withLock { catalogue.saveAdded() } }
        override suspend fun flush() = withContext(Dispatchers.IO) { catalogueLock.withLock { catalogue.save() } }

        override suspend fun finish(request: TransferRequest): Boolean = withContext(Dispatchers.IO) {
            // A folder is synced when a connected peer of it confirmed its list, the list was read for
            // this run and nothing selected is left to fetch; its changes are done with only large files left.
            val now = wallClock()
            val confirmed = confirmedFolders()
            val decision = decide(request.kind)
            val read = folders.value.filter { (id, data) -> id in confirmed && id in verified && data.listing != null }
            val synced = read.filter { (_, data) -> data.pending.isEmpty() }.keys
            val changesDone = read.any { (_, data) -> data.pending.none { decision.classOf(it.sizeBytes) == TransferClass.CHANGES } }
            if (synced.isNotEmpty()) {
                // The refresh writes the cache under the same lock.
                configLock.withLock {
                    live.update { it.copy(syncedAt = it.syncedAt + synced.associateWith { now }) }
                    saveCache()
                }
            }
            changesDone
        }

        override suspend fun synced() = withContext(Dispatchers.IO) {
            configLock.withLock {
                live.update { it.copy(lastSync = wallClock()) }
                saveCache()
            }
            Unit
        }

        override fun pendingChanges(): List<PhoneChange> =
            changes.changes.value.filter { it.state == PhoneChange.State.QUEUED && changesAllowed(it.folderId) }

        override suspend fun startChange(change: PhoneChange): String = withContext(Dispatchers.IO) {
            catalogueLock.withLock {
                var current = checkNotNull(changes.get(change.id)) { "The change was cancelled" }
                check(current.state == PhoneChange.State.QUEUED && current.folderId !in selection.folderRemovals())
                if (PhoneChanges.unsendable(current)) {
                    // An attempt of release 0.8.0 can have deleted the old name on the computers. The phone's
                    // copy is then the only one, so it goes under a conflict name; otherwise the user cancels.
                    if (!current.attempted || !deletedEverywhere(current)) throw UnsendableChange()
                    val name = PhoneChanges.conflictName(checkNotNull(current.from), wallClock(), live.value.deviceId.take(7))
                    check(changes.update(current.id) { it.copy(to = name) }) { "Could not rename the change" }
                    current = current.copy(to = name)
                }
                current = withoutFilesGoneMeanwhile(current) ?: throw ChangeDone()
                // Each file's content: the outbox copy of a new file, otherwise the library copy.
                val sources = current.moves.map { (from) -> catalogue.localPath(FileRef(current.folderId, from)) }
                    .ifEmpty { listOf(changes.outboxFile(current.id)) }
                check(sources.all { it?.isFile == true }) { "The file of the change is missing" }
                // A deletion moves the files. After a kill they come back, and only their rows say what they are.
                if (current.kind == PhoneChange.Kind.DELETE) {
                    try {
                        catalogue.saveRows(current.folderId, current.moves.map { it.first })
                    } catch (e: IOException) {
                        throw RowNotSaved(e)
                    }
                }
                // From here computers may get the change, so a cancel checks the index first.
                // Its result carries the phone's current ID, which a restore can replace before the next attempt.
                val phoneIds = (current.phoneIds + live.value.deviceId).distinct()
                if (!current.attempted || phoneIds != current.phoneIds) {
                    check(changes.update(current.id) { it.copy(attempted = true, phoneIds = phoneIds) }) { "Could not record the attempt" }
                    current = current.copy(attempted = true, phoneIds = phoneIds)
                }
                process.startChange(current.folderId, current, sources.map { checkNotNull(it) }).also { runningChange = current.id }
            }
        }

        override suspend fun changeProgress(id: String): ChangeProgress = withContext(Dispatchers.IO) { process.changeProgress(id) }
        override suspend fun cancelChange(id: String) = withContext(Dispatchers.IO) { process.cancelChange(id) }

        override suspend fun changeEnded(change: PhoneChange, progress: ChangeProgress) = endChange(change, progress)
    }

    /** Whether a path at or under one of [paths], or a directory above one, has an unfinished change; unknown counts as yes. */
    private fun guardedUnder(folderId: String, paths: List<String>): Boolean {
        val guarded = changes.guarded(folderId) ?: return true
        return guarded.any { it.isAtOrUnderAny(paths.toSet()) }
    }

    /** A folder takes changes when a trusted computer shares it: an encrypted-only device never confirms one. */
    private fun changesAllowed(folderId: String): Boolean =
        buildFolders(live.value).firstOrNull { it.id == folderId }?.takesChanges == true

    override val phoneChanges: StateFlow<List<PhoneChange>> get() = changes.changes

    override fun renameFile(folderId: String, from: String, to: String): ChangeRefusal? =
        queueChange(PhoneChange("", folderId, PhoneChange.Kind.RENAME, from = from, to = PhoneChanges.composed(to)))

    override fun deleteEverywhere(folderId: String, path: String): ChangeRefusal? =
        queueChange(PhoneChange("", folderId, PhoneChange.Kind.DELETE, from = path))

    private val copyProgress = MutableStateFlow<Map<String, CopyProgress>>(emptyMap())
    override val copies: StateFlow<Map<String, CopyProgress>> get() = copyProgress

    override fun newFileRefusal(folderId: String, path: String): ChangeRefusal? = refusal(folderId, PhoneChanges.composed(path))

    private fun refusal(folderId: String, path: String): ChangeRefusal? {
        if (!visibleFolder(folderId) || offline.value || !changesAllowed(folderId)) return ChangeRefusal.UNAVAILABLE
        PhoneChanges.destinationProblem(path)?.let { return it }
        if (nameTaken(folderId, path, except = null)) return ChangeRefusal.NAME_TAKEN
        val guarded = changes.guarded(folderId) ?: return ChangeRefusal.STORAGE
        if (guarded.any { PhoneChanges.foldCase(it) == PhoneChanges.foldCase(path) }) return ChangeRefusal.NAME_TAKEN
        if (changes.underRoot(folderId, path) != false) return ChangeRefusal.NAME_TAKEN
        return null
    }

    override suspend fun addFiles(folderId: String, files: List<NewFile>): AddFilesResult {
        cataloguePublished.first { it }
        val queued = catalogueLock.withLock {
            val folded = files.map { PhoneChanges.foldCase(it.path) }
            val refusals = files.mapIndexed { i, file ->
                refusal(folderId, file.path)
                    ?: ChangeRefusal.NAME_TAKEN.takeIf { folded.indexOf(folded[i]) != i }
            }.toMutableList()
            val known = files.sumOf { it.size ?: 0L }
            if (refusals.all { it == null } && known > freeSpace()) refusals.fill(ChangeRefusal.NO_SPACE)
            if (refusals.any { it != null }) {
                files.forEach { it.discard() }
                return AddFilesResult.Refused(refusals)
            }
            val entries = mutableListOf<PhoneChange>()
            for (file in files) {
                val entry = changes.add(
                    PhoneChange("", folderId, PhoneChange.Kind.NEW, to = file.path, size = file.size ?: 0, state = PhoneChange.State.COPYING),
                ).getOrElse { error ->
                    entries.forEach { changes.remove(it.id) }
                    copyProgress.update { it - entries.map { e -> e.id }.toSet() }
                    files.forEach { it.discard() }
                    val refusal = (error as? PhoneChanges.RefusedChange)?.refusal ?: ChangeRefusal.STORAGE
                    return AddFilesResult.Refused(files.map { refusal })
                }
                entries += entry
                copyProgress.update { it + (entry.id to CopyProgress(0, file.size, folderId = folderId, path = file.path)) }
            }
            entries
        }
        DiagnosticLog.info("Files added on the phone: ${queued.size}, copying")
        scope.launch(Dispatchers.IO) {
            queued.zip(files).forEach { (entry, file) -> copyIn(entry.id, folderId, file) }
        }
        return AddFilesResult.Queued(queued.map { it.id })
    }

    /**
     * Copies [file] into the part file of change [id], then moves it to the outbox and queues the
     * change. A cancel during the copy ends it; a failure drops the entry and is shown as failed.
     */
    private suspend fun copyIn(id: String, folderId: String, file: NewFile) {
        val part = changes.partFile(id)
        try {
            var done = 0L
            var shownAt = monotonicMillis()
            part.parentFile?.mkdirs()
            file.open().use { input ->
                java.io.FileOutputStream(part).use { output ->
                    val buffer = ByteArray(COPY_BUFFER)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        if (monotonicMillis() - shownAt >= COPY_PROGRESS_MILLIS) {
                            shownAt = monotonicMillis()
                            if (changes.get(id) == null) throw CancelledCopy()
                            copyProgress.update { it + (id to (it[id] ?: CopyProgress(0, file.size, folderId = folderId, path = file.path)).copy(doneBytes = done)) }
                        }
                    }
                    output.fd.sync()
                }
            }
            catalogueLock.withLock {
                if (changes.get(id) == null) throw CancelledCopy()
                java.nio.file.Files.move(part.toPath(), changes.outboxFile(id).toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                check(changes.update(id) { it.copy(state = PhoneChange.State.QUEUED, size = done) }) { "Could not queue a copied file" }
            }
            copyProgress.update { it - id }
            DiagnosticLog.info("Change from the phone queued: new")
            transfers.request(TransferRequest(SyncKind.SYNC))
        } catch (e: Exception) {
            part.delete()
            val cancelled = e is CancelledCopy
            withContext(NonCancellable) { catalogueLock.withLock { changes.remove(id) } }
            copyProgress.update { if (cancelled) it - id else it + (id to (it[id] ?: CopyProgress(0, file.size, folderId = folderId, path = file.path)).copy(failed = true)) }
            if (!cancelled) DiagnosticLog.info("A file added on the phone could not be copied: ${DiagnosticText.reason(e)}")
            if (e is CancellationException) throw e
        } finally {
            file.discard()
        }
    }

    private class CancelledCopy : Exception("cancelled")

    /**
     * Queues a rename or delete of a file or a folder on the phone and asks for a Sync, which
     * sends it first. Every file must be on the phone; a new name must be one a computer can
     * create and must not exist in the folder, ignoring case.
     */
    private fun queueChange(change: PhoneChange): ChangeRefusal? {
        if (!visibleFolder(change.folderId) || offline.value || !changesAllowed(change.folderId)) return ChangeRefusal.UNAVAILABLE
        val from = change.from ?: return ChangeRefusal.UNAVAILABLE
        val data = folders.value[change.folderId] ?: return ChangeRefusal.UNAVAILABLE
        val directory = data.tree.any { it.path == from && it.isDirectory }
        val content = if (!directory) null
            else FolderContent.of(data.tree, data.local, catalogue.entries(change.folderId), selection.snapshot(change.folderId), from)
                ?: return ChangeRefusal.UNAVAILABLE
        val copy = if (directory) null else catalogue.entries(change.folderId)[from] ?: return ChangeRefusal.UNAVAILABLE
        change.to?.let { to ->
            PhoneChanges.destinationProblem(to)?.let { return it }
            // A folder cannot move into itself.
            if (directory && to.isAtOrUnder(from)) return ChangeRefusal.INVALID_NAME
            if (nameTaken(change.folderId, to, except = from)) return ChangeRefusal.NAME_TAKEN
        }
        val queued = if (content == null) change.copy(size = checkNotNull(copy).size)
            else change.copy(directory = true, files = content.files, dirs = content.dirs, size = content.size)
        val entry = changes.add(queued).getOrElse {
            return (it as? PhoneChanges.RefusedChange)?.refusal ?: ChangeRefusal.STORAGE
        }
        DiagnosticLog.info("Change from the phone queued: ${entry.kind.name.lowercase()}${if (entry.directory) " of a folder" else ""}")
        transfers.request(TransferRequest(SyncKind.SYNC))
        return null
    }

    /**
     * Whether [path] or one of its parents names an existing entry of the folder other than
     * [except], ignoring case: a computer with a case-insensitive filesystem could not hold both.
     */
    private fun nameTaken(folderId: String, path: String, except: String?): Boolean {
        val tree = folders.value[folderId]?.tree ?: return true
        val names = foldedNames(tree)
        fun others(name: String) = names[PhoneChanges.foldCase(name)].orEmpty().filter { it.path != except }
        if (others(path).isNotEmpty()) return true
        // A parent that exists as a file blocks the name too.
        var parent = path.parentPath()
        while (parent.isNotEmpty()) {
            if (others(parent).any { !it.isDirectory }) return true
            parent = parent.parentPath()
        }
        return false
    }

    /** The last tree's entries by case-folded path, kept while the tree stays the same. */
    @Volatile private var folded: Pair<List<RemoteEntry>, Map<String, List<RemoteEntry>>>? = null

    private fun foldedNames(tree: List<RemoteEntry>): Map<String, List<RemoteEntry>> =
        folded?.takeIf { it.first === tree }?.second
            ?: tree.groupBy { PhoneChanges.foldCase(it.path) }.also { folded = tree to it }

    override suspend fun cancelChange(id: String): Boolean = withContext(Dispatchers.IO) {
        catalogueLock.withLock {
            // A failed copy has no entry: cancelling it dismisses it.
            val entry = changes.get(id) ?: return@withLock true.also { copyProgress.update { it - id } }
            if (entry.state == PhoneChange.State.CONFIRMED) return@withLock false
            if (runningChange == id) {
                // A job the bridge no longer runs, after an error or a stop, does not hold the entry.
                val running = runCatching { process.changeProgress(id).state == "running" }.getOrDefault(false)
                if (running) return@withLock false
                runningChange = null
            }
            if (entry.attempted && !resultAbsent(entry)) return@withLock false
            changes.remove(id).also { removed ->
                if (removed) DiagnosticLog.info("Change from the phone cancelled: ${entry.kind.name.lowercase()}")
            }
        }
    }

    /**
     * Whether the index shows none of an attempted change's result: the old name not deleted and
     * the new name absent. False while Syncthing is not running, since the index is unknown; the
     * next run then finishes a change that computers already have.
     */
    private fun resultAbsent(entry: PhoneChange): Boolean {
        if (!process.isRunning()) return false
        val moves: List<Pair<String?, String?>> = entry.moves.ifEmpty { listOf(null to entry.to) }
        val names = moves.flatMap { listOfNotNull(it.first, it.second) }
        val files = runCatching { process.globalFiles(entry.folderId, names) }.getOrNull() ?: return false
        val byName = files.associateBy { it.name }
        return moves.all { (from, to) ->
            val fromKept = from?.let { byName[it]?.state == IndexState.FILE } ?: true
            val toFree = to?.let { byName[it]?.state.let { state -> state == null || state == IndexState.ABSENT || state == IndexState.DELETED } } ?: true
            fromKept && toFree
        }
    }

    private fun deletedEverywhere(entry: PhoneChange): Boolean =
        entry.kind == PhoneChange.Kind.RENAME && process.globalFiles(entry.folderId, entry.moves.map { it.first }).any { it.state == IndexState.DELETED }

    /**
     * Called under [catalogueLock]: an attempt at a deletion has its files in Syncthing's folder for
     * a moment, where Syncthing takes a computer's own deletion or its newer file. After a kill then
     * nothing is left to send of a deleted file: it leaves [entry], which ends, for null, when no
     * other is left. A newer file ends the whole of it, as without the kill.
     */
    private fun withoutFilesGoneMeanwhile(entry: PhoneChange): PhoneChange? {
        if (entry.kind != PhoneChange.Kind.DELETE || !entry.attempted) return entry
        val missing = entry.moves.map { it.first }.filter { catalogue.localPath(FileRef(entry.folderId, it))?.isFile != true }
        if (missing.isEmpty()) return entry
        val states = process.globalFiles(entry.folderId, missing)
        if (states.any { it.state == IndexState.FILE }) {
            recordChange(entry, ChangeProgress("refused", reason = "changed-before-switch"))
            return null
        }
        val gone = states.filter { it.state == IndexState.DELETED }.map { it.name }.toSet()
        val left = entry.moves.map { it.first } - gone
        val now = when {
            gone.isEmpty() -> return entry
            left.isEmpty() -> entry.copy(state = PhoneChange.State.CONFIRMED)
            else -> entry.copy(files = entry.files.filter { "${entry.from}/$it" in left })
        }
        check(changes.update(entry.id) { now }) { "Could not record a deletion by a computer" }
        if (left.isNotEmpty()) return now
        DiagnosticLog.info("Change from the phone ended: a computer had deleted the file too")
        finishConfirmed(now)
        return null
    }

    override val selectionLost: StateFlow<Boolean> get() = selection.lostOnceRead

    override suspend fun confirmSelection(): Boolean = withContext(Dispatchers.IO) { selection.confirm() }

    override val changeQueueReadable: StateFlow<Boolean> get() = changes.readable

    override suspend fun resetChanges(): Boolean = withContext(Dispatchers.IO) {
        catalogueLock.withLock {
            changes.reset().also { reset ->
                if (reset) DiagnosticLog.info("The unreadable queue of changes from the phone was set aside; files added on the phone stay in the outbox")
            }
        }
    }

    /** Records how a change the bridge ran ended. */
    internal suspend fun endChange(change: PhoneChange, progress: ChangeProgress) = withContext(Dispatchers.IO) {
        catalogueLock.withLock {
            runningChange = null
            recordChange(change, progress)
            readSoon(change.folderId)
        }
        refreshRequests?.trySend(setOf(change.folderId))
        Unit
    }

    /** Called under [catalogueLock]: records how a change ended. */
    private fun recordChange(change: PhoneChange, progress: ChangeProgress) {
        val entry = changes.get(change.id) ?: return
        val kind = entry.kind.name.lowercase()
        when (progress.state) {
            "applied" -> {
                check(changes.update(entry.id) {
                    if (entry.directory) it.copy(state = PhoneChange.State.CONFIRMED, results = progress.results)
                    else it.copy(state = PhoneChange.State.CONFIRMED, result = progress.result?.copy(name = checkNotNull(entry.to)))
                }) {
                    "Could not record a confirmed change"
                }
                DiagnosticLog.info("Change from the phone confirmed by a computer: $kind${if (entry.directory) " of a folder" else ""}")
                if (progress.keptDirs.isNotEmpty()) {
                    DiagnosticLog.info("A computer kept a folder the phone deleted or moved: it holds files that computer ignores")
                }
                finishConfirmed(checkNotNull(changes.get(entry.id)))
            }
            "superseded", "refused" -> when {
                entry.directory -> {
                    // As for a renamed file: a file whose old name is deleted everywhere but whose new
                    // name a computer's newer file took is only on the phone, so it is sent again under
                    // a conflict name. The rest follows the computers by the usual folder reads.
                    val lost = entry.moves.mapNotNull { (from, to) -> if (to != null && from in progress.mine && to !in progress.mine) from to to else null }
                    val held = catalogue.entries(entry.folderId)
                    val again = lost.map { (from, to) ->
                        PhoneChange("", entry.folderId, PhoneChange.Kind.RENAME, from = from,
                            to = PhoneChanges.conflictName(to, wallClock(), live.value.deviceId.take(7)), size = held[from]?.size ?: 0)
                    }
                    changes.replace(entry.id, again)
                    val dropped = when {
                        progress.reason == "folder-changed" -> LogNotice.Reason.FOLDER_CHANGED
                        progress.state == "refused" -> LogNotice.Reason.FILE_CHANGED
                        else -> LogNotice.Reason.NEWER_CHANGE
                    }
                    DiagnosticLog.info(when {
                        again.isNotEmpty() -> "A computer's files took new names of a folder changed on the phone; they are sent under conflict names"
                        progress.reason == "folder-changed" -> "Change from the phone dropped: the folder changed on a computer first ($kind)"
                        progress.state == "refused" -> "Change from the phone dropped: a file of the folder changed on a computer first ($kind)"
                        else -> "Change from the phone dropped: a newer change on a computer won ($kind of a folder)"
                    }, LogNotice.dropped(entry, dropped).takeIf { again.isEmpty() })
                }
                entry.kind == PhoneChange.Kind.RENAME && !progress.partial &&
                    entry.from in progress.mine && entry.to !in progress.mine -> {
                    // The old name is deleted everywhere, also by an earlier attempt whose result
                    // was not recorded, but a computer's newer file took the new one: the phone's
                    // copy is the only one left, so it goes under a conflict name.
                    val name = PhoneChanges.conflictName(checkNotNull(entry.to), wallClock(), live.value.deviceId.take(7))
                    changes.update(entry.id) { it.copy(to = name, failures = 0, problem = null) }
                    DiagnosticLog.info("A computer's file took the new name of a file renamed on the phone; it is sent under a conflict name")
                }
                entry.kind == PhoneChange.Kind.NEW -> {
                    // A computer's newer file took the name: the phone's file goes under a conflict name.
                    val name = PhoneChanges.conflictName(checkNotNull(entry.to), wallClock(), live.value.deviceId.take(7))
                    changes.update(entry.id) { it.copy(to = name, failures = 0, problem = null) }
                    DiagnosticLog.info("A computer's file took the name of a file added on the phone; it is sent under a conflict name")
                }
                else -> {
                    changes.remove(entry.id)
                    DiagnosticLog.info(when {
                        progress.partial -> "Renamed on the computers, but an edit there kept the old name too"
                        progress.state == "refused" -> "Change from the phone dropped: the file changed on a computer first ($kind)"
                        else -> "Change from the phone dropped: a newer change on a computer won ($kind)"
                    }, LogNotice.dropped(entry, if (progress.state == "refused") LogNotice.Reason.FILE_CHANGED else LogNotice.Reason.NEWER_CHANGE)
                        .takeUnless { progress.partial })
                }
            }
            "cancelled" -> Unit
            else -> {
                val problem = ChangeProblem.of(progress)
                changes.update(entry.id) { it.copy(failures = it.failures + 1, problem = problem) }
                // The bridge's error can hold the path of a file.
                if (progress.reason.isEmpty()) Log.w(TAG, "change not sent: ${progress.error}")
                DiagnosticLog.info(
                    "Change from the phone not sent ($kind): ${progress.reason.ifEmpty { "unexpected error" }}" +
                        progress.cause.takeIf { it.isNotEmpty() }?.let { ", $it" }.orEmpty(),
                    LogNotice.notSent(entry, problem),
                )
            }
        }
    }

    /**
     * Called under [catalogueLock]: updates the library for a change a computer confirmed, then
     * deletes its entry. Each step can be repeated after a crash; the entry goes last, and until
     * then its paths are guarded, so no cleanup touches them.
     */
    private fun finishConfirmed(entry: PhoneChange) {
        val folderId = entry.folderId
        when {
            entry.directory && entry.kind == PhoneChange.Kind.DELETE -> {
                // Every rule at or under the folder goes; one on a parent directory stays.
                selection.forgetTree(folderId, checkNotNull(entry.from))
                for ((from) in entry.moves) catalogue.forget(folderId, from)
            }
            entry.directory -> {
                // The folder's rules move with it, and it stays kept at its new place.
                selection.moveTree(folderId, checkNotNull(entry.from), checkNotNull(entry.to))
                val results = entry.results.associateBy { it.name }
                catalogue.moveLocal(folderId, entry.moves.map { (from, to) -> from to checkNotNull(results[to]) { "No result for a moved file" } }, selection)
            }
            entry.kind == PhoneChange.Kind.NEW -> {
                val result = checkNotNull(entry.result)
                selection.select(folderId, result.name, result)
                catalogue.publishNew(folderId, changes.outboxFile(entry.id), result)
            }
            entry.kind == PhoneChange.Kind.RENAME -> {
                val result = checkNotNull(entry.result)
                // The phone's rename wins over a deselect recorded for either name.
                selection.select(folderId, result.name, result)
                selection.forget(folderId, checkNotNull(entry.from))
                catalogue.moveLocal(folderId, entry.from, result, selection)
            }
            else -> {
                // Only this file: a rule on a parent directory stays, whatever it keeps.
                selection.forget(folderId, checkNotNull(entry.from))
                catalogue.forget(folderId, entry.from)
            }
        }
        // A rule that is only in memory would be lost with the entry at the next start.
        check(selection.saved) { "Could not save the selection of a finished change" }
        check(changes.remove(entry.id)) { "Could not end a finished change" }
        folders.update { current ->
            val data = current[folderId] ?: return@update current
            val held = catalogue.entries(folderId)
            current + (folderId to data.copy(held = held, local = data.local.filterKeys { it in held } +
                held.keys.filter { it !in data.local }.associateWith { LocalCopy.CURRENT }))
        }
    }

    /**
     * Marks the folders of [also] and of the computers whose index exchange is current as confirmed
     * now, and saves the cache when that changes what it holds.
     */
    private fun confirmLists(also: Set<String>) {
        val confirming = also + live.value.indexActivity.keys
        if (confirming.isEmpty()) return
        val now = wallClock()
        live.update { current ->
            val peers = current.config?.folders.orEmpty().filterNot { it.id in current.removing }.associate { it.id to it.deviceIds }
            current.copy(listConfirmed = listConfirmations(current.listConfirmed, peers, confirming, now))
        }
        saveCache()
    }

    /** The addresses to dial the connected computers on next time; empty when they cannot be read. */
    private fun readKnownAddresses(rest: RestApi, connectionsJson: kotlinx.serialization.json.JsonElement): Map<String, List<String>> = try {
        val links = parseDirectLinks(connectionsJson)
        // A link the computer opened says only its host: discovery has the computer's port.
        val discovered = if (links.values.flatten().any { !it.dialed }) parseDiscoveryAddresses(rest.get("rest", "system", "discovery")) else emptyMap()
        knownAddresses(links, discovered)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "read connection addresses", e)
        emptyMap()
    }

    /** Drops remembered addresses whose dial failed after the computer was last seen, and saves the cache. */
    private fun forgetFailedAddresses(rest: RestApi) {
        if (live.value.knownAddresses.isEmpty()) return
        val failed = failedDials(rest) ?: return
        try {
            val lastSeen = parseLastSeen(rest.get("rest", "stats", "device"))
            live.update { it.copy(knownAddresses = withoutFailedDials(it.knownAddresses, failed, lastSeen)) }
            saveCache()
        } catch (e: Exception) {
            Log.w(TAG, "read device stats", e)
        }
    }

    /** The addresses whose last dial in this session failed, with the time; null when unreadable. */
    private fun failedDials(rest: RestApi): Map<String, Instant>? = try {
        parseFailedDials(rest.get("rest", "system", "status"))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "read failed dials", e)
        null
    }

    /** Hands Syncthing the remembered addresses of the computers; a failure only costs the head start. */
    private fun announceKnown() {
        val known = live.value.knownAddresses
        if (known.isEmpty()) return
        try {
            process.announceKnown(known)
        } catch (e: Exception) {
            Log.w(TAG, "announce known addresses", e)
        }
    }

    override suspend fun refreshList(folderId: String?): Boolean = withTimeoutOrNull(LIST_REFRESH_MILLIS) {
        // Waits for a session that is starting; offline mode or a failed start ends the wait.
        val session = combine(api, offline, live) { rest, disabled, l -> if (disabled || l.failure != null) false else rest }
            .first { it != null }
        if (session !is RestApi) return@withTimeoutOrNull false
        withContext(Dispatchers.IO) {
            announceKnown()
            // The bridge pauses and resumes computers for a moment: no device setting of the app
            // may read the paused state and write it back.
            configLock.withLock {
                try {
                    process.dialNow()
                } catch (e: Exception) {
                    Log.w(TAG, "dial now", e)
                }
            }
        }
        suspend fun readNow() {
            if (folderId != null) catalogueLock.withLock { readSoon(folderId) }
            refreshRequests?.trySend(folderId?.let(::setOf))
        }
        readNow()
        var settled = false
        while (!settled) {
            val l = live.value
            if (offline.value || l.failure != null) return@withTimeoutOrNull false
            val peers = l.config?.folders.orEmpty().filter { folderId == null || it.id == folderId }.flatMap { it.deviceIds }
            settled = listSettled(l.indexActivity, peers, monotonicMillis(), LIST_QUIET_MILLIS)
            if (!settled) delay(LIST_POLL_MILLIS)
        }
        // What arrived meanwhile does not wait for its turn.
        if (folderId?.let { it in stale } ?: stale.isNotEmpty()) readNow()
        true
    } ?: false

    @Synchronized
    private fun saveCache(): Boolean {
        val l = live.value
        val next = CachedStatus(
            l.deviceId,
            buildDevices(l).map { it.copy(connected = false, awaitingApproval = false) },
            // Whole minutes, which is what the screen shows: a connected computer writes once a minute.
            buildFolders(l).map { f -> f.copy(listCurrent = false, listConfirmedMillis = f.listConfirmedMillis?.let { it - it % 60_000 }) },
            ownName(l),
            l.indexedFolders,
            l.lastSync,
            l.knownAddresses,
        )
        if (next == lastCached) return true
        return try {
            cache.save(next)
            lastCached = next
            true
        } catch (e: IOException) {
            Log.w(TAG, "status cache", e)
            false
        }
    }

    private fun ownName(l: Live): String =
        l.config?.devices?.firstOrNull { it.id == l.deviceId }?.name ?: cached?.thisDeviceName.orEmpty()

    private fun buildDevices(l: Live): List<Device> = l.config?.let { config ->
        config.devices.filter { it.id != l.deviceId }.map {
            Device(
                it.id,
                it.name.ifBlank { null },
                connected = it.id in l.confirmed,
                untrusted = it.untrusted,
                password = l.encryption.problems[it.id],
                introducer = it.introducer,
                introducedBy = it.introducedBy,
                lastSeen = lastSeenOf(l.lastSeen, it.id, cached?.devices?.firstOrNull { cached -> cached.id == it.id }?.lastSeen),
                awaitingApproval = it.id in l.approval.awaiting,
                ignoredFolders = it.ignoredFolders,
            )
        }
    } ?: cached?.devices.orEmpty()

    private fun buildFolders(l: Live): List<SharedFolder> = (l.config?.folders
        ?.map { f ->
            f.deviceIds.filter { it != l.deviceId }.let { ids -> SharedFolder(f.id, f.label, ids.size, ids, f.passwordDevices) }
        }
        ?: cached?.folders.orEmpty()).filterNot { it.id in l.removing }.map { folder ->
            folder.copy(
                syncedAtMillis = l.syncedAt[folder.id],
                listConfirmedMillis = l.listConfirmed[folder.id],
                listCurrent = l.running && folder.deviceIds.any { it in l.indexActivity },
                notSharedBy = l.remoteFolders.computers(folder.id, RemoteFolder.NOT_SHARED),
                pausedOn = l.remoteFolders.computers(folder.id, RemoteFolder.PAUSED),
                sharingUnknown = l.remoteFolders.unknown(folder.id),
            )
        }

    private fun buildStatus(
        l: Live,
        allData: Map<String, FolderData>,
        allRules: Map<String, Map<String, Boolean>>,
        state: TransferState,
        availability: Availability,
    ): EngineStatus {
        val (offline, decision, removalFailed, networkPending) = availability
        val waits = decision.waits
        val read = availability.libraryRead
        // Both were filled before the library counted as read, but their own updates can come after.
        val data = (if (read && allData.isEmpty()) folders.value else allData) - l.removing
        val rules = if (read && allRules.isEmpty()) selection.rules.value else allRules
        val devices = buildDevices(l)
        val connected = devices.count { it.connected }
        val views = data.map { (id, d) -> folderView(id, d, rules[id].orEmpty(), state) }
        val pending = plannedFiles(TransferRequest(SyncKind.SYNC), data)
        return EngineStatus(
            thisDeviceId = l.deviceId,
            thisDeviceName = ownName(l),
            listSource = when {
                offline -> ListSource.OFFLINE
                l.failure != null || l.listed == false -> ListSource.FAILED
                l.listed == true -> ListSource.LIVE
                else -> ListSource.STARTING
            },
            folderConnections = l.folderConnections,
            libraryRead = read,
            hasSelectionOrCopies = !read || rules.values.any { true in it.values } || data.values.any { it.local.isNotEmpty() },
            connection = when {
                offline -> Connection.Disabled
                l.failure != null -> Connection.Failed(l.failure)
                !l.running -> Connection.Connecting
                connected > 0 -> Connection.Online(connected, devices.size)
                !l.settled && devices.isNotEmpty() -> Connection.Connecting
                else -> Connection.NoDevice
            },
            devices = devices,
            folders = buildFolders(l).map { folder ->
                folder.copy(inUse = !read || inUse(folder.id, rules[folder.id].orEmpty(),
                    data[folder.id]?.local?.isNotEmpty() ?: catalogue.entries(folder.id).isNotEmpty()))
            },
            pendingDevices = if (l.running && !offline) l.pendingDevices.filterNot { pending -> devices.any { it.id == pending.id } } else emptyList(),
            pendingOffers = if (l.running) l.offers.filterNot { it.folderId in l.removing } else emptyList(),
            offersRead = l.running && l.offersRead,
            offerRefresh = l.offerRefresh,
            removedFolders = if (read) selection.removedFolders() else emptySet(),
            removingFolders = l.removing,
            sync = state.status,
            failure = state.failure,
            pendingBytes = views.sumOf { it.pendingBytes },
            onDeviceBytes = views.sumOf { it.onDeviceBytes },
            freeBytes = freeSpace(),
            spaceRequired = neededBytes(pending, data),
            hasPendingFiles = pending.isNotEmpty(),
            networkWaits = waits,
            removalFailed = removalFailed,
            networkPending = networkPending,
            lastSyncMillis = l.lastSync,
            queuedChanges = availability.queued.size,
            failedChanges = availability.queued.count { it.failures > 0 },
            waitingBytes = pending.filter { decision.classOf(it.size) in waits }.sumOf { it.size },
            waitingChanges = availability.queued.count { classOf(it, decision.largeBytes) in waits },
            waitingSendBytes = availability.queued
                .filter { it.kind == PhoneChange.Kind.NEW && classOf(it, decision.largeBytes) in waits }.sumOf { it.size },
            network = decision.network,
            onWifi = decision.onWifi,
            settling = l.running && !l.settled,
        )
    }

    private companion object {
        const val TAG = "AvoskaEngine"
        const val SETTLE_MILLIS = 15_000L
        /**
         * How long a probe listens: a computer that hears its announcement answers at once, one that
         * misses it announces itself every 30 s.
         */
        const val PROBE_MILLIS = 10_000L
        /** How long a pull to refresh waits for a computer's index. */
        const val LIST_REFRESH_MILLIS = 30_000L
        /** A computer's index exchange counts as done for a pull to refresh after this long without news. */
        const val LIST_QUIET_MILLIS = 1_000L
        const val LIST_POLL_MILLIS = 250L
        const val REFRESH_DELAY_MILLIS = 250L
        const val RETRY_MILLIS = 1_000L

        /** How long an event about the index waits after a read of [millis], so that reads take a tenth of the time. */
        fun listWait(millis: Long) = (9 * millis).coerceAtMost(LIST_WAIT_MILLIS)
        const val LIST_WAIT_MILLIS = 60_000L

        /** How long no list is read after a read ran out of memory. */
        const val MEMORY_WAIT_MILLIS = 30_000L
        const val DATA_USAGE_MILLIS = 10 * 60_000L
        const val COPY_BUFFER = 256 * 1024
        const val COPY_PROGRESS_MILLIS = 200L

        fun millisSince(t0: Long) = (System.nanoTime() - t0) / 1_000_000


        fun under(path: String, root: String): Boolean = root.isEmpty() || path == root || path.startsWith("$root/")
    }
}

/**
 * The directory for a folder ID, one per ID: the ID's safe characters for readability,
 * plus a hash of the whole ID, so IDs that read the same (`.media`, `media`, `a/b`, `a_b`)
 * never share a directory.
 */
internal fun folderDirName(folderId: String): String {
    val readable = folderId.map { if (it.isLetterOrDigit() || it in "-_") it else '_' }.joinToString("").take(40)
    val hash = MessageDigest.getInstance("SHA-256").digest(folderId.toByteArray())
        .take(6).joinToString("") { "%02x".format(it) }
    return "${readable.ifEmpty { "folder" }}-$hash"
}
