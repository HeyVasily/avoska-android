package app.avoska.transfer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HeldLockTest {
    // SyncJobService releases the lock in onStopJob while the job's coroutine may still flush
    // parts, and again when that coroutine ends: the lock is freed at the stop, exactly once.
    @Test
    fun aStopReleasesTheLockWhileCleanupIsStillRunning() = runTest {
        var unlocks = 0
        val lock = HeldLock { unlocks++ }
        val cleanup = CompletableDeferred<Unit>()
        val job = launch {
            try {
                cleanup.await()
            } finally {
                lock.release()
            }
        }
        runCurrent()

        lock.release()
        assertEquals(1, unlocks)

        cleanup.complete(Unit)
        job.join()
        assertEquals(1, unlocks)
    }

    @Test
    fun aJobThatEndsWithoutAStopReleasesTheLockOnce() {
        var unlocks = 0
        val lock = HeldLock { unlocks++ }
        lock.release()
        lock.release()
        assertEquals(1, unlocks)
    }

    // UpdateWorker: a WorkManager stop cancels the work while the transfer still flushes parts
    // and releases Syncthing without cancellation. The lock goes at the stop.
    @Test
    fun aStoppedWorkReleasesTheLockBeforeItsCleanupEnds() = runTest {
        var unlocks = 0
        val lock = HeldLock { unlocks++ }
        val cleanup = CompletableDeferred<Unit>()
        val work = launch {
            holdingUntilStopped(lock) {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { cleanup.await() }
                }
            }
        }
        runCurrent()
        assertEquals(0, unlocks)
        work.cancel()
        runCurrent()
        assertEquals(1, unlocks)
        assertFalse(work.isCompleted)
        cleanup.complete(Unit)
        work.join()
        assertEquals(1, unlocks)
        assertEquals("done", holdingUntilStopped(lock) { "done" })
    }
}
