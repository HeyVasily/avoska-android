package app.avoska.ui.pairing

import androidx.lifecycle.viewModelScope
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.Device
import app.avoska.engine.FolderOffer
import app.avoska.engine.SyncEngine
import app.avoska.ui.files.OfferItem
import app.avoska.ui.files.offerItems
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The offer cards that Add a device and My device ID show while pairing. */
@OptIn(ExperimentalCoroutinesApi::class)
class FolderOffersViewModelTest {
    private val pc = Device(DemoData.SCANNED_DEVICE_ID, "PC", connected = true)
    private val vault = Device(DemoData.NAS_ID, "Vault", connected = true, untrusted = true)
    private val media = FolderOffer("media", "Media", pc.id)
    private val notes = FolderOffer("notes", "Notes", pc.id, receiveEncrypted = true)
    private val secret = FolderOffer("secret", "Secret", vault.id)

    private fun demo(scope: CoroutineScope) = DemoSyncEngine(scope, initial = DemoData.initialState().copy(
        devices = listOf(pc, vault),
        folders = emptyList(),
        offers = listOf(media, notes, secret),
        connecting = false,
    ), autoAdvance = false)

    private suspend fun TestScope.withModel(engine: (SyncEngine) -> SyncEngine = { it }, test: suspend TestScope.(FolderOffersViewModel, SyncEngine) -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val wrapped = engine(demo(backgroundScope))
        val model = FolderOffersViewModel(wrapped)
        try {
            test(model, wrapped)
        } finally {
            model.viewModelScope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun cardsListEveryComputersOffersWithTheActionEachNeeds() = runTest {
        withModel { model, _ ->
            assertEquals(
                listOf(
                    OfferItem(media, "PC", needsPassword = false),
                    OfferItem(notes, "PC", needsPassword = false),
                    OfferItem(secret, "Vault", needsPassword = true),
                ),
                model.status.value.offerItems(),
            )
        }
    }

    @Test
    fun acceptConfiguresTheFolderAndReportsItOnceForFiles() = runTest {
        val accepted = mutableListOf<Pair<FolderOffer, String?>>()
        withModel({ demo ->
            object : SyncEngine by demo {
                override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean {
                    accepted += offer to password
                    return demo.acceptFolder(offer, password)
                }
            }
        }) { model, engine ->
            model.accept(media)
            assertTrue(model.acceptance.value.accepting)
            runCurrent()
            assertEquals(listOf(media to null), accepted)
            assertTrue(engine.status.value.folders.any { it.id == media.folderId && pc.id in it.deviceIds })
            assertEquals(media, model.consumeAccepted())
            assertNull(model.consumeAccepted())
            assertEquals(listOf(notes, secret), engine.status.value.pendingOffers)
        }
    }

    @Test
    fun aFailedAcceptCanBeRetriedOrIgnored() = runTest {
        var attempts = 0
        val ignored = mutableListOf<FolderOffer>()
        withModel({ demo ->
            object : SyncEngine by demo {
                override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean =
                    attempts++ > 0 && demo.acceptFolder(offer, password)

                override fun ignoreFolder(offer: FolderOffer) {
                    ignored += offer
                    demo.ignoreFolder(offer)
                }
            }
        }) { model, _ ->
            model.accept(media)
            runCurrent()
            assertEquals(OfferAcceptance(failed = media), model.acceptance.value)
            model.finishRetry(media, retry = true)
            runCurrent()
            assertEquals(OfferAcceptance(accepted = media), model.acceptance.value)
            assertEquals(media, model.consumeAccepted())

            attempts = 0
            model.accept(secret)
            runCurrent()
            model.ignore(secret)
            assertEquals(OfferAcceptance(), model.acceptance.value)
            assertEquals(listOf(secret), ignored)
        }
    }
}
