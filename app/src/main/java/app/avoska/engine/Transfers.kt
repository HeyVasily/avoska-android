package app.avoska.engine

import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.DiagnosticText
import app.avoska.diagnostics.LogNotice
import app.avoska.diagnostics.TransferProblem
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

internal data class TransferRequest(
    val kind: SyncKind,
    val refs: List<FileRef> = emptyList(),
    /** The classes the run carries: an urgent automatic run carries changes only. */
    val classes: Set<TransferClass> = TransferClass.entries.toSet(),
    /** False: local passes only, as a charging run soon after the last sync. */
    val internet: Boolean = true,
)

enum class TransferPause { USER, NETWORK, OFFLINE }

internal enum class TransferPhase { IDLE, STARTING, RUNNING, PAUSED }

internal data class TransferFile(val ref: FileRef, val size: Long)

internal data class TransferFileProgress(
    val name: String,
    val bytesDone: Long,
    val bytesTotal: Long,
    val completed: Boolean,
    val blocksHash: String,
    val modTime: String,
    val version: String,
    val blocksReused: Int = 0,
    val blocksFetched: Int = 0,
)

internal data class TransferProgress(
    val state: String,
    val reason: String = "",
    val files: List<TransferFileProgress>,
)

internal data class TransferState(
    val phase: TransferPhase = TransferPhase.IDLE,
    val request: TransferRequest? = null,
    val status: SyncStatus? = null,
    val failure: SyncFailure? = null,
    val queued: Set<FileRef> = emptySet(),
    val active: Set<FileRef> = emptySet(),
    val progress: Map<FileRef, TransferFileProgress> = emptyMap(),
    /** The ID of a transfer accepted while another run still holds the job; it starts when that run ends. */
    val next: Long? = null,
) {
    /** Whether transfer [id] runs, is paused, or is about to start. */
    fun has(id: Long): Boolean = status?.id == id || next == id
}

internal sealed interface TransferResult {
    data class Finished(val files: Int) : TransferResult
    data class Paused(val reason: TransferPause) : TransferResult
    data class Failed(val reason: SyncFailure) : TransferResult
    data object Stopped : TransferResult
    data object Busy : TransferResult
    /**
     * An automatic run used its time budget with work left: a continuation takes over and leaves
     * the [setAside] folders, whose computers had nothing to send.
     */
    data class Continued(val setAside: Set<String> = emptySet()) : TransferResult {
        /** Outcomes go to the diagnostics export, which carries no folder IDs. */
        override fun toString() = "Continued(setAside=${setAside.size})"
    }
    /** No computer connected within an automatic run's connect window. */
    data object Unreachable : TransferResult
}

/** Files still to fetch, with completeness from the configured folders read for this plan. */
internal data class TransferPlan(val files: List<TransferFile>, val complete: Boolean)

internal interface TransferBackend {
    fun gate(request: TransferRequest): TransferPause?
    fun freeBytes(): Long
    /** Whether a run of [request] may download now; otherwise it only sends changes. */
    fun mayDownload(request: TransferRequest): Boolean = true
    /** Bytes still needed, accounting for known staging. Zero if the plan is not known yet. */
    fun estimate(request: TransferRequest): Long
    fun select(ref: FileRef)
    fun isKept(ref: FileRef): Boolean
    fun connected(): Boolean
    /** The folders shared with a connected computer: only their files can download now. */
    fun reachable(): Set<String>
    /**
     * A connected computer sent its cluster configuration in this session and its index exchange
     * has gone quiet, so a plan reads files changed while the app was closed.
     */
    fun indexesCurrent(): Boolean = connected()
    /** A connected computer confirmed its list on its current connection. */
    fun listConfirmed(): Boolean = connected()
    fun alive(): Boolean = true

    /**
     * Before a run of [request] picks its passes: listens for a computer on the local network while
     * no session runs, so the decision knows whether a local pass can reach one.
     */
    suspend fun probe(request: TransferRequest) = Unit

    /**
     * The passes a run of [request] makes, in order, as the network decision gives them now;
     * empty when none may run. Download now has one internet pass for everything.
     */
    fun passes(request: TransferRequest): List<Pass> = listOf(Pass(SessionMode.INTERNET, TransferClass.entries.toSet()))

    /** The classes a pass of [mode] may carry now: it shrinks when the network changes mid-pass. */
    fun allowed(request: TransferRequest, mode: SessionMode): Set<TransferClass> = TransferClass.entries.toSet()

    /** A file's class by its full indexed size. */
    fun classOf(size: Long): TransferClass = TransferClass.CHANGES

    /** Every folder has a connected computer that confirmed its list, and the list was read in this session. */
    fun allConfirmed(): Boolean = false

    /**
     * Holds Syncthing for [request] and waits for its session; the session is of [mode] when this
     * hold is the first. [taken] runs once the hold counts: from then on [release] balances it,
     * even if waiting for the session is cancelled.
     */
    suspend fun acquire(request: TransferRequest, mode: SessionMode, taken: () -> Unit)
    suspend fun release()
    suspend fun plan(request: TransferRequest): TransferPlan
    suspend fun stagedBytes(folderId: String): Long
    /** Check [canStart] after acquiring the backend's lock, just before starting the batch. */
    suspend fun start(folderId: String, names: List<String>, canStart: () -> Boolean): String?
    suspend fun progress(id: String): TransferProgress
    suspend fun cancel(id: String)
    /** Records a published file; false when it was deselected meanwhile and has been removed. */
    suspend fun complete(folderId: String, file: TransferFileProgress): Boolean

    /** Discards staged parts of the folder's deselected files after their batch was cancelled. */
    suspend fun discardUnkept(folderId: String)
    /** Makes the records of the files completed so far durable, at a cost that follows their number. */
    suspend fun saveCompleted()
    /** Writes every record, at the end of a session's work. */
    suspend fun flush()

    /**
     * Records which folders this run leaves synced: a computer confirmed the list and nothing
     * selected is left to fetch. True when some folder with a confirmed list has nothing of the
     * Changes class left: large files waiting for their network do not hold back the time of the last sync.
     */
    suspend fun finish(request: TransferRequest): Boolean

    /** A pass finished the Changes class of a folder whose list a computer confirmed: the time of the last sync. */
    suspend fun synced() = Unit
    fun report(error: Exception) = Unit

    /** Queued changes from the phone, in order; a Sync or an automatic update sends them first. */
    fun pendingChanges(): List<PhoneChange> = emptyList()
    /** Starts [change] in the bridge; its job ID. Throws when it cannot start. */
    suspend fun startChange(change: PhoneChange): String = throw UnsupportedOperationException()
    suspend fun changeProgress(id: String): ChangeProgress = throw UnsupportedOperationException()
    suspend fun cancelChange(id: String) = Unit
    /** Records how [change] ended: finishes an applied one, renames or drops a superseded one, counts a failure. */
    suspend fun changeEnded(change: PhoneChange, progress: ChangeProgress) = Unit
}

/** A change whose destination Syncthing never announces, so no attempt can send it. */
class UnsendableChange : Exception("Syncthing never sends a file or folder of this name")

/** A change with nothing left to send, which has ended already. */
class ChangeDone : Exception("Nothing is left to send of the change")

/** A file of a deletion has no row on the storage, and none could be written: after a kill nothing would know the file. */
class RowNotSaved(cause: IOException) : IOException("the row of a file was not saved", cause) {
    val noSpace = generateSequence<Throwable>(cause) { it.cause }.any { e -> listOf("ENOSPC", "No space left", "EDQUOT").any { it in e.message.orEmpty() } }
}

/**
 * The user's last Stop or Pause, of a transfer of [kind]. No automatic run starts while it holds: a
 * pause until Resume, Stop or another transfer the user starts, a Stop until the app opens or a
 * background period is due, too. A paused Download now keeps its [refs] for Resume.
 */
data class UserHold(val kind: SyncKind, val paused: Boolean, val refs: List<FileRef> = emptyList())

/** Keeps the user's hold on disk, because the work it holds back outlives the process. */
internal interface UserHolds {
    val current: UserHold?

    /** Replaces the hold with one write; false when it could not be saved and the old one stays. */
    fun save(hold: UserHold?): Boolean
}

internal class UserHoldInMemory : UserHolds {
    override var current: UserHold? = null
        private set

    override fun save(hold: UserHold?): Boolean {
        current = hold
        return true
    }
}

