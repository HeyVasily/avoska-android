package app.avoska.probe

import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPhase
import app.avoska.engine.TransferRequest
import app.avoska.engine.TransferResult
import app.avoska.engine.TransferState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class EngineProbeTest {
    private fun JsonObject.seq() = getValue("seq").jsonPrimitive.long
    private fun JsonObject.at(group: String, key: String) = getValue(group).jsonObject.getValue(key).jsonPrimitive

    @Test
    fun everyEventAdvancesSeqAndCountsExactly() {
        val probe = EngineProbe(boot = "b1")
        assertEquals(0L, probe.snapshot().seq())
        probe.visibility(true)
        probe.started()
        probe.published("a.mkv", reused = 3, fetched = 5)
        probe.published("b.mkv", reused = 0, fetched = 1)
        probe.stopped()
        probe.started()
        probe.reconciled("f", moves = 1, auto = 2)
        probe.reconciled("f", moves = 0, auto = 0)
        probe.jobStarted()
        probe.jobStopped(reason = 10)
        probe.jobEnded(TransferResult.Failed(SyncFailure.OTHER))
        probe.transfer(TransferState(phase = TransferPhase.RUNNING, request = TransferRequest(SyncKind.SYNC)))

        val s = probe.snapshot()
        assertEquals(12L, s.seq())
        assertEquals(JsonPrimitive("b1"), s.getValue("boot"))
        assertEquals(JsonPrimitive(true), s.at("engine", "visible"))
        assertEquals(JsonPrimitive(true), s.at("engine", "running"))
        assertEquals(JsonPrimitive(2), s.at("engine", "starts"))
        assertEquals(JsonPrimitive(1), s.at("engine", "stops"))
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
    }

    @Test
    fun awaitAnswersAtOnceWhenSeqIsAlreadyPast() {
        val probe = EngineProbe(boot = "b1")
        probe.started()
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
    fun awaitWakesOnTheNextEvent() {
        val probe = EngineProbe(boot = "b1")
        val waiting = CountDownLatch(1)
        var answer: JsonObject? = null
        val waiter = thread {
            waiting.countDown()
            answer = probe.await(after = 0, afterBoot = "b1", timeoutMillis = 30_000)
        }
        waiting.await()
        probe.jobStarted()
        waiter.join(TimeUnit.SECONDS.toMillis(20))
        assertEquals(1L, checkNotNull(answer) { "await did not wake" }.seq())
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
        probe.started()
        val s = probe.await(after = 1, afterBoot = "b1", timeoutMillis = 1_000)
        assertEquals(1L, s.seq())
        assertEquals(JsonPrimitive(1), s.at("engine", "starts"))
    }

    @Test
    fun processesHaveDistinctBoots() {
        assertNotEquals(EngineProbe().boot, EngineProbe().boot)
    }
}
