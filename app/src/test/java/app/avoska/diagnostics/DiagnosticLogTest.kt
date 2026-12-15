package app.avoska.diagnostics

import androidx.work.WorkInfo
import app.avoska.Preferences
import app.avoska.engine.Connection
import app.avoska.engine.Device
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.transfer.updateInterruption
import app.avoska.ui.UiLog
import app.avoska.ui.peerChanges
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticLogTest {
    @get:Rule val folder = TemporaryFolder()

    private val empty = EngineStatus(
        thisDeviceId = "", connection = Connection.Connecting, devices = emptyList(), folders = emptyList(),
        pendingOffers = emptyList(), sync = null, failure = null, pendingBytes = 0, onDeviceBytes = 0, freeBytes = 0,
    )
    private val now = System.currentTimeMillis()

    @Before
    fun open() = DiagnosticLog.open(folder.root)

    @After
    fun forgetKnownValues() {
        DiagnosticLog.redactor = { DiagnosticRedactor.generic }
    }

    private suspend fun shown() = Diagnostics.recentEvents(empty, Preferences()).map { it.message }

    @Test
    fun navigationNeverDisplacesAFailureAndTheNewestTimeIsFirst() = runTest {
        DiagnosticLog.record(DiagnosticLog.TAG, "later", now)
        DiagnosticLog.record(DiagnosticLog.TAG, "earlier", now - 1)
        DiagnosticLog.record(DiagnosticLog.TAG, "old failure", now - Duration.ofDays(8).toMillis())
        repeat(1_000) { UiLog.info("stack settings") }
        assertEquals(listOf("later", "earlier", "old failure"), shown())
    }

    @Test
    fun valuesKnownAtTheEventNeverReachTheFileAndTheAppsWordsStay() = runTest {
        // Neither value is known any more when the log is read.
        DiagnosticLog.redactor = { DiagnosticRedactor(listOf("OLD-PEER01"), listOf("stun.example:3478")) }
        DiagnosticLog.info("Reached stun.example:3478 of old-peer01")
        DiagnosticLog.info("token=fixture-value")
        val label = "annual-family-photos-and-videos-archive"
        val offered = empty.copy(
            devices = listOf(Device("STALE", "PC", connected = false)),
            pendingOffers = listOf(FolderOffer(label, label, "ABCDEFG-HIJKLMN")),
        )
        peerChanges(offered, empty).forEach(DiagnosticLog::info)

        val expected = listOf(
            "Reached [endpoint omitted] of oldpeer…",
            "Computer [device ID omitted] removed",
            "Offer of folder $label from ABCDEFG ended",
        )
        assertEquals(expected, shown().reversed())
        val report = DiagnosticText.logs(DiagnosticLog.events(), Instant.ofEpochMilli(now - 1_000))
        assertEquals(expected, report.trimEnd().lines().map { it.substringAfter(": ") })
        val stored = File(folder.root, "events.log").readText()
        listOf("stun.example", "old-peer", "fixture-value", "STALE").forEach { assertTrue(it, it !in stored) }
    }

    @Test
    fun whatEndsAWorkerIsOnDiskWhenItReturnsUnlessItReplacedItself() = runTest {
        fun last() = File(folder.root, "events.log").readLines().last().substringAfterLast('\t')
        runCatching { DiagnosticLog.worker("automatic sync") { throw IOException("/private/path") } }
        assertEquals("Error during automatic sync: IOException", last())
        suspend fun stopped(reason: Int, replacing: Boolean) = runCatching {
            DiagnosticLog.worker("automatic sync", { updateInterruption(reason, replacing) }) { throw CancellationException() }
        }
        // Android can stop a run before its transfer, also while it looks whether to replace itself.
        stopped(WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY, replacing = true)
        assertEquals("Automatic sync interrupted: no allowed network", last())
        stopped(WorkInfo.STOP_REASON_CONSTRAINT_CHARGING, replacing = false)
        stopped(WorkInfo.STOP_REASON_CANCELLED_BY_APP, replacing = true)
        assertEquals("Automatic sync interrupted: the phone no longer charges", last())
    }

    @Test
    fun flushKeepsTheLastEventOfACancelledRun() = runTest {
        val backlog = CountDownLatch(1)
        DiagnosticLog.writer.executor.execute { backlog.await() }
        val run = launch(start = CoroutineStart.UNDISPATCHED) {
            cancel()
            DiagnosticLog.info("Automatic sync interrupted")
            DiagnosticLog.flush()
        }
        val endedEarly = run.isCompleted
        backlog.countDown()
        run.join()
        assertFalse(endedEarly)
        assertTrue(File(folder.root, "events.log").readText().endsWith("Automatic sync interrupted\n"))
    }
}
