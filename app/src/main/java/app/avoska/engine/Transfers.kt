package app.avoska.engine

import java.util.UUID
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

internal data class TransferRequest(
    val kind: SyncKind,
    val refs: List<FileRef> = emptyList(),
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
    val present: Set<Long> = emptySet(),
    val waitingSync: SyncStatus? = null,
    val waitingTicket: String? = null,
) {
    /** Whether transfer [id] runs, is paused, or is about to start. */
    fun has(id: Long): Boolean = status?.id == id || next == id || id in present
}

internal sealed interface TransferResult {
    data class Finished(val files: Int) : TransferResult
    data class Paused(val reason: TransferPause) : TransferResult
    data class Failed(val reason: SyncFailure) : TransferResult
    data object Stopped : TransferResult
    data object Busy : TransferResult
}

/** Files still to fetch, with completeness from the configured folders read for this plan. */
internal data class TransferPlan(val files: List<TransferFile>, val complete: Boolean)

internal interface TransferBackend {
    fun gate(request: TransferRequest): TransferPause?
    fun freeBytes(): Long
    /** Bytes still needed, accounting for known staging. Zero if the plan is not known yet. */
    fun estimate(request: TransferRequest): Long
    fun select(ref: FileRef)
    fun isKept(ref: FileRef): Boolean
    fun connected(): Boolean
    fun alive(): Boolean = true

    /** Acquire a hold that [release] balances even if waiting for startup is cancelled. */
    suspend fun acquire()
    suspend fun release()
    suspend fun plan(request: TransferRequest): TransferPlan
    suspend fun stagedBytes(folderId: String): Long
    suspend fun start(folderId: String, names: List<String>): String
    suspend fun progress(id: String): TransferProgress
    suspend fun cancel(id: String)
    /** Records a published file; false when it was deselected meanwhile and has been removed. */
    suspend fun complete(folderId: String, file: TransferFileProgress): Boolean

    /** Discards staged parts of the folder's deselected files after their batch was cancelled. */
    suspend fun discardUnkept(folderId: String)
    suspend fun flush()
    suspend fun finish(request: TransferRequest)
    fun report(error: Exception) = Unit
}

internal interface TransferHost {
    fun schedule(request: TransferRequest, estimatedBytes: Long, ticket: String): Boolean
    fun cancelScheduled(kind: SyncKind) = Unit
    fun showPause(request: TransferRequest, status: SyncStatus) = Unit
    fun clearPause(kind: SyncKind, id: Long) = Unit
    fun enqueueUpdate(expediteRetry: Boolean)
    fun resumeUpdate(): Boolean
}

