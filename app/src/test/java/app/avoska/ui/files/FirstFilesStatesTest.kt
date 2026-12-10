package app.avoska.ui.files

import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.Preferences
import app.avoska.engine.DemoData
import app.avoska.engine.DemoFile
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.EngineStatus
import app.avoska.engine.FileKind
import app.avoska.engine.FileRef
import app.avoska.engine.LocalCopy
import app.avoska.engine.Listing
import app.avoska.ui.Screen
import app.avoska.ui.filesWhenConfigured
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FirstFilesStatesTest {
    private val clock = TestCoroutineScheduler()
    private val demo = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false, clock = clock.timeSource)
    private val folderId = DemoData.OFFERED_FOLDER_ID
    private val peer = DemoData.SCANNED_DEVICE_ID
    private val models = mutableListOf<FilesViewModel>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher(clock))
        runBlocking { demo.addDevice(peer) }
        demo.connectPendingDevices()
    }

    @After
    fun tearDown() {
        val jobs = models.map { checkNotNull(it.viewModelScope.coroutineContext[Job]) }
        jobs.forEach { it.cancel() }
        clock.runCurrent()
        runBlocking { withTimeout(5_000) { jobs.joinAll() } }
        Dispatchers.resetMain()
    }

    @Test
    fun acceptWaitsForThisFoldersIndexAndShowsItsRows() {
        acceptFolder()
        val model = model()
        model.await(FilesList.Getting(DemoData.NEW_DEVICE_NAME))
        demo.receiveIndex(DemoData.FOLDER_ID)
        assertEquals(Listing.UNCONFIRMED, runBlocking { demo.fileList(folderId, "").first().listing })
        demo.receiveIndex(folderId)
        model.await(FilesList.Empty)
        val ref = FileRef(folderId, "Video.mkv")
        demo.receiveIndex(folderId, listOf(DemoFile(ref, 60, 0, FileKind.VIDEO, false, LocalCopy.NONE)))
        val rows = waitForState(model) { it.list is FilesList.Rows }.list as FilesList.Rows
        assertEquals(listOf(ref), rows.entries.map { it.entry.ref })
    }

    @Test
    fun disconnectShowsNoPeerAndReconnectStartsANewDeadline() {
        acceptFolder()
        val model = model()
        model.await(FilesList.Getting(DemoData.NEW_DEVICE_NAME))
        clock.advanceTimeBy(20_000)
        demo.setDeviceConnected(peer, false)
        model.await(FilesList.NoPeer(DemoData.NEW_DEVICE_NAME))
        demo.setDeviceConnected(peer, true)
        model.await(FilesList.Getting(DemoData.NEW_DEVICE_NAME))
        clock.advanceTimeBy(29_999)
        model.selectTab(FilesTab.ON_DEVICE)
        model.await(FilesList.NothingKept)
        model.selectTab(FilesTab.ALL)
        model.await(FilesList.Getting(DemoData.NEW_DEVICE_NAME))
        clock.advanceTimeBy(1)
        clock.runCurrent()
        model.await(FilesList.Empty)
        demo.setDeviceConnected(peer, false)
        model.await(FilesList.NoPeer(DemoData.NEW_DEVICE_NAME))
    }

    @Test
    fun aWarmUnconfirmedListingShowsOfflineAfterTheEngineStops() {
        acceptFolder()
        val model = model()
        model.await(FilesList.Getting(DemoData.NEW_DEVICE_NAME))
        assertEquals(Listing.UNCONFIRMED, runBlocking { demo.fileList(folderId, "").first().listing })
        demo.setOffline(true)
        model.await(FilesList.Offline)
    }

    @Test
    fun aReusedFolderStartsWithAnUnconfirmedListing() {
        val offer = demo.status.value.pendingOffers.single()
        acceptFolder()
        val model = model()
        demo.receiveIndex(folderId)
        model.await(FilesList.Empty)
        demo.removeFolder(folderId)
        model.await(FilesList.Removed)
        runBlocking { demo.acceptFolder(offer) }
        model.await(FilesList.Getting(DemoData.NEW_DEVICE_NAME))
    }

    @Test
    fun anOpenOrRestoredRouteShowsRemovedAfterAnAuthoritativeRefresh() {
        acceptFolder()
        val open = model()
        open.await(FilesList.Getting(DemoData.NEW_DEVICE_NAME))
        demo.removeFolder(folderId)
        assertEquals(emptyList<FileRow>(), open.await(FilesList.Removed).rows.orEmpty())
        model().await(FilesList.Removed)
        demo.setOffline(true)
        model().await(FilesList.Offline)
    }

    @Test
    fun navigationWaitsUntilTheAcceptedFolderIsInTheConfiguration(): Unit = runBlocking {
        val opening = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { demo.status.filesWhenConfigured(folderId, peer) }
        assertFalse(opening.isCompleted)
        demo.acceptFolder(demo.status.value.pendingOffers.single().copy(deviceId = DemoData.HOME_PC_ID))
        yield()
        assertFalse("a share with a different computer cannot finish acceptance", opening.isCompleted)
        demo.acceptFolder(app.avoska.engine.FolderOffer(folderId, DemoData.OFFERED_FOLDER_LABEL, peer))
        assertEquals(Screen.Files(folderId), withTimeout(5_000) { opening.await() })
    }

    @Test
    fun selectionHintRequiresNeitherSelectionsNorCopies() {
        val noFiles = demo.status.value.copy(hasSelectionOrCopies = false, hasPendingFiles = false, pendingBytes = 0, onDeviceBytes = 0)
        fun hint(engineStatus: EngineStatus) =
            (syncBar(engineStatus, Preferences()) as SyncBar.Idle).showSelectionHint

        assertTrue(hint(noFiles))
        assertFalse(hint(noFiles.copy(hasSelectionOrCopies = true)))
    }

    private fun model() = FilesViewModel(demo, AppSettings(), folderId, dir = "").also(models::add)
    private fun acceptFolder() = runBlocking { demo.acceptFolder(demo.status.value.pendingOffers.single()) }
    private fun FilesViewModel.await(expected: FilesList) = waitForState(this) { it.list == expected }

    private fun waitForState(model: FilesViewModel, predicate: (FilesUiState) -> Boolean) = runBlocking {
        withTimeout(5_000) { model.uiState.first { predicate(it) } }
    }
}
