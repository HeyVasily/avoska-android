package app.avoska.transfer

import app.avoska.engine.NetworkLevel
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncLevels
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferResult
import app.avoska.engine.decide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TransferNetworkTest {
    private val wifi = NetworkState(metered = false, roaming = false)
    private val mobile = NetworkState(metered = true, roaming = false)

    @Test
    fun theSyncJobWaitsForTheChangesLevelOrTakesAnyNetworkForALocalComputer() {
        val levels = SyncLevels(changes = NetworkLevel.WIFI, large = NetworkLevel.WIFI)
        assertEquals(NetworkLevel.WIFI, syncConstraint(levels, decide(levels, wifi, local = false)))
        assertEquals(NetworkLevel.WIFI, syncConstraint(levels, decide(levels, mobile, local = false)))
        // On mobile data with a computer on the local network the Sync runs local-only there.
        assertEquals(NetworkLevel.EVERYWHERE, syncConstraint(levels, decide(levels, mobile, local = true)))
        // Local only has no network of its own to wait for: Wi-Fi, where a computer most likely is.
        val local = SyncLevels(changes = NetworkLevel.LOCAL, large = NetworkLevel.LOCAL)
        assertEquals(NetworkLevel.WIFI, syncConstraint(local, decide(local, wifi, local = false)))
        assertEquals(NetworkLevel.EVERYWHERE, syncConstraint(local, decide(local, wifi, local = true)))
    }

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
    fun onlyARefusedRestrictionCancelsTheSyncJob() {
        assertEquals(true, refusalCancelsSyncJob(syncJobRefusal(NetworkLevel.WIFI)))
        assertEquals(true, refusalCancelsSyncJob(syncJobRefusal(NetworkLevel.WIFI_MOBILE)))
        // A refused loosening keeps the stricter job, which retries on its own network.
        assertEquals(false, refusalCancelsSyncJob(syncJobRefusal(NetworkLevel.EVERYWHERE)))
        assertEquals(false, refusalCancelsSyncJob(SyncJobRefresh.KEPT))
        assertEquals(false, refusalCancelsSyncJob(SyncJobRefresh.REPLACED))
    }

    @Test
    fun aRefusalIsClassifiedByTheConstraintItAttempted() {
        // The setting moved to Wi-Fi after the refresh tried "any network": the refusal still
        // keeps the installed job, as the attempted loosening asked; the next refresh restricts it.
        val refused = syncJobRefusal(NetworkLevel.EVERYWHERE)
        assertEquals(SyncJobRefresh.REFUSED_ANY, refused)
        assertEquals(false, refusalCancelsSyncJob(refused))
        // The setting moved to any network after the refresh tried Wi-Fi: the refused restriction
        // still cancels the job, whose constraint the setting no longer matches.
        assertEquals(true, refusalCancelsSyncJob(syncJobRefusal(NetworkLevel.WIFI)))
    }

    @Test
    fun aSyncStartAfterTheRefusalEndsWithoutARetryOrANotification() {
        val network = TransferResult.Paused(TransferPause.NETWORK)
        assertEquals(SyncJobEnd.REFUSED, syncJobEnd(SyncKind.SYNC, network, shown = true, refused = true))
        assertEquals(SyncJobEnd.RETRY, syncJobEnd(SyncKind.SYNC, network, shown = true, refused = false))
        assertEquals(SyncJobEnd.REPORT, syncJobEnd(SyncKind.SYNC, TransferResult.Finished(1), shown = true, refused = false))
        // The refusal concerns the Sync only.
        assertEquals(SyncJobEnd.REPORT, syncJobEnd(SyncKind.SINGLE_DOWNLOAD, TransferResult.Finished(1), shown = false, refused = true))
        assertEquals(SyncJobEnd.QUIET, syncJobEnd(SyncKind.SINGLE_DOWNLOAD, network, shown = false, refused = true))
        assertEquals(SyncJobEnd.REPORT, syncJobEnd(SyncKind.SINGLE_DOWNLOAD, network, shown = true, refused = false))
    }
}
