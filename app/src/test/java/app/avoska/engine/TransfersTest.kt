package app.avoska.engine

import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.LogNotice
import app.avoska.transfer.NetworkState
import app.avoska.transfer.UPDATE_BUDGET_MILLIS
import app.avoska.transfer.UpdateRun
import app.avoska.transfer.UpdateTier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class TransfersTest {
    @get:Rule val folder = TemporaryFolder()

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

    /** A kill can come at any time, and the whole catalogue is too large to write each second. */
    @Test
    fun finishedFilesAreSavedEachSecondAndTheCatalogueOnceAtTheEnd() = runTest {
        val refs = (0..<20).map { FileRef("first", "file $it") }
        val f = fixture(*refs.toTypedArray())
        for (done in 1..refs.size) {
            f.backend.terminal += TransferProgress(if (done == refs.size) "completed" else "running", files = refs.mapIndexed { n, ref ->
                TransferFileProgress(ref.path, 10, 10, n < done, "hash", "time", "version")
            })
        }
        f.transfers.request(SYNC)
        assertEquals(TransferResult.Finished(20), f.transfers.run(SYNC))
        assertEquals(refs.toSet(), f.backend.catalogue)
        assertEquals((1..20).toList(), f.backend.saves)
        assertEquals(1, f.backend.cleanup.count { it == "flush" })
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
        assertFalse(f.transfers.systemStopped(SYNC, connectivity = true))
        assertFalse(f.host.hasScheduledSync())
        assertEquals(TransferResult.Paused(TransferPause.USER), sync.await())
        assertEquals(listOf("cancel", "flush", "release"), f.backend.cleanup)
        assertEquals(TransferPause.USER, f.transfers.state.value.status?.pauseReason)
        assertTrue(f.transfers.resume())

        val resumed = async { f.transfers.run(SYNC) }
        runCurrent()
        f.transfers.stop()
        assertEquals(TransferResult.Stopped, resumed.await())
        assertEquals(TransferPhase.IDLE, f.transfers.state.value.phase)
        f.offer()
        assertEquals(0, f.host.updates)
        f.transfers.appOpened()
        f.offer()
        assertEquals(1, f.host.updates)
    }

    @Test
    fun aOneTimePermissionOutlastsPauseAndResumeAndEndsWithItsSync() = runTest {
        val f = fixture(ONE)
        f.backend.allowCompletion = false
        val allowance = OneTimeAllowance(SyncLevels())
        val follow = launch { f.transfers.state.collect(allowance::transfer) }
        val mobile = NetworkState(metered = true, roaming = false, key = "mobile")
        allowance.allow(setOf(TransferClass.LARGE), mobile.key)
        runCurrent()
        f.transfers.request(SYNC)
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        f.transfers.pause()
        sync.await()
        runCurrent()
        assertEquals(setOf(TransferClass.LARGE), allowance.override(SyncKind.SYNC, mobile)?.classes)

        assertTrue(f.transfers.resume())
        val resumed = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(setOf(TransferClass.LARGE), allowance.override(SyncKind.SYNC, mobile)?.classes)
        f.transfers.stop()
        resumed.await()
        runCurrent()
        assertEquals(null, allowance.override(SyncKind.SYNC, mobile))
        follow.cancel()
    }

    @Test
    fun networkPausedSyncResumesAfterDownloadNowWithoutANewRequest() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.allowCompletion = false
        val syncId = f.transfers.submit(SYNC)
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        f.backend.networkAllowed = false
        f.transfers.wake()
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), sync.await())
        assertFalse(f.transfers.resume())
        assertFalse(f.transfers.request(SYNC))

        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        assertTrue(f.transfers.request(download))
        assertTrue(f.host.hasScheduledSync())
        val userJob = async { f.transfers.run(download) }
        runCurrent()
        assertEquals(syncId, f.transfers.syncWaitingForNetwork.value?.id)
        f.backend.networkAllowed = true
        val retry = async { f.transfers.run(SYNC) }
        runCurrent()
        assertFalse(retry.isCompleted)
        assertEquals(download, f.transfers.state.value.request)
        assertEquals(listOf(SYNC, download), f.host.scheduled)

        f.backend.allowCompletion = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(1), userJob.await())
        assertEquals(TransferResult.Finished(1), retry.await())
        assertEquals(listOf(TWO, ONE), f.backend.fetched)
        assertEquals(1, f.backend.maxHolds)
        assertEquals(null, f.transfers.syncWaitingForNetwork.value)
        assertEquals(TransferPhase.IDLE, f.transfers.state.value.phase)
    }

    @Test
    fun downloadNowWaitsWhileNetworkPausedSyncReleasesItsHold() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.allowCompletion = false
        f.transfers.submit(SYNC)
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        val release = CompletableDeferred<Unit>()
        f.backend.releaseGate = release
        f.backend.networkAllowed = false
        f.transfers.wake()
        runCurrent()
        assertEquals(1, f.backend.holds)

        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        assertTrue(f.transfers.request(download))
        assertEquals(listOf(SYNC, download), f.host.scheduled)
        assertTrue(f.transfers.systemStopped(SYNC, connectivity = true))
        val userJob = async { f.transfers.run(download) }
        runCurrent()
        assertFalse(userJob.isCompleted)
        assertEquals(listOf(listOf(ONE)), f.backend.starts)

        f.backend.allowCompletion = true
        release.complete(Unit)
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), sync.await())
        assertEquals(TransferResult.Finished(1), userJob.await())
        assertEquals(listOf(TWO), f.backend.fetched)
        assertEquals(1, f.backend.maxHolds)
        assertEquals(SYNC, f.transfers.state.value.request)
        assertFalse(f.transfers.resume())
    }

    @Test
    fun stopWaitingSyncKeepsDownloadNowRunning() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.allowCompletion = false
        f.transfers.submit(SYNC)
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertTrue(f.transfers.systemStopped(SYNC, connectivity = true))
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), sync.await())

        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        assertTrue(f.transfers.request(download))
        val userJob = async { f.transfers.run(download) }
        runCurrent()
        f.transfers.stopSync()
        assertEquals(1, f.host.cancelledSyncs)
        assertFalse(f.host.hasScheduledSync())
        assertEquals(0, f.host.cancelledDownloads)
        assertEquals(null, f.transfers.syncWaitingForNetwork.value)
        assertEquals(download, f.transfers.state.value.request)

        f.backend.allowCompletion = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(1), userJob.await())
        assertEquals(TransferPhase.IDLE, f.transfers.state.value.phase)
    }

    @Test
    fun connectivityStopBeforeSyncStartsLeavesItsRetryEligible() = runTest {
        val f = fixture(ONE)
        val id = f.transfers.submit(SYNC)
        assertTrue(f.transfers.systemStopped(SYNC, connectivity = true))
        assertEquals(id, f.transfers.syncWaitingForNetwork.value?.id)
        assertFalse(f.transfers.resume())
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
    }

    @Test
    fun aSyncWhoseJobEndedAfterANetworkPauseNoLongerWaits() = runTest {
        val f = fixture(ONE)
        f.backend.allowCompletion = false
        assertTrue(f.transfers.request(SYNC))
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        f.backend.networkAllowed = false
        f.transfers.wake()
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), sync.await())
        f.transfers.syncEnded()
        assertEquals(null, f.transfers.syncWaitingForNetwork.value)
        assertEquals(TransferPhase.IDLE, f.transfers.state.value.phase)
        // The bar's next Download now, allowed once on this network, starts it again.
        f.backend.networkAllowed = true
        assertTrue(f.transfers.request(SYNC))
    }

    @Test
    fun undispatchedSyncWaitsOnItsOriginalJobAndDoesNotTransferOnMeteredData() = runTest {
        val f = fixture(ONE, TWO)
        val id = f.transfers.submit(SYNC)
        f.backend.networkAllowed = false
        f.transfers.wake()
        assertEquals(TransferPhase.PAUSED, f.transfers.state.value.phase)
        assertEquals(id, f.transfers.syncWaitingForNetwork.value?.id)
        assertTrue(f.host.hasScheduledSync())
        assertTrue(f.backend.starts.isEmpty())

        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        assertTrue(f.transfers.request(download))
        assertEquals(TransferResult.Finished(1), f.transfers.run(download))
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), f.transfers.run(SYNC))
        assertEquals(listOf(TWO), f.backend.fetched)
        assertTrue(f.host.hasScheduledSync())
        assertEquals(id, f.transfers.syncWaitingForNetwork.value?.id)

        f.backend.networkAllowed = true
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
        assertEquals(listOf(TWO, ONE), f.backend.fetched)
        assertEquals(listOf(SYNC, download), f.host.scheduled)
    }

    @Test
    fun syncWaitsOnlyWhileScheduledOrPausedForItsNetwork() = runTest {
        val f = fixture(ONE)
        f.backend.allowCompletion = false
        assertFalse(f.transfers.syncWaiting())
        f.transfers.submit(SYNC)
        assertTrue(f.transfers.syncWaiting())
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        // A running job keeps the constraint it runs under.
        assertFalse(f.transfers.syncWaiting())
        f.backend.networkAllowed = false
        f.transfers.wake()
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), sync.await())
        assertTrue(f.transfers.syncWaiting())

        f.backend.networkAllowed = true
        f.backend.allowCompletion = true
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
        // A finished Sync gets no replacement job, so Android does not run it again.
        assertFalse(f.transfers.syncWaiting())
    }

    @Test
    fun aNetworkPauseSaysWhetherAPassHadBegun() = runTest {
        val before = fixture(ONE)
        before.transfers.submit(SYNC)
        before.backend.networkAllowed = false
        var noPass = false
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), before.transfers.run(SYNC, noPass = { noPass = true }))
        assertTrue(noPass)

        val during = fixture(ONE)
        during.backend.allowCompletion = false
        during.transfers.submit(SYNC)
        noPass = false
        val sync = async { during.transfers.run(SYNC, noPass = { noPass = true }) }
        runCurrent()
        during.backend.networkAllowed = false
        during.transfers.wake()
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), sync.await())
        assertFalse(noPass)
    }

    @Test
    fun refusedSyncJobLeavesTheSyncPausedForTheUser() = runTest {
        val f = fixture(ONE)
        val id = f.transfers.submit(SYNC)
        f.backend.networkAllowed = false
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), f.transfers.run(SYNC))
        assertEquals(id, f.transfers.syncWaitingForNetwork.value?.id)

        f.transfers.syncNotRescheduled()
        assertFalse(f.transfers.syncWaiting())
        assertFalse(f.host.hasScheduledSync())
        assertEquals(null, f.transfers.syncWaitingForNetwork.value)
        assertEquals(listOf(TransferPause.NETWORK), f.host.syncPauses)
        assertEquals(TransferPhase.PAUSED, f.transfers.state.value.phase)
        assertEquals(id, f.transfers.state.value.status?.id)

        f.backend.networkAllowed = true
        assertTrue(f.transfers.resume())
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
    }

    @Test
    fun aRetryDispatchedBeforeTheRefusalOfAParkedSyncEndsWithoutATransfer() = runTest {
        val f = fixture(ONE)
        val id = f.transfers.submit(SYNC)
        f.backend.networkAllowed = false
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), f.transfers.run(SYNC))
        f.backend.acquired.clear()

        // Android started the parked Sync's retry; the refusal lands before its start runs.
        f.transfers.syncNotRescheduled()
        assertTrue(f.transfers.syncStartRefused())
        f.backend.networkAllowed = true
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), f.transfers.run(SYNC))
        assertTrue(f.backend.acquired.isEmpty())
        assertEquals(null, f.transfers.syncWaitingForNetwork.value)
        assertFalse(f.transfers.syncWaiting())
        assertEquals(TransferPhase.PAUSED, f.transfers.state.value.phase)
        assertEquals(id, f.transfers.state.value.status?.id)
        // A later stale start is refused too: the job service ends it without a retry and keeps
        // the refusal's notification.
        assertTrue(f.transfers.syncStartRefused())
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), f.transfers.run(SYNC))
        assertTrue(f.backend.acquired.isEmpty())

        // A resume Android refuses keeps the guard; an accepted one lifts it.
        f.host.accept = false
        assertFalse(f.transfers.resume())
        assertTrue(f.transfers.syncStartRefused())
        f.host.accept = true
        assertTrue(f.transfers.resume())
        assertFalse(f.transfers.syncStartRefused())
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
    }

    @Test
    fun stoppingAPendingDownloadNowKeepsTheRefusalOfTheSyncWaitingForIt() = runTest {
        val f = fixture(ONE, TWO)
        val id = f.transfers.submit(SYNC)
        f.backend.networkAllowed = false
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), f.transfers.run(SYNC))
        f.backend.acquired.clear()

        // A Download now is pending, and the parked Sync's retry waits for it.
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        assertTrue(f.transfers.request(download))
        val retry = async { f.transfers.run(SYNC) }
        runCurrent()
        assertFalse(retry.isCompleted)

        // Android refuses the Sync's job, then the user stops the pending download.
        f.transfers.syncNotRescheduled()
        f.backend.networkAllowed = true
        f.transfers.stop(SyncKind.SINGLE_DOWNLOAD)
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), retry.await())
        assertTrue(f.backend.acquired.isEmpty())
        assertTrue(f.transfers.syncStartRefused())
        assertEquals(TransferPhase.PAUSED, f.transfers.state.value.phase)
        assertEquals(SYNC, f.transfers.state.value.request)
        assertEquals(id, f.transfers.state.value.status?.id)

        assertTrue(f.transfers.resume())
        assertEquals(TransferResult.Finished(2), f.transfers.run(SYNC))
    }

    @Test
    fun refusedJobForAScheduledSyncCancelsItBeforeItStarts() = runTest {
        val f = fixture(ONE)
        f.transfers.submit(SYNC)
        assertTrue(f.host.hasScheduledSync())

        f.transfers.syncNotRescheduled()
        assertFalse(f.transfers.syncWaiting())
        assertFalse(f.host.hasScheduledSync())
        assertEquals(listOf(TransferPause.NETWORK), f.host.syncPauses)
        assertEquals(TransferPhase.PAUSED, f.transfers.state.value.phase)
        // A job Android started before the cancel ends without a transfer.
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), f.transfers.run(SYNC))
        assertTrue(f.backend.acquired.isEmpty())

        assertTrue(f.transfers.resume())
        assertTrue(f.host.hasScheduledSync())
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
    }

    @Test
    fun refusedJobDuringDownloadNowKeepsTheDownloadAndThenShowsTheSyncPaused() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.allowCompletion = false
        f.transfers.submit(SYNC)
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertTrue(f.transfers.systemStopped(SYNC, connectivity = true))
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), sync.await())
        val syncId = checkNotNull(f.transfers.syncWaitingForNetwork.value).id

        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        assertTrue(f.transfers.request(download))
        val downloader = async { f.transfers.run(download) }
        runCurrent()
        f.transfers.syncNotRescheduled()
        assertFalse(f.host.hasScheduledSync())
        assertEquals(listOf(TransferPause.NETWORK), f.host.syncPauses)
        // The running Download now keeps the screen and its progress.
        assertEquals(download, f.transfers.state.value.request)
        assertEquals(TransferPhase.RUNNING, f.transfers.state.value.phase)

        f.backend.allowCompletion = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(1), downloader.await())
        // Then the Sync shows paused under its ID, for the user to resume.
        assertEquals(TransferPhase.PAUSED, f.transfers.state.value.phase)
        assertEquals(SYNC, f.transfers.state.value.request)
        assertEquals(syncId, f.transfers.state.value.status?.id)

        // Another Download now does not lose the paused Sync.
        val second = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ONE))
        assertTrue(f.transfers.request(second))
        assertEquals(TransferResult.Finished(1), f.transfers.run(second))
        assertEquals(TransferPhase.PAUSED, f.transfers.state.value.phase)
        assertEquals(syncId, f.transfers.state.value.status?.id)

        // Nor does a resume that Android refuses.
        f.host.accept = false
        assertFalse(f.transfers.resume())
        assertEquals(TransferPhase.PAUSED, f.transfers.state.value.phase)
        assertEquals(SYNC, f.transfers.state.value.request)
        assertEquals(syncId, f.transfers.state.value.status?.id)

        f.host.accept = true
        assertTrue(f.transfers.resume())
        assertTrue(f.host.hasScheduledSync())
        // ONE came with the Download now runs: the resumed Sync has nothing left to fetch.
        assertEquals(TransferResult.Finished(0), f.transfers.run(SYNC))
        assertEquals(TransferPhase.IDLE, f.transfers.state.value.phase)
    }

    @Test
    fun refusalBeforeDownloadNowKeepsTheSyncPausedForAfterIt() = runTest {
        val f = fixture(ONE, TWO)
        val id = f.transfers.submit(SYNC)
        f.backend.networkAllowed = false
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), f.transfers.run(SYNC))
        f.transfers.syncNotRescheduled()
        assertEquals(TransferPhase.PAUSED, f.transfers.state.value.phase)
        assertEquals(id, f.transfers.state.value.status?.id)

        // Download now takes the screen from the paused Sync and gives it back when it ends.
        f.backend.networkAllowed = true
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        assertTrue(f.transfers.request(download))
        assertEquals(download, f.transfers.state.value.request)
        assertEquals(TransferResult.Finished(1), f.transfers.run(download))
        assertEquals(TransferPhase.PAUSED, f.transfers.state.value.phase)
        assertEquals(SYNC, f.transfers.state.value.request)
        assertEquals(id, f.transfers.state.value.status?.id)

        assertTrue(f.transfers.resume())
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
        assertEquals(TransferPhase.IDLE, f.transfers.state.value.phase)
    }

    @Test
    fun refusalWithoutAWaitingSyncChangesNothing() = runTest {
        val f = fixture(ONE)
        f.transfers.syncNotRescheduled()
        assertEquals(0, f.host.cancelledSyncs)
        assertTrue(f.host.syncPauses.isEmpty())
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
    }

    @Test
    fun aRunStoppedBeforeItsHoldCountsReleasesNothing() = runTest {
        val f = fixture(ONE)
        f.backend.beforeHold = CompletableDeferred()
        f.transfers.submit(SYNC)
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(listOf(SyncKind.SYNC), f.backend.acquired)
        f.transfers.stop()
        assertEquals(TransferResult.Stopped, sync.await())
        assertEquals(0, f.backend.holds)
        assertFalse("release" in f.backend.cleanup)

        // The next Sync takes and releases exactly its own hold.
        f.backend.beforeHold = null
        f.transfers.submit(SYNC)
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
        assertEquals(0, f.backend.holds)
        assertEquals(1, f.backend.cleanup.count { it == "release" })
    }

    @Test
    fun eachRunHoldsSyncthingForItsOwnRequest() = runTest {
        val f = fixture(ONE, TWO)
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ONE))
        assertTrue(f.transfers.request(download))
        assertEquals(TransferResult.Finished(1), f.transfers.run(download))
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
        assertEquals(listOf(SyncKind.SINGLE_DOWNLOAD, SyncKind.SYNC), f.backend.acquired)
    }

    @Test
    fun pauseAfterConnectivityStopCancelsTheSchedulerRetryAndKeepsTheManualResume() = runTest {
        val f = fixture(ONE)
        val id = f.transfers.submit(SYNC)
        assertTrue(f.transfers.systemStopped(SYNC, connectivity = true))

        f.transfers.pause(SyncKind.SYNC)
        assertFalse(f.transfers.systemStopped(SYNC, connectivity = true))
        assertFalse(f.host.hasScheduledSync())
        assertEquals(null, f.transfers.syncWaitingForNetwork.value)
        assertEquals(TransferPause.USER, f.transfers.state.value.status?.pauseReason)
        assertEquals(id, f.transfers.state.value.status?.id)
        assertEquals(listOf(TransferPause.USER), f.host.syncPauses)
        assertTrue(f.transfers.resume())
        assertEquals(id, f.transfers.state.value.status?.id)
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
    }

    @Test
    fun offlineDuringTheWaitCancelsTheJobAndUsesManualResume() = runTest {
        val f = fixture(ONE)
        val id = f.transfers.submit(SYNC)
        assertTrue(f.transfers.systemStopped(SYNC, connectivity = true))

        f.backend.offline = true
        f.transfers.wake()
        assertFalse(f.host.hasScheduledSync())
        assertEquals(null, f.transfers.syncWaitingForNetwork.value)
        assertEquals(id, f.transfers.state.value.status?.id)
        assertEquals(listOf(TransferPause.OFFLINE), f.host.syncPauses)
        assertFalse(f.transfers.resume())

        f.backend.offline = false
        assertTrue(f.transfers.resume())
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
    }

    @Test
    fun offlineDuringDownloadAlsoPublishesTheWaitingSyncsManualPause() = runTest {
        val f = fixture(ONE, TWO)
        f.transfers.submit(SYNC)
        assertTrue(f.transfers.systemStopped(SYNC, connectivity = true))
        f.backend.allowCompletion = false
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        assertTrue(f.transfers.request(download))
        val downloader = async { f.transfers.run(download) }
        runCurrent()

        f.backend.offline = true
        f.transfers.wake()
        assertFalse(f.host.hasScheduledSync())
        assertEquals(listOf(TransferPause.OFFLINE), f.host.syncPauses)
        assertEquals(TransferResult.Paused(TransferPause.OFFLINE), downloader.await())
        assertEquals(download, f.transfers.state.value.request)
    }

    @Test
    fun terminalStopWhileRetryWaitsBehindDownloadKeepsTheDownloadAndClearsTheSync() = runTest {
        val f = fixture(ONE, TWO)
        val id = f.transfers.submit(SYNC)
        assertTrue(f.transfers.systemStopped(SYNC, connectivity = true))
        f.backend.allowCompletion = false
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        assertTrue(f.transfers.request(download))
        val downloader = async { f.transfers.run(download) }
        runCurrent()
        var stopped = false
        val retry = async { f.transfers.run(SYNC, isStopped = { stopped }) }
        runCurrent()
        assertFalse(retry.isCompleted)

        stopped = true
        f.host.pendingSync = false
        assertFalse(f.transfers.systemStopped(SYNC))
        assertEquals(null, f.transfers.syncWaitingForNetwork.value)
        assertEquals(download, f.transfers.state.value.request)
        assertEquals(0, f.host.cancelledDownloads)
        f.backend.allowCompletion = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(1), downloader.await())
        assertEquals(TransferResult.Failed(SyncFailure.OTHER), retry.await())
        assertEquals(SyncFailure.OTHER, f.transfers.state.value.failure)
        assertNotEquals(id, f.transfers.submit(SYNC))
        assertEquals(null, f.transfers.state.value.failure)
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
    }

    @Test
    fun nextSyncTapReplacesTheWaitingStateWhenAndroidDroppedItsJob() = runTest {
        val f = fixture(ONE)
        val id = f.transfers.submit(SYNC)
        assertTrue(f.transfers.systemStopped(SYNC, connectivity = true))
        f.host.pendingSync = false

        val next = f.transfers.submit(SYNC)
        assertTrue(next != null)
        assertNotEquals(id, next)
        assertEquals(null, f.transfers.syncWaitingForNetwork.value)
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
    }

    @Test
    fun aTransferKeepsItsIdWhilePausedAndResumedAndATapJoiningItGetsThatId() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.allowCompletion = false
        val id = f.transfers.submit(SYNC)!!
        assertEquals(id, f.transfers.state.value.status?.id)
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(id, f.transfers.state.value.status?.id)
        assertEquals(id, f.transfers.submit(TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))))

        f.transfers.pause()
        assertEquals(TransferResult.Paused(TransferPause.USER), sync.await())
        assertTrue(f.transfers.state.value.has(id))
        assertTrue(f.transfers.resume())
        assertEquals(id, f.transfers.state.value.status?.id)
        val resumed = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(id, f.transfers.state.value.status?.id)

        f.transfers.stop()
        assertEquals(TransferResult.Stopped, resumed.await())
        assertFalse(f.transfers.state.value.has(id))
        val next = f.transfers.submit(SYNC)!!
        assertNotEquals(id, next)
    }

    @Test
    fun aSystemRestartedPausedTransferKeepsItsId() = runTest {
        val f = fixture(ONE)
        f.backend.allowCompletion = false
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ONE))
        val id = f.transfers.submit(download)!!
        val job = async { f.transfers.run(download) }
        runCurrent()
        f.backend.offline = true
        f.transfers.wake()
        assertEquals(TransferResult.Paused(TransferPause.OFFLINE), job.await())
        assertEquals(id, f.transfers.state.value.status?.id)
        f.backend.offline = false
        f.backend.allowCompletion = true
        // Android runs the job again from its extras, without a new request.
        val again = async { f.transfers.run(download) }
        runCurrent()
        assertEquals(TransferResult.Finished(1), again.await())
        assertFalse(f.transfers.state.value.has(id))
    }

    @Test
    fun aDownloadQueuedDuringNetworkPauseHasItsIdFromTheRequest() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.allowCompletion = false
        val syncId = f.transfers.submit(SYNC)!!
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        val release = CompletableDeferred<Unit>()
        f.backend.releaseGate = release
        f.backend.networkAllowed = false
        f.transfers.wake()
        runCurrent()

        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        val id = f.transfers.submit(download)!!
        assertNotEquals(syncId, id)
        // The sync still holds the job and is shown, but the download is already present.
        assertEquals(syncId, f.transfers.state.value.status?.id)
        assertTrue(f.transfers.state.value.has(id))
        assertTrue(f.transfers.systemStopped(SYNC, connectivity = true))
        val userJob = async { f.transfers.run(download) }
        runCurrent()
        assertTrue(f.transfers.state.value.has(id))

        release.complete(Unit)
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), sync.await())
        runCurrent()
        assertEquals(id, f.transfers.state.value.status?.id)
        f.backend.allowCompletion = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(1), userJob.await())
        assertFalse(f.transfers.state.value.has(id))
    }

    @Test
    fun stoppingAQueuedDownloadLeavesTheSyncRetryEligible() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.allowCompletion = false
        f.transfers.submit(SYNC)
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        val release = CompletableDeferred<Unit>()
        f.backend.releaseGate = release
        f.backend.networkAllowed = false
        f.transfers.wake()
        runCurrent()

        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        val id = f.transfers.submit(download)!!
        f.transfers.stop(download.kind)
        assertFalse(f.transfers.state.value.has(id))
        assertEquals(1, f.host.cancelledDownloads)
        assertEquals(0, f.host.cancelledSyncs)
        release.complete(Unit)
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), sync.await())
        assertFalse(f.transfers.state.value.has(id))
        assertTrue(f.host.hasScheduledSync())
        f.backend.networkAllowed = true
        f.backend.allowCompletion = true
        assertEquals(TransferResult.Finished(2), f.transfers.run(SYNC))
    }

    @Test
    fun terminalStopOverridesProvisionalNetworkPauseWhileSyncReleasesItsHold() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.allowCompletion = false
        f.transfers.submit(SYNC)
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        val release = CompletableDeferred<Unit>()
        f.backend.releaseGate = release
        f.backend.networkAllowed = false
        f.transfers.wake()
        runCurrent()
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        assertTrue(f.transfers.request(download)) // Sets the provisional network-pause instruction.
        val downloader = async { f.transfers.run(download) }
        runCurrent()

        f.host.pendingSync = false
        assertFalse(f.transfers.systemStopped(SYNC))
        release.complete(Unit)
        f.backend.allowCompletion = true
        assertEquals(TransferResult.Failed(SyncFailure.OTHER), sync.await())
        assertEquals(TransferResult.Finished(1), downloader.await())
        assertEquals(null, f.transfers.syncWaitingForNetwork.value)
        assertEquals(SyncFailure.OTHER, f.transfers.state.value.failure)
        f.backend.networkAllowed = true
        assertTrue(f.transfers.request(SYNC))
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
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
    fun connectivityStopWhileReadingStagedBytesStartsNoBatch() = runTest {
        val f = fixture(ONE)
        val staged = CompletableDeferred<Unit>()
        f.backend.stagingGate = staged
        assertTrue(f.transfers.request(SYNC))
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(1, f.backend.stagingReads)

        f.backend.networkAllowed = false
        assertTrue(f.transfers.systemStopped(SYNC, connectivity = true))
        staged.complete(Unit)

        assertEquals(TransferResult.Paused(TransferPause.NETWORK), sync.await())
        assertEquals(0, f.backend.startAttempts)
        assertTrue(f.backend.starts.isEmpty())
    }

    @Test
    fun networkLossWhileWaitingForTheStartLockStartsNoBatch() = runTest {
        val f = fixture(ONE)
        val start = CompletableDeferred<Unit>()
        f.backend.startGate = start
        assertTrue(f.transfers.request(SYNC))
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(1, f.backend.startAttempts)

        f.backend.networkAllowed = false
        start.complete(Unit)

        assertEquals(TransferResult.Paused(TransferPause.NETWORK), sync.await())
        assertTrue(f.backend.starts.isEmpty())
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
    fun automaticRunFetchesNewSelectionsFailuresAndUpdatesAlike() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.terminal += TransferProgress("failed", "other", emptyList())
        assertEquals(TransferResult.Failed(SyncFailure.OTHER), f.transfers.run(SYNC))
        // The failed files are still selected: an automatic run is offered for them.
        assertEquals(1, f.host.updates)
        assertEquals(TransferResult.Finished(2), f.transfers.run(UPDATE))
        assertEquals(setOf(ONE, TWO), f.backend.catalogue)
        assertEquals(listOf(UPDATE), f.backend.finished)
    }

    @Test
    fun downloadNowTakesOverAnAutomaticRunWhichIsOfferedAgainAfterIt() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.allowCompletion = false
        val update = async { f.transfers.run(UPDATE) }
        runCurrent()
        assertEquals(listOf(listOf(ONE)), f.backend.starts)

        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        assertTrue(f.transfers.request(download))
        val userJob = async { f.transfers.run(download) }
        runCurrent()
        assertEquals(TransferResult.Stopped, update.await())
        assertEquals(0, f.host.updates)
        f.backend.allowCompletion = true
        f.backend.stopsOnRelease = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(1), userJob.await())
        f.backend.stopsOnRelease = false
        f.backend.online = true
        assertEquals(1, f.backend.maxHolds)
        // ONE is still selected and missing: the automatic run is offered again at once, also when
        // the release stopped Syncthing because the app is closed.
        assertEquals(1, f.host.updates)
        assertEquals(TransferResult.Finished(1), f.transfers.run(UPDATE))
        assertEquals(setOf(ONE, TWO), f.backend.catalogue)
    }

    @Test
    fun aFinishedSyncOffersNothingAndAStoppedOneSuppressesAutomaticRuns() = runTest {
        val f = fixture(ONE)
        assertTrue(f.transfers.request(SYNC))
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
        assertEquals(0, f.host.updates)
        assertEquals(1, f.backend.syncs)
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ONE))
        assertTrue(f.transfers.request(download))
        assertEquals(TransferResult.Finished(0), f.transfers.run(download))
        assertEquals("one file is no sync of everything", 1, f.backend.syncs)

        val g = fixture(ONE)
        g.backend.allowCompletion = false
        assertTrue(g.transfers.request(SYNC))
        val sync = async { g.transfers.run(SYNC) }
        runCurrent()
        g.transfers.stop()
        assertEquals(TransferResult.Stopped, sync.await())
        assertEquals(0, g.host.updates)
        g.transfers.appOpened()
        g.offer()
        assertEquals(1, g.host.updates)
    }

    @Test
    fun automaticRunWaitsWhileSyncRunsAndSyncPreemptsAWaitingOne() = runTest {
        val f = fixture(ONE)
        f.backend.allowCompletion = false
        assertTrue(f.transfers.request(SYNC))
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(TransferResult.Busy, f.transfers.run(UPDATE))
        f.offer()
        assertEquals(0, f.host.updates)
        f.backend.allowCompletion = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(1), sync.await())
        assertEquals(0, f.host.updates)
    }

    @Test
    fun automaticRunWaitsUpToTwoMinutesForAComputerAndItsIndex() = runTest {
        val f = fixture(ONE)
        f.backend.online = false
        val alone = async { f.transfers.run(UPDATE) }
        advanceTimeBy(119_000)
        assertFalse(alone.isCompleted)
        advanceTimeBy(2_000)
        // Nobody connected: the run ends without reading the index, failing, or recording a sync.
        assertEquals(TransferResult.Unreachable, alone.await())
        assertEquals(0, f.backend.plans)
        assertEquals(0, f.backend.holds)
        assertTrue(f.backend.finished.isEmpty())
        assertEquals(null, f.transfers.state.value.failure)

        // The window covers a slow start of Syncthing.
        f.backend.ready = CompletableDeferred()
        val slow = async { f.transfers.run(UPDATE) }
        advanceTimeBy(121_000)
        assertEquals(TransferResult.Unreachable, slow.await())
        assertEquals(0, f.backend.holds)
        f.backend.ready = null

        // A computer connects after 30 seconds; the run plans once its index exchange is quiet.
        f.backend.indexes = false
        val start = currentTime
        val fresh = async { f.transfers.run(UPDATE) }
        advanceTimeBy(30_000)
        f.backend.online = true
        advanceTimeBy(20_000)
        assertEquals(0, f.backend.plans)
        f.backend.indexes = true
        assertEquals(TransferResult.Finished(1), fresh.await())
        assertTrue(currentTime - start in 50_000..52_000)
        assertEquals(setOf(ONE), f.backend.catalogue)

        // An index that keeps changing is used as it is once the window ends.
        val g = fixture(TWO)
        g.backend.indexes = false
        val busy = async { g.transfers.run(UPDATE) }
        advanceTimeBy(119_000)
        assertEquals(0, g.backend.plans)
        assertEquals(TransferResult.Finished(1), busy.await())
    }

    @Test
    fun anAutomaticRunTellsWhenItEndsWithoutAComputersList() = runTest {
        val f = fixture(ONE)
        var told = 0
        suspend fun run(budget: Long? = null) = f.transfers.run(UPDATE, budgetMillis = budget, noList = { told++ })
        // Refused: no computer connects.
        f.backend.online = false
        assertEquals(TransferResult.Unreachable, run())
        assertEquals(1, told)
        // Accepted without a list: known files still download.
        f.backend.online = true
        f.backend.indexes = false
        f.backend.listed = false
        assertEquals(TransferResult.Finished(1), run())
        assertEquals(setOf(ONE), f.backend.catalogue)
        assertEquals(2, told)
        // A run that goes on or waits for its network has not ended without a list.
        assertEquals(TransferResult.Continued(), run(budget = 60_000))
        f.backend.networkAllowed = false
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), run())
        f.backend.networkAllowed = true
        // A list still arriving when the window ends counts.
        f.backend.listed = true
        assertEquals(TransferResult.Finished(0), run())
        // So does one from the local pass when the internet pass finds no computer.
        f.backend.indexes = true
        f.backend.passes = listOf(Pass(SessionMode.LOCAL, ALL), Pass(SessionMode.INTERNET, ALL))
        f.backend.stopsOnRelease = true
        assertEquals(TransferResult.Unreachable, run())
        assertEquals(listOf(SessionMode.LOCAL, SessionMode.INTERNET), f.backend.modes.takeLast(2))
        assertEquals(2, told)
    }

    @Test
    fun automaticRunHandsOverAtItsBudgetKeepingItsPartsAndTheContinuationFinishes() = runTest {
        val f = fixture(ONE, TWO)
        // ONE completes; TWO then downloads until the budget ends the run.
        f.backend.onPlan = { if (ONE in f.backend.catalogue) f.backend.allowCompletion = false }
        val run = async { f.transfers.run(UPDATE, budgetMillis = 60_000) }
        advanceTimeBy(30_000)
        val status = checkNotNull(f.transfers.state.value.status)
        assertEquals(1 to 2, status.filesDone to status.fileCount)
        assertEquals(TransferResult.Continued(), run.await())
        assertTrue(currentTime in 60_000..62_000)
        assertEquals(listOf("cancel", "flush", "release"), f.backend.cleanup.takeLast(3))
        assertTrue(f.backend.discarded.isEmpty())
        // A hand-over is not a Stop: automatic runs are still offered.
        f.offer()
        assertEquals(1, f.host.updates)

        f.backend.onPlan = null
        f.backend.allowCompletion = true
        assertEquals(TransferResult.Finished(1), f.transfers.run(UPDATE, budgetMillis = 60_000))
        assertEquals(setOf(ONE, TWO), f.backend.catalogue)
    }

    @Test
    fun automaticRunFetchesReachableFoldersAndLeavesTheOthers() = runTest {
        // The computer of the first folder is away, the one of the second is connected.
        val f = fixture(ONE, TWO)
        f.backend.away += ONE.folderId
        val run = async { f.transfers.run(UPDATE, budgetMillis = 540_000) }
        advanceTimeBy(121_000)
        assertEquals(TransferResult.Finished(1), run.await())
        assertEquals(listOf(TWO), f.backend.fetched)
        // Its folder is synced, but files are left: the 12 hours without a finished sync go on.
        assertEquals(listOf(UPDATE), f.backend.finished)
        assertEquals(0, f.backend.syncs)
        // Nothing reachable is left: no new run is offered, and one that starts anyway fetches nothing.
        f.offerPending()
        assertEquals(0, f.host.updates)
        val idle = async { f.transfers.run(UPDATE) }
        advanceTimeBy(121_000)
        assertEquals(TransferResult.Unreachable, idle.await())
    }

    @Test
    fun foldersWithoutASourceDoNotKeepAnotherOneWaitingAndTheChainEnds() = runTest {
        val three = FileRef("third", "three")
        val f = fixture(ONE, TWO, three)
        f.backend.withoutSource += setOf(ONE.folderId, TWO.folderId)
        // Each folder can use its whole wait within one run.
        assertTrue(Transfers.CONNECT_WINDOW_MILLIS + Transfers.CONNECTION_TIMEOUT_MILLIS < UPDATE_BUDGET_MILLIS)
        val first = f.transfers.run(UPDATE, budgetMillis = UPDATE_BUDGET_MILLIS)
        assertEquals(TransferResult.Continued(setOf(ONE.folderId)), first)
        assertEquals("folder IDs stay out of the diagnostics export", "Continued(setAside=1)", first.toString())

        // The chain carries what it left through WorkManager, with far more folders than input data could name.
        val stalled = List(302) { FileRef("%036d".format(it), "file") }
        val g = fixture(*stalled.toTypedArray(), three)
        g.backend.withoutSource += stalled.map { it.folderId }
        var run = UpdateRun(UpdateTier.CHARGE, setAside = stalled.take(300).map { it.folderId }.toSet())
        val results = List(2) {
            run = UpdateRun.of(run.tags)
            g.transfers.run(UPDATE, budgetMillis = UPDATE_BUDGET_MILLIS, setAside = run.setAside).also { result ->
                (result as? TransferResult.Continued)?.let { run = run.copy(setAside = it.setAside) }
            }
        }
        assertEquals(TransferResult.Finished(1), results.last())
        assertEquals(listOf(three), g.backend.fetched)
        assertEquals(UpdateTier.CHARGE, run.tier)
    }

    @Test
    fun filesLeftInAConnectedFolderGetASecondTryAndTheOpenAppWaitsAsLong() = runTest {
        val f = fixture(ONE)
        f.backend.withoutSource += ONE.folderId
        // With the app closed the end of the run also ends the connection.
        f.backend.stopsOnRelease = true
        var tries = 0
        val end = suspend { f.transfers.run(UPDATE, budgetMillis = UPDATE_BUDGET_MILLIS, leftReachable = { tries++ }) }
        assertEquals(TransferResult.Unreachable, end())
        assertEquals(1, tries)
        // The app opens, and a list refresh does not try the same folder again at once.
        f.backend.online = true
        f.offerPending()
        assertEquals(0, f.host.updates)
        advanceTimeBy(Transfers.FRUITLESS_MILLIS)
        f.offerPending()
        assertEquals(1, f.host.updates)

        // More is selected meanwhile: that is offered at once.
        f.backend.stopsOnRelease = false
        assertEquals(TransferResult.Unreachable, end())
        f.transfers.selected()
        f.offerPending()
        assertEquals(2, f.host.updates)

        // Nobody connected: a connection starts the next run, not the clock.
        f.backend.online = false
        tries = 0
        assertEquals(TransferResult.Unreachable, end())
        assertEquals(0, tries)
    }

    @Test
    fun aBatchWhoseComputerLeavesGivesWayToAReachableFolder() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.allowCompletion = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(listOf(listOf(ONE)), f.backend.starts)
        f.backend.away += ONE.folderId
        f.backend.allowCompletion = true
        advanceTimeBy(2_000)
        assertEquals(listOf(TWO), f.backend.fetched)
        assertEquals(true, f.transfers.state.value.status?.waitingForDevice)
        f.backend.away -= ONE.folderId
        assertEquals(TransferResult.Finished(2), sync.await())
    }

    @Test
    fun turningBackgroundSyncOffDropsAWaitingRunAndOffersWhatTheOpenAppMayFetch() = runTest {
        val f = fixture(ONE)
        f.backend.networkAllowed = false
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), f.transfers.run(UPDATE))
        f.transfers.backgroundCancelled()
        assertEquals(TransferPhase.IDLE, f.transfers.state.value.phase)
        assertEquals(1, f.host.updates)

        // A running one is cancelled by WorkManager, and its files are offered the same way.
        val g = fixture(ONE)
        g.backend.allowCompletion = false
        val run = async { g.transfers.run(UPDATE) }
        runCurrent()
        run.cancelAndJoin()
        assertEquals(1, g.host.updates)
    }

    @Test
    fun anEmptyPlanFromAFailedReadIsReadAgainBeforeTheRunEnds() = runTest {
        val f = fixture(ONE)
        f.backend.kept.clear()
        f.backend.indexRead = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertFalse(sync.isCompleted)
        // The next read works and finds an edited file.
        f.backend.indexRead = true
        f.backend.kept += ONE
        assertEquals(TransferResult.Finished(1), sync.await())
    }

    @Test
    fun syncEndsAnAutomaticRunInItsConnectWindow() = runTest {
        val f = fixture(ONE)
        f.backend.online = false
        val waiting = async { f.transfers.run(UPDATE) }
        advanceTimeBy(10_000)
        assertTrue(f.transfers.request(SYNC))
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(TransferResult.Stopped, waiting.await())
        f.backend.online = true
        assertEquals(TransferResult.Finished(1), sync.await())
    }

    @Test
    fun syncRefusedForSpaceDuringAnAutomaticRunShowsOutOfSpaceAfterIt() = runTest {
        val f = fixture(ONE)
        f.backend.allowCompletion = false
        val update = async { f.transfers.run(UPDATE) }
        runCurrent()
        f.backend.preview = 100
        f.backend.available = 50
        assertFalse(f.transfers.request(SYNC))
        assertEquals(TransferPhase.RUNNING, f.transfers.state.value.phase)
        // WorkManager stops the automatic run for low storage.
        update.cancelAndJoin()
        assertEquals(TransferPhase.IDLE, f.transfers.state.value.phase)
        assertEquals(SyncFailure.OUT_OF_SPACE, f.transfers.state.value.failure)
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
        f.transfers.selectionChanged()
        f.transfers.wake()
        runCurrent()
        assertEquals(0, f.host.cancelledDownloads)
        assertEquals(listOf(ONE), f.backend.starts.last())
        assertFalse(f.transfers.state.value.queued.contains(TWO))
        f.backend.allowCompletion = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(1), sync.await())
        assertEquals(listOf(ONE), f.backend.fetched)
    }

    @Test
    fun userJobWaitsTenMinutesWithoutADevice() = runTest {
        for (request in listOf(SYNC, TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ONE)))) {
            val f = fixture(ONE)
            f.backend.online = false
            val ready = CompletableDeferred<Unit>()
            f.backend.ready = ready
            val job = async { f.transfers.run(request) }
            runCurrent()
            assertEquals(true, f.transfers.state.value.status?.waitingForDevice)
            advanceTimeBy(120_000)
            ready.complete(Unit)
            advanceTimeBy(479_999)
            assertFalse(job.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(TransferResult.Failed(SyncFailure.CONNECTION_LOST), job.await())
            assertEquals(0, f.backend.holds)
        }
    }

    @Test
    fun anAutomaticRunWaitsFiveMinutesForALostComputer() = runTest {
        val f = fixture(ONE)
        f.backend.allowCompletion = false
        val run = async { f.transfers.run(UPDATE, budgetMillis = UPDATE_BUDGET_MILLIS) }
        runCurrent()
        assertEquals(listOf(listOf(ONE)), f.backend.starts)
        f.backend.online = false
        advanceTimeBy(Transfers.CONNECTION_TIMEOUT_MILLIS - 1_000)
        assertFalse(run.isCompleted)
        advanceTimeBy(3_000)
        assertEquals(TransferResult.Failed(SyncFailure.CONNECTION_LOST), run.await())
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
        f.transfers.submit(SYNC)
        val uidt = async { f.transfers.run(SYNC) }
        runCurrent()
        f.transfers.systemStopped(SYNC, connectivity = true)
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), uidt.await())

        assertFalse(f.transfers.resume())
        val restarted = async { f.transfers.run(SYNC) }
        runCurrent()
        f.backend.online = false
        f.transfers.systemStopped(SYNC, connectivity = false)
        assertEquals(TransferResult.Failed(SyncFailure.CONNECTION_LOST), restarted.await())
        // Without a computer nothing is offered; the next connection offers the file.
        assertEquals(0, f.host.updates)

        f.backend.online = true
        val worker = launch { f.transfers.run(UPDATE, stoppedForConnectivity = { true }) }
        runCurrent()
        worker.cancelAndJoin()
        assertEquals(TransferPause.NETWORK, f.transfers.state.value.status?.pauseReason)
        assertEquals(0, f.backend.holds)
        // The stopped run leaves its file to the offer of the open app.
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
        assertEquals(SyncFailure.REFUSED, f.transfers.state.value.failure)

        f.host.accept = true
        assertTrue(f.transfers.request(SYNC))
        f.transfers.stop()
        assertEquals(TransferResult.Stopped, f.transfers.run(SYNC))
        assertTrue(f.backend.starts.isEmpty())
    }

    @Test
    fun stopAndPauseHoldAutomaticRunsBackInALaterProcessToo() = runTest {
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ONE))
        for (request in listOf(UPDATE, SYNC, download)) for (pause in listOf(false, true)) {
            val holds = FakeHolds()
            val f = fixture(ONE, holds = holds)
            f.backend.allowCompletion = false
            if (request != UPDATE) assertTrue(f.transfers.request(request))
            val run = async { f.transfers.run(request) }
            runCurrent()
            val command = { if (pause) f.transfers.pause() else f.transfers.stop() }
            // A command that cannot be saved is refused, and the transfer goes on.
            holds.writable = false
            assertFalse(command())
            runCurrent()
            assertEquals(TransferPhase.RUNNING, f.transfers.state.value.phase)
            holds.writable = true
            assertTrue(command())
            assertEquals("one write", 1, holds.writes)

            // The process ends before the run cleaned up, and Android starts its work again in a new one.
            val later = fixture(ONE, holds = holds, host = FakeHost().apply { pendingDownload = request == download })
            // Cancelled at once: the app opening, a due period or another transfer can lift the hold
            // before Android starts the job.
            assertFalse(later.host.pendingDownload)
            if (request == download) {
                // A start that Android sent before the cancel can also arrive once the hold is lifted.
                val late = fixture(ONE, holds = FakeHolds().apply { current = holds.current }, host = FakeHost().apply { pendingDownload = true })
                if (pause) {
                    assertTrue(late.transfers.request(SYNC))
                    assertEquals(TransferResult.Finished(1), late.transfers.run(SYNC))
                } else late.transfers.appOpened()
                val runs = late.backend.acquired.size
                assertEquals(TransferResult.Stopped, late.transfers.run(download, attempt = "earlier process"))
                // Resume of the same file does not let it in either: only the job of that request runs.
                late.backend.catalogue.clear()
                assertTrue(late.transfers.request(download))
                assertEquals(TransferResult.Stopped, late.transfers.run(download, attempt = "earlier process"))
                assertEquals(runs, late.backend.acquired.size)
                assertEquals(TransferResult.Finished(1), late.transfers.run(download, attempt = checkNotNull(late.host.attempt)))
            }
            val refused = if (pause && request != UPDATE) TransferResult.Paused(TransferPause.USER) else TransferResult.Stopped
            assertEquals(refused, later.transfers.run(request))
            assertEquals(TransferResult.Stopped, later.transfers.run(UPDATE))
            later.offer()
            assertEquals(0, later.host.updates)
            // A due period lifts a Stop. Only Resume continues what the user paused.
            later.transfers.backgroundRunDue()
            if (pause) {
                assertEquals(TransferResult.Stopped, later.transfers.run(UPDATE))
                assertEquals(TransferPause.USER, later.transfers.state.value.status?.pauseReason)
                holds.writable = false
                assertFalse(later.transfers.resume())
                assertEquals(TransferPhase.PAUSED, later.transfers.state.value.phase)
                holds.writable = true
                assertTrue(later.transfers.resume())
            }
            assertTrue(later.backend.acquired.isEmpty())
            assertEquals(TransferResult.Finished(1), later.transfers.run(if (pause) request else UPDATE))
            run.await()
        }

        // The stop of an earlier process's job can come after a request for the same file, while
        // both wait for an automatic run to end: it ends that job alone.
        val busy = fixture(ONE)
        busy.backend.allowCompletion = false
        val release = CompletableDeferred<Unit>()
        busy.backend.releaseGate = release
        val update = async { busy.transfers.run(UPDATE) }
        runCurrent()
        var stopped = false
        val old = async { busy.transfers.run(download, attempt = "earlier process", isStopped = { stopped }) }
        runCurrent()
        assertTrue(busy.transfers.request(download))
        stopped = true
        assertFalse(busy.transfers.systemStopped(download, cancelledByApp = true, attempt = "earlier process"))
        val next = async { busy.transfers.run(download, attempt = checkNotNull(busy.host.attempt)) }
        runCurrent()
        busy.backend.allowCompletion = true
        release.complete(Unit)
        assertEquals(TransferResult.Stopped, old.await())
        assertEquals(TransferResult.Finished(1), next.await())
        update.await()

        // Between a run and its continuation nothing is shown, and Stop holds the continuation back.
        val f = fixture(ONE)
        f.backend.allowCompletion = false
        assertEquals(TransferResult.Continued(), f.transfers.run(UPDATE, budgetMillis = 60_000))
        f.transfers.stop(SyncKind.UPDATE)
        assertEquals(TransferResult.Stopped, f.transfers.run(UPDATE))
    }

    @Test
    fun stoppingNetworkPausedUpdateCancelsItsWorkerWithoutTouchingSync() = runTest {
        val f = fixture(ONE)
        f.backend.networkAllowed = false
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), f.transfers.run(UPDATE))
        f.offer()
        assertTrue(f.host.pendingUpdate)
        f.transfers.stop(SyncKind.UPDATE)
        assertFalse(f.host.pendingUpdate)
        assertEquals(0, f.host.cancelledSyncs)
        assertEquals(TransferPhase.IDLE, f.transfers.state.value.phase)
    }

    @Test
    fun syncAndDownloadNowCanReplaceAResumedUpdateWaitingForConstraints() = runTest {
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ONE))
        for (request in listOf(SYNC, download)) {
            val f = fixture(ONE)
            f.resumeUpdateWithoutStartingWorker()

            assertTrue(f.transfers.request(request))
            assertEquals(TransferResult.Busy, f.transfers.run(UPDATE))
            assertEquals(request, f.transfers.state.value.request)
            assertEquals(TransferResult.Finished(1), f.transfers.run(request))
        }
    }

    @Test
    fun switchingUpdatesOffClearsPendingResumeAndRejectsLateWorker() = runTest {
        val f = fixture(ONE)
        f.resumeUpdateWithoutStartingWorker()
        f.transfers.setUpdatesEnabled(false)

        assertEquals(TransferPhase.IDLE, f.transfers.state.value.phase)
        assertEquals(TransferResult.Stopped, f.transfers.run(UPDATE))
        assertTrue(f.backend.fetched.isEmpty())
        f.offer()
        assertEquals(0, f.host.updates)

        // Allowed again: what waits is offered at once.
        f.transfers.setUpdatesEnabled(true)
        assertEquals(1, f.host.updates)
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

    @Test
    fun restartedOrResumedDownloadNowKeepsAnExplicitDeselect() = runTest {
        val f = fixture(ONE)
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ONE))
        f.backend.kept -= ONE
        // Android restarts the job from its extras after the user deselected the file.
        assertEquals(TransferResult.Stopped, f.transfers.run(download))
        assertFalse(ONE in f.backend.kept)
        assertTrue(f.backend.starts.isEmpty())
        f.backend.offline = true
        assertEquals(TransferResult.Stopped, f.transfers.run(download))

        f.backend.kept += ONE
        assertEquals(TransferResult.Paused(TransferPause.OFFLINE), f.transfers.run(download))
        f.backend.kept -= ONE
        f.backend.offline = false
        assertTrue(f.transfers.resume())
        assertFalse(ONE in f.backend.kept)
        assertEquals(TransferResult.Stopped, f.transfers.run(download))
        assertTrue(f.backend.starts.isEmpty())
    }

    @Test
    fun deselectingABatchMemberDiscardsItsPartAfterTheCancel() = runTest {
        val first = FileRef("media", "a")
        val second = FileRef("media", "b")
        val f = fixture(first, second)
        f.backend.allowCompletion = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(listOf(listOf(first, second)), f.backend.starts)

        f.backend.kept -= second
        f.transfers.wake()
        runCurrent()
        assertEquals(listOf("cancel"), f.backend.cleanup)
        assertEquals(listOf("media"), f.backend.discarded)
        assertEquals(listOf(first), f.backend.starts.last())
        assertEquals(10L, f.transfers.state.value.status?.totalBytes)
        f.backend.allowCompletion = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(1), sync.await())
    }

    @Test
    fun deselectingTheWholeActivePlanFinishesWhileThePeerIsAway() = runTest {
        val ref = FileRef("media", "a")
        val f = fixture(ref)
        f.backend.allowCompletion = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(listOf(listOf(ref)), f.backend.starts)

        f.backend.online = false
        f.backend.kept.clear()
        f.transfers.wake()
        runCurrent()

        assertTrue(sync.isCompleted)
        assertEquals(TransferResult.Finished(0), sync.await())
        assertEquals(listOf("media"), f.backend.discarded)
        assertEquals(listOf(SYNC), f.backend.finished)
        assertEquals(0, f.backend.holds)
    }

    @Test
    fun deselectingOneActiveFileStillWaitsForThePeerForRemainingWork() = runTest {
        val first = FileRef("media", "a")
        val second = FileRef("media", "b")
        val f = fixture(first, second)
        f.backend.allowCompletion = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()

        f.backend.online = false
        f.backend.kept -= first
        f.transfers.wake()
        runCurrent()
        assertFalse(sync.isCompleted)
        assertEquals(listOf("media"), f.backend.discarded)

        f.backend.online = true
        f.backend.allowCompletion = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(1), sync.await())
        assertEquals(listOf(second), f.backend.fetched)
    }

    @Test
    fun deselectingTheRemainingKnownWorkFinishesAfterTheBatchWasCancelledOffline() = runTest {
        val first = FileRef("media", "a")
        val second = FileRef("media", "b")
        val f = fixture(first, second)
        f.backend.allowCompletion = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()

        f.backend.online = false
        f.backend.kept -= first
        f.transfers.wake()
        runCurrent()
        assertFalse(sync.isCompleted)

        f.backend.kept -= second
        f.transfers.wake()
        runCurrent()
        assertTrue(sync.isCompleted)
        assertEquals(TransferResult.Finished(0), sync.await())
        assertEquals(0, f.backend.holds)
    }

    @Test
    fun offlineDeselectKeepsWorkSelectedAfterTheBatchStarted() = runTest {
        val first = FileRef("media", "a")
        val second = FileRef("media", "b")
        val f = fixture(first, second)
        f.backend.kept -= second
        f.backend.allowCompletion = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(listOf(listOf(first)), f.backend.starts)

        f.backend.kept += second
        f.transfers.wake()
        runCurrent()
        assertEquals(listOf(listOf(first)), f.backend.starts)
        f.backend.online = false
        f.backend.kept -= first
        f.transfers.wake()
        runCurrent()

        assertFalse(sync.isCompleted)
        assertEquals(1, f.backend.holds)
        assertTrue(f.backend.finished.isEmpty())
        f.backend.online = true
        f.backend.allowCompletion = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(1), sync.await())
        assertEquals(listOf(second), f.backend.fetched)
    }

    @Test
    fun offlineDeselectKeepsAReselectedFileWhoseCopyWasRemoved() = runTest {
        val first = FileRef("media", "a")
        val second = FileRef("media", "b")
        val f = fixture(first, second)
        f.backend.allowCompletion = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(listOf(listOf(first, second)), f.backend.starts)

        f.backend.disk += first
        f.transfers.wake()
        runCurrent()
        assertTrue(first in f.backend.catalogue)

        f.backend.online = false
        f.backend.kept -= first
        f.backend.disk -= first
        f.backend.catalogue -= first
        f.backend.kept += first
        f.backend.kept -= second
        f.transfers.wake()
        runCurrent()
        assertFalse(sync.isCompleted)
        assertEquals(1, f.backend.holds)

        f.backend.online = true
        f.backend.allowCompletion = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(2), sync.await())
        assertEquals(listOf(first), f.backend.fetched)
    }

    @Test
    fun offlineDeselectFinishesAfterAJoinedDownloadChangesPriorities() = runTest {
        for (deselectAtMillis in listOf(0L, 1_000L)) {
            val first = FileRef("media", "a")
            val second = FileRef("media", "b")
            val f = fixture(first, second)
            f.backend.allowCompletion = false
            val sync = async { f.transfers.run(SYNC) }
            runCurrent()

            f.backend.online = false
            assertTrue(f.transfers.request(TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(second))))
            runCurrent()
            assertFalse(sync.isCompleted)
            assertEquals(listOf("cancel"), f.backend.cleanup)

            val plans = f.backend.plans
            // At one second the poll is due, but advanceTimeBy leaves its callback queued.
            advanceTimeBy(deselectAtMillis)
            f.backend.kept.clear()
            f.transfers.wake()
            runCurrent()
            assertEquals("plan reads after a deselect at ${deselectAtMillis}ms", plans + 1, f.backend.plans)
            assertTrue(sync.isCompleted)
            assertEquals(TransferResult.Finished(0), sync.await())
            assertEquals(0, f.backend.holds)
            assertEquals(listOf(SYNC), f.backend.finished)
            assertEquals(listOf(listOf(first, second)), f.backend.starts)
        }
    }

    @Test
    fun anUnreadOfflineIndexWaitsUntilTimeoutOrAFreshRead() = runTest {
        for (readAgain in listOf(false, true)) {
            val f = fixture(ONE)
            f.backend.allowCompletion = false
            val sync = async { f.transfers.run(SYNC) }
            runCurrent()

            f.backend.online = false
            f.backend.indexRead = false
            f.backend.kept.clear()
            f.transfers.wake()
            runCurrent()
            assertFalse(sync.isCompleted)
            assertEquals(1, f.backend.holds)
            assertTrue(f.backend.finished.isEmpty())

            if (readAgain) {
                f.backend.indexRead = true
                f.transfers.wake()
                runCurrent()
                assertTrue(sync.isCompleted)
                assertEquals(TransferResult.Finished(0), sync.await())
            } else {
                advanceTimeBy(599_999)
                assertFalse(sync.isCompleted)
                advanceTimeBy(1)
                runCurrent()
                assertEquals(TransferResult.Failed(SyncFailure.CONNECTION_LOST), sync.await())
            }
            assertEquals(0, f.backend.holds)
        }
    }

    @Test
    fun connectionPollingReadsThePlanAgainOnlyWhenWoken() = runTest {
        val f = fixture(ONE)
        f.backend.online = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        val reads = f.backend.plans
        assertEquals(1, reads)

        advanceTimeBy(240_000)
        runCurrent()
        assertFalse(sync.isCompleted)
        assertEquals(reads, f.backend.plans)
        f.transfers.wake()
        runCurrent()
        assertEquals(reads + 1, f.backend.plans)
        f.transfers.stop()
        assertEquals(TransferResult.Stopped, sync.await())
    }

    @Test
    fun aSelectionDuringTheEmptyPlanReadPreventsCompletion() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.kept -= TWO
        f.backend.allowCompletion = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()

        f.backend.online = false
        f.backend.kept -= ONE
        f.backend.onPlan = {
            f.backend.onPlan = null
            f.backend.kept += TWO
            f.transfers.wake()
        }
        f.transfers.wake()
        runCurrent()
        assertFalse(sync.isCompleted)
        assertTrue(f.backend.finished.isEmpty())

        f.backend.online = true
        f.backend.allowCompletion = true
        f.transfers.wake()
        assertEquals(TransferResult.Finished(1), sync.await())
        assertEquals(listOf(TWO), f.backend.fetched)
    }

    @Test
    fun aDownloadCannotJoinWhileTheClosedSyncFinishes() = runTest {
        val f = fixture(TWO)
        f.backend.kept.clear()
        f.backend.onFinish = {
            assertFalse(f.transfers.request(TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))))
        }

        assertEquals(TransferResult.Finished(0), f.transfers.run(SYNC))
        assertEquals(listOf(SYNC), f.backend.finished)
        assertTrue(f.backend.kept.isEmpty())
        assertEquals(0, f.backend.holds)
    }

    @Test
    fun aDownloadCanBeScheduledWhileAClosedUpdateReleasesItsHold() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.kept -= TWO
        val release = CompletableDeferred<Unit>()
        f.backend.releaseGate = release
        val update = async { f.transfers.run(UPDATE) }
        runCurrent()

        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        val userJob = try {
            assertEquals(listOf(UPDATE), f.backend.finished)
            assertEquals(1, f.backend.holds)
            assertFalse(update.isCompleted)
            val id = checkNotNull(f.transfers.submit(download))
            assertEquals(listOf(download), f.host.scheduled)
            assertTrue(f.transfers.state.value.has(id))
            async { f.transfers.run(download) }.also {
                runCurrent()
                assertFalse(it.isCompleted)
                assertEquals(listOf(listOf(ONE)), f.backend.starts)
            }
        } finally {
            release.complete(Unit)
        }
        assertEquals(TransferResult.Finished(1), update.await())
        assertEquals(TransferResult.Finished(1), userJob.await())
        assertEquals(listOf(ONE, TWO), f.backend.fetched)
        assertEquals(0, f.backend.holds)
    }

    @Test
    fun restartingSyncWithNothingSelectedFinishesWithoutAConnection() = runTest {
        val f = fixture(ONE)
        f.backend.kept.clear()
        f.backend.online = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()

        assertTrue(sync.isCompleted)
        assertEquals(TransferResult.Finished(0), sync.await())
        assertEquals(listOf(SYNC), f.backend.finished)
        assertTrue(f.backend.starts.isEmpty())
        assertEquals(0, f.backend.holds)
    }

    @Test
    fun aFileDeselectedJustBeforeItCompletesIsNotCounted() = runTest {
        val f = fixture(ONE)
        f.backend.allowCompletion = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        // The bridge publishes the file in the instant between the deselect and the cancel.
        f.backend.kept -= ONE
        f.backend.disk += ONE
        f.transfers.wake()
        assertEquals(TransferResult.Finished(0), sync.await())
        assertTrue(f.backend.catalogue.isEmpty())
        assertFalse(ONE in f.backend.disk)
    }

    @Test
    fun deselectingDuringPauseCleanupCommitsStoppedAndLeavesNoResume() = runTest {
        val f = fixture(ONE, TWO)
        val release = CompletableDeferred<Unit>()
        f.backend.releaseGate = release
        f.backend.allowCompletion = false
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ONE))
        val id = checkNotNull(f.transfers.submit(download))
        val job = async { f.transfers.run(download) }
        try {
            runCurrent()
            f.transfers.pause()
            runCurrent()
            assertEquals(listOf("cancel", "flush"), f.backend.cleanup)
            assertEquals(1, f.backend.holds)
            assertEquals(TransferPhase.RUNNING, f.transfers.state.value.phase)

            f.backend.kept -= ONE
            f.transfers.selectionChanged()
            runCurrent()
            assertFalse(job.isCompleted)
        } finally {
            release.complete(Unit)
        }
        assertEquals(TransferResult.Stopped, job.await())
        assertEquals(TransferState(), f.transfers.state.value)
        assertFalse(f.transfers.state.value.has(id))
        assertEquals(0, f.backend.holds)
        assertFalse(f.transfers.resume())
        assertEquals(setOf(TWO), f.backend.kept)
    }

    @Test
    fun deselectingADispatchedDownloadEndsItsWaitForThePreviousJob() = runTest {
        val f = fixture(ONE, TWO)
        val release = CompletableDeferred<Unit>()
        f.backend.releaseGate = release
        f.backend.allowCompletion = false
        val sync = async { f.transfers.run(SYNC) }
        try {
            runCurrent()
            f.backend.networkAllowed = false
            f.transfers.wake()
            runCurrent()
            val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
            assertTrue(f.transfers.request(download))
            val job = async { f.transfers.run(download) }
            runCurrent()
            assertFalse(job.isCompleted)

            f.backend.kept -= TWO
            f.transfers.selectionChanged()
            runCurrent()
            assertTrue(job.isCompleted)
            assertEquals(TransferResult.Stopped, job.await())
            assertFalse(sync.isCompleted)
            assertEquals(SYNC, f.transfers.state.value.request)
            assertEquals(1, f.backend.holds)
        } finally {
            release.complete(Unit)
        }
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), sync.await())
        assertEquals(0, f.backend.holds)
    }

    private enum class DownloadStage {
        QUEUED, ACQUIRING, PLANNING, CHECKING_SPACE, FETCHING, WAITING_FOR_INDEX, FINISHING, PAUSED,
    }

    @Test
    fun deselectingASingleDownloadEndsItAtEveryStage() = runTest {
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ONE))
        val next = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        for (stage in DownloadStage.entries) {
            val f = fixture(ONE, TWO)
            f.backend.allowCompletion = false
            val id = checkNotNull(f.transfers.submit(download))
            when (stage) {
                DownloadStage.QUEUED, DownloadStage.FETCHING -> Unit
                DownloadStage.ACQUIRING -> f.backend.ready = CompletableDeferred()
                DownloadStage.PLANNING -> f.backend.planGate = CompletableDeferred()
                DownloadStage.CHECKING_SPACE -> f.backend.stagingGate = CompletableDeferred()
                DownloadStage.FINISHING -> {
                    f.backend.catalogue += ONE
                    f.backend.finishGate = CompletableDeferred()
                }
                DownloadStage.WAITING_FOR_INDEX -> {
                    f.backend.online = false
                    f.backend.indexRead = false
                    f.backend.catalogue += ONE
                }
                DownloadStage.PAUSED -> f.backend.offline = true
            }
            val job = if (stage == DownloadStage.QUEUED) null else async { f.transfers.run(download) }
            runCurrent()
            when (stage) {
                DownloadStage.QUEUED -> assertEquals(TransferPhase.STARTING, f.transfers.state.value.phase)
                DownloadStage.ACQUIRING -> {
                    assertEquals(TransferPhase.RUNNING, f.transfers.state.value.phase)
                    assertEquals(1, f.backend.holds)
                    assertEquals(0, f.backend.plans)
                }
                DownloadStage.PLANNING -> {
                    assertEquals(1, f.backend.plans)
                    assertTrue(f.backend.starts.isEmpty())
                }
                DownloadStage.CHECKING_SPACE -> {
                    assertEquals(1, f.backend.stagingReads)
                    assertTrue(f.backend.starts.isEmpty())
                }
                DownloadStage.FETCHING -> assertEquals(listOf(listOf(ONE)), f.backend.starts)
                DownloadStage.FINISHING -> assertEquals(listOf(download), f.backend.finished)
                DownloadStage.WAITING_FOR_INDEX -> {
                    assertEquals(true, f.transfers.state.value.status?.waitingForDevice)
                    assertEquals(1, f.backend.plans)
                }
                DownloadStage.PAUSED -> assertEquals(TransferResult.Paused(TransferPause.OFFLINE), job!!.await())
            }

            f.backend.kept -= ONE
            f.transfers.selectionChanged()
            runCurrent()

            assertEquals(stage.name, TransferPhase.IDLE, f.transfers.state.value.phase)
            assertFalse(stage.name, f.transfers.state.value.has(id))
            assertEquals(stage.name, 0, f.backend.holds)
            assertEquals(stage.name, null, f.transfers.state.value.failure)
            assertEquals(if (stage == DownloadStage.QUEUED) 1 else 0, f.host.cancelledDownloads)
            if (stage != DownloadStage.QUEUED && stage != DownloadStage.PAUSED) {
                assertEquals(TransferResult.Stopped, job!!.await())
            }
            if (stage == DownloadStage.FETCHING) {
                assertEquals(listOf(listOf(ONE)), f.backend.starts)
                assertEquals(listOf(ONE.folderId), f.backend.discarded)
                assertTrue(f.backend.fetched.isEmpty())
            } else {
                assertTrue(stage.name, f.backend.starts.isEmpty())
            }
            f.backend.offline = false
            assertTrue(stage.name, f.transfers.request(next))
            for (gate in listOfNotNull(f.backend.ready, f.backend.planGate, f.backend.stagingGate, f.backend.finishGate)) {
                assertFalse(stage.name, gate.isCompleted)
            }
            if (stage == DownloadStage.QUEUED) {
                assertEquals(TransferResult.Stopped, f.transfers.run(download))
                assertEquals(next, f.transfers.state.value.request)
            }
        }
    }

    @Test
    fun failedAutomaticRunsAreLoggedWithTheirReason() = runTest {
        DiagnosticLog.open(folder.root)
        val f = fixture(ONE)
        f.backend.startFailures = 3
        assertEquals(TransferResult.Failed(SyncFailure.OTHER), f.transfers.run(UPDATE))
        f.backend.online = false
        assertEquals(TransferResult.Unreachable, f.transfers.run(UPDATE))
        f.backend.online = true
        f.backend.available = 1
        assertEquals(TransferResult.Failed(SyncFailure.OUT_OF_SPACE), f.transfers.run(UPDATE))
        f.backend.available = Long.MAX_VALUE
        for ((reason, failure) in listOf("peers-failed" to SyncFailure.NOT_SENT, "storage-error" to SyncFailure.STORAGE)) {
            f.backend.terminal += TransferProgress("failed", reason, emptyList())
            assertEquals(TransferResult.Failed(failure), f.transfers.run(UPDATE))
            assertEquals(failure, f.transfers.state.value.failure)
        }
        f.backend.indexRead = false
        f.backend.catalogue += ONE
        assertEquals(TransferResult.Failed(SyncFailure.LIST_UNREAD), f.transfers.run(UPDATE))
        assertTrue(f.transfers.request(SYNC))
        // WorkManager tries a deferred run again and again: one entry.
        repeat(2) { assertEquals(TransferResult.Busy, f.transfers.run(UPDATE)) }
        assertEquals(
            listOf(
                "Automatic sync failed: IllegalStateException",
                "Automatic sync ended: no computer with files to download connected in time",
                "Automatic sync failed: not enough free space",
                "Automatic sync failed: no computer could send a file",
                "Automatic sync failed: the phone could not read or write a file",
                "Automatic sync failed: a folder could not be read",
                "Automatic sync not started: another transfer is running or waiting",
            ),
            DiagnosticLog.events().map { it.message }.filter { "failed" in it || "ended" in it || "not started" in it },
        )
        // View log names the folder; what interrupted its download is the failure that follows.
        assertEquals(
            listOf(LogNotice.Reason.NOT_SENT, LogNotice.Reason.STORAGE).map { LogNotice(LogNotice.Kind.FAILED, LogNotice.Subject.AUTOMATIC_SYNC, it, ONE.folderId) },
            DiagnosticLog.events().mapNotNull { it.notice }.filter { it.folder != null },
        )
    }

    @Test
    fun whatAnAutomaticRunLeavesIsLogged() = runTest {
        DiagnosticLog.open(folder.root)
        val f = fixture(ONE, TWO)
        f.backend.away += ONE.folderId
        assertEquals(TransferResult.Finished(1), f.transfers.run(UPDATE))
        f.backend.away.clear()
        f.backend.withoutSource += ONE.folderId
        assertEquals(TransferResult.Continued(), f.transfers.run(UPDATE, budgetMillis = 60_000))
        assertEquals(TransferResult.Unreachable, f.transfers.run(UPDATE))
        assertEquals(
            listOf(
                "Automatic sync left files for later, folders: 1",
                "Automatic sync finished, files downloaded: 1",
                "Automatic sync used its time",
                "Automatic sync set a folder aside: no computer sent its files for 5 minutes",
                "Automatic sync left files for later, folders: 1",
                "Automatic sync ended: no computer with files to download connected in time",
            ),
            DiagnosticLog.events().map { it.message }.filter { "downloading" !in it },
        )
    }

    @Test
    fun refusedStartsAndUnsavedHoldsAreLoggedButARestoredPauseIsNot() = runTest {
        DiagnosticLog.open(folder.root)
        // The process ended between saving the pause and cancelling the job.
        val holds = FakeHolds().apply { current = UserHold(SyncKind.SINGLE_DOWNLOAD, paused = true, listOf(ONE)) }
        val f = fixture(ONE, holds = holds, host = FakeHost().apply { pendingDownload = true })
        assertEquals(TransferResult.Stopped, f.transfers.run(UPDATE))
        holds.writable = false
        assertFalse(f.transfers.resume())
        assertFalse(f.transfers.stop())
        holds.writable = true
        assertTrue(f.transfers.stop())
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(ONE))
        assertTrue(f.transfers.request(download))
        assertEquals(TransferResult.Stopped, f.transfers.run(download, attempt = "earlier"))
        assertTrue(f.transfers.stop())
        assertTrue(f.transfers.request(SYNC))
        repeat(2) { f.transfers.syncNotRescheduled() }
        assertEquals(
            listOf(
                "Download now not started: its job outlived the user's stop or pause",
                "Automatic sync not started: the settings, or the user's stop or pause, do not allow it",
                "Download now failed: the end of the user's stop or pause could not be saved, estimated bytes: 0",
                "Download now: the user's stop could not be saved",
                "Download now stopped",
                "Download now scheduled, estimated bytes: 0",
                "Download now not started: its job was cancelled or replaced",
                "Download now stopped",
                "Sync scheduled, estimated bytes: 0",
                "Sync paused: Android refused a job for the allowed network",
            ),
            DiagnosticLog.events().map { it.message },
        )
    }

    @Test
    fun aSyncSendsTheQueuedChangesBeforeItsDownloads() = runTest {
        val f = fixture(ONE)
        f.backend.changes += listOf(change("a", ONE.folderId), change("b", ONE.folderId))
        // The status counts the changes left to send, the one in progress included.
        val left = mutableListOf<Int?>()
        f.backend.changeAnswer = {
            left += f.transfers.state.value.status?.changesLeft
            ChangeProgress("applied")
        }
        f.backend.onPlan = {
            assertEquals("changes go first", listOf("a" to "applied", "b" to "applied"), f.backend.changeEnds)
            assertEquals(0, f.transfers.state.value.status?.changesLeft)
        }
        assertTrue(f.transfers.request(SYNC))
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
        assertEquals(listOf("a", "b"), f.backend.changeStarts)
        assertEquals(listOf<Int?>(2, 1), left)
        assertEquals(emptyList<PhoneChange>(), f.backend.changes)
        assertEquals(listOf(listOf(ONE)), f.backend.starts)
    }

    /** A run that a waiting deletion starts on low storage does not fill what is left. */
    @Test
    fun anAutomaticRunOnLowStorageSendsChangesAndDownloadsNothing() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.storageLow = true
        f.backend.changes += change("a", ONE.folderId)
        assertEquals(TransferResult.Finished(0), f.transfers.run(UPDATE))
        assertEquals(listOf("a"), f.backend.changeStarts)
        assertEquals(emptyList<List<FileRef>>(), f.backend.starts)
        // The user's own Sync goes on until the storage is full.
        assertEquals(TransferResult.Finished(2), f.transfers.run(SYNC))
    }

    @Test
    fun anAutomaticRunStopsItsDownloadsOnceStorageIsLow() = runTest {
        val f = fixture(ONE)
        f.backend.allowCompletion = false
        val run = async { f.transfers.run(UPDATE) }
        while (f.backend.starts.isEmpty()) delay(10)
        f.backend.storageLow = true
        assertEquals(TransferResult.Finished(0), run.await())
        assertEquals(emptyList<FileRef>(), f.backend.fetched)
        assertTrue("its parts stay for the next run", "cancel" in f.backend.cleanup)
    }

    /** The bridge could not restore the folder after the change and stopped Syncthing: automatic runs give up as after any failure. */
    @Test
    fun aChangeThatStopsSyncthingCountsAsFailed() = runTest {
        val f = fixture(ONE)
        f.backend.changes += change("a", ONE.folderId)
        f.backend.changeAnswer = { throw IOException("Syncthing is not running") }
        repeat(Transfers.MAX_CHANGE_FAILURES + 2) { f.transfers.run(UPDATE) }
        assertEquals(List(Transfers.MAX_CHANGE_FAILURES) { "a" }, f.backend.changeStarts)
        assertEquals(Transfers.MAX_CHANGE_FAILURES, f.backend.changes.single().failures)
    }

    @Test
    fun aFailedChangeHoldsBackOnlyItsFolderForTheRun() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.changes += listOf(change("a", ONE.folderId), change("b", ONE.folderId), change("c", TWO.folderId))
        f.backend.changeAnswer = { if (it.id == "a") ChangeProgress("failed", reason = "no-space") else ChangeProgress("applied") }
        assertTrue(f.transfers.request(SYNC))
        assertEquals(TransferResult.Finished(2), f.transfers.run(SYNC))
        assertEquals(listOf("a", "c"), f.backend.changeStarts)
        assertEquals(listOf("a", "b"), f.backend.changes.map { it.id })
        assertEquals(1, f.backend.changes.first().failures)

        // The next run tries the folder again, from its first change.
        f.backend.changeAnswer = { ChangeProgress("applied") }
        assertTrue(f.transfers.request(SYNC))
        f.transfers.run(SYNC)
        assertEquals(listOf("a", "c", "a", "b"), f.backend.changeStarts)
        assertEquals(emptyList<PhoneChange>(), f.backend.changes)
    }

    @Test
    fun aChangeNoComputerConfirmsTimesOutAsAFailure() = runTest {
        val f = fixture(ONE)
        f.backend.changes += change("a", ONE.folderId)
        f.backend.changeAnswer = { ChangeProgress("running", stage = "confirm") }
        assertTrue(f.transfers.request(SYNC))
        val sync = async { f.transfers.run(SYNC) }
        advanceTimeBy(Transfers.CHANGE_STALL_MILLIS - 5_000)
        assertTrue("still waiting", f.backend.changeCancels.isEmpty())
        advanceTimeBy(10_000)
        assertEquals(TransferResult.Finished(1), sync.await())
        assertEquals(listOf("job-a"), f.backend.changeCancels)
        assertEquals(listOf("a" to "failed"), f.backend.changeEnds)
        assertEquals(1, f.backend.changes.single().failures)
    }

    @Test
    fun aChangeWaitsForALostComputerAsLongAsItsSyncAndThatIsNoFailure() = runTest {
        for (returns in listOf(true, false)) {
            val f = fixture(ONE)
            f.backend.changes += change("a", ONE.folderId)
            var state = "running"
            f.backend.changeAnswer = { ChangeProgress(state, stage = "confirm") }
            val sync = async { f.transfers.run(SYNC) }
            // It waited for its confirmation a while before the computer went away.
            advanceTimeBy(120_000)
            f.backend.online = false
            advanceTimeBy(Transfers.USER_CONNECTION_TIMEOUT_MILLIS - 5_000)
            assertFalse(sync.isCompleted)
            assertTrue(f.backend.changeCancels.isEmpty())
            if (returns) {
                f.backend.online = true
                advanceTimeBy(2_000)
                state = "applied"
                assertEquals(TransferResult.Finished(1), sync.await())
                assertEquals(listOf("a" to "applied"), f.backend.changeEnds)
            } else {
                assertEquals(TransferResult.Failed(SyncFailure.CONNECTION_LOST), sync.await())
                assertEquals(listOf("a" to "cancelled"), f.backend.changeEnds)
                assertEquals(0, f.backend.changes.single().failures)
            }
        }
    }

    @Test
    fun aChangeGivesUpOnAComputerThatComesAndGoesAndNeverConfirms() = runTest {
        val f = fixture(ONE)
        f.backend.changes += change("a", ONE.folderId)
        f.backend.changeAnswer = { ChangeProgress("running", stage = "confirm") }
        val sync = async { f.transfers.run(SYNC) }
        // Ten minutes with the computer connected, in turns of four with one away between them.
        repeat(2) {
            advanceTimeBy(240_000)
            f.backend.online = false
            advanceTimeBy(60_000)
            f.backend.online = true
        }
        advanceTimeBy(110_000)
        assertTrue("the time away does not count", f.backend.changeCancels.isEmpty())
        advanceTimeBy(20_000)
        assertEquals("the time before each absence does", listOf("job-a"), f.backend.changeCancels)
        assertEquals(TransferResult.Finished(1), sync.await())
        assertEquals(listOf("a" to "failed"), f.backend.changeEnds)
        assertEquals(1, f.backend.changes.single().failures)
    }

    @Test
    fun aPauseCancelsTheRunningChangeWithoutCountingAFailure() = runTest {
        val f = fixture(ONE)
        f.backend.changes += change("a", ONE.folderId)
        f.backend.changeAnswer = { ChangeProgress("running") }
        assertTrue(f.transfers.request(SYNC))
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(listOf("a"), f.backend.changeStarts)
        f.transfers.pause()
        assertEquals(TransferResult.Paused(TransferPause.USER), sync.await())
        assertEquals(listOf("job-a"), f.backend.changeCancels)
        assertEquals(listOf("a" to "cancelled"), f.backend.changeEnds)
        assertEquals(0, f.backend.changes.single().failures)
        assertEquals(0, f.backend.holds)
    }

    @Test
    fun aChangeConfirmedAsItIsCancelledIsFinished() = runTest {
        val f = fixture(ONE)
        f.backend.changes += change("a", ONE.folderId)
        f.backend.changeAnswer = { ChangeProgress("running", stage = "confirm") }
        f.backend.confirmedBeforeCancel = true
        assertTrue(f.transfers.request(SYNC))
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        f.transfers.pause()
        assertEquals(TransferResult.Paused(TransferPause.USER), sync.await())
        assertEquals(listOf("a" to "applied"), f.backend.changeEnds)
        assertEquals(emptyList<PhoneChange>(), f.backend.changes)
    }

    @Test
    fun theWorkBeforeTheConfirmationDoesNotCountAsAStall() = runTest {
        val f = fixture(ONE)
        f.backend.changes += change("a", ONE.folderId)
        var stage = "scan"
        f.backend.changeAnswer = { ChangeProgress("running", stage = stage) }
        assertTrue(f.transfers.request(SYNC))
        val sync = async { f.transfers.run(SYNC) }
        advanceTimeBy(2 * Transfers.CHANGE_STALL_MILLIS)
        assertTrue("a long scan is no stall", f.backend.changeCancels.isEmpty())
        stage = "confirm"
        advanceTimeBy(Transfers.CHANGE_STALL_MILLIS - 5_000)
        assertTrue(f.backend.changeCancels.isEmpty())
        advanceTimeBy(10_000)
        assertEquals(TransferResult.Finished(1), sync.await())
        assertEquals(listOf("a" to "failed"), f.backend.changeEnds)
    }

    @Test
    fun aChangeThatCanNeverBeSentDoesNotHoldUpItsFolder() = runTest {
        val f = fixture(ONE)
        f.backend.changes += listOf(change("a", ONE.folderId), change("b", ONE.folderId))
        f.backend.unsendable = "a"
        assertTrue(f.transfers.request(SYNC))
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
        assertEquals(listOf("a" to "failed", "b" to "applied"), f.backend.changeEnds)
        assertEquals(listOf("a" to 1), f.backend.changes.map { it.id to it.failures })
    }

    @Test
    fun downloadNowAndASyncWaitingForItsNetworkSendNoChange() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.changes += change("a", ONE.folderId)
        val download = TransferRequest(SyncKind.SINGLE_DOWNLOAD, listOf(TWO))
        assertTrue(f.transfers.request(download))
        assertEquals(TransferResult.Finished(1), f.transfers.run(download))
        assertEquals(emptyList<String>(), f.backend.changeStarts)

        // A Sync on a network the setting does not allow waits, and its job pauses at once.
        f.backend.networkAllowed = false
        f.transfers.request(SYNC)
        assertEquals(TransferResult.Paused(TransferPause.NETWORK), f.transfers.run(SYNC))
        assertEquals(emptyList<String>(), f.backend.changeStarts)
    }

    @Test
    fun anAutomaticUpdateLeavesARepeatedlyFailingChangeToASync() = runTest {
        val f = fixture(ONE)
        f.backend.changes += change("a", ONE.folderId, failures = Transfers.MAX_CHANGE_FAILURES)
        f.transfers.offerUpdates(setOf(ONE.folderId))
        f.transfers.run(UPDATE)
        assertEquals(emptyList<String>(), f.backend.changeStarts)
        assertTrue(f.transfers.request(SYNC))
        assertTrue(f.transfers.run(SYNC) is TransferResult.Finished)
        assertEquals(listOf("a"), f.backend.changeStarts)
    }

    @Test
    fun aPassCarriesOnlyTheClassesItsNetworkAllowsAndALocalPassTakesTheRest() = runTest {
        val f = fixture(ONE, TWO)
        f.backend.largeBytes = 50
        f.backend.sizes[TWO] = 100
        f.backend.internet = CHANGES_ONLY
        f.backend.passes = listOf(Pass(SessionMode.INTERNET, CHANGES_ONLY))
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
        assertEquals(setOf(ONE), f.backend.catalogue)
        // Large files waiting for their network do not hold back the time of the last sync.
        assertEquals(1, f.backend.syncs)

        // A local computer: everything goes local first, then changes over the internet.
        f.backend.passes = listOf(Pass(SessionMode.LOCAL, ALL), Pass(SessionMode.INTERNET, CHANGES_ONLY))
        f.backend.modes.clear()
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
        assertEquals(setOf(ONE, TWO), f.backend.catalogue)
        assertEquals(listOf(SessionMode.LOCAL, SessionMode.INTERNET), f.backend.modes)
        assertEquals(0, f.backend.holds)
        // With every folder's list read in the local pass, the internet pass is left out.
        f.backend.confirmed = true
        f.backend.modes.clear()
        assertEquals(TransferResult.Finished(0), f.transfers.run(UPDATE))
        assertEquals(listOf(SessionMode.LOCAL), f.backend.modes)
    }

    @Test
    fun aLargeFileThatLosesItsNetworkMidBatchIsCancelledAndTheRunEnds() = runTest {
        val f = fixture(ONE)
        f.backend.largeBytes = 5
        f.backend.allowCompletion = false
        val sync = async { f.transfers.run(SYNC) }
        runCurrent()
        assertEquals(listOf(listOf(ONE)), f.backend.starts)
        f.backend.internet = CHANGES_ONLY
        f.transfers.wake()
        assertEquals(TransferResult.Finished(0), sync.await())
        assertTrue("cancel" in f.backend.cleanup)
        assertEquals(listOf(listOf(ONE)), f.backend.starts)
    }

    @Test
    fun aNewLargeFileFromThePhoneWaitsForItsNetworkWhileOtherChangesGo() = runTest {
        val f = fixture(ONE)
        f.backend.largeBytes = 50
        f.backend.internet = CHANGES_ONLY
        val big = PhoneChange("big", ONE.folderId, PhoneChange.Kind.NEW, to = "film.mkv", size = 100)
        f.backend.changes += listOf(big, change("gone", ONE.folderId))
        assertEquals(TransferResult.Finished(1), f.transfers.run(SYNC))
        assertEquals(listOf("gone"), f.backend.changeStarts)
        assertEquals(listOf("big"), f.backend.changes.map { it.id })
        // On a network for large files it goes.
        f.backend.internet = ALL
        f.transfers.run(SYNC)
        assertEquals(listOf("gone", "big"), f.backend.changeStarts)
    }

    private fun TestScope.fixture(
        vararg refs: FileRef,
        holds: UserHolds = UserHoldInMemory(),
        host: FakeHost = FakeHost(),
    ): Fixture {
        val backend = FakeBackend(refs.toList())
        lateinit var fixture: Fixture
        // As the engine does: after a Sync or Download now ends, what is still selected is offered to an automatic run.
        val transfers = Transfers(
            backend, host, holds, nowMillis = { testScheduler.currentTime },
            offerPending = { before -> fixture.offerPending(before) },
        )
        fixture = Fixture(backend, host, transfers)
        return fixture
    }

    private data class Fixture(val backend: FakeBackend, val host: FakeHost, val transfers: Transfers) {
        /** What the engine offers after a list refresh: reachable folders with files left. */
        fun offerPending(reachableBefore: Set<String> = emptySet()) = transfers.offerUpdates(
            (backend.reachable() + reachableBefore).filter { id -> backend.kept.any { it.folderId == id && it !in backend.catalogue } }.toSet(),
        )

        fun offer() = transfers.offerUpdates(backend.reachable())

        suspend fun resumeUpdateWithoutStartingWorker() {
            backend.networkAllowed = false
            assertEquals(TransferResult.Paused(TransferPause.NETWORK), transfers.run(UPDATE))
            backend.networkAllowed = true
            assertTrue(transfers.resume())
            assertEquals(TransferPhase.STARTING, transfers.state.value.phase)
        }
    }

    private class FakeHolds : UserHolds {
        var writable = true
        var writes = 0
        override var current: UserHold? = null
        override fun save(hold: UserHold?): Boolean {
            if (!writable) return false
            writes++
            current = hold
            return true
        }
    }

    private class FakeHost : TransferHost {
        var accept = true
        var updates = 0
        var resumedUpdates = 0
        var cancelledDownloads = 0
        var cancelledSyncs = 0
        var pendingSync = false
        var pendingDownload = false
        var pendingUpdate = false
        val syncPauses = mutableListOf<TransferPause>()
        val scheduled = mutableListOf<TransferRequest>()
        var attempt: String? = null
        override fun schedule(request: TransferRequest, estimatedBytes: Long, attempt: String?): Boolean {
            scheduled += request
            this.attempt = attempt
            if (accept && request == SYNC) pendingSync = true
            return accept
        }

        override fun cancelScheduledDownload() {
            cancelledDownloads++
            pendingDownload = false
        }

        override fun hasScheduledDownload() = pendingDownload

        override fun cancelScheduledSync() {
            cancelledSyncs++
            pendingSync = false
        }

        override fun hasScheduledSync() = pendingSync

        override fun showSyncPause(status: SyncStatus) {
            syncPauses += checkNotNull(status.pauseReason)
        }

        override fun cancelScheduledUpdate() { pendingUpdate = false }

        override fun enqueueUpdate() {
            updates++
            pendingUpdate = true
        }

        override fun resumeUpdate(): Boolean {
            resumedUpdates++
            pendingUpdate = true
            return true
        }
    }

    private class FakeBackend(private val refs: List<FileRef>) : TransferBackend {
        val catalogue = mutableSetOf<FileRef>()
        val disk = mutableSetOf<FileRef>()
        val kept = refs.toMutableSet()
        val starts = mutableListOf<List<FileRef>>()
        val acquired = mutableListOf<SyncKind>()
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
        /** Holds acquire before the hold counts, like a backend that waits to take it. */
        var beforeHold: CompletableDeferred<Unit>? = null
        var releaseGate: CompletableDeferred<Unit>? = null
        var stagingGate: CompletableDeferred<Unit>? = null
        var stagingReads = 0
        var startGate: CompletableDeferred<Unit>? = null
        var startAttempts = 0
        var finishGate: CompletableDeferred<Unit>? = null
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
        var storageLow = false
        override fun mayDownload(request: TransferRequest) = request.kind != SyncKind.UPDATE || !storageLow
        override fun estimate(request: TransferRequest) = preview
        override fun connected() = online
        /** Folders whose computers are not connected while others are. */
        val away = mutableSetOf<String>()
        /** Folders with a file that no connected computer has. */
        val withoutSource = mutableSetOf<String>()
        /** Releasing Syncthing with the app closed stops it, which ends its connections. */
        var stopsOnRelease = false
        override fun reachable() = if (online) refs.map { it.folderId }.toSet() - away else emptySet()
        /** Whether the connected computer's index exchange went quiet. */
        var indexes = true
        override fun indexesCurrent() = online && indexes
        /** Whether the connected computer confirmed its list. */
        var listed = true
        override fun listConfirmed() = online && listed
        override fun alive() = running
        override fun select(ref: FileRef) { kept += ref }
        override fun isKept(ref: FileRef) = ref in kept

        /** The decision's passes and what an internet pass may carry; files over [largeBytes] are large. */
        var passes = listOf(Pass(SessionMode.INTERNET, ALL))
        var internet = ALL
        var largeBytes = Long.MAX_VALUE
        val sizes = mutableMapOf<FileRef, Long>()
        var confirmed = false
        val modes = mutableListOf<SessionMode>()
        override fun passes(request: TransferRequest) =
            if (request.kind == SyncKind.SINGLE_DOWNLOAD) listOf(Pass(SessionMode.INTERNET, ALL)) else passes
        override fun allowed(request: TransferRequest, mode: SessionMode) =
            if (request.kind == SyncKind.SINGLE_DOWNLOAD || mode == SessionMode.LOCAL) ALL else internet
        override fun classOf(size: Long) = classOf(size, largeBytes)
        override fun allConfirmed() = confirmed

        override suspend fun acquire(request: TransferRequest, mode: SessionMode, taken: () -> Unit) {
            modes += mode
            acquired += request.kind
            beforeHold?.await()
            holds++
            taken()
            maxHolds = maxOf(holds, maxHolds)
            ready?.await()
        }

        override suspend fun release() {
            releaseGate?.await()
            cleanup += "release"
            holds--
            if (stopsOnRelease) online = false
        }

        var plans = 0
        var planGate: CompletableDeferred<Unit>? = null
        var indexRead = true
        var onPlan: (() -> Unit)? = null
        var onFinish: (() -> Unit)? = null

        // Mirrors the engine: Sync and automatic runs plan selected files, Download now plans its refs.
        override suspend fun plan(request: TransferRequest): TransferPlan {
            check(++plans < MAX_PLANS) { "the transfer replans without waiting" }
            val files = refs.filter { it !in catalogue }.filter {
                when (request.kind) {
                    SyncKind.SYNC, SyncKind.UPDATE -> it in kept
                    SyncKind.SINGLE_DOWNLOAD -> it in request.refs
                }
            }.map { TransferFile(it, sizes[it] ?: 10) }
            val read = TransferPlan(files, indexRead)
            onPlan?.invoke()
            planGate?.await()
            return read
        }

        override suspend fun stagedBytes(folderId: String): Long {
            stagingReads++
            stagingGate?.await()
            return stage[folderId] ?: 0L
        }

        override suspend fun start(folderId: String, names: List<String>, canStart: () -> Boolean): String? {
            startAttempts++
            startGate?.await()
            if (!canStart()) return null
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
            if (allowCompletion && !cancelled && current.none { it.folderId in withoutSource || it.folderId in away }) {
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

        val discarded = mutableListOf<String>()

        override suspend fun complete(folderId: String, file: TransferFileProgress): Boolean {
            val ref = FileRef(folderId, file.name)
            if (ref !in kept) {
                disk -= ref
                return false
            }
            catalogue += ref
            return true
        }

        override suspend fun discardUnkept(folderId: String) {
            discarded += folderId
        }

        /** The files recorded at each save. */
        val saves = mutableListOf<Int>()
        override suspend fun saveCompleted() {
            saves += catalogue.size
        }
        override suspend fun flush() {
            cleanup += "flush"
        }

        override suspend fun finish(request: TransferRequest): Boolean {
            finished += request
            onFinish?.invoke()
            finishGate?.await()
            return true
        }

        var syncs = 0
        override suspend fun synced() { syncs++ }

        /** The queue of changes from the phone, as the engine keeps it. */
        val changes = mutableListOf<PhoneChange>()
        /** How the bridge answers each poll of a change: by the change's ID. */
        var changeAnswer: (PhoneChange) -> ChangeProgress = { ChangeProgress("applied") }
        val changeStarts = mutableListOf<String>()
        val changeCancels = mutableListOf<String>()
        val changeEnds = mutableListOf<Pair<String, String>>()
        private val jobs = mutableMapOf<String, PhoneChange>()
        private val cancelledJobs = mutableSetOf<String>()

        override fun pendingChanges() = changes.toList()

        /** The change whose destination Syncthing never announces. */
        var unsendable: String? = null

        override suspend fun startChange(change: PhoneChange): String {
            if (change.id == unsendable) throw UnsendableChange()
            changeStarts += change.id
            return "job-${change.id}".also { jobs[it] = change }
        }

        /** A computer confirmed the change just before the cancel took effect. */
        var confirmedBeforeCancel = false

        override suspend fun changeProgress(id: String): ChangeProgress = when {
            id !in cancelledJobs -> changeAnswer(checkNotNull(jobs[id]))
            confirmedBeforeCancel -> ChangeProgress("applied")
            else -> ChangeProgress("cancelled")
        }

        override suspend fun cancelChange(id: String) {
            changeCancels += id
            cancelledJobs += id
        }

        override suspend fun changeEnded(change: PhoneChange, progress: ChangeProgress) {
            changeEnds += change.id to progress.state
            val index = changes.indexOfFirst { it.id == change.id }
            when (progress.state) {
                "applied", "superseded", "refused" -> changes.removeAt(index)
                "cancelled" -> Unit
                else -> changes[index] = changes[index].copy(failures = changes[index].failures + 1)
            }
        }
    }

    private fun change(id: String, folderId: String, failures: Int = 0) =
        PhoneChange(id, folderId, PhoneChange.Kind.DELETE, from = "gone-$id", state = PhoneChange.State.QUEUED, failures = failures)

    private companion object {
        val ONE = FileRef("first", "one")
        val TWO = FileRef("second", "two")
        val SYNC = TransferRequest(SyncKind.SYNC)
        val UPDATE = TransferRequest(SyncKind.UPDATE)
        val ALL = TransferClass.entries.toSet()
        val CHANGES_ONLY = setOf(TransferClass.CHANGES)
        const val MAX_PLANS = 1_000
    }
}