internal interface TransferHost {
    /** The job of a Download now carries its [attempt] back to [Transfers.run]; a Sync has none. */
    fun schedule(request: TransferRequest, estimatedBytes: Long, attempt: String?): Boolean
    fun cancelScheduledDownload() = Unit
    fun cancelScheduledSync() = Unit
    fun cancelScheduledUpdate() = Unit
    fun clearResult(kind: SyncKind) = Unit
    fun hasScheduledSync(): Boolean = false
    fun hasScheduledDownload(): Boolean = false
    fun showSyncPause(status: SyncStatus) = Unit
    fun enqueueUpdate()
    fun resumeUpdate(): Boolean
}

/** One bridge job at a time. The hosts own coroutines, while the bridge and catalogue own durable progress. */
internal class Transfers(
    private val backend: TransferBackend,
    private val host: TransferHost,
    private val holds: UserHolds = UserHoldInMemory(),
    private val trace: EngineTrace = EngineTrace.NONE,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    /**
     * Offers selected work that waits to an automatic run: after a Sync or Download now ends, and
     * when automatic runs are allowed again. It gets the folders that were reachable when the run
     * ended, because releasing Syncthing can stop it and lose its connections.
     */
    private val offerPending: (reachable: Set<String>) -> Unit = {},
) {
    private val lock = Any()
    private val mutable = MutableStateFlow(TransferState())
    private val selectionChanges = MutableStateFlow(0L)
    val state: StateFlow<TransferState> = mutable.asStateFlow()
    private val waitingSync = MutableStateFlow<SyncStatus?>(null)
    val syncWaitingForNetwork = waitingSync.asStateFlow()

    /**
     * A Sync paused for the user to resume whose job Android refused. Another transfer may be
     * shown meanwhile; the Sync shows again each time that one ends, until it is resumed or stopped.
     */
    private var pausedSync: SyncStatus? = null

    /**
     * Android refused the Sync's job: a start it dispatched before that ends without a transfer,
     * until a Sync request is accepted. Other requests' cancellations leave it alone.
     */
    private var syncRefused = false

    /**
     * The only Download now job whose start is accepted: the one of the last accepted request. A
     * start that Android sent for an earlier job ends without a transfer, also for the same file.
     * Null until this process knows one: Android may then be restarting a job of an earlier process.
     */
    private var downloadAttempt: String? = null

    private var running: Run? = null
    private var scheduled: TransferRequest? = null
    private var scheduledId = 0L
    private var lastId = 0L
    private var cancelledStart: Pair<TransferRequest, TransferResult>? = null
    /** Why the running transfer fails, for the log, where its result does not say. */
    @Volatile private var problem: TransferProblem? = null
    /** An automatic run was deferred, and the log says so, since the last run started. */
    private var deferred = false
    private var updatesEnabled = true

    /** Folders the last automatic run left with files to fetch, and until when they are not offered alone. */
    private var left = emptySet<String>()
    private var fruitlessUntil: Long? = null

    init {
        holds.current?.let {
            // The process ended before it cancelled the Download now job. Done before anything can lift the hold.
            if (it.kind == SyncKind.SINGLE_DOWNLOAD) {
                // No job carries this one: a start already sent stays refused once the hold is lifted.
                downloadAttempt = newAttempt()
                if (host.hasScheduledDownload()) {
                    host.cancelScheduledDownload()
                    logHeldJob(it.kind)
                }
            }
            // Only Resume or Stop ends a pause, also one from before the process ended.
            if (it.paused) setOutcome(TransferRequest(it.kind, it.refs), USER_PAUSE, restored = true)
        }
    }

    private class Run(
        val request: TransferRequest,
        val id: Long,
        val deadline: Long?,
        var connectBy: Long,
        setAside: Set<String>,
        val connectMillis: Long = CONNECT_WINDOW_MILLIS,
    ) {
        /** The pass at work, and whether it is the run's last. */
        var pass = Pass(SessionMode.INTERNET, TransferClass.entries.toSet())
        var lastPass = true
        /** A pass began: a network pause after it is one the network's return ends. */
        var passStarted = false
        val wake = Channel<Unit>(Channel.CONFLATED)
        val ended = CompletableDeferred<Unit>()
        var instruction: TransferResult? = null
        var priorities = request.refs.distinct()
        var holdTaken = false
        var batch: Batch? = null
        /** The running change from the phone, with its job ID. */
        var change: Pair<PhoneChange, String>? = null
        var closed = false
        var filesDone = 0
        var bytesDone = 0L
        var lastSave: Long? = null
        var dirty = false
        var disconnectedAt: Long? = null
        /** Folders with files left for this run; any computer counts as a connection before the first plan. */
        var folders = emptySet<String>()
        /** Folders whose computers had nothing to send for a long time; an automatic run leaves them. */
        val stalled = setAside.toMutableSet()
        /** Folders whose files an ending automatic run leaves. */
        var left = emptySet<String>()
        /** A pass of this run finished the Changes class of a connected folder. */
        var synced = false
        /** An earlier pass did so; it counts whatever the last pass ends with. */
        var syncedEarly = false
        /** A computer confirmed its list during this run. */
        var listed = false
        val remaining = RemainingTime()
    }

    private class Batch(val id: String, val folder: String, val files: List<TransferFile>) {
        val recorded = mutableSetOf<String>()
    }

    fun request(request: TransferRequest): Boolean = submit(request) != null

    /**
     * Requests a transfer. Returns the ID of the transfer that will fetch [request]'s files, or null
     * when it cannot. A request that joins a running sync gets that sync's ID. A transfer keeps its
     * ID while it is paused and when it resumes.
     */
    fun submit(request: TransferRequest): Long? = submit(request, select = true)

    /** A resumed request keeps the current selection: an explicit deselect wins. */
    private fun submit(request: TransferRequest, select: Boolean): Long? = synchronized(lock) {
        refreshWaitingSync()
        val pending = scheduled
        val gate = backend.gate(request)
        if (gate != null) {
            DiagnosticLog.info("${DiagnosticText.transfer(request.kind)} not started: ${DiagnosticText.pause(gate)}")
            return null
        }
        if ((pending != null && pending.kind != SyncKind.UPDATE) || (request == SYNC && waitingSync.value != null)) {
            DiagnosticLog.info("${DiagnosticText.transfer(request.kind)} not started: another transfer is queued")
            return null
        }
        val active = running
        var queueAfterSync = false
        if (active != null && active.request.kind != SyncKind.UPDATE) {
            if (active.request.kind != SyncKind.SYNC || request.kind != SyncKind.SINGLE_DOWNLOAD) return null
            queueAfterSync = active.instruction == NETWORK_PAUSE ||
                (active.instruction == null && backend.gate(active.request) == TransferPause.NETWORK)
            if (!queueAfterSync) {
                if (active.instruction != null || active.closed) return null
                request.refs.forEach(backend::select)
                active.priorities = (request.refs + active.priorities).distinct()
                active.wake.trySend(Unit)
                DiagnosticLog.info("Download now joined running Sync ${active.id}")
                return active.id
            }
        }
        if (request.kind == SyncKind.UPDATE && (!updatesEnabled || active != null || pending != null)) return null

        val estimate = backend.estimate(request)
        if (estimate > backend.freeBytes()) {
            // An automatic run would give way to this request: it shows the failure once it ends.
            if (active == null || active.request.kind == SyncKind.UPDATE) {
                mutable.value = mutable.value.copy(failure = SyncFailure.OUT_OF_SPACE)
            }
            DiagnosticLog.info(
                "${DiagnosticText.transfer(request.kind)} failed: not enough free space for $estimate bytes",
                LogNotice(LogNotice.Kind.STOPPED, LogNotice.subject(request.kind), LogNotice.Reason.NO_SPACE),
            )
            return null
        }
        val previous = mutable.value
        val previousId = scheduledId
        // Resuming the paused transfer continues it under its ID.
        val id = previous.status?.takeIf { previous.phase == TransferPhase.PAUSED && previous.request == request }?.id
            ?: ++lastId
        scheduled = request
        scheduledId = id
        mutable.value = if (active == null) {
            TransferState(
                phase = TransferPhase.STARTING,
                request = request,
                status = initialStatus(request, id, estimate, starting = true),
            )
        } else {
            previous.copy(next = id)
        }
        val attempt = if (request.kind == SyncKind.SINGLE_DOWNLOAD) newAttempt() else null
        val scheduledNow = try {
            if (request.kind == SyncKind.UPDATE) {
                host.resumeUpdate()
            } else {
                host.schedule(request, estimate, attempt)
            }
        } catch (e: Exception) {
            backend.report(e)
            false
        }
        // Lifted last: if the process ends before, the hold still refuses the scheduled transfer.
        val accepted = scheduledNow && liftHold()
        if (scheduledNow && !accepted) cancelScheduled(request.kind)
        if (accepted) {
            if (cancelledStart?.first == request) cancelledStart = null
            if (request == SYNC) {
                pausedSync = null
                syncRefused = false
            }
            if (attempt != null) downloadAttempt = attempt
            if (select && request.kind == SyncKind.SINGLE_DOWNLOAD) request.refs.forEach(backend::select)
            if (queueAfterSync) {
                checkNotNull(active).instruction = NETWORK_PAUSE
                active.wake.trySend(Unit)
            }
        } else {
            scheduled = pending
            scheduledId = previousId
            val failure = if (scheduledNow) SyncFailure.OTHER else SyncFailure.REFUSED
            // A refused resume keeps the paused transfer shown, so it can be resumed again.
            mutable.value = if (active == null && pending == null && waitingSync.value == null && previous.phase != TransferPhase.PAUSED) {
                TransferState(failure = failure)
            } else previous.copy(failure = failure)
        }
        val scheduling = when {
            accepted -> "scheduled"
            scheduledNow -> "failed: the end of the user's stop or pause could not be saved"
            else -> "failed: Android refused to schedule it"
        }
        DiagnosticLog.info("${DiagnosticText.transfer(request.kind)} $scheduling, estimated bytes: $estimate")
        if (accepted) id else null
    }

    fun resume(): Boolean = synchronized(lock) {
        val paused = mutable.value
        if (paused.phase != TransferPhase.PAUSED) return false
        submit(checkNotNull(paused.request), select = false) != null
    }

    private fun orphaned(request: TransferRequest): Boolean =
        request.kind == SyncKind.SINGLE_DOWNLOAD && request.refs.none(backend::isKept)

    /** Ends a pending or paused Download now when all of its targets are deselected. */
    fun selectionChanged() = synchronized(lock) {
        val pending = scheduled
        if (pending != null && orphaned(pending)) {
            systemStopped(pending, cancelledByApp = true)
            host.cancelScheduledDownload()
        }
        val current = mutable.value
        if (current.phase == TransferPhase.PAUSED && running == null && scheduled == null &&
            current.request?.let(::orphaned) == true && endPause(SyncKind.SINGLE_DOWNLOAD)) {
            setOutcome(current.request, TransferResult.Stopped)
            host.clearResult(SyncKind.SINGLE_DOWNLOAD)
        }
        selectionChanges.value++
        running?.wake?.trySend(Unit)
    }

    fun appOpened() = synchronized(lock) {
        liftStop()
        refreshWaitingSync()
    }

    /** A background period is due: a Stop of an earlier automatic run no longer holds it back. */
    fun backgroundRunDue() = synchronized(lock) { liftStop() }

    private fun liftHold(): Boolean = holds.current == null || holds.save(null)

    private fun endPause(kind: SyncKind): Boolean =
        holds.current?.let { it.paused && it.kind == kind } != true || liftHold()

    private fun liftStop() {
        if (holds.current?.paused == false) liftHold()
        fruitlessUntil = null
        if (cancelledStart?.first?.kind == SyncKind.UPDATE) cancelledStart = null
    }

    /** More is selected: an automatic run may be offered at once. */
    fun selected() {
        synchronized(lock) { fruitlessUntil = null }
        wake()
    }

    /**
     * Background sync was turned off and its runs are cancelled: an automatic run that waited for
     * its network is no longer shown, and what the app itself may fetch is offered again.
     */
    fun backgroundCancelled() {
        synchronized(lock) {
            val current = mutable.value
            if (running == null && current.phase == TransferPhase.PAUSED && current.request?.kind == SyncKind.UPDATE && !pausedByUser()) {
                setOutcome(UPDATE, TransferResult.Stopped)
                host.clearResult(SyncKind.UPDATE)
            }
        }
        offerPendingWork()
    }

    private fun pausedByUser(): Boolean = mutable.value.let {
        it.phase == TransferPhase.PAUSED && it.status?.pauseReason == TransferPause.USER
    }

    fun setUpdatesEnabled(enabled: Boolean) {
        val allowed = synchronized(lock) {
            val was = updatesEnabled
            updatesEnabled = enabled
            if (!enabled && scheduled?.kind == SyncKind.UPDATE) {
                scheduled = null
                if (running == null) setOutcome(UPDATE, TransferResult.Stopped)
            }
            enabled && !was
        }
        if (allowed) offerPendingWork()
    }

    private fun offerPendingWork(reachable: Set<String> = emptySet()) {
        try {
            offerPending(reachable)
        } catch (e: Exception) {
            backend.report(e)
        }
    }

    /**
     * Offers [folders], reachable ones with files left, to an automatic run. The folders that a run
     * just left wait a while: trying them again and again would restart Syncthing.
     */
    fun offerUpdates(folders: Set<String>) = synchronized(lock) {
        val current = mutable.value
        val waitingForWorkManager = current.phase == TransferPhase.PAUSED && current.request?.kind == SyncKind.UPDATE && !pausedByUser()
        val fruitless = left.containsAll(folders) && fruitlessUntil?.let { nowMillis() < it } == true
        if (folders.isNotEmpty() && !fruitless && updatesEnabled && holds.current == null && running == null && scheduled == null &&
            (current.phase == TransferPhase.IDLE || waitingForWorkManager) &&
            backend.gate(UPDATE) != TransferPause.OFFLINE) {
            fruitlessUntil = null
            // The host queues unique work even when its network constraint is currently unmet.
            host.enqueueUpdate()
        }
    }

    fun wake() = synchronized(lock) {
        refreshWaitingSync()
        running?.wake?.trySend(Unit)
        Unit
    }

    private fun refreshWaitingSync() {
        val gate = backend.gate(SYNC)
        val waiting = waitingSync.value
        if (waiting != null) {
            if (gate == TransferPause.OFFLINE) {
                command(TransferResult.Paused(TransferPause.OFFLINE), SyncKind.SYNC)
            } else if (!host.hasScheduledSync()) {
                waitingSync.value = null
                if (mutable.value.status == waiting) mutable.value = TransferState(failure = mutable.value.failure)
            }
        } else if (scheduled == SYNC && gate == TransferPause.NETWORK && host.hasScheduledSync()) {
            scheduled = null
            parkSync()
        }
    }

    private fun parkSync() {
        val current = mutable.value
        val status = current.status?.takeIf { current.request == SYNC } ?: initialStatus(SYNC, scheduledId, 0)
        val waiting = pausedStatus(SYNC, NETWORK_PAUSE, status)
        waitingSync.value = waiting
        mutable.value = if (running == null) TransferState(TransferPhase.PAUSED, SYNC, waiting)
        else current.copy(next = null)
    }

    /** False when the pause could not be saved: the transfer then goes on. */
    fun pause(kind: SyncKind? = null): Boolean = command(USER_PAUSE, kind)

    /** False when the Stop could not be saved: the transfer then goes on. */
    fun stop(kind: SyncKind? = null): Boolean = command(TransferResult.Stopped, kind)

    fun stopSync(): Boolean = stop(SyncKind.SYNC)

    private fun command(result: TransferResult, kind: SyncKind?): Boolean = synchronized(lock) {
        val current = mutable.value
        val target = kind ?: current.request?.kind ?: return true
        val pending = scheduled?.takeIf { it.kind == target }
        val active = running?.takeIf { it.request.kind == target }
        val waiting = waitingSync.value?.takeIf { target == SyncKind.SYNC }
        val shown = current.request?.takeIf { it.kind == target }
        val stop = result == TransferResult.Stopped
        val idle = pending == null && active == null && waiting == null && shown == null
        val held = holds.current
        val paused = (active?.request ?: shown)?.takeIf { result == USER_PAUSE }
        val hold = when {
            paused != null -> UserHold(target, paused = true, paused.refs)
            // Offline mode pauses on its own, and the pause of another transfer outlasts this command.
            (!stop && result != USER_PAUSE) || (held?.paused == true && held.kind != target) -> held
            // Between an automatic run and its continuation nothing is shown, and Stop ends both.
            idle && !(stop && (target == SyncKind.UPDATE || held?.kind == target)) -> held
            else -> UserHold(target, paused = false)
        }
        // Saved before anything is cancelled or told to end: the process can end during the cleanup.
        if (hold != held && !holds.save(hold)) {
            DiagnosticLog.info("${DiagnosticText.transfer(target)}: the user's ${if (stop) "stop" else "pause"} could not be saved")
            return false
        }
        if (target == SyncKind.SYNC && stop) pausedSync = null
        if (idle) {
            if (stop) cancelScheduled(target)
            return true
        }
        if (pending != null) {
            scheduled = null
            cancelledStart = pending to result
            mutable.value = current.copy(next = null)
        }
        if (waiting != null) {
            waitingSync.value = null
            cancelledStart = SYNC to result
        }
        if (active != null) {
            active.instruction = result
            active.wake.trySend(Unit)
        }
        if (target == SyncKind.SYNC || stop ||
            (target == SyncKind.SINGLE_DOWNLOAD && pending != null)) cancelScheduled(target)
        if (active == null) {
            if (shown != null) setOutcome(shown, result)
            if (waiting != null && result is TransferResult.Paused) {
                host.showSyncPause(pausedStatus(SYNC, result, waiting))
            }
        }
        true
    }

    private fun cancelScheduled(kind: SyncKind) {
        when (kind) {
            SyncKind.SYNC -> host.cancelScheduledSync()
            SyncKind.SINGLE_DOWNLOAD -> host.cancelScheduledDownload()
            SyncKind.UPDATE -> host.cancelScheduledUpdate()
        }
    }

    /** A Sync is scheduled or waits for its network, and none runs. */
    fun syncWaiting(): Boolean = synchronized(lock) {
        running?.request != SYNC && (waitingSync.value != null || scheduled == SYNC)
    }

    /**
     * Android refused the job the scheduled or waiting Sync needs: its job is cancelled, and the
     * Sync stays paused for the user to resume.
     */
    /**
     * The Sync's job ended after a network pause and nothing retries it: the Sync no longer waits,
     * and the automatic runs take its work.
     */
    fun syncEnded() = synchronized(lock) {
        val waiting = waitingSync.value ?: return@synchronized
        if (running?.request == SYNC || scheduled == SYNC) return@synchronized
        waitingSync.value = null
        val current = mutable.value
        if (current.request == SYNC && current.status == waiting) mutable.value = TransferState(failure = current.failure)
    }

    fun syncNotRescheduled() = synchronized(lock) {
        if (running?.request == SYNC) return@synchronized
        val pending = scheduled == SYNC
        val waiting = waitingSync.value
        if (!pending && waiting == null) return@synchronized
        host.cancelScheduledSync()
        DiagnosticLog.info("Sync paused: Android refused a job for the allowed network")
        val current = mutable.value
        val status = pausedStatus(SYNC, NETWORK_PAUSE, waiting ?: current.status?.takeIf { current.request == SYNC })
        if (pending) scheduled = null
        // A start Android already dispatched, for the scheduled job or a parked retry, ends
        // without a transfer.
        syncRefused = true
        waitingSync.value = null
        // Kept until resumed or stopped: a transfer shown now or later shows the Sync again when it ends.
        pausedSync = status
        if (current.request != null && current.request != SYNC && current.phase != TransferPhase.IDLE) {
            // Another transfer is shown: it keeps the screen, and the Sync shows once it ends.
            mutable.value = current.copy(next = if (pending) null else current.next)
        } else {
            mutable.value = TransferState(TransferPhase.PAUSED, SYNC, status, current.failure)
        }
        host.showSyncPause(status)
    }

    /** Android refused the Sync's job, and no Sync was requested since: a Sync start is stale. */
    fun syncStartRefused(): Boolean = synchronized(lock) { syncRefused }

    /** The job of [attempt] was cancelled or replaced: its start is stale. */
    fun downloadStartStale(attempt: String): Boolean = synchronized(lock) {
        downloadAttempt?.let { it != attempt } == true
    }

    /** As [downloadStartStale] for a start that then ends without a transfer. */
    fun refusesStaleStart(attempt: String): Boolean = downloadStartStale(attempt).also {
        if (it) logNotStarted(SyncKind.SINGLE_DOWNLOAD, "its job was cancelled or replaced")
    }

    private fun newAttempt(): String = UUID.randomUUID().toString()

    fun systemStopped(
        request: TransferRequest,
        connectivity: Boolean = false,
        cancelledByApp: Boolean = false,
        replaced: Boolean = false,
        attempt: String? = null,
    ): Boolean = synchronized(lock) {
        // The stop of a replaced job: the transfer queued for the same file belongs to the next one.
        if (attempt != null && downloadStartStale(attempt)) return false
        val active = running
        val result = if (cancelledByApp) TransferResult.Stopped else systemResult(request, connectivity || replaced)
        if (active?.request == request) {
            if (active.instruction == null || active.instruction == NETWORK_PAUSE) active.instruction = result
            active.wake.trySend(Unit)
            return connectivity && request == SYNC && active.instruction == NETWORK_PAUSE
        }
        val pending = scheduled == request
        val waiting = waitingSync.value?.takeIf { request == SYNC }
        if (!pending && waiting == null) return false
        if (pending) scheduled = null
        if (request == SYNC && result == NETWORK_PAUSE) {
            if (pending) parkSync()
            return connectivity
        }
        if (waiting != null) waitingSync.value = null
        cancelledStart = request to result
        val current = mutable.value
        if (current.request == request && active == null) {
            setOutcome(request, result)
        } else {
            mutable.value = current.copy(
                next = if (pending) null else current.next,
                failure = (result as? TransferResult.Failed)?.reason ?: current.failure,
            )
        }
        if (waiting != null && result is TransferResult.Paused) {
            host.showSyncPause(pausedStatus(SYNC, result, waiting))
        }
        false
    }

    private fun systemResult(request: TransferRequest, connectivity: Boolean): TransferResult {
        val gate = backend.gate(request)
        return when {
            gate == TransferPause.OFFLINE -> TransferResult.Paused(TransferPause.OFFLINE)
            (request == SYNC && connectivity) || (request.kind == SyncKind.UPDATE && (connectivity || gate == TransferPause.NETWORK)) ->
                NETWORK_PAUSE
            request.kind == SyncKind.UPDATE -> TransferResult.Stopped
            !backend.connected() -> TransferResult.Failed(SyncFailure.CONNECTION_LOST)
            else -> TransferResult.Failed(SyncFailure.OTHER)
        }
    }

    /**
     * Runs [request] in the caller's job. An automatic run waits up to [CONNECT_WINDOW_MILLIS] for
     * a computer's index first, startup included. With [budgetMillis] it ends
     * [TransferResult.Continued] once that time is used, keeping its parts for a continuation; that
     * one gets the folders it must leave as [setAside]. [admitted] decides whether an automatic run
     * may start; it is asked under the same lock that saves Stop and Pause. [leftReachable] tells that an automatic
     * run left files in a folder whose computer is connected. [noPass] tells that it ended with a
     * network pause before any pass began. [noList] tells that it finished, or found no computer,
     * without any computer confirming its list. [attempt] is what the job of a
     * Download now carries, empty for a job of a version without it; null when no job calls.
     */
    suspend fun run(
        request: TransferRequest,
        stoppedForConnectivity: () -> Boolean = { false },
        isStopped: () -> Boolean = { false },
        budgetMillis: Long? = null,
        setAside: Set<String> = emptySet(),
        connectMillis: Long = CONNECT_WINDOW_MILLIS,
        admitted: () -> Boolean = { holds.current == null },
        leftReachable: () -> Unit = {},
        attempt: String? = null,
        noPass: () -> Unit = {},
        noList: () -> Unit = {},
    ): TransferResult {
        var started: Run? = null
        while (true) {
            var pendingDownload: Long? = null
            val previous = synchronized(lock) {
                if (request == SYNC && syncRefused) return NETWORK_PAUSE
                cancelledStart?.let { (cancelled, result) ->
                    if (cancelled == request) {
                        cancelledStart = null
                        return if (orphaned(request)) TransferResult.Stopped else result
                    }
                }
                if (isStopped()) return TransferResult.Stopped
                // The process ended between saving a Stop or Pause and cancelling the job it ends.
                holds.current?.takeIf { it.kind == request.kind && request.kind != SyncKind.UPDATE }?.let {
                    logNotStarted(request.kind, "the user stopped or paused it")
                    return if (it.paused) USER_PAUSE else TransferResult.Stopped
                }
                if (attempt != null && refusesStaleStart(attempt)) return TransferResult.Stopped
                val active = running
                // A Sync retry and Download now have separate jobs, and share one engine hold.
                if (request == SYNC && active != null && active.request.kind != SyncKind.UPDATE) {
                    return@synchronized active
                }
                if (request == SYNC && scheduled?.kind == SyncKind.SINGLE_DOWNLOAD) {
                    pendingDownload = scheduledId
                    return@synchronized null
                }
                val queuedAfterSync = scheduled == request && request.kind == SyncKind.SINGLE_DOWNLOAD &&
                    active?.request == SYNC
                if (request.kind == SyncKind.UPDATE) {
                    // A transfer the user paused holds automatic runs back until Resume or Stop.
                    if (!updatesEnabled || pausedByUser() || !admitted()) {
                        logNotStarted(request.kind, "the settings, or the user's stop or pause, do not allow it")
                        return TransferResult.Stopped
                    }
                    val paused = mutable.value.phase == TransferPhase.PAUSED
                    if (active != null || (scheduled != null && scheduled != request) ||
                        (paused && mutable.value.request?.kind != SyncKind.UPDATE)) {
                        // WorkManager tries again, after 30 seconds at first, until the other transfer ends.
                        if (!deferred) DiagnosticLog.info(DiagnosticText.outcome(request.kind, TransferResult.Busy))
                        deferred = true
                        return TransferResult.Busy
                    }
                } else if ((active != null && active.request.kind != SyncKind.UPDATE && !queuedAfterSync) ||
                    (scheduled != null && scheduled != request && scheduled?.kind != SyncKind.UPDATE)) {
                    return TransferResult.Busy
                }

                if (active == null) {
                    val current = mutable.value
                    val shown = current.status?.takeIf { current.request == request }
                        ?: if (request == SYNC) waitingSync.value else null
                    // A transfer keeps the ID it was requested, or paused, with.
                    val id = when {
                        scheduled == request -> scheduledId
                        shown != null -> shown.id
                        else -> ++lastId
                    }
                    if (scheduled == request) scheduled = null
                    val now = nowMillis()
                    started = Run(request, id, budgetMillis?.let { now + it }, now + connectMillis, setAside, connectMillis)
                        .also { running = it }
                    problem = null
                    deferred = false
                    mutable.value = TransferState(
                        phase = TransferPhase.RUNNING,
                        request = request,
                        status = initialStatus(request, id, shown?.totalBytes ?: 0L),
                        failure = current.failure.takeIf { request.kind == SyncKind.SINGLE_DOWNLOAD },
                    )
                    if (request == SYNC) waitingSync.value = null
                } else if (!active.closed) {
                    if (active.instruction == null) active.instruction = TransferResult.Stopped
                    active.wake.trySend(Unit)
                }
                active
            }
            val downloadId = pendingDownload
            if (downloadId != null) {
                state.first { it.phase != TransferPhase.STARTING || !it.has(downloadId) }
                continue
            }
            if (previous == null) break
            awaitSelected(request) { previous.ended.await() } ?: return TransferResult.Stopped
        }
        val run = checkNotNull(started)

        // A job Android restarted from its extras does not select its files again: an explicit
        // deselect since the request wins, and the plan below skips what is no longer selected.
        var result: TransferResult = TransferResult.Failed(SyncFailure.OTHER)
        var cancelled = false
        var reachable = emptySet<String>()
        try {
            // Before the gate: a computer the probe hears gives a run without an internet pass its local one.
            backend.probe(request)
            result = interruption(run, starting = true) ?: runPasses(run)
            if (result == NETWORK_PAUSE && !run.passStarted) noPass()
        } catch (e: CancellationException) {
            cancelled = true
            result = instruction(run) ?: systemResult(request, stoppedForConnectivity())
            throw e
        } catch (e: Exception) {
            backend.report(e)
            problem = TransferProblem(e)
            result = instruction(run) ?: gate(run)?.let { TransferResult.Paused(it) }
                ?: TransferResult.Failed(SyncFailure.OTHER)
        } finally {
            withContext(NonCancellable) {
                try {
                    try {
                        cancelChange(run)
                        cancelBatch(run)
                    } finally {
                        backend.flush()
                    }
                } catch (e: Exception) {
                    backend.report(e)
                    problem = TransferProblem(e)
                    if (result is TransferResult.Finished) result = TransferResult.Failed(SyncFailure.OTHER)
                } finally {
                    try {
                        clearActiveBatch()
                        reachable = backend.reachable()
                        if (run.holdTaken && backend.listConfirmed()) run.listed = true
                        if (run.holdTaken) backend.release()
                    } catch (e: Exception) {
                        backend.report(e)
                        problem = TransferProblem(e)
                        if (result is TransferResult.Finished) result = TransferResult.Failed(SyncFailure.OTHER)
                    } finally {
                        synchronized(lock) {
                            result = if (orphaned(request)) TransferResult.Stopped else run.instruction ?: result
                            running = null
                            if (run.left.isNotEmpty()) {
                                left = run.left
                                fruitlessUntil = nowMillis() + FRUITLESS_MILLIS
                                DiagnosticLog.info("${DiagnosticText.transfer(request.kind)} left files for later, folders: ${run.left.size}")
                            }
                            if (scheduled == null) {
                                setOutcome(request, result)
                            } else {
                                logOutcome(request, result)
                                if (request == SYNC && result == NETWORK_PAUSE) {
                                    waitingSync.value = pausedStatus(request, NETWORK_PAUSE, mutable.value.status)
                                }
                                val next = checkNotNull(scheduled)
                                mutable.value = TransferState(
                                    phase = TransferPhase.STARTING,
                                    request = next,
                                    status = initialStatus(next, scheduledId, 0, starting = true),
                                    failure = (result as? TransferResult.Failed)?.reason ?: mutable.value.failure,
                                )
                            }
                            // A deselect won over the pause.
                            if (result != USER_PAUSE) endPause(request.kind)
                        }
                        // A run that leaves a folder for later does not count: it must not put off the next period.
                        if (((result is TransferResult.Finished && run.synced) || run.syncedEarly) &&
                            request.kind != SyncKind.SINGLE_DOWNLOAD) {
                            try {
                                backend.synced()
                            } catch (e: Exception) {
                                backend.report(e)
                            }
                        }
                        run.wake.close()
                        run.ended.complete(Unit)
                        if (run.left.any(reachable::contains)) leftReachable()
                        if (!run.listed && (result is TransferResult.Finished || result == TransferResult.Unreachable)) noList()
                        // A cancelled automatic run leaves its files to the app's own offer, while it is open.
                        if (request.kind != SyncKind.UPDATE) offerPendingWork(reachable)
                        else if (cancelled) offerPendingWork()
                    }
                }
            }
        }
        return result
    }

    /**
     * Runs the decision's passes in order, each in its own session. A pass that is not the last
     * ends when its plan is done or its connect window ends; the internet pass is left out when
     * the local pass finished with every folder's list read.
     */
    private suspend fun runPasses(run: Run): TransferResult {
        val passes = backend.passes(run.request)
        if (passes.isEmpty()) return NETWORK_PAUSE
        var result: TransferResult = TransferResult.Unreachable
        for ((index, pass) in passes.withIndex()) {
            if (index > 0) nextPass(run)
            run.pass = pass
            run.passStarted = true
            run.lastPass = index == passes.lastIndex
            result = awaitStartup(run)
                ?: (if (run.request.kind == SyncKind.UPDATE) awaitComputer(run) else null) ?: sendChanges(run) ?: execute(run)
            if (run.lastPass) break
            if (result !is TransferResult.Finished && result != TransferResult.Unreachable) return result
            if (run.synced) run.syncedEarly = true
            if (result is TransferResult.Finished && backend.allConfirmed()) break
            DiagnosticLog.info("${DiagnosticText.transfer(run.request.kind)} pass ended: ${pass.mode.name.lowercase()}")
        }
        return if (result == TransferResult.Unreachable && run.filesDone > 0) TransferResult.Finished(run.filesDone) else result
    }

    /** Ends the session of the pass that ended, so the next pass's hold picks its own. */
    private suspend fun nextPass(run: Run) {
        withContext(NonCancellable) {
            cancelChange(run)
            cancelBatch(run)
            try {
                backend.flush()
            } catch (e: IOException) {
                // On full storage the next pass can still send a deletion; the end of the run writes again.
                backend.report(e)
            }
            clearActiveBatch()
            if (run.holdTaken) {
                run.holdTaken = false
                backend.release()
            }
        }
        synchronized(lock) { run.closed = false }
        run.connectBy = nowMillis() + run.connectMillis
        run.folders = emptySet()
        run.disconnectedAt = null
        run.left = emptySet()
    }

    /** An automatic run, and a pass that is not the last, end after their connect window. */
    private fun windowed(run: Run): Boolean = run.request.kind == SyncKind.UPDATE || !run.lastPass

    /** Whether [file] may go in this pass now: its class, or a Download now that joined a Sync. */
    private fun permitted(run: Run, file: TransferFile, priorities: List<FileRef>): Boolean =
        backend.classOf(file.size) in backend.allowed(run.request, run.pass.mode) || priorities.any { inside(file.ref, it) }

    private fun changeClass(change: PhoneChange): TransferClass =
        if (change.kind == PhoneChange.Kind.NEW) backend.classOf(change.size) else TransferClass.CHANGES

    /** Cancel a single download's suspended preparation and join it before releasing its hold. */
    private suspend fun <T : Any> awaitSelected(request: TransferRequest, work: suspend () -> T): T? {
        if (request.kind != SyncKind.SINGLE_DOWNLOAD) return work()
        if (orphaned(request)) return null
        return coroutineScope {
            val deselected = async(start = CoroutineStart.UNDISPATCHED) { selectionChanges.first { orphaned(request) } }
            val operation = async(start = CoroutineStart.UNDISPATCHED) { work() }
            try {
                select {
                    deselected.onAwait { null }
                    operation.onAwait { value -> value.takeUnless { orphaned(request) } }
                }
            } finally {
                operation.cancel()
                deselected.cancel()
            }
        }
    }

    private suspend fun awaitStartup(run: Run): TransferResult? = coroutineScope {
        val startup = async(start = CoroutineStart.UNDISPATCHED) {
            // The run owns a hold only once the backend counted it: a cancelled acquire releases nothing.
            backend.acquire(run.request, run.pass.mode) { run.holdTaken = true }
        }
        try {
            do {
                interruption(run, starting = true)?.let { return@coroutineScope it }
                if (windowed(run) && windowEnded(run) && !backend.connected()) {
                    return@coroutineScope TransferResult.Unreachable
                }
                // A start that uses the whole time is tried again later, not continued at once.
                if (run.deadline != null && nowMillis() >= run.deadline) {
                    DiagnosticLog.info("Error: Syncthing was not ready within an automatic run's time")
                    return@coroutineScope TransferResult.Failed(SyncFailure.CONNECTION_LOST)
                }
                val ready = withTimeoutOrNull(POLL_MILLIS) {
                    select {
                        startup.onAwait { true }
                        run.wake.onReceive { false }
                    }
                } == true
            } while (!ready)
            null
        } finally {
            startup.cancel()
        }
    }

    /**
     * Waits until a computer connected and its index exchange went quiet, so the plan reads what
     * changed while the app was closed. With several computers the first one ends the wait. When
     * the window ends, a connected computer's index is used as it is; with none the run ends. The
     * window starts with the run, so a slow start of Syncthing is part of it.
     */
    private suspend fun awaitComputer(run: Run): TransferResult? {
        while (true) {
            interruption(run)?.let { return it }
            if (backend.indexesCurrent()) return null
            if (windowEnded(run)) return if (backend.connected()) null else TransferResult.Unreachable
            waitForChange(run)
        }
    }

    private fun windowEnded(run: Run): Boolean = nowMillis() >= run.connectBy

    /** The status of [run] counts the changes from the phone it has [left] to send. */
    private fun showChangesLeft(run: Run, left: Int) = synchronized(lock) {
        val current = mutable.value
        val status = current.status ?: return@synchronized
        if (current.phase == TransferPhase.RUNNING && status.id == run.id && status.changesLeft != left) {
            mutable.value = current.copy(status = status.copy(changesLeft = left))
        }
    }

    /**
     * Sends the queued changes from the phone before any download: a Sync and an automatic
     * update, which carry the sync network setting; never a Download now. Each change is tried
     * once per run. After a change of a folder fails or times out, the folder's other changes wait
     * for the next run, so a computer that never confirms costs one wait per run, not one per file.
     * An automatic update leaves a change that failed [MAX_CHANGE_FAILURES] times in a row to a Sync.
     * Pause, Stop and the loss of every computer end the run as they do downloads.
     */
    private suspend fun sendChanges(run: Run): TransferResult? {
        if (run.request.kind == SyncKind.SINGLE_DOWNLOAD) return null
        val tried = mutableSetOf<String>()
        val skipped = mutableSetOf<String>()
        sending@ while (true) {
            interruption(run)?.let { return it }
            val reachable = backend.reachable()
            val allowed = backend.allowed(run.request, run.pass.mode)
            // A new file over the size threshold waits for a pass that carries large files.
            val left = backend.pendingChanges().filter { c ->
                c.id !in tried && c.folderId !in skipped && c.folderId in reachable && changeClass(c) in allowed &&
                    (run.request.kind != SyncKind.UPDATE || c.failures < MAX_CHANGE_FAILURES)
            }
            showChangesLeft(run, left.size)
            val change = left.firstOrNull() ?: return null
            tried += change.id
            val label = DiagnosticText.transfer(run.request.kind)
            val id = try {
                withContext(NonCancellable) { backend.startChange(change).also { run.change = change to it } }
            } catch (e: CancellationException) {
                throw e
            } catch (_: ChangeDone) {
                continue
            } catch (e: Exception) {
                backend.report(e)
                DiagnosticLog.info("$label could not send a change from the phone: ${DiagnosticText.reason(e)}")
                val reason = if (e is RowNotSaved) { if (e.noSpace) "no-space" else "storage-error" } else ""
                backend.changeEnded(change, ChangeProgress("failed", reason = reason, error = e.message.orEmpty()))
                // What stops only this one does not hold back another deletion, which may free the space.
                if (e !is UnsendableChange && e !is RowNotSaved) skipped += change.folderId
                continue
            }
            DiagnosticLog.info("$label sending a change from the phone: ${change.kind.name.lowercase()}")
            var bytes = -1L
            var progressAt = nowMillis()
            var awayAt: Long? = null
            var checkedAt = progressAt
            var progress: ChangeProgress
            while (true) {
                interruption(run)?.let { result ->
                    cancelChange(run)
                    return result
                }
                // Its class lost the network: it stays queued for a pass that carries it.
                if (changeClass(change) !in backend.allowed(run.request, run.pass.mode)) {
                    cancelChange(run)
                    continue@sending
                }
                progress = changeProgress(run, change, id)
                if (progress.state != "running") break
                val now = nowMillis()
                // Without its computer the change waits for the connection, not for progress.
                if (awayAt != null) progressAt += now - checkedAt
                checkedAt = now
                // The copies and scans before the confirmation are the phone's own work.
                if (progress.stage != "confirm" || progress.bytesDone != bytes) {
                    bytes = progress.bytesDone
                    progressAt = now
                }
                awayAt = if (change.folderId in backend.reachable()) null else awayAt ?: now
                val away = awayAt?.let { now - it >= connectionTimeout(run) } == true
                if (away || now - progressAt >= CHANGE_STALL_MILLIS) {
                    DiagnosticLog.info("$label gave up waiting for a computer to confirm a change from the phone")
                    val ended = cancelChange(run, timedOut = true)
                    if (ended?.state == "failed") skipped += change.folderId
                    break
                }
                waitForChange(run)
            }
            if (run.change == null) continue
            run.change = null
            withContext(NonCancellable) { backend.changeEnded(change, progress) }
            if (progress.state == "failed" || progress.state == "cancelled") skipped += change.folderId
        }
    }

    /**
     * Cancels the running change and records how it ended: one that a computer confirmed before
     * the cancel took effect is applied all the same. A cancel for a confirmation that did not
     * come ([timedOut]) counts as a failure; one for Pause, Stop or a lost connection does not.
     */
    private suspend fun cancelChange(run: Run, timedOut: Boolean = false): ChangeProgress? {
        val (change, id) = run.change ?: return null
        return withContext(NonCancellable) {
            try {
                backend.cancelChange(id)
            } catch (e: Exception) {
                // The change has ended all the same, and may even be applied: its progress says how.
                backend.report(e)
            }
            var progress = changeProgress(run, change, id)
            run.change = null
            if (timedOut && progress.state == "cancelled") progress = progress.copy(state = "failed", reason = "no-confirmation")
            backend.changeEnded(change, progress)
            progress
        }
    }

    /**
     * The progress of [run]'s [change]. Without an answer Syncthing has stopped, perhaps over
     * the change, whose end is then unknown: it counts as a failure, so that automatic runs do not stop
     * Syncthing with it again and again.
     */
    private suspend fun changeProgress(run: Run, change: PhoneChange, id: String): ChangeProgress = try {
        backend.changeProgress(id)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        run.change = null
        withContext(NonCancellable) { backend.changeEnded(change, ChangeProgress("failed", reason = "syncthing-stopped")) }
        throw e
    }

    private suspend fun execute(run: Run): TransferResult {
        var startFailures = 0
        var incompleteReads = 0
        while (true) {
            interruption(run)?.let { return it }
            val connected = backend.connected()
            val priorities = synchronized(lock) { run.priorities }
            val read = awaitSelected(run.request) { backend.plan(run.request) } ?: return TransferResult.Stopped
            // A Download now plans its refs whether selected or not; deselected files are dropped here,
            // and so are the files of a class this pass does not carry now, or all on low storage.
            val mayDownload = backend.mayDownload(run.request)
            val plan = read.files.filter { mayDownload && backend.isKept(it.ref) && permitted(run, it, priorities) }.sortedBy { file ->
                priorities.indexOfFirst { inside(file.ref, it) }.takeIf { it >= 0 } ?: priorities.size
            }
            if (!mayDownload && read.files.isNotEmpty()) {
                DiagnosticLog.info("${DiagnosticText.transfer(run.request.kind)} downloads nothing: storage is low", LogNotice.REPORT_ONLY)
            }
            run.folders = plan.mapTo(mutableSetOf()) { it.ref.folderId } - run.stalled
            interruption(run)?.let { return it }
            if (plan.isEmpty() && (connected || read.complete)) {
                // A folder that could not be read may have files left: look again, and never call that finished.
                if (!read.complete) {
                    if (++incompleteReads >= MAX_READ_ATTEMPTS) {
                        problem = TransferProblem("a folder could not be read")
                        return TransferResult.Failed(SyncFailure.LIST_UNREAD)
                    }
                    waitForChange(run)
                    continue
                }
                if (!close(run)) continue
                val synced = awaitSelected(run.request) { backend.finish(run.request) } ?: return TransferResult.Stopped
                run.synced = run.synced || synced
                return TransferResult.Finished(run.filesDone)
            }
            publish(run, plan)
            val eligible = eligible(run, plan)
            if (!connected || eligible.isEmpty()) {
                awaitDevice(run, plan)?.let { return it }
                continue
            }
            val bytesRequired = awaitSelected(run.request) {
                eligible.groupBy { it.ref.folderId }.entries.sumOf { (folder, files) ->
                    (files.sumOf { it.size } - backend.stagedBytes(folder)).coerceAtLeast(0)
                }
            } ?: return TransferResult.Stopped
            interruption(run)?.let { return it }
            if (bytesRequired > backend.freeBytes()) return TransferResult.Failed(SyncFailure.OUT_OF_SPACE)

            val folder = eligible.first().ref.folderId
            val files = eligible.asSequence().filter { it.ref.folderId == folder }.take(MAX_BATCH).toList()
            if (needsReplan(run, priorities, files)) continue
            publish(run, plan, files)
            var blocked: TransferResult? = null
            val batch = try {
                // Capture the ID before a concurrent host cancellation can unwind the run.
                withContext(NonCancellable) {
                    val id = backend.start(folder, files.map { it.ref.path }) {
                        blocked = instruction(run) ?: gate(run)?.let { TransferResult.Paused(it) }
                        blocked == null
                    }
                    id?.let { Batch(it, folder, files).also { run.batch = it } }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                clearActiveBatch()
                if (needsReplan(run, priorities, files)) continue
                backend.report(e)
                problem = TransferProblem(e)
                if (++startFailures >= MAX_START_ATTEMPTS) return TransferResult.Failed(SyncFailure.OTHER)
                continue
            }
            if (batch == null) return checkNotNull(blocked)
            startFailures = 0
            val sample = files.take(8).joinToString("; ") { DiagnosticText.file(it.ref.path, it.size) }
            DiagnosticLog.info("${DiagnosticText.transfer(run.request.kind)} downloading: ${files.size} files, ${files.sumOf { it.size }} bytes; $sample")

            val result = watch(run, batch, plan, priorities)
            if (result != null) return result
            clearActiveBatch()
        }
    }

    // A replan can wait for a config change. Publish the end of the batch before reading it.
    private fun clearActiveBatch() = synchronized(lock) {
        mutable.value = mutable.value.copy(active = emptySet(), progress = emptyMap())
    }

    private suspend fun watch(
        run: Run,
        batch: Batch,
        plan: List<TransferFile>,
        priorities: List<FileRef>,
    ): TransferResult? {
        var bytes = -1L
        var progressAt = nowMillis()
        while (true) {
            interruption(run)?.let { return it }
            // A batch whose computers left gives way to a folder that can download.
            val reachable = backend.reachable()
            val elsewhere = batch.folder !in reachable && run.folders.any(reachable::contains)
            val stalled = run.request.kind == SyncKind.UPDATE && nowMillis() - progressAt >= CONNECTION_TIMEOUT_MILLIS
            if (stalled) {
                run.stalled += batch.folder
                DiagnosticLog.info(
                    "${DiagnosticText.transfer(run.request.kind)} set a folder aside: no computer sent its files for 5 minutes",
                    LogNotice(LogNotice.Kind.LEFT_FOR_LATER, folder = batch.folder),
                )
            }
            if (elsewhere || stalled || needsReplan(run, priorities, batch.files)) {
                cancelBatch(run)
                backend.discardUnkept(batch.folder)
                return null
            }

            val progress = backend.progress(batch.id)
            record(run, batch, progress)
            val received = run.bytesDone + progress.files.filterNot { it.completed }.sumOf { it.bytesDone }
            if (received != bytes || batch.folder !in reachable) progressAt = nowMillis()
            bytes = received
            val pending = plan.filterNot { it.ref.folderId == batch.folder && it.ref.path in batch.recorded }
                .filter { backend.isKept(it.ref) }
            publish(run, pending, batch.files, progress.files)
            when (progress.state) {
                "completed" -> {
                    run.batch = null
                    return null
                }
                "failed" -> {
                    run.batch = null
                    val reason = when (progress.reason) {
                        "index-changed" -> "the file list changed"
                        "no-space" -> "not enough free space"
                        "peers-failed" -> "no computer could send a file".also { problem = TransferProblem(it, batch.folder) }
                        "storage-error" -> "the phone could not read or write a file".also { problem = TransferProblem(it, batch.folder) }
                        else -> "Syncthing could not download a file".also { problem = TransferProblem(it, batch.folder) }
                    }
                    DiagnosticLog.info("${DiagnosticText.transfer(run.request.kind)} download interrupted: $reason", LogNotice.REPORT_ONLY)
                    return when (progress.reason) {
                        "index-changed" -> null
                        "no-space" -> TransferResult.Failed(SyncFailure.OUT_OF_SPACE)
                        "peers-failed" -> TransferResult.Failed(SyncFailure.NOT_SENT)
                        "storage-error" -> TransferResult.Failed(SyncFailure.STORAGE)
                        else -> TransferResult.Failed(SyncFailure.OTHER)
                    }
                }
                "running" -> waitForChange(run)
                else -> return TransferResult.Failed(SyncFailure.OTHER)
            }
        }
    }

    private suspend fun record(run: Run, batch: Batch, progress: TransferProgress) {
        val names = batch.files.mapTo(mutableSetOf()) { it.ref.path }
        for (file in progress.files) {
            if (file.completed && file.name in names && file.name !in batch.recorded) {
                batch.recorded += file.name
                if (backend.complete(batch.folder, file)) {
                    run.filesDone++
                    run.bytesDone += file.bytesTotal
                    run.dirty = true
                }
            }
        }
        val now = nowMillis()
        if (run.dirty && run.lastSave?.let { now - it >= POLL_MILLIS } != false) {
            backend.saveCompleted()
            run.lastSave = now
            run.dirty = false
        }
    }

    private suspend fun cancelBatch(run: Run) {
        val batch = run.batch ?: return
        withContext(NonCancellable) {
            backend.cancel(batch.id)
            run.batch = null
            record(run, batch, backend.progress(batch.id))
        }
    }

    /** The priorities changed, the run may download no more, or a file of [files] was deselected or lost its class's network. */
    private fun needsReplan(run: Run, priorities: List<FileRef>, files: List<TransferFile>): Boolean =
        synchronized(lock) { priorities != run.priorities } || !backend.mayDownload(run.request) || files.any { !backend.isKept(it.ref) || !permitted(run, it, priorities) }

    private fun interruption(run: Run, starting: Boolean = false): TransferResult? {
        trace.transferChecked()
        instruction(run)?.let { return it }
        // An active batch must replan and discard deselected parts before the request can end.
        if (run.batch == null && orphaned(run.request)) return TransferResult.Stopped
        gate(run)?.let { return TransferResult.Paused(it) }
        if (!starting && !backend.alive()) {
            problem = TransferProblem("Syncthing stopped")
            return TransferResult.Failed(SyncFailure.OTHER)
        }
        if (!starting && run.deadline != null && nowMillis() >= run.deadline) return TransferResult.Continued(run.stalled.toSet())
        if (!starting && backend.listConfirmed()) run.listed = true
        val connected = if (run.folders.isEmpty()) backend.connected() else backend.reachable().any(run.folders::contains)
        synchronized(lock) {
            val current = mutable.value
            val status = current.status
            if (status != null && status.waitingForDevice == connected) {
                mutable.value = current.copy(status = status.copy(waitingForDevice = !connected))
            }
        }
        if (connected) {
            run.disconnectedAt = null
        } else {
            val now = nowMillis()
            val disconnected = run.disconnectedAt ?: now.also { run.disconnectedAt = it }
            if (now - disconnected >= connectionTimeout(run)) {
                return TransferResult.Failed(SyncFailure.CONNECTION_LOST)
            }
        }
        return null
    }

    private fun connectionTimeout(run: Run): Long =
        if (run.request.kind == SyncKind.UPDATE) CONNECTION_TIMEOUT_MILLIS else USER_CONNECTION_TIMEOUT_MILLIS

    private fun gate(run: Run): TransferPause? = backend.gate(run.request)

    private fun instruction(run: Run): TransferResult? = synchronized(lock) { run.instruction }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun waitForChange(run: Run): Boolean = select {
        run.wake.onReceive { true }
        onTimeout(POLL_MILLIS) { false }
    }

    /** The files of [plan] a connected computer may have. */
    private fun eligible(run: Run, plan: List<TransferFile>): List<TransferFile> {
        val reachable = backend.reachable()
        return plan.filter { it.ref.folderId in reachable && it.ref.folderId !in run.stalled }
    }

    /**
     * Waits until some file of [plan] can download. An automatic run does not hold Syncthing for
     * folders whose computers stay away while others are connected: it ends after its connect window.
     * A pass that is not the last ends then too, also with no computer connected.
     */
    private suspend fun awaitDevice(run: Run, plan: List<TransferFile>): TransferResult? {
        while (true) {
            interruption(run)?.let { return it }
            val canDownload = if (plan.isEmpty()) backend.connected() else eligible(run, plan).isNotEmpty()
            if (canDownload) return null
            if (windowed(run) && windowEnded(run) && (backend.connected() || !run.lastPass)) {
                if (!close(run)) return null
                run.left = plan.mapTo(mutableSetOf()) { it.ref.folderId }
                backend.finish(run.request)
                return if (run.filesDone > 0) TransferResult.Finished(run.filesDone) else TransferResult.Unreachable
            }
            if (waitForChange(run)) return null
        }
    }

    private fun close(run: Run): Boolean = synchronized(lock) {
        if (run.wake.tryReceive().isSuccess) return false
        run.closed = true
        true
    }

    private fun publish(
        run: Run,
        plan: List<TransferFile>,
        active: List<TransferFile> = emptyList(),
        progress: List<TransferFileProgress> = emptyList(),
    ) {
        val waiting = plan.mapTo(mutableSetOf()) { it.ref }
        val current = active.mapTo(mutableSetOf()) { it.ref }
        // Syncthing lists every file of the batch at once; one without bytes still waits.
        val rows = progress.asSequence().filter { !it.completed && it.bytesDone > 0 }
            .associateBy { FileRef(active.first().ref.folderId, it.name) }.filterKeys(current::contains)
        val count = run.filesDone + plan.size
        val done = run.bytesDone + rows.values.sumOf { it.bytesDone }
        val total = run.bytesDone + plan.sumOf { it.size }
        val waitingForDevice = run.disconnectedAt != null
        if (waitingForDevice) run.remaining.reset()
        val secondsLeft = if (waitingForDevice) null else run.remaining.sample(done, total, nowMillis())
        synchronized(lock) {
            mutable.value = mutable.value.copy(
                status = SyncStatus(
                    run.request.kind,
                    done,
                    total,
                    minOf(run.filesDone + 1, count),
                    count,
                    filesDone = run.filesDone,
                    paused = false,
                    waitingForDevice = waitingForDevice,
                    id = run.id,
                    secondsLeft = secondsLeft,
                ),
                progress = rows,
                queued = waiting,
                active = current,
            )
        }
    }

    private fun logOutcome(request: TransferRequest?, result: TransferResult) {
        DiagnosticLog.info(DiagnosticText.outcome(request?.kind, result, problem?.text), LogNotice.of(request?.kind, result, problem))
        problem = null
    }

    private fun logNotStarted(kind: SyncKind, reason: String) =
        DiagnosticLog.info("${DiagnosticText.transfer(kind)} not started: $reason")

    private fun logHeldJob(kind: SyncKind) =
        logNotStarted(kind, "its job outlived the user's stop or pause")

    /** A pause [restored] from before the process started was logged when it began. */
    private fun setOutcome(request: TransferRequest?, result: TransferResult, restored: Boolean = false) {
        if (!restored) logOutcome(request, result)
        mutable.value = when (result) {
            is TransferResult.Paused -> {
                if (request == null) return
                val status = pausedStatus(request, result, mutable.value.status)
                if (request == SYNC && result == NETWORK_PAUSE) waitingSync.value = status
                TransferState(TransferPhase.PAUSED, request, status)
            }
            else -> {
                val waiting = waitingSync.value ?: pausedSync
                // An automatic run starts without a failure: one set meanwhile is a refused request's.
                val failure = (result as? TransferResult.Failed)?.reason
                    ?: mutable.value.failure.takeIf {
                        request?.kind == SyncKind.SINGLE_DOWNLOAD ||
                            (request?.kind == SyncKind.UPDATE && result !is TransferResult.Finished)
                    }
                if (waiting == null) TransferState(failure = failure)
                else TransferState(TransferPhase.PAUSED, SYNC, waiting, failure)
            }
        }
    }

    /** A Sync job is installed at the process start: it waits, unless a saved Stop or Pause was about to cancel it. */
    fun restoreWaitingSync() = synchronized(lock) {
        if (holds.current?.kind == SyncKind.SYNC) {
            host.cancelScheduledSync()
            logHeldJob(SyncKind.SYNC)
        } else if (mutable.value.phase == TransferPhase.IDLE) {
            setOutcome(SYNC, NETWORK_PAUSE, restored = true)
            refreshWaitingSync()
        }
    }

    private fun pausedStatus(request: TransferRequest, result: TransferResult.Paused, status: SyncStatus?) =
        (status ?: initialStatus(request, ++lastId, 0)).copy(
            paused = true,
            pauseReason = result.reason,
            starting = false,
            waitingForDevice = false,
        )

    private fun initialStatus(request: TransferRequest, id: Long, bytes: Long, starting: Boolean = false) =
        SyncStatus(request.kind, 0, bytes, 0, 0, paused = false, starting = starting, id = id)

    companion object {
        /** An automatic run waits so long for a computer, and so long for one with nothing to send. */
        const val CONNECT_WINDOW_MILLIS = 2 * 60 * 1_000L
        /** An automatic run waits so long for a lost computer, and for files from a connected one. */
        const val CONNECTION_TIMEOUT_MILLIS = 5 * 60 * 1_000L
        /**
         * A Sync or Download now outlasts the up to 7.5 minutes a computer's Syncthing holds dead
         * connections of this phone and can refuse new ones.
         */
        const val USER_CONNECTION_TIMEOUT_MILLIS = 10 * 60 * 1_000L
        const val FRUITLESS_MILLIS = 15 * 60 * 1_000L

        private const val MAX_BATCH = 500
        private const val MAX_START_ATTEMPTS = 3
        private const val MAX_READ_ATTEMPTS = 3
        private const val POLL_MILLIS = 1_000L

        /** A change waits this long for a connected computer to make progress fetching it. */
        const val CHANGE_STALL_MILLIS = 10 * 60 * 1_000L

        /** An automatic update leaves a change that failed this often in a row to a Sync. */
        const val MAX_CHANGE_FAILURES = 3
        private val UPDATE = TransferRequest(SyncKind.UPDATE)
        private val SYNC = TransferRequest(SyncKind.SYNC)
        private val NETWORK_PAUSE = TransferResult.Paused(TransferPause.NETWORK)
        private val USER_PAUSE = TransferResult.Paused(TransferPause.USER)

        private fun inside(file: FileRef, root: FileRef): Boolean = file.folderId == root.folderId &&
            (root.path.isEmpty() || file.path == root.path || file.path.startsWith(root.path + "/"))
    }
}
