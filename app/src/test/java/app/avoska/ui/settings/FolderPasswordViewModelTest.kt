package app.avoska.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.PasswordCheck
import app.avoska.engine.FolderOffer
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FolderPasswordViewModelTest {
    private val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false)

    private val models = mutableListOf<FolderPasswordViewModel>()

    @Before
    fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After
    fun tearDown() {
        val jobs = models.map { checkNotNull(it.viewModelScope.coroutineContext[Job]) }
        jobs.forEach { it.cancel() }
        runBlocking { withTimeout(TIMEOUT) { jobs.joinAll() } }
        Dispatchers.resetMain()
    }

    @Test
    fun anOfferFromAnUntrustedDeviceIsAcceptedWithThePassword() = runBlocking {
        engine.addDevice(DemoData.SCANNED_DEVICE_ID, untrusted = true)
        engine.connectPendingDevices()
        val offer = engine.status.value.pendingOffers.single()
        assertTrue("an untrusted device's offer is encrypted in the demo", offer.remoteEncrypted)
        val viewModel = FolderPasswordViewModel(engine, offer.folderId, offer.deviceId, forOffer = true).also(models::add)
        assertFalse("no password, nothing saved", viewModel.save())
        viewModel.onPassword("secret")
        assertTrue(viewModel.save())
        val status = engine.status.value
        assertTrue(status.pendingOffers.isEmpty())
        assertTrue(status.folders.any { it.id == offer.folderId })
        assertEquals(PasswordCheck.ACCEPTED, status.devices.single { it.id == offer.deviceId }.password)
        assertTrue(offer.deviceId in status.folders.single { it.id == offer.folderId }.passwordDeviceIds)
    }

    @Test
    fun aDeviceWithAPlainAndAnEncryptedFolderLetsTheUserPickAndStaysTrusted() = runBlocking {
        engine.connectPendingDevices()
        // The Home PC shares Movies and Books. Syncthing's result names no folder, so nothing is preselected.
        engine.showPasswordCheck(DemoData.HOME_PC_ID, PasswordCheck.REQUIRED)
        val viewModel = FolderPasswordViewModel(engine, folderId = "", DemoData.HOME_PC_ID, forOffer = false).also(models::add)
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        val picking = withTimeout(TIMEOUT) { viewModel.uiState.first { it.choices.size == 2 } }
        assertEquals(null, picking.folder)
        viewModel.onPassword("books password")
        assertFalse("no folder picked, nothing saved", viewModel.save())
        viewModel.selectFolder("books")
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.canSave } }
        assertTrue(viewModel.save())
        val status = engine.status.value
        assertTrue(DemoData.HOME_PC_ID in status.folders.single { it.id == "books" }.passwordDeviceIds)
        assertFalse("the plain folder keeps no password", DemoData.HOME_PC_ID in status.folders.single { it.id == DemoData.FOLDER_ID }.passwordDeviceIds)
        assertFalse("saving a password does not change the device's trust", status.devices.single { it.id == DemoData.HOME_PC_ID }.untrusted)
        withTimeout(TIMEOUT) { viewModel.uiState.first { s -> s.choices.single { it.id == "books" }.hasPassword } }
        collector.cancel()
    }

    @Test
    fun changingAPasswordShowsTheCheckAndNeverTheStoredPassword() = runBlocking {
        engine.connectPendingDevices()
        engine.showPasswordCheck(DemoData.NAS_ID, PasswordCheck.WRONG)
        val viewModel = FolderPasswordViewModel(engine, DemoData.FOLDER_ID, DemoData.NAS_ID, forOffer = false).also(models::add)
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        val wrong = withTimeout(TIMEOUT) { viewModel.uiState.first { it.check == PasswordCheck.WRONG } }
        assertEquals("", wrong.password)
        assertEquals("NAS", wrong.deviceName)
        viewModel.onPassword("new password")
        viewModel.toggleReveal()
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.reveal && it.password == "new password" } }
        assertTrue(viewModel.save())
        // The NAS is offline: the password is checked when it connects.
        val checking = withTimeout(TIMEOUT) { viewModel.uiState.first { it.check == PasswordCheck.CHECKING } }
        assertTrue(checking.checking)
        assertFalse(checking.canSave)
        assertEquals("", checking.password)
        collector.cancel()
    }

    @Test
    fun openingFromAFolderPreselectsItAndKeepsTheOtherChoices() {
        val model = FolderPasswordViewModel(
            engine, DemoData.FOLDER_ID, DemoData.HOME_PC_ID, forOffer = false,
        ).also(models::add)
        assertEquals(DemoData.FOLDER_ID, model.uiState.value.folder?.id)
        assertEquals(setOf(DemoData.FOLDER_ID, "books"), model.uiState.value.choices.map { it.id }.toSet())
    }

    @Test
    fun anOfferWaitsForThePasswordResultAndCanBeCorrectedAfterARejection() = runBlocking {
        engine.addDevice(DemoData.SCANNED_DEVICE_ID, untrusted = true)
        engine.connectPendingDevices()
        val offer = engine.status.value.pendingOffers.single()
        val firstResult = CompletableDeferred<PasswordCheck>()
        val retryResult = CompletableDeferred<PasswordCheck>()
        val wrapped = object : SyncEngine by engine {
            var writes = 0

            override fun setFolderPassword(folderId: String, deviceId: String, password: String): Deferred<Boolean> {
                writes++
                return engine.setFolderPassword(folderId, deviceId, password)
            }

            override suspend fun awaitFolderPassword(folderId: String, deviceId: String): PasswordCheck =
                if (writes == 0) firstResult.await() else retryResult.await()
        }
        val model = FolderPasswordViewModel(wrapped, offer.folderId, offer.deviceId, forOffer = true).also(models::add)
        withTimeout(TIMEOUT) {
            model.onPassword("first password")
            assertTrue(model.save())
            val checking = model.uiState.first { it.checking }
            assertEquals(PasswordCheck.CHECKING, checking.check)
            assertFalse(checking.canSave)
            assertTrue(engine.status.value.pendingOffers.isEmpty())
            assertEquals(null, model.consumeAccepted())

            firstResult.complete(PasswordCheck.WRONG)
            model.uiState.first { it.check == PasswordCheck.WRONG }
            assertEquals(null, model.consumeAccepted())

            model.onPassword("corrected password")
            assertTrue(model.save())
            model.uiState.first { it.checking }
            assertEquals(1, wrapped.writes)
            retryResult.complete(PasswordCheck.ACCEPTED)
            model.uiState.first { it.acceptance.accepted != null }
            assertEquals(offer, model.consumeAccepted())
        }
    }

    @Test
    fun aFailedAcceptanceKeepsThePasswordAndTheOfferingPeerForRetry() = runBlocking {
        engine.addDevice(DemoData.SCANNED_DEVICE_ID, untrusted = true)
        engine.connectPendingDevices()
        val offer = engine.status.value.pendingOffers.single()
        var attempts = 0
        val wrapped = object : SyncEngine by engine {
            override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean {
                assertEquals(DemoData.SCANNED_DEVICE_ID, offer.deviceId)
                assertEquals("keep this password", password)
                if (attempts++ == 0) {
                    engine.ignoreFolder(offer)
                    return false
                }
                return engine.acceptFolder(offer, password)
            }
        }
        val model = FolderPasswordViewModel(wrapped, offer.folderId, offer.deviceId, forOffer = true).also(models::add)
        model.onPassword("keep this password")
        assertTrue(model.save())
        val failed = withTimeout(TIMEOUT) { model.uiState.first { it.acceptance.failed == offer } }
        assertEquals("keep this password", failed.password)
        assertEquals(null, model.consumeAccepted())

        assertTrue(model.save())
        val accepted = withTimeout(TIMEOUT) { model.uiState.first { it.acceptance.accepted == offer } }
        assertEquals("", accepted.password)
        assertEquals(offer, model.consumeAccepted())
        assertEquals(null, model.consumeAccepted())
    }

    @Test
    fun aFailedAcceptanceRetriesTheOfferEvenWhenItsPasswordIsAlreadyPublished() = runBlocking {
        engine.addDevice(DemoData.SCANNED_DEVICE_ID, untrusted = true)
        engine.connectPendingDevices()
        val offer = engine.status.value.pendingOffers.single()
        val wrapped = object : SyncEngine by engine {
            var attempts = 0

            override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean {
                // A failed acceptance can already have written the password.
                engine.acceptFolder(offer, password)
                return ++attempts == 2
            }

            override fun setFolderPassword(folderId: String, deviceId: String, password: String): Deferred<Boolean> =
                error("An unfinished offer must retry acceptance")
        }
        val model = FolderPasswordViewModel(wrapped, offer.folderId, offer.deviceId, forOffer = true).also(models::add)
        withTimeout(TIMEOUT) {
            model.onPassword("offer password")
            assertTrue(model.save())
            model.uiState.first { it.acceptance.failed == offer }
            assertTrue(engine.status.value.folders.any { offer.deviceId in it.passwordDeviceIds })
            assertTrue(model.save())
            model.uiState.first { it.acceptance.accepted == offer }
            assertEquals(2, wrapped.attempts)
        }
    }

    @Test
    fun restoredPendingOfferObservesTheCheckAndConsumesSuccessOnce() = runBlocking {
        engine.addDevice(DemoData.SCANNED_DEVICE_ID, untrusted = true)
        engine.connectPendingDevices()
        val offer = engine.status.value.pendingOffers.single()
        val result = CompletableDeferred<PasswordCheck>()
        val wrapped = object : SyncEngine by engine {
            override suspend fun awaitFolderPassword(folderId: String, deviceId: String): PasswordCheck {
                assertEquals(offer.folderId, folderId)
                assertEquals(offer.deviceId, deviceId)
                return result.await()
            }
        }
        val saved = SavedStateHandle()
        val model = FolderPasswordViewModel(wrapped, offer.folderId, offer.deviceId, forOffer = true, saved).also(models::add)
        withTimeout(TIMEOUT) {
            model.onPassword("typed offer password")
            assertTrue(model.save())
            model.uiState.first { it.checking && it.password.isEmpty() }
            val (key) = saved.keys().toList()
            val snapshot = checkNotNull(saved.get<ArrayList<String>>(key))
            assertEquals(arrayListOf(offer.folderId, offer.deviceId, offer.label, "CHECKING"), snapshot)
            model.viewModelScope.cancel()

            val restored = FolderPasswordViewModel(
                wrapped, offer.folderId, offer.deviceId, forOffer = true, SavedStateHandle(mapOf(key to ArrayList(snapshot))),
            ).also(models::add)
            assertTrue(restored.uiState.value.checking)
            assertEquals("", restored.uiState.value.password)
            result.complete(PasswordCheck.ACCEPTED)
            restored.uiState.first { it.acceptance.accepted != null }
            assertEquals(offer.folderId, restored.consumeAccepted()?.folderId)
            assertEquals(null, restored.consumeAccepted())
        }
    }

    private companion object {
        const val TIMEOUT = 5_000L
    }
}
