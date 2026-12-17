package app.avoska.ui.files

import app.avoska.SortOrder
import app.avoska.engine.Entry
import app.avoska.engine.FileList
import app.avoska.engine.NameSearch
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlin.coroutines.CoroutineContext

/**
 * Search results for [query] on the current tab, in the chosen order, from every shared folder.
 * [labels] names each folder for the rows. [unsearched] folders could not answer All files yet;
 * when none could, All files shows [waiting] instead.
 */
data class SearchResults(
    val query: String,
    val rows: List<FileRow>,
    val labels: Map<String, String> = emptyMap(),
    val unsearched: Int = 0,
    val waiting: FilesList? = null,
)

/** One shared folder's matches. */
data class FolderMatches(val folderId: String, val label: String, val list: FileList) {
    /** Whether All files could search it: its index is read and its listing works. */
    val searched: Boolean get() = list.listing != null && !list.acceptFailed
}

/** The engine's matches for [query] in every shared folder. */
data class SearchMatches(val query: String, val folders: List<FolderMatches>)

/**
 * The search of one screen: whether it is open, the typed text, and the engine's matches for it in
 * every shared folder once typing pauses for [DEBOUNCE_MILLIS]. Matching runs on [context], off
 * the main thread, one engine search per folder.
 */
class FileSearch(
    private val engine: SyncEngine,
    private val context: CoroutineContext = Dispatchers.Default,
) {
    private val text = MutableStateFlow<String?>(null)

    /** The typed text, null while the search is closed. */
    val query: StateFlow<String?> = text.asStateFlow()

    fun open() {
        if (text.value == null) text.value = ""
    }

    fun close() {
        text.value = null
    }

    fun type(value: String) {
        if (text.value != null) text.value = value
    }

    /** The last matches, so a screen coming back shows them at once instead of the folder's list. */
    @Volatile private var last: SearchMatches? = null

    /**
     * Null while the search is closed or its text is blank, so the screen shows the tab's own list.
     * A new collection starts with the last matches while they are for the current text.
     */
    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    val matches: Flow<SearchMatches?> = text
        // Text that folds to nothing, such as a lone accent, searches nothing.
        .map(::searched)
        .distinctUntilChanged()
        .debounce { if (it == null) 0L else DEBOUNCE_MILLIS }
        .distinctUntilChanged()
        .flatMapLatest { q -> if (q == null) flowOf(null) else everyFolder(q) }
        .onEach { last = it }
        .onStart { emit(last?.takeIf { it.query == searched(text.value) }) }
        .flowOn(context)

    private fun searched(value: String?): String? = value?.trim()?.takeIf { NameSearch.fold(it).isNotEmpty() }

    /** One engine search per shared folder, started again when the folders change. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun everyFolder(query: String): Flow<SearchMatches> = engine.status
        .map { status -> status.folders.map { it.id to it.label } }
        .distinctUntilChanged()
        .flatMapLatest { folders ->
            if (folders.isEmpty()) return@flatMapLatest flowOf(SearchMatches(query, emptyList()))
            combine(folders.map { (id, label) -> engine.searchFiles(id, query).map { FolderMatches(id, label, it) } }) {
                SearchMatches(query, it.toList())
            }
        }

    companion object {
        const val DEBOUNCE_MILLIS = 150L
    }
}

/**
 * The rows a tab shows for [matches]: every match on All files, the local copies on On device.
 * On All files, folders whose index is not read are counted; when no folder could answer, the
 * results are [waiting] instead.
 */
internal fun searchResults(
    matches: SearchMatches,
    tab: FilesTab,
    sort: SortOrder,
    /**
     * The row of an entry, on the On device tab or not: as the screen shows it, with a selection
     * change that is still being saved and what its folder allows.
     */
    row: (Entry, Boolean) -> FileRow = { entry, onDeviceTab -> FileRow(entry, onDeviceTab) },
    /** What All files shows while no folder can answer. */
    waiting: () -> FilesList = { FilesList.Getting() },
): SearchResults {
    val labels = matches.folders.associate { it.folderId to it.label }
    if (tab == FilesTab.ON_DEVICE) {
        val rows = matches.folders.flatMap { f -> f.list.onDevice.map { row(it, true) } }
        return SearchResults(matches.query, sortRows(rows, sort), labels)
    }
    val (searched, unsearched) = matches.folders.partition { it.searched }
    if (searched.isEmpty() && unsearched.isNotEmpty()) return SearchResults(matches.query, emptyList(), labels, unsearched.size, waiting())
    val rows = searched.flatMap { f -> f.list.entries.map { row(it, false) } }
    return SearchResults(matches.query, sortRows(rows, sort), labels, unsearched.size)
}

