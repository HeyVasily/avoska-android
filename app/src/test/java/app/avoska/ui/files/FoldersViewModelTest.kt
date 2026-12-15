package app.avoska.ui.files

import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.FolderOffer
import app.avoska.engine.SyncEngine
import app.avoska.ui.pairing.OfferAcceptance
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FoldersViewModelTest {
    @Test
    fun ignoringTheMatchingOfferInvalidatesItsInFlightFailure() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val demo = DemoSyncEngine(backgroundScope, autoAdvance = false)
        val offer = FolderOffer("photos", "Photos", DemoData.HOME_PC_ID)
        val result = CompletableDeferred<Boolean>()
        val ignored = mutableListOf<FolderOffer>()
        val engine = object : SyncEngine by demo {
            override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean = result.await()
            override fun ignoreFolder(offer: FolderOffer) { ignored += offer }
        }
        val model = FoldersViewModel(engine, AppSettings())
        try {
            model.accept(offer)
            runCurrent()
            val other = offer.copy(deviceId = DemoData.SCANNED_DEVICE_ID)
            model.ignore(other)
            assertTrue(model.acceptance.value.accepting)

            val refreshed = offer.copy(label = "Renamed photos")
            model.ignore(refreshed)
            result.complete(false)
            runCurrent()
            assertEquals(listOf(other, refreshed), ignored)
            assertEquals(OfferAcceptance(), model.acceptance.value)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aStopOrPauseThatCannotBeSavedIsReported() = runTest {
        var saved = false
        val engine = object : SyncEngine by DemoSyncEngine(backgroundScope, autoAdvance = false) {
            override fun pauseSync() = saved
            override fun stopSync() = saved
        }
        val model = FoldersViewModel(engine, AppSettings())
        for (command in listOf(model::pause, model::stop)) {
            saved = false
            command()
            assertTrue(model.syncNotChanged.value)
            model.syncNotChangedShown()
            saved = true
            command()
            assertFalse(model.syncNotChanged.value)
        }
    }
}
