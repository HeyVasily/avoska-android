package app.avoska.ui.files

import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.FileList
import app.avoska.engine.FileRef
import app.avoska.engine.MB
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
import app.avoska.Sort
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
    fun eachFolderIsAskedOnceTypingPauses() = runTest {
        val asked = mutableListOf<Pair<String, String>>()
        val engine = object : SyncEngine by demo {
            override fun searchFiles(folderId: String, query: String): Flow<FileList> =
                flowOf(FileList(null, emptyList(), emptyList())).onStart { asked += folderId to query }
        }
        val search = FileSearch(engine, StandardTestDispatcher(testScheduler))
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
        assertEquals(emptyList<Pair<String, String>>(), asked)
        advanceTimeBy(2)
        runCurrent()
        val once = listOf(DemoData.FOLDER_ID to "con", DemoData.BOOKS_ID to "con")
        assertEquals(once, asked)
        assertEquals(listOf(DemoData.FOLDER_ID, DemoData.BOOKS_ID), shown.last()?.folders?.map { it.folderId })
        // Closing clears the results at once.
        search.close()
        runCurrent()
        assertNull(shown.last())
        assertEquals(once, asked)
    }

    @Test
    fun eachTabSearchesEveryFolderOffTheMainThreadAndResultsInAnotherFolderKeepTheirActions() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val threads = Collections.synchronizedList(mutableListOf<String>())
        val engine = object : SyncEngine by demo {
            override fun searchFiles(folderId: String, query: String): Flow<FileList> =
                demo.searchFiles(folderId, query).onStart { threads += Thread.currentThread().name }
        }
        // Opened in a subfolder of Movies, the search covers every shared folder.
        val model = FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, "Series")
        try {
            fun await(condition: (FilesUiState) -> Boolean) =
                runBlocking { withTimeout(TIMEOUT) { model.uiState.first(condition) } }
            fun FileRow.place() = entry.ref.folderId + ":" + entry.ref.path
            model.search.open()
            model.search.type("co")
            val all = await { it.search?.query == "co" }.search!!
            assertEquals(
                setOf(
                    "movies:Courses", "movies:Courses/Compose layouts.mp4", "movies:Conference talk.mp4",
                    "movies:Courses/Workshop recording.mkv", "books:Cookbook.pdf", "books:Travel/Corsica guide.pdf",
                ),
                all.rows.map { it.place() }.toSet(),
            )
            assertEquals("Books", all.labels[DemoData.BOOKS_ID])
            assertTrue(threads.isNotEmpty() && threads.all { it.startsWith("DefaultDispatcher-worker") })

            model.selectTab(FilesTab.ON_DEVICE)
            val onDevice = await { it.tab == FilesTab.ON_DEVICE && it.search != null }.search!!.rows
            assertEquals(setOf("movies:Conference talk.mp4", "books:Travel/Corsica guide.pdf"), onDevice.map { it.place() }.toSet())
            // Each result offers the changes its own folder takes, as in Files, and a pending change guards it.
            assertTrue(MenuAction.DELETE in onDevice.single { it.place() == "books:Travel/Corsica guide.pdf" }.menuActions)
            assertEquals(null, demo.deleteEverywhere(DemoData.BOOKS_ID, "Travel/Corsica guide.pdf"))
            val guarded = await { state -> state.search?.rows?.any { it.place() == "books:Travel/Corsica guide.pdf" && it.pending } == true }
            assertTrue(guarded.search!!.rows.none { it.place() == "movies:Conference talk.mp4" && it.pending })

            // A file of Books opens from a Movies screen once its download ends, and has its menu.
            model.selectTab(FilesTab.ALL)
            val cookbook = await { it.tab == FilesTab.ALL && it.search?.rows?.size == 6 }.search!!.rows
                .single { it.entry.ref == FileRef(DemoData.BOOKS_ID, "Cookbook.pdf") }
            model.showMenu(cookbook.entry.ref)
            assertEquals(cookbook.entry.ref, await { it.menu != null }.menu?.entry?.ref)
            model.dismissMenu()
            model.openFile(cookbook)
            runBlocking { model.awaitSelectionWrites() }
            demo.advance(24 * MB)
            assertEquals(cookbook.entry.ref, await { it.open != null }.open?.ref)
            model.openConsumed()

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
    fun allFilesNotesUnsearchedFoldersAndWaitsOnlyWhenNoFolderCanAnswer() {
        val found = runBlocking { demo.searchFiles(DemoData.FOLDER_ID, "co").first() }
        val searched = FolderMatches(DemoData.FOLDER_ID, "Movies", found)
        val unread = FolderMatches(DemoData.BOOKS_ID, "Books", FileList(null, emptyList(), emptyList()))
        val failed = FolderMatches("photos", "Photos", found.copy(acceptFailed = true))

        val some = searchResults(SearchMatches("co", listOf(searched, unread, failed)), FilesTab.ALL, Sort())
        assertEquals(found.entries.size, some.rows.size)
        assertEquals(2, some.unsearched)
        assertNull(some.waiting)

        val none = searchResults(SearchMatches("co", listOf(unread, failed)), FilesTab.ALL, Sort()) { FilesList.Offline }
        assertEquals(FilesList.Offline, none.waiting)
        assertEquals(emptyList<FileRow>(), none.rows)

        // On device needs no index: a folder still being read shows its local copies.
        val local = searchResults(SearchMatches("co", listOf(failed.copy(list = found.copy(listing = null)))), FilesTab.ON_DEVICE, Sort())
        assertEquals(found.onDevice.map { it.ref }, local.rows.map { it.entry.ref })
        assertNull(local.waiting)
    }

    @Test
    fun aSavedChoiceOnAResultInAnotherFolderStaysShownUntilTheSearchHasIt() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val ref = FileRef(DemoData.BOOKS_ID, "Cookbook.pdf")
        // Books answers only when the test lets it: it still holds the file unselected.
        val served = MutableStateFlow(runBlocking { demo.searchFiles(DemoData.BOOKS_ID, "cook").first() })
        val engine = object : SyncEngine by demo {
            override fun searchFiles(folderId: String, query: String): Flow<FileList> =
                if (folderId == DemoData.BOOKS_ID) served else demo.searchFiles(folderId, query)
        }
        val model = FilesViewModel(engine, AppSettings(), DemoData.FOLDER_ID, "")
        try {
            fun await(condition: (FilesUiState) -> Boolean) =
                runBlocking { withTimeout(TIMEOUT) { model.uiState.first(condition) } }
            fun keep(state: FilesUiState) = state.search?.rows?.singleOrNull { it.entry.ref == ref }?.entry?.keep
            model.search.open()
            model.search.type("cook")
            val row = await { keep(it) == false }.search!!.rows.single { it.entry.ref == ref }
            model.toggleKeep(row, true)
            runBlocking { model.awaitSelectionWrites() }
            assertTrue(runBlocking { demo.searchFiles(DemoData.BOOKS_ID, "cook").first() }.entries.single().keep)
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
        val answered = Collections.synchronizedSet(mutableSetOf<String>())
        // Only each folder's first search answers, so a screen coming back can show only what it kept.
        val engine = object : SyncEngine by demo {
            override fun searchFiles(folderId: String, query: String): Flow<FileList> = flow {
                searches.incrementAndGet()
                if (answered.add(folderId)) emitAll(demo.searchFiles(folderId, query)) else awaitCancellation()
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
            withTimeout(TIMEOUT) { while (searches.get() < 4) delay(10) }
            settings.setSort(Sort(SortOrder.SIZE, reversed = true))
            val returned = withTimeout(TIMEOUT) { model.uiState.first { it.sort == Sort(SortOrder.SIZE, reversed = true) } }
            assertEquals(found!!.rows.map { it.entry.ref }.toSet(), returned.search?.rows?.map { it.entry.ref }?.toSet())
            assertEquals(sortRows(found.rows, returned.sort), returned.search?.rows)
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
