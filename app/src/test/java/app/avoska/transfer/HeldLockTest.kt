package app.avoska.transfer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
}
