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
import kotlinx.coroutines.flow.MutableStateFlow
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
        model.onPassword(folderId, passwordInput)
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
        assertEquals(PasswordCheck.WRONG, engine.status.value.devices.single { it.id == peer }.password)
    }

    /** An engine whose [status] the test publishes, recording manual accepts. */
    private inner class Published(initial: app.avoska.engine.EngineStatus) : SyncEngine by engine {
        override val status = MutableStateFlow(initial)
        val accepted = mutableListOf<Pair<FolderOffer, String?>>()
        override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean {
            accepted += offer to password
            return true
        }
    }

    private val protectedOffer = FolderOffer("secret", "Secret", peer, remoteEncrypted = true)

    @Test
    fun aRestoredOfferFormWaitsForItsOfferInsteadOfBecomingUnavailable() = runBlocking {
        val published = Published(engine.status.value.copy(pendingOffers = emptyList(), offersRead = false))
        val model = model(published, protectedOffer.folderId, peer, offer = true)
        model.onPassword(protectedOffer.folderId, passwordInput)
        val waiting = withTimeout(TIMEOUT) { model.uiState.first { it.password == passwordInput } }
        assertFalse(waiting.canSave)
        assertFalse(model.save())
        assertEquals(PasswordFormOperation.EDITING, model.uiState.first().operation)
        // Syncthing's offers are read and include it: Accept works without reopening the form.
        published.status.value = published.status.value.copy(pendingOffers = listOf(protectedOffer), offersRead = true)
        withTimeout(TIMEOUT) { model.uiState.first { it.canSave } }
        assertTrue(model.save())
        assertEquals(listOf(protectedOffer to passwordInput), published.accepted)
    }

    @Test
    fun anUntouchedOfferFormCannotRewriteAShareConfiguredMeanwhile() = runBlocking {
        val share = app.avoska.engine.SharedFolder(protectedOffer.folderId, "Secret", 1, listOf(peer))
        val published = Published(engine.status.value.copy(pendingOffers = emptyList(), folders = listOf(share), offersRead = true))
        val model = model(published, protectedOffer.folderId, peer, offer = true)
        model.onPassword(protectedOffer.folderId, passwordInput)
        val form = withTimeout(TIMEOUT) { model.uiState.first { it.password == passwordInput } }
        assertFalse(form.canSave)
        assertFalse(model.save())
        assertTrue(published.accepted.isEmpty())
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
        model.onPassword(offer.folderId, passwordInput)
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
    fun aFormRestoredAfterAFailedAcceptFollowsTheShareThatAcceptWrote() = runBlocking {
        val offer = offer()
        for (applied in listOf(false, true)) {
            val wrapped = object : SyncEngine by engine {
                override suspend fun acceptFolder(offer: FolderOffer, password: String?): Boolean {
                    if (applied) engine.acceptFolder(offer, password)
                    return false
                }
            }
            val original = SavedStateHandle()
            val failed = model(wrapped, offer.folderId, offer.deviceId, offer = true, saved = original)
            failed.onPassword(offer.folderId, passwordInput)
            assertTrue(failed.save())
            withTimeout(TIMEOUT) { failed.uiState.first { it.operation == PasswordFormOperation.RETRY } }
            val snapshot = snapshot(original, offer.folderId, offer.deviceId)
            failed.viewModelScope.cancel()

            val restored = model(engine, offer.folderId, offer.deviceId, offer = true, saved = SavedStateHandle(snapshot))
            val state = withTimeout(TIMEOUT) { restored.uiState.first { it.operation != PasswordFormOperation.RESTORING } }
            // The share is there: the form completes. Without it, Retry takes the password again.
            assertEquals(if (applied) PasswordFormOperation.SAVED else PasswordFormOperation.RETRY, state.operation)
            assertEquals(offer.folderId.takeIf { applied }, restored.consumeAccepted()?.folderId)
        }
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
        submitting.onPassword(offer.folderId, passwordInput)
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
    fun aBannerEditRestoresTheSubmittedFolderForBothAnOwnedWriteAndALostResponse() = runBlocking {
        val submittedFolder = "books"
        assertTrue(engine.setFolderPassword(submittedFolder, peer, "existing fixture entry").await())
        val write = CompletableDeferred<Boolean>()
        val wrapped = object : SyncEngine by engine {
            override fun setFolderPassword(folderId: String, deviceId: String, password: String): Deferred<Boolean> {
                assertEquals(submittedFolder, folderId)
                return write
            }

            override fun activeFolderPasswordWrite(folderId: String, deviceId: String): Deferred<Boolean>? =
                write.takeIf { folderId == submittedFolder && deviceId == peer }
        }
        val original = SavedStateHandle()
        val submitting = model(wrapped, saved = original)
        assertEquals(folderId, submitting.uiState.value.folder?.id)
        submitting.selectFolder(submittedFolder)
        submitting.onPassword(submittedFolder, passwordInput)
        assertTrue(submitting.save())
        val snapshot = snapshot(original, submittedFolder, peer)
        submitting.viewModelScope.cancel()

        val restarted = object : SyncEngine by engine {
            override suspend fun restoreFolderPassword(folderId: String, deviceId: String, forOffer: Boolean): FolderPasswordRestore {
                assertEquals(submittedFolder, folderId)
                assertEquals(peer, deviceId)
                assertFalse(forOffer)
                return engine.restoreFolderPassword(folderId, deviceId, forOffer)
            }
        }
        val lost = model(restarted, saved = SavedStateHandle(snapshot))
        val editing = withTimeout(TIMEOUT) { lost.uiState.first { it.operation == PasswordFormOperation.EDITING } }
        assertEquals(submittedFolder, editing.folder?.id)
        assertEquals(true, editing.folder?.hasPassword)
        assertTrue(editing.password.isEmpty())

        val owned = model(wrapped, saved = SavedStateHandle(snapshot))
        val saving = withTimeout(TIMEOUT) { owned.uiState.first { it.operation == PasswordFormOperation.SAVING } }
        assertEquals(submittedFolder, saving.folder?.id)
        write.complete(true)
        val saved = withTimeout(TIMEOUT) { owned.uiState.first { it.operation == PasswordFormOperation.SAVED } }
        assertTrue(saved.password.isEmpty())
    }

    @Test
    fun restoredEditsValidateThePeerAndOfferSnapshotsMatchTheExactRoute() {
        val wrapped = object : SyncEngine by engine {
            override suspend fun restoreFolderPassword(folderId: String, deviceId: String, forOffer: Boolean): FolderPasswordRestore =
                error("A snapshot for a different peer or offer route must be ignored")
        }
        val wrongPeer = SavedStateHandle(mapOf("passwordSubmission" to arrayListOf("books", DemoData.LAPTOP_ID, "SUBMITTING")))
        assertEquals(folderId, model(wrapped, saved = wrongPeer).uiState.value.folder?.id)
        val wrongOffer = SavedStateHandle(mapOf("passwordSubmission" to arrayListOf("books", peer, "SUBMITTING")))
        assertEquals(folderId, model(wrapped, offer = true, saved = wrongOffer).uiState.value.folder?.id)
    }

    @Test
    fun aLateBooksFieldCallbackCannotBindItsTextToMovies() = runBlocking {
        val wrapped = object : SyncEngine by engine {
            val configuration = engine.status.value
            override val status = MutableStateFlow(configuration.copy(folders = configuration.folders.filter { it.id == "books" }))
            val writes = mutableListOf<String>()

            override fun setFolderPassword(folderId: String, deviceId: String, password: String): Deferred<Boolean> {
                writes += folderId
                return CompletableDeferred(true)
            }
        }
        val model = model(wrapped, folder = "")
        val displayedFolder = checkNotNull(model.uiState.value.folder)
        assertEquals("books", displayedFolder.id)
        val booksFieldCallback = { text: String -> model.onPassword(displayedFolder.id, text) }

        wrapped.status.value = wrapped.configuration.copy(folders = wrapped.configuration.folders.filter { it.id == folderId })
        booksFieldCallback(passwordInput)
        val movies = withTimeout(TIMEOUT) { model.uiState.first { it.folder?.id == folderId } }
        assertTrue(movies.password.isEmpty())
        assertFalse(model.save())
        assertTrue(wrapped.writes.isEmpty())
    }

    @Test
    fun removingTheSelectedFolderClearsItsTextAndCannotWriteTheRemainingFolder() = runBlocking {
        val wrapped = object : SyncEngine by engine {
            var writes = 0
            override fun setFolderPassword(folderId: String, deviceId: String, password: String): Deferred<Boolean> {
                writes++
                return engine.setFolderPassword(folderId, deviceId, password)
            }
        }
        val model = model(wrapped, folder = "")
        model.selectFolder("books")
        model.onPassword("books", passwordInput)
        withTimeout(TIMEOUT) { model.uiState.first { it.canSave && it.folder?.id == "books" } }
        engine.removeFolder("books")
        val removed = withTimeout(TIMEOUT) { model.uiState.first { it.choices.size == 1 } }
        assertNull(removed.folder)
        assertTrue(removed.password.isEmpty())
        assertFalse(model.save())
        model.selectFolder(folderId)
        val selected = withTimeout(TIMEOUT) { model.uiState.first { it.folder?.id == folderId } }
        assertTrue(selected.password.isEmpty())
        assertFalse(model.save())
        assertEquals(0, wrapped.writes)
    }

    @Test
    fun aSavedFolderLeavesTheChoicesWhenFreshConfigRevokesItsShare() = runBlocking {
        val wrapped = object : SyncEngine by engine {
            override val status = MutableStateFlow(engine.status.value)
            var writes = 0

            override fun setFolderPassword(folderId: String, deviceId: String, password: String): Deferred<Boolean> {
                writes++
                return engine.setFolderPassword(folderId, deviceId, password).also { status.value = engine.status.value }
            }
        }
        val model = model(wrapped, folder = "books")
        model.onPassword("books", passwordInput)
        assertTrue(model.save())
        withTimeout(TIMEOUT) { model.uiState.first { it.operation == PasswordFormOperation.SAVED } }
        val current = wrapped.status.value
        wrapped.status.value = current.copy(folders = current.folders.map {
            if (it.id == "books") it.copy(deviceIds = emptyList(), passwordDeviceIds = emptySet()) else it
        })
        val revoked = withTimeout(TIMEOUT) { model.uiState.first { it.choices.size == 1 } }
        assertNull(revoked.folder)
        model.onPassword("books", passwordInput)
        assertFalse(model.save())
        assertEquals(1, wrapped.writes)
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
        model.onPassword(folderId, passwordInput)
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