/** One bridge job at a time. The hosts own coroutines, while the bridge and catalogue own durable progress. */
internal class Transfers(
    private val backend: TransferBackend,
    private val host: TransferHost,
    private val trace: EngineTrace = EngineTrace.NONE,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val lock = Any()
    private val mutable = MutableStateFlow(TransferState())
    private val selectionChanges = MutableStateFlow(0L)
    val state: StateFlow<TransferState> = mutable.asStateFlow()
    private val slots = SyncKind.entries.associateWith { Slot() }
    private var running: Run? = null
    private var lastId = 0L
    private var failure: SyncFailure? = null
    private var suppressUpdates = false
    private var updatesEnabled = true

    private class Slot {
        var owner: Owner? = null
        var retired: Owner? = null
    }

    private class Owner(val request: TransferRequest, val id: Long, val ticket: String?, bytes: Long) {
        var view = TransferState(
            TransferPhase.STARTING, request,
            SyncStatus(request.kind, 0, bytes, 0, 0, paused = false, starting = true, id = id),
        )
        val entered = CompletableDeferred<Unit>()
        val retired = CompletableDeferred<Unit>()
        var outcome: TransferResult? = null
        val waitingForNetwork get() = request.kind == SyncKind.SYNC && view.status?.pauseReason == TransferPause.NETWORK
    }

    private class Run(val owner: Owner) {
        val request get() = owner.request
        val id get() = owner.id
        val wake = Channel<Unit>(Channel.CONFLATED)
        val ended = CompletableDeferred<Unit>()
        var instruction: TransferResult? = null
        var priorities = request.refs.distinct()
        var holdTaken = false
        var batch: Batch? = null
        var closed = false
        var filesDone = 0
        var bytesDone = 0L
        var lastFlush: Long? = null
        var dirty = false
        var disconnectedAt: Long? = null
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
        parkPendingSync()
        val slot = slots.getValue(request.kind)
        val existing = slot.owner
        if (backend.gate(request) != null ||
            (existing != null && (existing.view.phase != TransferPhase.PAUSED || existing.waitingForNetwork))) return null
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
                return active.id
            }
        }
        if (owners().any { it.request.kind != request.kind && it.request.kind != SyncKind.UPDATE &&
                it.view.phase == TransferPhase.STARTING }) return null
        if (request.kind == SyncKind.UPDATE && (!updatesEnabled || active != null || owners().any {
                it.view.phase == TransferPhase.STARTING })) return null

        val estimate = backend.estimate(request)
        if (estimate > backend.freeBytes()) {
            if (active == null) {
                failure = SyncFailure.OUT_OF_SPACE
                publishOwners()
            }
            return null
        }
        val id = existing?.id?.takeIf { existing.request == request } ?: ++lastId
        val ticket = if (request.kind == SyncKind.UPDATE) null else UUID.randomUUID().toString()
        val owner = Owner(request, id, ticket, estimate)
        val accepted = try {
            if (ticket == null) host.resumeUpdate() else host.schedule(request, estimate, ticket)
        } catch (e: Exception) {
            backend.report(e)
            false
        }
        if (!accepted) {
            failure = SyncFailure.OTHER
            publishOwners()
            return null
        }
        if (request.kind != SyncKind.UPDATE) {
            slots.getValue(SyncKind.UPDATE).owner?.takeIf { it.view.phase == TransferPhase.STARTING }?.let {
                retire(it, TransferResult.Busy)
            }
        }
        slot.owner = owner
        if (ticket == null) slot.retired = null
        failure = null
        suppressUpdates = false
        if (select && request.kind == SyncKind.SINGLE_DOWNLOAD) request.refs.forEach(backend::select)
        if (queueAfterSync) {
            checkNotNull(active).instruction = NETWORK_PAUSE
            active.wake.trySend(Unit)
        }
        publishOwners()
        id
    }

    fun resume(id: Long? = null): Boolean = synchronized(lock) {
        val owner = target(id = id) ?: return false
        if (owner.view.phase != TransferPhase.PAUSED || owner.waitingForNetwork) return false
        submit(owner.request, select = false) != null
    }

    private fun owners() = slots.values.mapNotNull { it.owner }

    private fun target(kind: SyncKind? = null, id: Long? = null, ticket: String? = null): Owner? =
        when {
            kind != null -> slots.getValue(kind).owner
            id != null -> owners().firstOrNull { it.id == id }
            else -> mutable.value.request?.kind?.let { slots.getValue(it).owner }
        }?.takeIf { (id == null || it.id == id) && (ticket == null || it.ticket == ticket) }

    private fun publishOwners() {
        val owners = owners()
        val pending = owners.filter { it.view.phase == TransferPhase.STARTING }.maxByOrNull { it.id }
        val shown = running?.owner ?: pending ?: owners.maxByOrNull { it.id }
        val waiting = slots.getValue(SyncKind.SYNC).owner?.takeIf { it.waitingForNetwork }
        mutable.value = (shown?.view ?: TransferState()).copy(
            failure = failure,
            next = pending?.id?.takeIf { pending !== shown },
            present = owners.mapTo(mutableSetOf()) { it.id },
            waitingSync = waiting?.view?.status,
            waitingTicket = waiting?.ticket,
        )
    }

    private fun orphaned(request: TransferRequest): Boolean =
        request.kind == SyncKind.SINGLE_DOWNLOAD && request.refs.none(backend::isKept)

    /** Ends a pending or paused Download now when all of its targets are deselected. */
    fun selectionChanged() = synchronized(lock) {
        val download = slots.getValue(SyncKind.SINGLE_DOWNLOAD).owner
        if (download != null && running?.owner !== download && orphaned(download.request)) {
            if (download.view.phase == TransferPhase.STARTING) host.cancelScheduled(SyncKind.SINGLE_DOWNLOAD)
            else host.clearPause(SyncKind.SINGLE_DOWNLOAD, download.id)
            settle(download, TransferResult.Stopped)
        }
        selectionChanges.value++
        running?.wake?.trySend(Unit)
        Unit
    }

    fun appOpened() = synchronized(lock) {
        suppressUpdates = false
        slots.getValue(SyncKind.UPDATE).retired = null
    }

    fun setUpdatesEnabled(enabled: Boolean) = synchronized(lock) {
        updatesEnabled = enabled
        if (!enabled) slots.getValue(SyncKind.UPDATE).owner
            ?.takeIf { it.view.phase == TransferPhase.STARTING }
            ?.let { retire(it, TransferResult.Stopped); publishOwners() }
    }

    fun offerUpdates(hasWork: Boolean, expediteRetry: Boolean = false) = synchronized(lock) {
        val current = mutable.value
        val waitingForWorkManager = current.phase == TransferPhase.PAUSED && current.request == UPDATE
        if (hasWork && updatesEnabled && !suppressUpdates &&
            (current.phase == TransferPhase.IDLE || waitingForWorkManager) &&
            backend.gate(UPDATE) != TransferPause.OFFLINE) {
            // The host queues unique work even when its network constraint is currently unmet.
            host.enqueueUpdate(expediteRetry)
        }
    }

    fun wake() = synchronized(lock) {
        parkPendingSync()
        running?.wake?.trySend(Unit)
        Unit
    }

    private fun parkPendingSync() {
        val sync = slots.getValue(SyncKind.SYNC).owner ?: return
        if (sync.view.phase == TransferPhase.STARTING && backend.gate(SYNC) == TransferPause.NETWORK) {
            settle(sync, NETWORK_PAUSE)
        }
    }

    fun pause(kind: SyncKind? = null, id: Long? = null, ticket: String? = null) = synchronized(lock) {
        target(kind, id, ticket)?.let { command(it, TransferResult.Paused(TransferPause.USER)) }
        Unit
    }

    fun stop(kind: SyncKind? = null, id: Long? = null, ticket: String? = null) = synchronized(lock) {
        target(kind, id, ticket)?.let { command(it, TransferResult.Stopped) }
        Unit
    }

    fun refreshSync(action: (String) -> Unit) = synchronized(lock) {
        val owner = slots.getValue(SyncKind.SYNC).owner
        if (owner != null && !owner.retired.isCompleted) owner.ticket?.let(action)
        Unit
    }

    private fun command(owner: Owner, result: TransferResult) {
        suppressUpdates = true
        val active = running
        if (result == TransferResult.Stopped && owner.view.phase == TransferPhase.PAUSED) {
            host.clearPause(owner.request.kind, owner.id)
        }
        if (active?.owner === owner) {
            active.instruction = result
            active.wake.trySend(Unit)
            owner.retired.complete(Unit)
        } else {
            settle(owner, result)
            if (result is TransferResult.Paused) {
                host.showPause(owner.request, checkNotNull(owner.view.status))
            }
        }
        if (owner.request.kind != SyncKind.UPDATE || active?.owner !== owner) {
            host.cancelScheduled(owner.request.kind)
        }
    }

    private fun retire(owner: Owner, result: TransferResult) {
        val slot = slots.getValue(owner.request.kind)
        check(slot.owner === owner)
        owner.outcome = result
        owner.retired.complete(Unit)
        owner.entered.complete(Unit)
        slot.retired = owner
        if (result !is TransferResult.Paused) slot.owner = null
    }

    private fun settle(owner: Owner, result: TransferResult) {
        if (result is TransferResult.Paused) {
            val status = checkNotNull(owner.view.status).copy(
                paused = true,
                pauseReason = result.reason,
                starting = false,
                waitingForDevice = false,
            )
            owner.view = TransferState(TransferPhase.PAUSED, owner.request, status)
            if (result != NETWORK_PAUSE || owner.request != SYNC) retire(owner, result)
        } else {
            retire(owner, result)
            if (result is TransferResult.Failed) failure = result.reason
        }
        publishOwners()
    }

    fun systemStopped(
        request: TransferRequest,
        connectivity: Boolean = false,
        cancelledByApp: Boolean = false,
        ticket: String? = null,
    ): Boolean = synchronized(lock) {
        val owner = target(request.kind, ticket = ticket)?.takeIf { it.request == request } ?: return false
        val result = if (cancelledByApp) TransferResult.Stopped else systemResult(request, connectivity)
        val active = running
        if (active?.owner === owner) {
            if (active.instruction == null) active.instruction = result
            active.wake.trySend(Unit)
            return owner.request == SYNC && active.instruction == NETWORK_PAUSE
        }
        if (owner.retired.isCompleted) return false
        settle(owner, result)
        request == SYNC && result == NETWORK_PAUSE
    }

    private fun systemResult(request: TransferRequest, connectivity: Boolean): TransferResult {
        val gate = backend.gate(request)
        return when {
            gate == TransferPause.OFFLINE -> TransferResult.Paused(TransferPause.OFFLINE)
            (request == SYNC && connectivity) || (request == UPDATE && (connectivity || gate == TransferPause.NETWORK)) ->
                NETWORK_PAUSE
            request.kind == SyncKind.UPDATE -> TransferResult.Stopped
            !backend.connected() -> TransferResult.Failed(SyncFailure.CONNECTION_LOST)
            else -> TransferResult.Failed(SyncFailure.OTHER)
        }
    }

    fun attach(request: TransferRequest, ticket: String): Boolean = synchronized(lock) {
        val slot = slots.getValue(request.kind)
        val owner = slot.owner
        if (owner != null) return owner.request == request && owner.ticket == ticket && !owner.retired.isCompleted
        if (slot.retired?.ticket == ticket) return false
        slot.owner = Owner(request, ++lastId, ticket, 0)
        publishOwners()
        true
    }

    suspend fun run(
        request: TransferRequest,
        ticket: String? = null,
        stopped: CompletableDeferred<Unit>? = null,
        stoppedForConnectivity: () -> Boolean = { false },
    ): TransferResult {
        val owner = synchronized(lock) {
            val slot = slots.getValue(request.kind)
            val existing = slot.owner
            if (request == UPDATE) {
                if (!updatesEnabled || suppressUpdates) return TransferResult.Stopped
                if (running != null || owners().any { it.request != UPDATE }) return TransferResult.Busy
            }
            if (ticket != null) {
                if (existing == null || existing.ticket != ticket) return TransferResult.Stopped
                existing
            } else {
                val retired = slot.retired?.takeIf { it.request == request && existing?.request != request }
                if (retired != null) {
                    slot.retired = null
                    if (retired.ticket != null &&
                        (retired.outcome == TransferResult.Stopped || retired.outcome is TransferResult.Paused)
                    ) return checkNotNull(retired.outcome)
                }
                if (existing != null && existing.request != request) return TransferResult.Busy
                if (existing == null || existing.retired.isCompleted) {
                    Owner(request, existing?.id ?: ++lastId, null, existing?.view?.status?.totalBytes ?: 0L)
                        .also { slot.owner = it }
                } else existing
            }
        }
        var started: Run? = null
        while (true) {
            val available = synchronized(lock) {
                if (stopped?.isCompleted == true || target(request.kind) !== owner || owner.retired.isCompleted) {
                    return owner.outcome ?: TransferResult.Stopped
                }
                val active = running
                val download = target(SyncKind.SINGLE_DOWNLOAD)?.takeIf { it.view.phase == TransferPhase.STARTING }
                when {
                    active != null -> {
                        if (active.request == UPDATE && !active.closed && active.instruction == null) {
                            active.instruction = TransferResult.Stopped
                            active.wake.trySend(Unit)
                        }
                        active.ended
                    }
                    request == SYNC && download != null -> download.entered
                    else -> {
                        val bytes = owner.view.status?.totalBytes ?: 0L
                        started = Run(owner).also { running = it }
                        owner.view = TransferState(TransferPhase.RUNNING, request, initialStatus(request, owner.id, bytes))
                        owner.entered.complete(Unit)
                        failure = null
                        publishOwners()
                        null
                    }
                }
            } ?: break
            awaitSelected(request) {
                select {
                    available.onAwait { Unit }
                    owner.retired.onAwait { Unit }
                    stopped?.onAwait { Unit }
                }
            } ?: return TransferResult.Stopped
        }
        val run = checkNotNull(started)

        // A job Android restarted from its extras does not select its files again: an explicit
        // deselect since the request wins, and the plan below skips what is no longer selected.
        var result: TransferResult = TransferResult.Failed(SyncFailure.OTHER)
        try {
            result = interruption(run, starting = true) ?: awaitStartup(run) ?: execute(run)
        } catch (e: CancellationException) {
            result = instruction(run) ?: systemResult(request, stoppedForConnectivity())
            throw e
        } catch (e: Exception) {
            backend.report(e)
            result = instruction(run) ?: backend.gate(request)?.let { TransferResult.Paused(it) }
                ?: TransferResult.Failed(SyncFailure.OTHER)
        } finally {
            withContext(NonCancellable) {
                try {
                    try {
                        cancelBatch(run)
                    } finally {
                        backend.flush()
                    }
                } catch (e: Exception) {
                    backend.report(e)
                    if (result is TransferResult.Finished) result = TransferResult.Failed(SyncFailure.OTHER)
                } finally {
                    try {
                        clearActiveBatch()
                        if (run.holdTaken) backend.release()
                    } catch (e: Exception) {
                        backend.report(e)
                        if (result is TransferResult.Finished) result = TransferResult.Failed(SyncFailure.OTHER)
                    } finally {
                        synchronized(lock) {
                            result = if (orphaned(request)) TransferResult.Stopped else run.instruction ?: result
                            running = null
                            settle(run.owner, result)
                        }
                        run.wake.close()
                        run.ended.complete(Unit)
                    }
                }
            }
        }
        return result
    }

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
            run.holdTaken = true
            backend.acquire()
        }
        try {
            do {
                interruption(run, starting = true)?.let { return@coroutineScope it }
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

    private suspend fun execute(run: Run): TransferResult {
        var startFailures = 0
        while (true) {
            interruption(run)?.let { return it }
            val connected = backend.connected()
            val priorities = synchronized(lock) { run.priorities }
            val read = awaitSelected(run.request) { backend.plan(run.request) } ?: return TransferResult.Stopped
            // A Download now plans its refs whether selected or not; deselected files are dropped here.
            val plan = read.files.filter { backend.isKept(it.ref) }.sortedBy { file ->
                priorities.indexOfFirst { inside(file.ref, it) }.takeIf { it >= 0 } ?: priorities.size
            }
            interruption(run)?.let { return it }
            if (plan.isEmpty() && (connected || read.complete)) {
                if (!close(run)) continue
                awaitSelected(run.request) { backend.finish(run.request) } ?: return TransferResult.Stopped
                return TransferResult.Finished(run.filesDone)
            }
            publish(run, plan)
            if (!connected) {
                awaitDevice(run)?.let { return it }
                continue
            }
            val bytesRequired = awaitSelected(run.request) {
                plan.groupBy { it.ref.folderId }.entries.sumOf { (folder, files) ->
                    (files.sumOf { it.size } - backend.stagedBytes(folder)).coerceAtLeast(0)
                }
            } ?: return TransferResult.Stopped
            if (bytesRequired > backend.freeBytes()) return TransferResult.Failed(SyncFailure.OUT_OF_SPACE)

            val folder = plan.first().ref.folderId
            val files = plan.asSequence().filter { it.ref.folderId == folder }.take(MAX_BATCH).toList()
            if (needsReplan(run, priorities, files)) continue
            publish(run, plan, files)
            val batch = try {
                // Capture the ID before a concurrent host cancellation can unwind the run.
                withContext(NonCancellable) {
                    Batch(backend.start(folder, files.map { it.ref.path }), folder, files).also { run.batch = it }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                clearActiveBatch()
                if (needsReplan(run, priorities, files)) continue
                backend.report(e)
                if (++startFailures >= MAX_START_ATTEMPTS) return TransferResult.Failed(SyncFailure.OTHER)
                continue
            }
            startFailures = 0

            val result = watch(run, batch, plan, priorities)
            if (result != null) return result
            clearActiveBatch()
        }
    }

    // A replan can wait for a config change. Publish the end of the batch before reading it.
    private fun clearActiveBatch() = synchronized(lock) {
        running?.owner?.let {
            it.view = it.view.copy(active = emptySet(), progress = emptyMap())
            publishOwners()
        }
    }

    private suspend fun watch(
        run: Run,
        batch: Batch,
        plan: List<TransferFile>,
        priorities: List<FileRef>,
    ): TransferResult? {
        while (true) {
            interruption(run)?.let { return it }
            if (needsReplan(run, priorities, batch.files)) {
                cancelBatch(run)
                backend.discardUnkept(batch.folder)
                return null
            }

            val progress = backend.progress(batch.id)
            record(run, batch, progress)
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
                    return when (progress.reason) {
                        "index-changed" -> null
                        "no-space" -> TransferResult.Failed(SyncFailure.OUT_OF_SPACE)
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
        if (run.dirty && run.lastFlush?.let { now - it >= POLL_MILLIS } != false) {
            backend.flush()
            run.lastFlush = now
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

    private fun needsReplan(run: Run, priorities: List<FileRef>, files: List<TransferFile>): Boolean =
        synchronized(lock) { priorities != run.priorities } || files.any { !backend.isKept(it.ref) }

    private fun interruption(run: Run, starting: Boolean = false): TransferResult? {
        trace.transferChecked()
        instruction(run)?.let { return it }
        // An active batch must replan and discard deselected parts before the request can end.
        if (run.batch == null && orphaned(run.request)) return TransferResult.Stopped
        backend.gate(run.request)?.let { return TransferResult.Paused(it) }
        if (!starting && !backend.alive()) return TransferResult.Failed(SyncFailure.OTHER)
        val connected = backend.connected()
        synchronized(lock) {
            val current = run.owner.view
            val status = current.status
            if (status != null && status.waitingForDevice == connected) {
                run.owner.view = current.copy(status = status.copy(waitingForDevice = !connected))
                publishOwners()
            }
        }
        if (connected) {
            run.disconnectedAt = null
        } else {
            val now = nowMillis()
            val disconnected = run.disconnectedAt ?: now.also { run.disconnectedAt = it }
            if (now - disconnected >= CONNECTION_TIMEOUT_MILLIS) {
                return TransferResult.Failed(SyncFailure.CONNECTION_LOST)
            }
        }
        return null
    }

    private fun instruction(run: Run): TransferResult? = synchronized(lock) { run.instruction }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun waitForChange(run: Run): Boolean = select {
        run.wake.onReceive { true }
        onTimeout(POLL_MILLIS) { false }
    }

    private suspend fun awaitDevice(run: Run): TransferResult? {
        while (true) {
            interruption(run)?.let { return it }
            if (backend.connected() || waitForChange(run)) return null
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
        val rows = progress.asSequence().filterNot { it.completed }
            .associateBy { FileRef(active.first().ref.folderId, it.name) }.filterKeys(current::contains)
        val count = run.filesDone + plan.size
        synchronized(lock) {
            run.owner.view = run.owner.view.copy(
                status = SyncStatus(
                    run.request.kind,
                    run.bytesDone + rows.values.sumOf { it.bytesDone },
                    run.bytesDone + plan.sumOf { it.size },
                    minOf(run.filesDone + 1, count),
                    count,
                    paused = false,
                    waitingForDevice = run.disconnectedAt != null,
                    id = run.id,
                ),
                progress = rows,
                queued = waiting,
                active = current,
            )
            publishOwners()
        }
    }

    fun restoreWaitingSync(ticket: String) = synchronized(lock) {
        if (attach(SYNC, ticket)) parkPendingSync()
    }

    fun status(kind: SyncKind, ticket: String): SyncStatus? = synchronized(lock) {
        target(kind, ticket = ticket)?.view?.status
    }

    private fun initialStatus(request: TransferRequest, id: Long, bytes: Long, starting: Boolean = false) =
        SyncStatus(request.kind, 0, bytes, 0, 0, paused = false, starting = starting, id = id)

    private companion object {
        const val MAX_BATCH = 500
        const val MAX_START_ATTEMPTS = 3
        const val POLL_MILLIS = 1_000L
        const val CONNECTION_TIMEOUT_MILLIS = 5 * 60 * 1_000L
        val UPDATE = TransferRequest(SyncKind.UPDATE)
        val SYNC = TransferRequest(SyncKind.SYNC)
        val NETWORK_PAUSE = TransferResult.Paused(TransferPause.NETWORK)

        fun inside(file: FileRef, root: FileRef): Boolean = file.folderId == root.folderId &&
            (root.path.isEmpty() || file.path == root.path || file.path.startsWith(root.path + "/"))
    }
}
