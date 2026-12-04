package app.avoska.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TransfersTest {
    @Test
    fun downloadsAcrossFoldersAndAdoptsAlreadyPublishedFile() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.disk += ONE
        assertTrue(f.transfers.request(SYNC))
        assertEquals(TransferPhase.STARTING, f.transfers.state.value.phase)
        assertEquals(true, f.transfers.state.value.status?.starting)

        assertEquals(TransferResult.Finished(2), f.transfers.run(SYNC))
        assertEquals(listOf(listOf(ONE), listOf(TWO)), f.backend.starts)
        assertEquals(setOf(ONE, TWO), f.backend.catalogue)
        assertEquals(listOf(TWO), f.backend.fetched)
        assertEquals(listOf(SYNC), f.backend.finished)
        assertEquals(0, f.backend.holds)
        assertEquals(TransferPhase.IDLE, f.transfers.state.value.phase)
    }

    @Test
    fun pauseResumeAndStopReleaseBeforePublishingOutcomeAndSuppressUpdates() = runTest {
        val f = fixture(ONE)
        f.backend.allowCompletion = false
        f.transfers.request(SYNC)
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertTrue(f.transfers.state.value.active.contains(ONE))
        assertEquals(4L, f.transfers.state.value.status?.doneBytes)

        f.transfers.pause()
        assertEquals(TransferResult.Paused(TransferPause.USER), sync.await())
        assertEquals(listOf("cancel", "flush", "release"), f.backend.cleanup)
        assertEquals(TransferPause.USER, f.transfers.state.value.status?.pauseReason)
        assertTrue(f.transfers.resume())

        val resumed = async { f.transfers.run(SYNC) }
        runCurrent()
        f.transfers.stop()
        assertEquals(TransferResult.Stopped, resumed.await())
        assertEquals(TransferPhase.IDLE, f.transfers.state.value.phase)
        f.transfers.offerUpdates(true)
        assertEquals(0, f.host.updates)
        f.transfers.appOpened()
        f.transfers.offerUpdates(true)
        assertEquals(1, f.host.updates)
    }

    @Test
    fun disallowedNetworkPausesSyncUntilResumeAndAllowsDownloadNow() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.allowCompletion = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        f.backend.networkAllowed = false
        f.transfers.wake()
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), sync.await())
        assertFalse(f.transfers.resume())
        assertFalse(f.transfers.request(SYNC))

        f.backend.allowCompletion = true
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        assertTrue(f.transfers.request(download))
        assertEquals(TransferResult.Finished(1), f.transfers.run(download))
        assertEquals(listOf(TWO), f.backend.fetched)
        assertEquals(TransferPhase.IDLE, f.transfers.state.value.phase)
    }

    @Test
    fun goingOfflinePausesDownloadNowAndBlocksRequests() = runTest {
        val f = fixture(ONE)
        f.backend.allowCompletion = false
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ONE))
        val job = async { f.transfers.run(download) }
        runCurrent()
        f.backend.offline = true
        f.transfers.wake()
        assertEquals(TransferResult.Paused(TransferPause.OFFLINE), job.await())
        assertFalse(f.transfers.resume())
        assertFalse(f.transfers.request(download))
        f.backend.offline = false
        f.backend.allowCompletion = true
        assertTrue(f.transfers.resume())
        assertEquals(TransferResult.Finished(1), f.transfers.run(download))
    }

    @Test
    fun checksStagingBeforeStartingAndMapsDiskFullFromBridge() = runTest {
        val f = fixture(ONE)
        f.backend.available = 2
        assertEquals(TransferResult.Failed(SyncFailure.OUT_OF_SPACE), f.transfers.run(SYNC))
        assertTrue(f.backend.starts.isEmpty())

        f.backend.stage[ONE.folderId] = 8
        f.backend.terminal += TransferProgress("failed", "no-space", emptyList())
        assertEquals(TransferResult.Failed(SyncFailure.OUT_OF_SPACE), f.transfers.run(SYNC))
        assertEquals(listOf(listOf(ONE)), f.backend.starts)
        assertEquals(SyncFailure.OUT_OF_SPACE, f.transfers.state.value.failure)
    }

    @Test
    fun blocksUserRequestWhenPreviewAlreadyExceedsFreeBytes() = runTest {
        val f = fixture(ONE)
        f.backend.available = 2
        f.backend.preview = 10
        assertFalse(f.transfers.request(SYNC))
        assertEquals(SyncFailure.OUT_OF_SPACE, f.transfers.state.value.failure)
        assertTrue(f.host.scheduled.isEmpty())
    }

    @Test
    fun replansAfterIndexChangedAndBoundsAttemptsToStart() = runTest {
        val f = fixture(ONE)
        f.backend.terminal += TransferProgress("failed", "index-changed", emptyList())
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
        assertEquals(2, f.backend.starts.size)
        assertEquals(listOf(ONE), f.backend.fetched)

        val failed = fixture(TWO)
        failed.backend.startFailures = 4
        assertEquals(TransferResult.Failed(SyncFailure.OTHER), failed.transfers.run(SYNC))
        assertEquals(3, failed.backend.starts.size)
        assertEquals(0, failed.backend.holds)
    }

    @Test
    fun splitsLargeFolderIntoBoundedBatches() = runTest {
        val refs = (1..501).map { FileRef("media", "file-$it") }
        val f = fixture(*refs.toTypedArray())
        assertEquals(TransferResult.Finished(501), f.transfers.run(SYNC))
        assertEquals(listOf(500, 1), f.backend.starts.map(List<FileRef>::size))
    }

    @Test
    fun userJobPreemptsUpdateAfterItsHoldIsReleased() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.automatic += TWO
        f.backend.allowCompletion = false
        val update = async { f.transfers.run(UPDATE) }
        runCurrent()
        assertEquals(TransferResult.Busy, f.transfers.run(UPDATE))

        assertTrue(f.transfers.request(SYNC))
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(TransferResult.Stopped, update.await())
        assertEquals(1, f.backend.holds)
        assertEquals(1, f.backend.maxHolds)
        f.backend.allowCompletion = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(2), sync.await())
    }

    @Test
    fun prioritisesDownloadNowDuringSyncAndDropsDeselectedBatchMember() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.allowCompletion = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(listOf(ONE), f.backend.starts.single())

        assertTrue(f.transfers.request(TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ONE))))
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        assertTrue(f.transfers.request(download))
        runCurrent()
        assertEquals(listOf(TWO), f.backend.starts.last())
        f.backend.kept -= TWO
        f.transfers.wake()
        runCurrent()
        assertEquals(listOf(ONE), f.backend.starts.last())
        assertFalse(f.transfers.state.value.queued.contains(TWO))
        f.backend.allowCompletion = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(1), sync.await())
        assertEquals(listOf(ONE), f.backend.fetched)
    }

    @Test
    fun userJobWaitsFiveMinutesWithoutADevice() = runTest {
        val f = fixture(ONE)
        f.backend.online = false
        val ready = CompletableDeferred<Unit>()
        f.backend.ready = ready
        val job = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(true, f.transfers.state.value.status?.waitingForDevice)
        advanceTimeBy(120_000)
        ready.complete(Unit)
        advanceTimeBy(179_999)
        assertFalse(job.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(TransferResult.Failed(SyncFailure.CONNECTION_LOST), job.await())
        assertEquals(0, f.backend.holds)
    }

    @Test
    fun pauseDuringStartupCancelsReadinessWaitAndReleasesHold() = runTest {
        val f = fixture(ONE)
        val ready = CompletableDeferred<Unit>()
        f.backend.ready = ready
        f.backend.online = false
        val job = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(1, f.backend.holds)
        assertEquals(true, f.transfers.state.value.status?.waitingForDevice)
        f.transfers.pause()
        assertEquals(TransferResult.Paused(TransferPause.USER), job.await())
        assertFalse(ready.isCompleted)
        assertEquals(0, f.backend.holds)
        assertEquals(false, f.transfers.state.value.status?.waitingForDevice)
    }

    @Test
    fun systemStopMapsNetworkAndConnectionAndCancellationLetsWorkerRetry() = runTest {
        val f = fixture(ONE)
        f.backend.allowCompletion = false
        val uidt = async { f.transfers.run(SYNC) }
        runCurrent()
        f.transfers.systemStopped(SYNC, connectivity = true)
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), uidt.await())

        assertTrue(f.transfers.resume())
        val restarted = async { f.transfers.run(SYNC) }
        runCurrent()
        f.backend.online = false
        f.transfers.systemStopped(SYNC, connectivity = false)
        assertEquals(TransferResult.Failed(SyncFailure.CONNECTION_LOST), restarted.await())

        f.backend.online = true
        f.backend.automatic += ONE
        val worker = launch { f.transfers.run(UPDATE) { true } }
        runCurrent()
        worker.cancelAndJoin()
        assertEquals(TransferPause.NETWORK, f.transfers.state.value.status?.pauseReason)
        assertEquals(0, f.backend.holds)
        f.transfers.offerUpdates(true)
        assertEquals(1, f.host.updates)
        f.backend.allowCompletion = true
        assertEquals(TransferResult.Finished(1), f.transfers.run(UPDATE))
    }

    @Test
    fun schedulingFailureClearsStartingAndLateStartAfterStopDoesNotDownload() = runTest {
        val f = fixture(ONE)
        f.host.accept = false
        assertFalse(f.transfers.request(SYNC))
        assertEquals(TransferPhase.IDLE, f.transfers.state.value.phase)
        assertEquals(SyncFailure.OTHER, f.transfers.state.value.failure)

        f.host.accept = true
        assertTrue(f.transfers.request(SYNC))
        f.transfers.stop()
        assertEquals(TransferResult.Stopped, f.transfers.run(SYNC))
        assertTrue(f.backend.starts.isEmpty())
    }

    @Test
    fun explicitlyResumingPausedUpdateUsesWorkerResumeScheduling() = runTest {
        val f = fixture(ONE)
        f.backend.automatic += ONE
        f.backend.allowCompletion = false
        val update = async { f.transfers.run(UPDATE) }
        runCurrent()
        f.transfers.pause()
        assertEquals(TransferResult.Paused(TransferPause.USER), update.await())
        f.transfers.offerUpdates(true)
        assertEquals(0, f.host.updates)
        f.transfers.appOpened()
        f.transfers.offerUpdates(true)
        assertEquals(1, f.host.updates)
        assertTrue(f.transfers.resume())
        assertEquals(1, f.host.resumedUpdates)
        assertTrue(f.host.scheduled.isEmpty())
        f.backend.allowCompletion = true
        assertEquals(TransferResult.Finished(1), f.transfers.run(UPDATE))
    }

    @Test
    fun engineExitFailsAndReleasesHold() = runTest {
        val f = fixture(ONE)
        f.backend.allowCompletion = false
        val job = async { f.transfers.run(SYNC) }
        runCurrent()
        f.backend.running = false
        f.transfers.wake()
        assertEquals(TransferResult.Failed(SyncFailure.OTHER), job.await())
        assertEquals(0, f.backend.holds)
    }

    private fun TestScope.fixture(vararg refs: FileRef): Fixture {
        val backend = FakeBackend(refs.toList())
        val host = FakeHost()
        return Fixture(backend, host, Transfers(backend, host) { testScheduler.currentTime })
    }

    private data class Fixture(val backend: FakeBackend, val host: FakeHost, val transfers: Transfers)

    private class FakeHost : TransferHost {
        var accept = true
        var updates = 0
        var resumedUpdates = 0
        val scheduled = mutableListOf<TransferRequest>()
        override fun schedule(request: TransferRequest, estimatedBytes: Long): Boolean {
            scheduled += request
            return accept
        }

        override fun enqueueUpdate() {
            updates++
        }

        override fun resumeUpdate() {
            resumedUpdates++
        }
    }

    private class FakeBackend(private val refs: List<FileRef>) : TransferBackend {
        val catalogue = mutableSetOf<FileRef>()
        val disk = mutableSetOf<FileRef>()
        val automatic = mutableSetOf<FileRef>()
        val kept = refs.toMutableSet()
        val starts = mutableListOf<List<FileRef>>()
        val fetched = mutableListOf<FileRef>()
        val stage = mutableMapOf<String, Long>()
        val terminal = ArrayDeque<TransferProgress>()
        val cleanup = mutableListOf<String>()
        val finished = mutableListOf<TransferRequest>()
        var offline = false
        var networkAllowed = true
        var online = true
        var running = true
        var ready: CompletableDeferred<Unit>? = null
        var allowCompletion = true
        var preview = 0L
        var available = Long.MAX_VALUE
        var startFailures = 0
        var holds = 0
        var maxHolds = 0
        private var cancelled = false
        private var current = emptyList<FileRef>()

        override fun gate(request: TransferRequest): TransferPause? = when {
            offline -> TransferPause.OFFLINE
            !networkAllowed && request.kind != SyncKind.SINGLE_DOWNLOAD -> TransferPause.NETWORK
            else -> null
        }
        override fun freeBytes() = available
        override fun estimate(request: TransferRequest) = preview
        override fun connected() = online
        override fun alive() = running
        override fun select(ref: FileRef) { kept += ref }
        override fun isKept(ref: FileRef) = ref in kept

        override suspend fun acquire() {
            holds++
            maxHolds = maxOf(holds, maxHolds)
            ready?.await()
        }

        override suspend fun release() {
            cleanup += "release"
            holds--
        }

        override suspend fun plan(request: TransferRequest): List<TransferFile> =
            refs.filter { it in kept && it !in catalogue }.filter {
                when (request.kind) {
                    SyncKind.SYNC -> true
                    SyncKind.UPDATE -> it in automatic
                    SyncKind.SINGLE_DOWNLOAD -> it in request.refs
                }
            }.map { TransferFile(it, 10) }

        override suspend fun stagedBytes(folderId: String): Long = stage[folderId] ?: 0L

        override suspend fun start(folderId: String, names: List<String>): String {
            current = names.map { FileRef(folderId, it) }
            starts += current
            cancelled = false
            if (startFailures > 0) {
                startFailures--
                error("stale index")
            }
            return starts.size.toString()
        }

        override suspend fun progress(id: String): TransferProgress {
            if (terminal.isNotEmpty()) return terminal.removeFirst()
            if (allowCompletion && !cancelled) {
                fetched += current.filterNot { it in disk }
                disk += current
            }
            val files = current.map {
                val complete = it in disk
                TransferFileProgress(it.path, if (complete) 10 else 4, 10, complete, "hash", "time", "version")
            }
            val state = when {
                cancelled -> "cancelled"
                files.all { it.completed } -> "completed"
                else -> "running"
            }
            return TransferProgress(state, files = files)
        }

        override suspend fun cancel(id: String) {
            cleanup += "cancel"
            cancelled = true
        }

        override suspend fun complete(folderId: String, file: TransferFileProgress) {
            catalogue += FileRef(folderId, file.name)
        }

        override suspend fun flush() {
            cleanup += "flush"
        }

        override suspend fun finish(request: TransferRequest) {
            finished += request
        }
    }

    private companion object {
        val ONE = FileRef("first", "one")
        val TWO = FileRef("second", "two")
        val SYNC = TransferRequest(SyncKind.SYNC)
        val UPDATE = TransferRequest(SyncKind.UPDATE)
    }
}
