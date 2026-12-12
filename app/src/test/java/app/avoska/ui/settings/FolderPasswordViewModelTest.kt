package app.avoska.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.FolderOffer
import app.avoska.engine.FolderPasswordRestore
import app.avoska.engine.PasswordCheck
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FolderPasswordViewModelTest {
    private val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false)
    private val models = mutableListOf<FolderPasswordViewModel>()
    private val folderId = DemoData.FOLDER_ID
    private val peer = DemoData.HOME_PC_ID
    private val passwordInput = "fixture entry"

    @Before
    fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After
    fun tearDown() {
        models.forEach { it.viewModelScope.cancel() }
        Dispatchers.resetMain()
    }

    private fun model(
        engine: SyncEngine = this.engine,
        folder: String = folderId,
        device: String = peer,
        offer: Boolean = false,
        saved: SavedStateHandle = SavedStateHandle(),
    ) = FolderPasswordViewModel(engine, folder, device, offer, saved).also(models::add)

    private suspend fun offer(): FolderOffer {
        engine.addDevice(DemoData.SCANNED_DEVICE_ID, untrusted = true)
        engine.connectPendingDevices()
        return engine.status.value.pendingOffers.single()
    }

    @Test
    fun aFolderBannerPreselectsItsFolderAndKeepsTheOtherChoices() {
        val state = model().uiState.value
        assertEquals(folderId, state.folder?.id)
        assertEquals(setOf(folderId, "books"), state.choices.map { it.id }.toSet())
    }

    @Test
    fun saveUsesOnlyTheWriteReceiptAndKeepsTheFormEditable() = runBlocking {
        val first = CompletableDeferred<Boolean>()
        val second = CompletableDeferred<Boolean>()
        val wrapped = object : SyncEngine by engine {
            var writes = 0
            override fun setFolderPassword(folderId: String, deviceId: String, password: String): Deferred<Boolean> =
                if (writes++ == 0) first else second
        }
        val model = model(wrapped)
        assertFalse(model.save())
        model.onPassword(passwordInput)
        assertTrue(model.save())
        val saving = withTimeout(TIMEOUT) { model.uiState.first { it.operation == PasswordFormOperation.SAVING } }
        assertFalse(saving.canEdit)
        engine.showPasswordProblem(peer, PasswordCheck.WRONG)
        first.complete(false)
        val failed = withTimeout(TIMEOUT) { model.uiState.first { it.operation == PasswordFormOperation.RETRY } }
        assertTrue(failed.canSave)
        assertTrue(model.save())
        second.complete(true)
        val saved = withTimeout(TIMEOUT) { model.uiState.first { it.operation == PasswordFormOperation.SAVED } }
        assertTrue(saved.password.isEmpty())
        assertTrue(saved.canEdit)
        assertEquals(true, saved.folder?.hasPassword)
        assertEquals(PasswordCheck.WRONG, engine.status.value.devices.single { it.id == peer }.password)
    }

    @Test
    fun aPartialOfferRetriesTheFullAcceptAndNavigatesOnItsLocalSuccess() = runBlocking {
        val offer = offer()
        val wrapped = object : SyncEngine by engine {
            var attempts = 0
            override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean {
                engine.acceptFolder(offer, password)
                return ++attempts == 2
            }
            override fun setFolderPassword(folderId: String, deviceId: String, password: String): Deferred<Boolean> =
                error("An offer uses the acceptance sequence")
        }
        val model = model(wrapped, offer.folderId, offer.deviceId, offer = true)
        model.onPassword(passwordInput)
        assertTrue(model.save())
        withTimeout(TIMEOUT) { model.uiState.first { it.operation == PasswordFormOperation.RETRY } }
        assertNull(model.consumeAccepted())
        assertTrue(engine.status.value.folders.any { offer.deviceId in it.passwordDeviceIds })

        assertTrue(model.save())
        withTimeout(TIMEOUT) { model.uiState.first { it.accepted != null } }
        assertEquals(offer, model.consumeAccepted())
        assertNull(model.consumeAccepted())
        assertEquals(2, wrapped.attempts)
    }

    @Test
    fun theSnapshotTakenOnTapRestoresOnlyLocalOfferSetup() = runBlocking {
        val offer = offer()
        val submitted = CompletableDeferred<Boolean>()
        val wrapped = object : SyncEngine by engine {
            override suspend fun acceptFolder(offer: FolderOffer, password: String?) = submitted.await()
        }
        val original = SavedStateHandle()
        val submitting = model(wrapped, offer.folderId, offer.deviceId, offer = true, saved = original)
        submitting.onPassword(passwordInput)
        assertTrue(submitting.save())
        val snapshot = snapshot(original, offer.folderId, offer.deviceId)
        submitting.viewModelScope.cancel()

        val pending = model(engine, offer.folderId, offer.deviceId, offer = true, saved = SavedStateHandle(snapshot))
        val retry = withTimeout(TIMEOUT) { pending.uiState.first { it.operation == PasswordFormOperation.RETRY } }
        assertTrue(retry.password.isEmpty())
        assertNull(pending.consumeAccepted())
        assertTrue(engine.acceptFolder(offer, passwordInput))

        val complete = model(engine, offer.folderId, offer.deviceId, offer = true, saved = SavedStateHandle(snapshot))
        withTimeout(TIMEOUT) { complete.uiState.first { it.accepted != null } }
        assertEquals(offer.folderId, complete.consumeAccepted()?.folderId)
        assertNull(complete.consumeAccepted())

        engine.removeFolder(offer.folderId)
        val vanished = model(engine, offer.folderId, offer.deviceId, offer = true, saved = SavedStateHandle(snapshot))
        withTimeout(TIMEOUT) { vanished.uiState.first { it.operation == PasswordFormOperation.UNAVAILABLE } }
        assertNull(vanished.consumeAccepted())
    }

    @Test
    fun interruptedEditReadsThePasswordFlagWhileAnOwnedWriteUsesItsReceipt() = runBlocking {
        assertTrue(engine.setFolderPassword(folderId, peer, "existing fixture entry").await())
        val write = CompletableDeferred<Boolean>()
        val wrapped = object : SyncEngine by engine {
            override fun setFolderPassword(folderId: String, deviceId: String, password: String) = write
            override fun activeFolderPasswordWrite(folderId: String, deviceId: String): Deferred<Boolean> = write
        }
        val original = SavedStateHandle()
        val submitting = model(wrapped, saved = original)
        submitting.onPassword(passwordInput)
        assertTrue(submitting.save())
        val snapshot = snapshot(original, folderId, peer)
        submitting.viewModelScope.cancel()

        val lost = model(saved = SavedStateHandle(snapshot))
        val editing = withTimeout(TIMEOUT) { lost.uiState.first { it.operation == PasswordFormOperation.EDITING } }
        assertEquals(true, editing.folder?.hasPassword)
        assertTrue(editing.password.isEmpty())
        val owned = model(wrapped, saved = SavedStateHandle(snapshot))
        withTimeout(TIMEOUT) { owned.uiState.first { it.operation == PasswordFormOperation.SAVING } }
        write.complete(true)
        val saved = withTimeout(TIMEOUT) { owned.uiState.first { it.operation == PasswordFormOperation.SAVED } }
        assertTrue(saved.password.isEmpty())
    }

    @Test
    fun aFailedSaveShowsTheRefreshedPasswordFlagAfterRestoration() = runBlocking {
        val wrapped = object : SyncEngine by engine {
            override fun setFolderPassword(folderId: String, deviceId: String, password: String): Deferred<Boolean> {
                engine.setFolderPassword(folderId, deviceId, password)
                return CompletableDeferred(false)
            }
        }
        val state = SavedStateHandle(mapOf("passwordSubmission" to arrayListOf(folderId, peer, "SUBMITTING")))
        val model = model(wrapped, saved = state)
        val editing = withTimeout(TIMEOUT) { model.uiState.first { it.operation == PasswordFormOperation.EDITING } }
        assertEquals(false, editing.folder?.hasPassword)
        model.onPassword(passwordInput)
        assertTrue(model.save())
        val retry = withTimeout(TIMEOUT) { model.uiState.first { it.operation == PasswordFormOperation.RETRY } }
        assertEquals(true, retry.folder?.hasPassword)
    }

    @Test
    fun oldVerdictSnapshotsRestoreConservativelyAndRetryThroughAccept() = runBlocking {
        val offer = offer()
        val wrapped = object : SyncEngine by engine {
            override suspend fun restoreFolderPassword(folderId: String, deviceId: String, forOffer: Boolean) =
                FolderPasswordRestore.Offer(offer, configured = false)
        }
        for (oldPhase in listOf("CHECKING", "CORRECTING")) {
            val state = SavedStateHandle(mapOf("passwordSubmission" to arrayListOf(offer.folderId, offer.deviceId, "old label", oldPhase)))
            val model = model(wrapped, offer.folderId, offer.deviceId, offer = true, saved = state)
            val retry = withTimeout(TIMEOUT) { model.uiState.first { it.operation == PasswordFormOperation.RETRY } }
            assertEquals(offer.label, retry.folder?.label)
            assertFalse(retry.canSave)
            assertNull(model.consumeAccepted())
        }
    }

    private fun snapshot(saved: SavedStateHandle, folderId: String, peerId: String): Map<String, ArrayList<String>> {
        val key = saved.keys().single()
        val fields = checkNotNull(saved.get<ArrayList<String>>(key))
        assertEquals(arrayListOf(folderId, peerId, "SUBMITTING"), fields)
        return mapOf(key to ArrayList(fields))
    }

    private companion object {
        const val TIMEOUT = 5_000L
    }
}
