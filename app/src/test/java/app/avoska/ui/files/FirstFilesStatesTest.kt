package app.avoska.ui.files

import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.Preferences
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.EngineStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
class FirstFilesStatesTest {
    private val clock = TestCoroutineScheduler()
    private val demo = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false, clock = clock.timeSource)
    private val folderId = DemoData.OFFERED_FOLDER_ID
    private val peer = DemoData.SCANNED_DEVICE_ID
    private lateinit var model: FilesViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher(clock))
        demo.addDevice(peer)
        demo.connectPendingDevices()
        model = FilesViewModel(demo, AppSettings(), folderId, dir = "")
    }

    @After
    fun tearDown() {
        model.viewModelScope.cancel()
        clock.runCurrent()
        Dispatchers.resetMain()
    }

    @Test
    fun waitsForTheAcceptedFoldersOwnIndex() {
        acceptFolder()
        val waiting = waitForState { it.title == DemoData.OFFERED_FOLDER_LABEL }.firstIndex as FirstIndex.Waiting
        assertEquals(DemoData.NEW_DEVICE_NAME, waiting.deviceName)
        demo.receiveIndex(DemoData.FOLDER_ID)
        assertFalse(folderId in demo.status.value.indexedFolders)
        demo.receiveIndex(folderId)
        waitForState { it.firstIndex == FirstIndex.Ready && it.rows?.isEmpty() == true }
    }

    @Test
    fun anEmptyFolderTimesOutFromItsOwnConnectionAndRestartsAfterDisconnect() {
        demo.setDeviceConnected(peer, false)
        acceptFolder()
        clock.advanceTimeBy(40_000)
        assertTrue(waitForState { it.title == DemoData.OFFERED_FOLDER_LABEL }.firstIndex is FirstIndex.Waiting)

        demo.setDeviceConnected(peer, true)
        clock.advanceTimeBy(20_000)
        demo.setDeviceConnected(peer, false)
        demo.setDeviceConnected(peer, true)
        clock.advanceTimeBy(10_000)
        clock.runCurrent()
        // The first deadline has passed. Changing tabs gives the UI an observable synchronization point.
        model.selectTab(FilesTab.ON_DEVICE)
        assertTrue(waitForState { it.tab == FilesTab.ON_DEVICE }.firstIndex is FirstIndex.Waiting)
        clock.advanceTimeBy(20_000)
        clock.runCurrent()
        model.selectTab(FilesTab.ALL)
        waitForState { it.tab == FilesTab.ALL && it.firstIndex == FirstIndex.Ready && it.rows?.isEmpty() == true }
    }

    @Test
    fun anOpenScreenWaitsForAnAcceptThenReportsTheFolderWasRemoved() {
        waitForState { it.title == folderId && it.firstIndex is FirstIndex.Waiting }
        acceptFolder()
        waitForState { it.title == DemoData.OFFERED_FOLDER_LABEL && it.firstIndex is FirstIndex.Waiting }
        demo.dropFolder(folderId)
        val removed = waitForState { it.firstIndex == FirstIndex.Removed }
        assertEquals(emptyList<FileRow>(), removed.rows)
    }

    @Test
    fun selectionHintRequiresNeitherSelectionsNorCopies() {
        val noFiles = demo.status.value.copy(hasSelectionOrCopies = false, hasPendingFiles = false, pendingBytes = 0, onDeviceBytes = 0)
        fun hint(engineStatus: EngineStatus) =
            (syncBar(engineStatus, Preferences()) as SyncBar.Idle).showSelectionHint

        assertTrue(hint(noFiles))
        assertFalse(hint(noFiles.copy(hasSelectionOrCopies = true)))
    }

    private fun acceptFolder() = demo.acceptFolder(demo.status.value.pendingOffers.single())

    private fun waitForState(predicate: (FilesUiState) -> Boolean) = runBlocking {
        withTimeout(5_000) { model.uiState.first { predicate(it) } }
    }
}
