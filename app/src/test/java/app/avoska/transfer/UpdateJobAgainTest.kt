package app.avoska.transfer

import app.avoska.engine.SyncFailure
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferResult
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdateJobAgainTest {
    private fun again(result: TransferResult, afterPause: AfterNetworkPause? = null, downloadNow: Boolean = false) =
        updateJobAgain(result, afterPause, downloadNow)

    @Test
    fun aRunThatLostItsNetworkOrFailedStartsAgainAndAnEndedOneDoesNot() {
        val network = TransferResult.Paused(TransferPause.NETWORK)
        assertEquals(true, again(network, AfterNetworkPause.RETRY))
        assertEquals(false, again(network, AfterNetworkPause.DONE))
        assertEquals(false, again(TransferResult.Paused(TransferPause.USER)))
        assertEquals(false, again(TransferResult.Paused(TransferPause.OFFLINE)))
        assertEquals(true, again(TransferResult.Failed(SyncFailure.CONNECTION_LOST)))
        assertEquals(false, again(TransferResult.Failed(SyncFailure.OUT_OF_SPACE)))
        assertEquals(false, again(TransferResult.Finished(3)))
        assertEquals(false, again(TransferResult.Unreachable))
    }

    @Test
    fun aRunThatGaveWayStartsAgainOnlyAfterADownloadNow() {
        for (result in listOf(TransferResult.Stopped, TransferResult.Busy)) {
            assertEquals(true, again(result, downloadNow = true))
            assertEquals(false, again(result))
        }
    }
}
