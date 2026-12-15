package app.avoska.probe

import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferRequest
import app.avoska.engine.TransferResult
import app.avoska.engine.TransferState
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class EngineProbeTest {
    @get:Rule val folder = TemporaryFolder()

    private fun JsonObject.seq() = getValue("seq").jsonPrimitive.long
    private fun JsonObject.at(group: String, key: String) = getValue(group).jsonObject.getValue(key).jsonPrimitive

    @Test
    fun restAddressTracksRebindAndRemainsAvailableAfterStop() {
        val probe = EngineProbe(log = {})
        var address = "127.0.0.1:12345"
        probe.started("DEVICE") { address }
        address = "127.0.0.1:23456"
        assertEquals(JsonPrimitive(address), probe.snapshot().at("engine", "apiAddress"))
        address = ""
        assertEquals(JsonPrimitive(false), probe.snapshot().at("engine", "running"))
        probe.stopped("127.0.0.1:34567")
        assertEquals(JsonPrimitive("127.0.0.1:34567"), probe.snapshot().at("engine", "apiAddress"))
    }

    @Test
    fun everyEventAdvancesSeqAndCountsExactly() {
        val probe = EngineProbe(boot = "b1", log = {})
        assertEquals(0L, probe.snapshot().seq())
        probe.session(visible = true, offline = false, holds = 0, start = true)
        probe.started("DEVICE") { "127.0.0.1:12345" }
        probe.published("a.mkv", reused = 3, fetched = 5)
        probe.published("b.mkv", reused = 0, fetched = 1)
        probe.stopped()
        assertEquals(JsonPrimitive("127.0.0.1:12345"), probe.snapshot().at("engine", "apiAddress"))
        probe.started("DEVICE") { "127.0.0.1:23456" }
        probe.reconciled("f", moves = 1, pending = 2)
        probe.reconciled("f", moves = 0, pending = 0)
        probe.jobStarted()
        probe.jobStopped(reason = 10)
        probe.jobEnded(TransferResult.Failed(SyncFailure.OTHER))
        probe.transfer(TransferState(phase = TransferPhase.RUNNING, request = TransferRequest(SyncKind.SYNC)))
        probe.transferChecked()
        probe.transferChecked()

        val s = probe.snapshot()
        assertEquals(JsonPrimitive("127.0.0.1:23456"), s.at("engine", "apiAddress"))
        assertEquals(14L, s.seq())
        assertEquals(JsonPrimitive("b1"), s.getValue("boot"))
        assertEquals(JsonPrimitive(true), s.at("session", "visible"))
        assertEquals(JsonPrimitive(1), s.at("session", "startDecisions"))
        assertEquals(JsonPrimitive(true), s.at("engine", "running"))
        assertEquals(JsonPrimitive(2), s.at("engine", "starts"))
        assertEquals(JsonPrimitive(1), s.at("engine", "stops"))
        assertEquals(JsonPrimitive("DEVICE"), s.at("engine", "deviceId"))
        assertEquals(JsonPrimitive(2), s.at("downloads", "published"))
        assertEquals(JsonPrimitive("b.mkv"), s.at("downloads", "last"))
        assertEquals(JsonPrimitive(0), s.at("downloads", "reused"))
        assertEquals(JsonPrimitive(1), s.at("reconcile", "moves"))
        assertEquals(JsonPrimitive(2), s.at("reconcile", "reads"))
        assertEquals(JsonPrimitive(0), s.getValue("reconcile").jsonObject.getValue("auto").jsonObject.getValue("f"))
        assertEquals(JsonPrimitive(10), s.at("job", "stopReason"))
        assertEquals(JsonPrimitive("Failed(reason=OTHER)"), s.at("job", "result"))
        assertEquals(JsonPrimitive("RUNNING"), s.at("transfer", "phase"))
        assertEquals(JsonPrimitive("SYNC"), s.at("transfer", "kind"))
        assertEquals(JsonPrimitive(2), s.at("transfer", "checks"))
    }

    @Test
    fun `each stop records the wall clock time of the last stop`() {
        var wall = 1_000L
        val probe = EngineProbe(boot = "b1", wallMillis = { wall })
        assertEquals(JsonNull, probe.snapshot().getValue("engine").jsonObject.getValue("stoppedAt"))
        probe.started("DEVICE") { "127.0.0.1:12345" }
        probe.stopped()
        assertEquals(JsonPrimitive(1_000L), probe.snapshot().at("engine", "stoppedAt"))
        wall = 2_500L
        probe.started("DEVICE") { "127.0.0.1:12345" }
        assertEquals(JsonPrimitive(1_000L), probe.snapshot().at("engine", "stoppedAt"))
        probe.stopped()
        assertEquals(JsonPrimitive(2_500L), probe.snapshot().at("engine", "stoppedAt"))
    }

    @Test
    fun `every fifth transfer check goes to the log`() {
        val lines = mutableListOf<String>()
        val probe = EngineProbe(boot = "b1", log = { lines += it })
        repeat(11) { probe.transferChecked() }
        assertEquals(listOf("Sync job transfer checks: 5", "Sync job transfer checks: 10"), lines)
    }

    @Test
    fun `every publication goes to the log with its name`() {
        val lines = mutableListOf<String>()
        val probe = EngineProbe(boot = "b1", log = { lines += it })
        probe.published("Series/Clip 001.mkv", reused = 1, fetched = 2)
        assertEquals(listOf("Download published: Series/Clip 001.mkv"), lines)
    }

    @Test
    fun `request history survives a process restart before publication`() {
        val journal = File(folder.root, "download-requests.jsonl")
        val first = EngineProbe(boot = "first", log = {})
        first.openRequestHistory(journal)
        first.requested(listOf("Series/Café 001.mkv"))
        val initial = first.snapshot()
        assertEquals(JsonPrimitive(0), initial.at("downloads", "published"))
        val history = initial.getValue("downloads").jsonObject.getValue("history")

        val restarted = EngineProbe(boot = "restarted", log = {})
        restarted.openRequestHistory(journal)
        assertEquals(history, restarted.snapshot().getValue("downloads").jsonObject.getValue("history"))
        restarted.requested(listOf("Series/Clip 002.mkv"))
        first.openRequestHistory(journal)
        val after = first.snapshot().getValue("downloads").jsonObject.getValue("history").jsonObject
        assertEquals(history.jsonObject.getValue("id"), after.getValue("id"))
        assertEquals("[\"Series/Café 001.mkv\",\"Series/Clip 002.mkv\"]", after.getValue("names").toString())
    }

    @Test
    fun `a partial journal cannot certify download request coverage`() {
        val journal = folder.newFile()
        journal.writeText("aabbccddeeff1234\n\"unfinished")
        val probe = EngineProbe(boot = "restarted", log = {})
        probe.openRequestHistory(journal)
        assertNull(probe.snapshot().getValue("downloads").jsonObject["history"])
    }

    @Test
    fun awaitAnswersAtOnceWhenSeqIsAlreadyPast() {
        val probe = EngineProbe(boot = "b1")
        probe.started("DEVICE") { "127.0.0.1:12345" }
        val start = System.nanoTime()
        assertEquals(1L, probe.await(after = 0, afterBoot = "b1", timeoutMillis = 10_000).seq())
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5))
    }

    @Test
    fun awaitAnswersAtOnceForAnotherBoot() {
        val probe = EngineProbe(boot = "new")
        val start = System.nanoTime()
        assertEquals(0L, probe.await(after = 7, afterBoot = "old", timeoutMillis = 10_000).seq())
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5))
    }

    @Test
    fun sessionKeepsTheLastInputsAndCountsEveryDecisionToStart() {
        val probe = EngineProbe(boot = "b1")
        probe.session(visible = false, offline = true, holds = 0, start = false)
        probe.session(visible = true, offline = true, holds = 0, start = false)
        var s = probe.snapshot()
        assertEquals(JsonPrimitive(true), s.at("session", "visible"))
        assertEquals(JsonPrimitive(true), s.at("session", "offline"))
        assertEquals(JsonPrimitive(2), s.at("session", "decisions"))
        assertEquals(JsonPrimitive(0), s.at("session", "startDecisions"))

        probe.session(visible = true, offline = false, holds = 0, start = true)
        probe.session(visible = false, offline = false, holds = 1, start = true)
        probe.session(visible = false, offline = true, holds = 1, start = false)
        s = probe.snapshot()
        assertEquals(JsonPrimitive(5), s.at("session", "decisions"))
        assertEquals(JsonPrimitive(2), s.at("session", "startDecisions"))
        assertEquals(JsonPrimitive(1), s.at("session", "holds"))
        assertEquals(JsonPrimitive(true), s.at("session", "offline"))
    }

    @Test
    fun awaitWakesOnTheNextEvent() {
        val probe = EngineProbe(boot = "b1")
        var answer: JsonObject? = null
        val start = System.nanoTime()
        val waiter = thread { answer = probe.await(after = 0, afterBoot = "b1", timeoutMillis = 30_000) }
        // The event comes only once the waiter is parked in await, so only notifyAll can wake it.
        while (waiter.state != Thread.State.TIMED_WAITING) {
            assertTrue("the waiter never parked", System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10))
            Thread.yield()
        }
        val fired = System.nanoTime()
        probe.jobStarted()
        waiter.join(TimeUnit.SECONDS.toMillis(40))
        // The await's timeout is 30 s; an answer within 15 s of the event is the wake-up.
        assertTrue("await woke only at its timeout", System.nanoTime() - fired < TimeUnit.SECONDS.toNanos(15))
        assertEquals(1L, checkNotNull(answer) { "await did not answer" }.seq())
        assertEquals(JsonPrimitive(1), answer!!.at("job", "starts"))
    }

    @Test
    fun awaitNeverLosesAnEventFromManyThreads() {
        val probe = EngineProbe(boot = "b1")
        val writers = (1..8).map { thread { repeat(500) { probe.jobStarted() } } }
        var seen = 0L
        while (seen < 4_000) {
            val next = probe.await(after = seen, afterBoot = null, timeoutMillis = 10_000).seq()
            assertTrue("await answered seq $next after $seen", next > seen)
            seen = next
        }
        writers.forEach { it.join() }
        assertEquals(JsonPrimitive(4_000), probe.snapshot().at("job", "starts"))
    }

    @Test
    fun awaitTimesOutWithTheCurrentSnapshot() {
        var now = 0L
        val probe = EngineProbe(boot = "b1", nowNanos = { now.also { now += 400_000_000 } })
        probe.started("DEVICE") { "127.0.0.1:12345" }
        val s = probe.await(after = 1, afterBoot = "b1", timeoutMillis = 1_000)
        assertEquals(1L, s.seq())
        assertEquals(JsonPrimitive(1), s.at("engine", "starts"))
    }

    @Test
    fun processesHaveDistinctBoots() {
        assertNotEquals(EngineProbe().boot, EngineProbe().boot)
    }
}
