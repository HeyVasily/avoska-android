package app.avoska.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
)

internal sealed interface TransferResult {
    data class Finished(val files: Int) : TransferResult
    data class Paused(val reason: TransferPause) : TransferResult
    data class Failed(val reason: SyncFailure) : TransferResult
    data object Stopped : TransferResult
    data object Busy : TransferResult
}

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
    suspend fun plan(request: TransferRequest): List<TransferFile>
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
    fun schedule(request: TransferRequest, estimatedBytes: Long): Boolean
    fun enqueueUpdate(expediteRetry: Boolean)
    fun resumeUpdate(): Boolean
}

/** One bridge job at a time. The hosts own coroutines, while the bridge and catalogue own durable progress. */
internal class Transfers(
    private val backend: TransferBackend,
    private val host: TransferHost,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val lock = Any()
    private val mutable = MutableStateFlow(TransferState())
    val state: StateFlow<TransferState> = mutable.asStateFlow()

    private var running: Run? = null
    private var scheduled: TransferRequest? = null
    private var cancelledStart: Pair<TransferRequest, TransferResult>? = null
    private var suppressUpdates = false
    private var updatesEnabled = true

    private class Run(val request: TransferRequest) {
        val wake = Channel<Unit>(Channel.CONFLATED)
        val ended = CompletableDeferred<Unit>()
        var instruction: TransferResult? = null
        var priorities = request.refs.distinct()
        var holdTaken = false
        var batch: Batch? = null
        var filesDone = 0
        var bytesDone = 0L
        var lastFlush: Long? = null
        var dirty = false
        var disconnectedAt: Long? = null
    }

    private class Batch(val id: String, val folder: String, val files: List<TransferFile>) {
        val recorded = mutableSetOf<String>()
    }

    fun request(request: TransferRequest): Boolean = request(request, select = true)

    /** A resumed request keeps the current selection: an explicit deselect wins. */
    private fun request(request: TransferRequest, select: Boolean): Boolean = synchronized(lock) {
        val pending = scheduled
        if (backend.gate(request) != null || (pending != null && pending.kind != SyncKind.UPDATE)) return false
        val active = running
        var replaceSync = false
        if (active != null && active.request.kind != SyncKind.UPDATE) {
            if (active.request.kind != SyncKind.SYNC || request.kind != SyncKind.SINGLE_DOWNLOAD) return false
            replaceSync = active.instruction == NETWORK_PAUSE ||
                (active.instruction == null && backend.gate(active.request) == TransferPause.NETWORK)
            if (!replaceSync) {
                if (active.instruction != null) return false
                request.refs.forEach(backend::select)
                active.priorities = (request.refs + active.priorities).distinct()
                active.wake.trySend(Unit)
                return true
            }
        }
        if (request.kind == SyncKind.UPDATE && (!updatesEnabled || active != null || pending != null)) return false

        val estimate = backend.estimate(request)
        if (estimate > backend.freeBytes()) {
            if (active == null) mutable.value = mutable.value.copy(failure = SyncFailure.OUT_OF_SPACE)
            return false
        }
        val previous = mutable.value
        scheduled = request
        if (active == null) {
            mutable.value = TransferState(
                phase = TransferPhase.STARTING,
                request = request,
                status = initialStatus(request, estimate, starting = true),
            )
        }
        val accepted = try {
            if (request.kind == SyncKind.UPDATE) {
                host.resumeUpdate()
            } else {
                host.schedule(request, estimate)
            }
        } catch (e: Exception) {
            backend.report(e)
            false
        }
        if (accepted) {
            cancelledStart = null
            suppressUpdates = false
            if (select && request.kind == SyncKind.SINGLE_DOWNLOAD) request.refs.forEach(backend::select)
            if (replaceSync) {
                checkNotNull(active).instruction = NETWORK_PAUSE
                active.wake.trySend(Unit)
            }
        } else {
            scheduled = pending
            mutable.value = if (active == null && pending == null) TransferState(failure = SyncFailure.OTHER)
                else previous.copy(failure = SyncFailure.OTHER)
        }
        accepted
    }

    fun resume(): Boolean = synchronized(lock) {
        val paused = mutable.value
        if (paused.phase != TransferPhase.PAUSED) return false
        request(checkNotNull(paused.request), select = false)
    }

    /** Ends a paused Download now once none of its files or folders is selected any more. */
    fun selectionChanged() = synchronized(lock) {
        val current = mutable.value
        val request = current.request ?: return@synchronized
        if (current.phase == TransferPhase.PAUSED && running == null && scheduled == null &&
            request.kind == SyncKind.SINGLE_DOWNLOAD && request.refs.none(backend::isKept)) {
            setOutcome(request, TransferResult.Stopped)
        }
    }

    fun appOpened() = synchronized(lock) {
        suppressUpdates = false
        if (cancelledStart?.first == UPDATE) cancelledStart = null
    }

    fun setUpdatesEnabled(enabled: Boolean) = synchronized(lock) {
        updatesEnabled = enabled
        if (!enabled && scheduled == UPDATE) {
            scheduled = null
            if (running == null) setOutcome(UPDATE, TransferResult.Stopped)
        }
    }

    fun offerUpdates(hasWork: Boolean, expediteRetry: Boolean = false) = synchronized(lock) {
        val current = mutable.value
        val waitingForWorkManager = current.phase == TransferPhase.PAUSED && current.request == UPDATE
        if (hasWork && updatesEnabled && !suppressUpdates && running == null && scheduled == null &&
            (current.phase == TransferPhase.IDLE || waitingForWorkManager) &&
            backend.gate(UPDATE) != TransferPause.OFFLINE) {
            // The host queues unique work even when its network constraint is currently unmet.
            host.enqueueUpdate(expediteRetry)
        }
    }

    fun wake() {
        synchronized(lock) { running?.wake?.trySend(Unit) }
    }

    fun pause() = command(TransferResult.Paused(TransferPause.USER))

    fun stop() = command(TransferResult.Stopped)

    private fun command(result: TransferResult) = synchronized(lock) {
        suppressUpdates = true
        val pending = scheduled
        scheduled = null
        if (pending != null) cancelledStart = pending to result
        val active = running
        if (active != null) {
            active.instruction = result
            active.wake.trySend(Unit)
        } else {
            setOutcome(pending ?: mutable.value.request, result)
        }
    }

    fun systemStopped(
        request: TransferRequest,
        connectivity: Boolean = false,
        cancelledByApp: Boolean = false,
    ) = synchronized(lock) {
        val active = running
        val result = if (cancelledByApp) TransferResult.Stopped else systemResult(request, connectivity)
        if (active?.request == request) {
            if (active.instruction == null) active.instruction = result
            active.wake.trySend(Unit)
        } else if (scheduled == request) {
            scheduled = null
            cancelledStart = request to result
            if (active == null) setOutcome(request, result)
        }
    }

    private fun systemResult(request: TransferRequest, connectivity: Boolean): TransferResult {
        val gate = backend.gate(request)
        return when {
            gate == TransferPause.OFFLINE -> TransferResult.Paused(TransferPause.OFFLINE)
            request.kind != SyncKind.SINGLE_DOWNLOAD && (connectivity || gate == TransferPause.NETWORK) ->
                TransferResult.Paused(TransferPause.NETWORK)
            request.kind == SyncKind.UPDATE -> TransferResult.Stopped
            !backend.connected() -> TransferResult.Failed(SyncFailure.CONNECTION_LOST)
            else -> TransferResult.Failed(SyncFailure.OTHER)
        }
    }

    suspend fun run(
        request: TransferRequest,
        stoppedForConnectivity: () -> Boolean = { false },
    ): TransferResult {
        val run = Run(request)
        while (true) {
            val previous = synchronized(lock) {
                cancelledStart?.let { (cancelled, result) ->
                    if (cancelled == request) {
                        cancelledStart = null
                        return result
                    }
                }
                val active = running
                val replacingPausedSync = scheduled == request && request.kind == SyncKind.SINGLE_DOWNLOAD &&
                    active?.instruction == NETWORK_PAUSE
                if (request.kind == SyncKind.UPDATE) {
                    if (!updatesEnabled || suppressUpdates) return TransferResult.Stopped
                    val paused = mutable.value.phase == TransferPhase.PAUSED
                    if (active != null || (scheduled != null && scheduled != request) ||
                        (paused && mutable.value.request?.kind != SyncKind.UPDATE)) return TransferResult.Busy
                } else if ((active != null && active.request.kind != SyncKind.UPDATE && !replacingPausedSync) ||
                    (scheduled != null && scheduled != request && scheduled?.kind != SyncKind.UPDATE)) {
                    return TransferResult.Busy
                }

                if (active == null) {
                    if (scheduled == request) scheduled = null
                    running = run
                    val current = mutable.value
                    val bytes = if (current.request == request) current.status?.totalBytes ?: 0L else 0L
                    mutable.value = TransferState(
                        phase = TransferPhase.RUNNING,
                        request = request,
                        status = initialStatus(request, bytes),
                    )
                } else {
                    if (active.instruction == null) active.instruction = TransferResult.Stopped
                    active.wake.trySend(Unit)
                }
                active
            }
            if (previous == null) break
            previous.ended.await()
        }

        // A job Android restarted from its extras does not select its files again: an explicit
        // deselect since the request wins, and the plan below skips what is no longer selected.
        var result: TransferResult = TransferResult.Failed(SyncFailure.OTHER)
        try {
            val gate = backend.gate(request)
            result = if (gate != null) {
                TransferResult.Paused(gate)
            } else {
                awaitStartup(run) ?: execute(run)
            }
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
                        if (run.holdTaken) backend.release()
                    } catch (e: Exception) {
                        backend.report(e)
                        if (result is TransferResult.Finished) result = TransferResult.Failed(SyncFailure.OTHER)
                    } finally {
                        synchronized(lock) {
                            result = instruction(run) ?: result
                            running = null
                            if (scheduled == null) {
                                setOutcome(request, result)
                            } else {
                                val next = checkNotNull(scheduled)
                                mutable.value = TransferState(
                                    phase = TransferPhase.STARTING,
                                    request = next,
                                    status = initialStatus(next, 0, starting = true),
                                )
                            }
                        }
                        run.wake.close()
                        run.ended.complete(Unit)
                    }
                }
            }
        }
        return result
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
            if (!backend.connected()) {
                waitForChange(run)
                continue
            }
            val priorities = synchronized(lock) { run.priorities }
            // A Download now plans its refs whether selected or not; deselected files are dropped here.
            val plan = backend.plan(run.request).filter { backend.isKept(it.ref) }.sortedBy { file ->
                priorities.indexOfFirst { inside(file.ref, it) }.takeIf { it >= 0 } ?: priorities.size
            }
            interruption(run)?.let { return it }
            if (plan.isEmpty()) {
                backend.finish(run.request)
                return TransferResult.Finished(run.filesDone)
            }
            publish(run, plan)
            val bytesRequired = plan.groupBy { it.ref.folderId }.entries.sumOf { (folder, files) ->
                (files.sumOf { it.size } - backend.stagedBytes(folder)).coerceAtLeast(0)
            }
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
                backend.report(e)
                if (++startFailures >= MAX_START_ATTEMPTS) return TransferResult.Failed(SyncFailure.OTHER)
                continue
            }
            startFailures = 0

            val result = watch(run, batch, plan, priorities)
            if (result != null) return result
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
        instruction(run)?.let { return it }
        backend.gate(run.request)?.let { return TransferResult.Paused(it) }
        if (!starting && !backend.alive()) return TransferResult.Failed(SyncFailure.OTHER)
        val connected = backend.connected()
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
            if (now - disconnected >= CONNECTION_TIMEOUT_MILLIS) {
                return TransferResult.Failed(SyncFailure.CONNECTION_LOST)
            }
        }
        return null
    }

    private fun instruction(run: Run): TransferResult? = synchronized(lock) { run.instruction }

    private suspend fun waitForChange(run: Run) {
        withTimeoutOrNull(POLL_MILLIS) { run.wake.receive() }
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
            mutable.value = mutable.value.copy(
                status = SyncStatus(
                    run.request.kind,
                    run.bytesDone + rows.values.sumOf { it.bytesDone },
                    run.bytesDone + plan.sumOf { it.size },
                    minOf(run.filesDone + 1, count),
                    count,
                    paused = false,
                    waitingForDevice = run.disconnectedAt != null,
                ),
                progress = rows,
                queued = waiting,
                active = current,
            )
        }
    }

    private fun setOutcome(request: TransferRequest?, result: TransferResult) {
        mutable.value = when (result) {
            is TransferResult.Paused -> {
                if (request == null) return
                val status = mutable.value.status ?: initialStatus(request, 0)
                TransferState(
                    phase = TransferPhase.PAUSED,
                    request = request,
                    status = status.copy(
                        paused = true,
                        pauseReason = result.reason,
                        starting = false,
                        waitingForDevice = false,
                    ),
                )
            }
            is TransferResult.Failed -> TransferState(failure = result.reason)
            else -> TransferState()
        }
    }

    private fun initialStatus(request: TransferRequest, bytes: Long, starting: Boolean = false) =
        SyncStatus(request.kind, 0, bytes, 0, 0, paused = false, starting = starting)

    private companion object {
        const val MAX_BATCH = 500
        const val MAX_START_ATTEMPTS = 3
        const val POLL_MILLIS = 1_000L
        const val CONNECTION_TIMEOUT_MILLIS = 5 * 60 * 1_000L
        val UPDATE = TransferRequest(SyncKind.UPDATE)
        val NETWORK_PAUSE = TransferResult.Paused(TransferPause.NETWORK)

        fun inside(file: FileRef, root: FileRef): Boolean = file.folderId == root.folderId &&
            (root.path.isEmpty() || file.path == root.path || file.path.startsWith(root.path + "/"))
    }
}
