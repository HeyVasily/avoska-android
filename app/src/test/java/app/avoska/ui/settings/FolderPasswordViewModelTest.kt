package app.avoska.ui.settings

import androidx.lifecycle.viewModelScope
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.PasswordCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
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
        assertFalse(checking.connected)
        assertEquals("", checking.password)
        collector.cancel()
    }

    private companion object {
        const val TIMEOUT = 5_000L
    }
}
