package app.avoska.ui.files

import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.Preferences
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.EngineStatus
import app.avoska.engine.Entry
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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
    private val demo = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false)
    private val folder = demo.status.value.folders.first()
    private val status = MutableStateFlow(demo.status.value.copy(indexedFolders = emptySet()))
    private lateinit var model: FilesViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher(clock))
        model = FilesViewModel(
            object : SyncEngine by demo {
                override val status = this@FirstFilesStatesTest.status
                override fun entries(folderId: String, dir: String) = flowOf(emptyList<Entry>())
            },
            AppSettings(),
            folder.id,
            dir = "",
        )
    }

    @After
    fun tearDown() {
        model.viewModelScope.cancel()
        clock.runCurrent()
        Dispatchers.resetMain()
    }

    @Test
    fun waitsForTheIndexOfThisFolder() {
        status.value = status.value.copy(indexedFolders = setOf("another-folder"))
        val waiting = waitForState { it.rows?.isEmpty() == true }.firstIndex as FirstIndex.Waiting
        assertTrue(waiting.deviceName in status.value.devices.map { it.name })
        status.value = status.value.copy(indexedFolders = setOf(folder.id))
        waitForState { it.firstIndex == FirstIndex.Ready }
    }

    @Test
    fun emptyFolderTimesOutFromItsOwnConnectionAndTheClockRestartsAfterDisconnect() {
        clock.advanceTimeBy(40_000)
        assertTrue(waitForState { it.rows?.isEmpty() == true }.firstIndex is FirstIndex.Waiting)

        connect()
        clock.advanceTimeBy(20_000)
        status.value = status.value.copy(folderConnections = emptyMap())
        connect()
        clock.advanceTimeBy(10_000)
        clock.runCurrent()
        // The first connection's deadline has passed. A changed label confirms the UI is up to date.
        status.value = status.value.copy(folders = listOf(folder.copy(label = "Renamed")))
        assertTrue(waitForState { it.title == "Renamed" }.firstIndex is FirstIndex.Waiting)
        clock.advanceTimeBy(20_000)
        clock.runCurrent()
        assertEquals(emptyList<FileRow>(), waitForState { it.firstIndex == FirstIndex.Ready }.rows)
    }

    @Test
    fun selectionHintRequiresNeitherSelectionsNorCopies() {
        val noFiles = status.value.copy(hasSelectionOrCopies = false, hasPendingFiles = false, pendingBytes = 0, onDeviceBytes = 0)
        fun hint(engineStatus: EngineStatus) =
            (syncBar(engineStatus, Preferences()) as SyncBar.Idle).showSelectionHint

        assertTrue(hint(noFiles))
        assertFalse(hint(noFiles.copy(hasSelectionOrCopies = true)))
    }

    private fun connect() {
        status.value = status.value.copy(folderConnections = mapOf(folder.id to clock.timeSource.markNow()))
    }

    private fun waitForState(predicate: (FilesUiState) -> Boolean) = runBlocking {
        withTimeout(5_000) { model.uiState.first { predicate(it) } }
    }
}
