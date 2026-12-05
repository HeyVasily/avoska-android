package app.avoska.ui.files

import app.avoska.AppSettings
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.FileRef
import app.avoska.engine.MB
import app.avoska.engine.OpenTarget
import app.avoska.engine.SyncEngine
import app.avoska.open.OpenResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FilesViewModelTest {
    private val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false).apply {
        connectPendingDevices()
    }
    private lateinit var viewModel: FilesViewModel
    private val drone = FileRef(DemoData.FOLDER_ID, "Drone footage raw.mov")

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        viewModel = FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, dir = "")
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun row(name: String) = runBlocking {
        withTimeout(TIMEOUT) { viewModel.uiState.first { s -> s.rows.orEmpty().any { it.entry.name == name } } }
            .rows!!.single { it.entry.name == name }
    }

    @Test
    fun tappingAFileNotOnTheDeviceOpensItWhenTheDownloadEnds() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        viewModel.openFile(row("Drone footage raw.mov"))
        assertNull(viewModel.uiState.value.message)
        engine.advance(12_800 * MB)
        assertEquals(drone, withTimeout(TIMEOUT) { viewModel.uiState.first { it.open != null } }.open)
        viewModel.openConsumed()
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.open == null } }
        collector.cancel()
    }

    @Test
    fun leavingTheScreenCancelsTheOpen() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        viewModel.openFile(row("Drone footage raw.mov"))
        viewModel.cancelPendingOpen()
        engine.advance(12_800 * MB)
        withTimeout(TIMEOUT) {
            viewModel.uiState.first { s -> s.rows.orEmpty().any { it.entry.name == "Drone footage raw.mov" && it.entry.localBytes > 0 } }
        }
        assertNull(viewModel.uiState.value.message)
        assertNull(viewModel.uiState.value.open)
        collector.cancel()
    }

    @Test
    fun stoppingTheTapDownloadEndsThePendingOpenEvenWithASetAsideSync() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        engine.startSync()
        engine.pauseSync()
        viewModel.openFile(row("Drone footage raw.mov"))
        engine.stopSync() // stops the tap-download; the paused sync is still there
        // The view model sees the stop on another thread. Without this wait the later download
        // could reach it first, and the file would open.
        withTimeout(TIMEOUT) { while (viewModel.isOpenPending) delay(1) }
        assertTrue(engine.status.value.sync!!.paused)
        engine.resumeSync()
        engine.advance(6_800 * MB) // the sync finishes; the drone file was not part of it
        engine.downloadNow(drone)
        engine.advance(12_800 * MB) // downloaded later by another action: must not open now
        withTimeout(TIMEOUT) {
            viewModel.uiState.first { s -> s.rows.orEmpty().any { it.entry.name == "Drone footage raw.mov" && it.entry.localBytes > 0 } }
        }
        assertNull(viewModel.uiState.value.message)
        assertNull(viewModel.uiState.value.open)
        collector.cancel()
    }

    @Test
    fun anOutdatedCopyOpensAsItIsWithoutADownload() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        val talk = row("Conference talk.mp4")
        viewModel.openFile(talk)
        assertEquals(talk.entry.ref, withTimeout(TIMEOUT) { viewModel.uiState.first { it.open != null } }.open)
        assertEquals(null, engine.status.value.sync)
        collector.cancel()
    }

    @Test
    fun openOutcomes() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        val video = FileRef(DemoData.FOLDER_ID, "Altai trip 2024.mp4")
        val pdf = FileRef(DemoData.FOLDER_ID, "Notes.pdf")
        viewModel.opened(video, OpenResult.MISSING)
        // The state is combined on another thread: wait for this message, not the previous one.
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.message == FilesMessage.FileMissing } }
        viewModel.messageShown()
        viewModel.opened(pdf, OpenResult.NO_APP)
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.message == FilesMessage.NoApp } }
        viewModel.messageShown()

        viewModel.opened(video, OpenResult.NO_APP)
        assertEquals(NoPlayer(video), withTimeout(TIMEOUT) { viewModel.uiState.first { it.noPlayer != null } }.noPlayer)
        assertNull(viewModel.uiState.value.message)
        viewModel.vlcPageOpened(false)
        assertEquals(NoPlayer(video, showAddress = true), withTimeout(TIMEOUT) { viewModel.uiState.first { it.noPlayer?.showAddress == true } }.noPlayer)
        viewModel.vlcPageOpened(true)
        withTimeout(TIMEOUT) { viewModel.uiState.first { it.noPlayer == null } }
        viewModel.opened(video, OpenResult.OPENED)
        assertNull(viewModel.uiState.value.noPlayer)
        assertNull(viewModel.uiState.value.message)
        collector.cancel()
    }

    @Test
    fun deselectAsksOnlyWhenSomethingIsOnTheDevice() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        val onDevice = withTimeout(TIMEOUT) {
            viewModel.uiState.first { s -> s.rows.orEmpty().any { it.entry.localBytes > 0 && !it.entry.isFolder } }
        }.rows!!.first { it.entry.localBytes > 0 && !it.entry.isFolder }
        viewModel.toggleKeep(onDevice, false)
        assertEquals(onDevice.entry.ref, withTimeout(TIMEOUT) { viewModel.uiState.first { it.confirmRemove != null } }.confirmRemove?.entry?.ref)
        assertTrue(engine.status.value.onDeviceBytes > 0)
        viewModel.confirmRemove()
        withTimeout(TIMEOUT) {
            viewModel.uiState.first { s -> s.confirmRemove == null && s.rows.orEmpty().any { it.entry.ref == onDevice.entry.ref && it.entry.localBytes == 0L } }
        }

        engine.setKeep(drone, true)
        val selected = withTimeout(TIMEOUT) { viewModel.uiState.first { s -> s.rows.orEmpty().any { it.entry.ref == drone && it.entry.keep } } }
            .rows!!.single { it.entry.ref == drone }
        viewModel.toggleKeep(selected, false)
        assertNull(viewModel.uiState.value.confirmRemove)
        withTimeout(TIMEOUT) { viewModel.uiState.first { s -> s.rows.orEmpty().any { it.entry.ref == drone && !it.entry.keep } } }
        assertNull(viewModel.uiState.value.message)
        collector.cancel()
    }

    @Test
    fun aChoiceThatCouldNotBeSavedSaysSo() = runBlocking {
        val failing = object : SyncEngine by engine {
            override fun setKeep(ref: FileRef, keep: Boolean): Boolean {
                engine.setKeep(ref, keep)
                return false
            }
        }
        val model = FilesViewModel(failing, AppSettings(), DemoData.FOLDER_ID, dir = "")
        val collector = launch(Dispatchers.Default) { model.uiState.collect {} }
        val row = withTimeout(TIMEOUT) { model.uiState.first { s -> s.rows.orEmpty().any { it.entry.ref == drone } } }
            .rows!!.single { it.entry.ref == drone }
        model.toggleKeep(row, true)
        assertEquals(FilesMessage.SelectionNotSaved, withTimeout(TIMEOUT) { model.uiState.first { it.message != null } }.message)
        collector.cancel()
    }

    @Test
    fun rowsAreNullUntilLoaded() {
        val fresh = FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, dir = "")
        assertNull(fresh.uiState.value.rows)
        assertNull(fresh.uiState.value.onDeviceBytes)
        assertEquals("Movies", fresh.uiState.value.title)
    }

    @Test
    fun anOpenRequestSurvivesTheStateChangeThatConsumesIt() = runBlocking {
        // The lookup is slow, as on a large catalogue; the opener must still run once, with its result.
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : SyncEngine by engine {
            override fun openTarget(ref: FileRef): OpenTarget? {
                runBlocking { gate.await() }
                return null
            }
        }
        val model = FilesViewModel(slow, AppSettings(), DemoData.FOLDER_ID, dir = "")
        val collector = launch(Dispatchers.Default) { model.uiState.collect {} }
        val talk = FileRef(DemoData.FOLDER_ID, "Conference talk.mp4")
        val opened = kotlinx.coroutines.CompletableDeferred<OpenTarget?>()
        model.launchOpen(talk) { target ->
            opened.complete(target)
            OpenResult.MISSING
        }
        // The request is consumed at once; the open goes on.
        withTimeout(TIMEOUT) { model.uiState.first { it.open == null } }
        gate.complete(Unit)
        assertNull(withTimeout(TIMEOUT) { opened.await() })
        withTimeout(TIMEOUT) { model.uiState.first { it.message == FilesMessage.FileMissing } }
        collector.cancel()
    }

    private companion object {
        const val TIMEOUT = 5_000L
    }
}
