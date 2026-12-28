package app.avoska.transfer

import app.avoska.engine.NetworkLevel
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncLevels
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TransferNetworkTest {
    @Test
    fun automaticRunsWaitForTheChangesLevelAndLocalOnlyForAnyNetwork() {
        for (level in NetworkLevel.entries) {
            val expected = if (level == NetworkLevel.LOCAL) NetworkLevel.EVERYWHERE else level
            assertEquals(level.name, expected, updateConstraint(SyncLevels(changes = level, large = NetworkLevel.LOCAL)))
        }
        assertNull(NetworkLevel.LOCAL.capability())
        assertNull(NetworkLevel.EVERYWHERE.capability())
    }

    @Test
    fun aSyncEndsWithoutARetryAndARefusedOneWithoutANotification() {
        val network = TransferResult.Paused(TransferPause.NETWORK)
        assertEquals(SyncJobEnd.REFUSED, syncJobEnd(SyncKind.SYNC, network, shown = true, refused = true))
        // On a network the levels do not allow a Sync ends quietly; the automatic runs take its work.
        assertEquals(SyncJobEnd.ENDED, syncJobEnd(SyncKind.SYNC, network, shown = true, refused = false))
        // Without any network it waits for one.
        assertEquals(SyncJobEnd.RETRY, syncJobEnd(SyncKind.SYNC, network, shown = true, refused = false, noNetwork = true))
        // The system saw the network go before the app did, and keeps the job.
        assertEquals(SyncJobEnd.RETRY, syncJobEnd(SyncKind.SYNC, network, shown = true, refused = false, rescheduled = true))
        assertEquals(SyncJobEnd.REPORT, syncJobEnd(SyncKind.SYNC, TransferResult.Finished(1), shown = true, refused = false))
        // The refusal concerns the Sync only.
        assertEquals(SyncJobEnd.REPORT, syncJobEnd(SyncKind.SINGLE_DOWNLOAD, TransferResult.Finished(1), shown = false, refused = true))
        assertEquals(SyncJobEnd.QUIET, syncJobEnd(SyncKind.SINGLE_DOWNLOAD, network, shown = false, refused = true))
        assertEquals(SyncJobEnd.REPORT, syncJobEnd(SyncKind.SINGLE_DOWNLOAD, network, shown = true, refused = false))
    }
}
