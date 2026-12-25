package app.avoska.probe

import android.util.Log
import app.avoska.engine.EngineTrace
import app.avoska.engine.TransferResult
import app.avoska.engine.TransferState
import app.avoska.transfer.TRANSFER_LOG_TAG
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.SecureRandom

/**
 * Debug-only record of engine events for the end-to-end test. Counters come from the events
 * themselves, so none is lost to a conflated flow. Every event advances [snapshot]'s `seq` under
 * one lock, and [await] compares under the same lock, so a waiter never misses a change.
 * `boot` is a nonce of this instance: a new process shows a new one.
 */
internal class EngineProbe(
    val boot: String = newBoot(),
    private val nowNanos: () -> Long = System::nanoTime,
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = { Log.d(TRANSFER_LOG_TAG, it) },
) : EngineTrace {
    private val lock = Object()
    private var seq = 0L

    /** While true, a decision to start Syncthing waits before the engine acts on it: the phone's network can change there. */
    @Volatile var startHeld: () -> Boolean = { false }

    private var visible = false
    private var offline = false
    private var holds = 0
    private var decisions = 0
    private var startDecisions = 0
    private var starts = 0
    private var stops = 0
    private var stoppedAt: Long? = null
    private var deviceId: String? = null
    private var readApiAddress: (() -> String)? = null
    private var lastApiAddress: String? = null

    private var phase = "IDLE"
    private var kind: String? = null
    private var pause: String? = null
    private var failure: String? = null
    private var transferChecks = 0L

    private var jobStarts = 0
    private var jobStops = 0
    private var jobStopReason: Int? = null
    private var jobEnds = 0
    private var jobResult: String? = null

    private var workerStarts = 0
    private var workerTier: String? = null
    private var workerStops = 0
    private var workerStopReason: Int? = null
    private var workerEnds = 0
    private var workerResult: String? = null

    private var published = 0
    private var removed = 0
    private var lastName: String? = null
    private var lastReused = 0
    private var lastFetched = 0
    private var requestHistory: RequestHistory? = null

    private var reads = 0
    private var moves = 0
    private val auto = sortedMapOf<String, Int>()

    private inline fun record(change: () -> Unit) = synchronized(lock) {
        change()
        seq++
        lock.notifyAll()
    }

    override fun session(visible: Boolean, offline: Boolean, holds: Int, start: Boolean) {
        record {
            this.visible = visible
            this.offline = offline
            this.holds = holds
            decisions++
            if (start) startDecisions++
        }
        while (start && startHeld()) Thread.sleep(50)
    }

    override fun started(deviceId: String, apiAddress: () -> String) = record {
        starts++
        this.deviceId = deviceId
        readApiAddress = apiAddress
        lastApiAddress = apiAddress().takeIf { it.isNotEmpty() }
    }

    override fun stopped(apiAddress: String) = record {
        readApiAddress = null
        stops++
        stoppedAt = wallMillis()
        // Keep the address after stop so the harness can check that the socket closed.
        if (apiAddress.isNotEmpty()) lastApiAddress = apiAddress
    }

    override fun transfer(state: TransferState) = record {
        phase = state.phase.name
        kind = state.request?.kind?.name
        pause = state.status?.pauseReason?.name
        failure = state.failure?.name
    }

    /** Every [CHECKS_LOGGED]th check also goes to the log, where dev/instrumented-tests.sh reads it per process. */
    override fun transferChecked() {
        var n = 0L
        record { n = ++transferChecks }
        if (n % CHECKS_LOGGED == 0L) log("$CHECKS_LINE $n")
    }

    override fun reconciled(folderId: String, moves: Int, pending: Int) = record {
        reads++
        this.moves += moves
        this.auto[folderId] = pending
    }

    override fun published(name: String, reused: Int, fetched: Int) {
        record {
            published++
            lastName = name
            lastReused = reused
            lastFetched = fetched
        }
        log("$PUBLISHED_LINE $name")
        EngineProbeMeasure.published(fetched)
    }

    override fun folderReadStarted() = EngineProbeMeasure.readStarted()
    override fun folderTreeRead(entries: Int) = EngineProbeMeasure.treeRead(entries)
    override fun folderReadEnded() = EngineProbeMeasure.readEnded()
    override fun catalogueWritten(bytes: Long, startNanos: Long) = EngineProbeMeasure.catalogueWritten(bytes, startNanos)

    override fun requested(names: List<String>) {
        // The journal's synced append per name would dominate a measured download of many small files.
        if (EngineProbeMeasure.on) return
        var failure: IOException? = null
        record {
            val history = checkNotNull(requestHistory) { "debug download request journal is unavailable" }
            try {
                names.forEach(history::record)
            } catch (e: IOException) {
                requestHistory = null
                failure = e
            }
        }
        failure?.let { throw it }
    }

    override fun removedAfterDeselect(name: String) = record { removed++ }
    override fun jobStarted() = record { jobStarts++ }
    override fun jobStopped(reason: Int) = record { jobStops++; jobStopReason = reason }
    override fun jobEnded(result: TransferResult) = record { jobEnds++; jobResult = result.toString() }
    override fun workerStarted(tier: String) = record { workerStarts++; workerTier = tier }
    override fun workerStopped(reason: Int) = record { workerStops++; workerStopReason = reason }
    override fun workerEnded(result: TransferResult) = record { workerEnds++; workerResult = result.toString() }

    fun snapshot(): JsonObject = synchronized(lock) { snapshotLocked() }

    fun openRequestHistory(file: File) = synchronized(lock) {
        requestHistory = try {
            RequestHistory(file)
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * The first snapshot whose `seq` is above [after], or that comes from another [boot] than
     * [afterBoot] when one is given; the current snapshot once [timeoutMillis] have passed.
     */
    fun await(after: Long, afterBoot: String?, timeoutMillis: Long): JsonObject = synchronized(lock) {
        val deadline = nowNanos() + timeoutMillis * 1_000_000
        while (seq <= after && (afterBoot == null || afterBoot == boot)) {
            val left = deadline - nowNanos()
            if (left <= 0) break
            lock.wait(left / 1_000_000, (left % 1_000_000).toInt())
        }
        snapshotLocked()
    }

    private fun snapshotLocked() = buildJsonObject {
        put("boot", boot)
        put("seq", seq)
        putJsonObject("session") {
            put("visible", visible)
            put("offline", offline)
            put("holds", holds)
            put("decisions", decisions)
            put("startDecisions", startDecisions)
        }
        putJsonObject("engine") {
            val address = readApiAddress?.invoke()?.takeIf { it.isNotEmpty() }
            if (address != null) lastApiAddress = address
            put("running", address != null)
            put("starts", starts)
            put("stops", stops)
            put("stoppedAt", stoppedAt)
            put("deviceId", deviceId)
            put("apiAddress", lastApiAddress)
        }
        putJsonObject("transfer") {
            put("phase", phase)
            put("kind", kind)
            put("pause", pause)
            put("failure", failure)
            put("checks", transferChecks)
        }
        putJsonObject("job") {
            put("starts", jobStarts)
            put("stops", jobStops)
            put("stopReason", jobStopReason)
            put("ends", jobEnds)
            put("result", jobResult)
        }
        putJsonObject("worker") {
            put("starts", workerStarts)
            put("tier", workerTier)
            put("stops", workerStops)
            put("stopReason", workerStopReason)
            put("ends", workerEnds)
            put("result", workerResult)
        }
        putJsonObject("downloads") {
            put("published", published)
            put("removedAfterDeselect", removed)
            put("last", lastName)
            put("reused", lastReused)
            put("fetched", lastFetched)
            requestHistory?.let { history ->
                putJsonObject("history") {
                    put("id", history.id)
                    putJsonArray("names") { history.names.forEach { add(JsonPrimitive(it)) } }
                }
            }
        }
        putJsonObject("reconcile") {
            put("reads", reads)
            put("moves", moves)
            putJsonObject("auto") { auto.forEach { (folder, n) -> put(folder, n) } }
        }
    }

    /** A synced append per new name. A partial record or replaced journal invalidates coverage. */
    private class RequestHistory(private val file: File) {
        val id: String
        val names = linkedSetOf<String>()

        init {
            if (!file.exists()) append(newBoot())
            val text = file.readText()
            require(text.endsWith('\n'))
            val lines = text.dropLast(1).split('\n')
            id = lines.first()
            require(id.matches(Regex("[0-9a-f]{16}")))
            for (line in lines.drop(1)) {
                val value = Json.parseToJsonElement(line)
                require(value is JsonPrimitive && value.isString)
                names.add(value.content)
            }
        }

        fun record(name: String) {
            if (name in names) return
            append(JsonPrimitive(name).toString())
            names.add(name)
        }

        private fun append(line: String) {
            FileOutputStream(file, true).use { out ->
                out.write((line + "\n").toByteArray())
                out.fd.sync()
            }
        }
    }

    companion object {
        const val CHECKS_LINE = "Sync job transfer checks:"
        const val PUBLISHED_LINE = "Download published:"
        private const val CHECKS_LOGGED = 5L

        /** The probe of this process, which the engine reports to and the provider reads. */
        val process = EngineProbe()

        private fun newBoot(): String {
            val bytes = ByteArray(8).also(SecureRandom()::nextBytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
