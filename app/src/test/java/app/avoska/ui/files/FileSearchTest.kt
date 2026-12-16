package app.avoska.ui.files

import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.FileList
import app.avoska.engine.FileRef
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import app.avoska.SortOrder
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.awaitCancellation
import java.util.concurrent.atomic.AtomicInteger
import java.util.Collections

@OptIn(ExperimentalCoroutinesApi::class)
class FileSearchTest {
    private val demo = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false).apply {
        connectPendingDevices()
    }

    @Test
    fun theEngineIsAskedOnceTypingPauses() = runTest {
        val asked = mutableListOf<String>()
        val engine = object : SyncEngine by demo {
            override fun searchFiles(folderId: String, query: String): Flow<FileList> =
                flowOf(FileList(null, emptyList(), emptyList())).onStart { asked += query }
        }
        val search = FileSearch(engine, DemoData.FOLDER_ID, StandardTestDispatcher(testScheduler))
        val shown = mutableListOf<SearchMatches?>()
        backgroundScope.launch { search.matches.collect { shown += it } }
        search.open()
        // A lone accent searches nothing.
        search.type("\u0301")
        advanceTimeBy(FileSearch.DEBOUNCE_MILLIS * 2)
        runCurrent()
        assertNull(shown.last())
        for (text in listOf("c", "co", "con")) {
            search.type(text)
            advanceTimeBy(FileSearch.DEBOUNCE_MILLIS - 50)
        }
        advanceTimeBy(49)
        runCurrent()
        assertEquals(emptyList<String>(), asked)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(listOf("con"), asked)
        assertEquals("con", shown.last()?.query)
        // Closing clears the results at once.
        search.close()
        runCurrent()
        assertNull(shown.last())
        assertEquals(listOf("con"), asked)
    }

    @Test
    fun eachTabSearchesItsOwnFilesOffTheMainThreadAndRowsKeepTheirActions() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val threads = Collections.synchronizedList(mutableListOf<String>())
        val engine = object : SyncEngine by demo {
            override fun searchFiles(folderId: String, query: String): Flow<FileList> =
                demo.searchFiles(folderId, query).onStart { threads += Thread.currentThread().name }
        }
        // Opened in a subfolder, the search still covers the whole shared folder.
        val model = FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, "Series")
        try {
            fun await(condition: (FilesUiState) -> Boolean) =
                runBlocking { withTimeout(TIMEOUT) { model.uiState.first(condition) } }
            model.search.open()
            model.search.type("co")
            val all = await { it.search?.query == "co" }.search!!.rows.map { it.entry.ref.path }
            assertEquals(
                listOf("Courses", "Courses/Compose layouts.mp4", "Conference talk.mp4", "Courses/Workshop recording.mkv"),
                all,
            )
            assertTrue(threads.isNotEmpty() && threads.all { it.startsWith("DefaultDispatcher-worker") })

            model.selectTab(FilesTab.ON_DEVICE)
            val onDevice = await { it.tab == FilesTab.ON_DEVICE && it.search != null }.search!!.rows
            assertEquals(listOf("Conference talk.mp4"), onDevice.map { it.entry.ref.path })

            // A result outside the opened folder has its menu.
            model.selectTab(FilesTab.ALL)
            await { it.tab == FilesTab.ALL && it.search?.rows?.size == 4 }
            model.showMenu(FileRef(DemoData.FOLDER_ID, "Courses/Compose layouts.mp4"))
            assertNotNull(await { it.menu != null }.menu)

            model.search.type("zzz")
            assertEquals(emptyList<FileRow>(), await { it.search?.query == "zzz" }.search!!.rows)
            model.search.close()
            await { it.search == null && it.rows != null }
        } finally {
            val job = checkNotNull(model.viewModelScope.coroutineContext[Job])
            job.cancel()
            runBlocking { withTimeout(TIMEOUT) { job.join() } }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aSavedChoiceOnAResultInAnotherFolderStaysShownUntilTheSearchHasIt() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val ref = FileRef(DemoData.FOLDER_ID, "Courses/Compose layouts.mp4")
        // The search answers only when the test lets it: it still holds the file unselected.
        val served = MutableStateFlow(runBlocking { demo.searchFiles(DemoData.FOLDER_ID, "compose").first() })
        val engine = object : SyncEngine by demo {
            override fun searchFiles(folderId: String, query: String): Flow<FileList> = served
        }
        val model = FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, "")
        try {
            fun await(condition: (FilesUiState) -> Boolean) =
                runBlocking { withTimeout(TIMEOUT) { model.uiState.first(condition) } }
            fun keep(state: FilesUiState) = state.search?.rows?.single { it.entry.ref == ref }?.entry?.keep
            model.search.open()
            model.search.type("compose")
            val row = await { keep(it) == false }.search!!.rows.single { it.entry.ref == ref }
            model.toggleKeep(row, true)
            runBlocking { model.awaitSelectionWrites() }
            // Two changes of the screen's state after the save: the second sees what the first decided.
            model.showMenu(ref)
            await { it.menu != null }
            model.dismissMenu()
            assertEquals(true, keep(await { it.menu == null }))
        } finally {
            val job = checkNotNull(model.viewModelScope.coroutineContext[Job])
            job.cancel()
            runBlocking { withTimeout(TIMEOUT) { job.join() } }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aScreenComingBackShowsItsSearchAtOnce() = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val searches = AtomicInteger()
        // Only the first search answers, so a screen coming back can show only what it kept.
        val engine = object : SyncEngine by demo {
            override fun searchFiles(folderId: String, query: String): Flow<FileList> = flow {
                if (searches.getAndIncrement() == 0) emitAll(demo.searchFiles(folderId, query)) else awaitCancellation()
            }
        }
        val settings = AppSettings()
        val model = FilesViewModel(engine, settings, DemoData.FOLDER_ID, "", stopTimeoutMillis = 0)
        try {
            model.search.open()
            model.search.type("co")
            val shown = launch(Dispatchers.Default) { model.uiState.collect {} }
            val found = withTimeout(TIMEOUT) { model.uiState.first { it.search?.query == "co" } }.search
            shown.cancelAndJoin()

            val back = launch(Dispatchers.Default) { model.uiState.collect {} }
            withTimeout(TIMEOUT) { while (searches.get() < 2) delay(10) }
            settings.setSortOrder(SortOrder.SIZE)
            val returned = withTimeout(TIMEOUT) { model.uiState.first { it.sort == SortOrder.SIZE } }
            assertEquals(found!!.rows.map { it.entry.ref }.toSet(), returned.search?.rows?.map { it.entry.ref }?.toSet())
            back.cancel()
        } finally {
            val job = checkNotNull(model.viewModelScope.coroutineContext[Job])
            job.cancel()
            withTimeout(TIMEOUT) { job.join() }
            Dispatchers.resetMain()
        }
    }

    private companion object {
        const val TIMEOUT = 5_000L
    }
}
