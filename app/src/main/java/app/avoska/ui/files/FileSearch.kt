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
 * Search results for [query] on the current tab, in the chosen order. While the folder's index is
 * not read, All files shows [waiting], the tab's own state, instead.
 */
data class SearchResults(val query: String, val rows: List<FileRow>, val waiting: FilesList? = null)

/** The engine's matches for [query] across the whole shared folder. */
data class SearchMatches(val query: String, val list: FileList)

/**
 * The search of one Files screen: whether it is open, the typed text, and the engine's matches for
 * it once typing pauses for [DEBOUNCE_MILLIS]. Matching runs on [context], off the main thread.
 */
class FileSearch(
    private val engine: SyncEngine,
    private val folderId: String,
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
        .flatMapLatest { q -> if (q == null) flowOf(null) else engine.searchFiles(folderId, q).map { SearchMatches(q, it) } }
        .onEach { last = it }
        .onStart { emit(last?.takeIf { it.query == searched(text.value) }) }
        .flowOn(context)

    private fun searched(value: String?): String? = value?.trim()?.takeIf { NameSearch.fold(it).isNotEmpty() }

    companion object {
        const val DEBOUNCE_MILLIS = 150L
    }
}

/** The rows a tab shows for [matches]: every match on All files, the local copies on On device. */
internal fun searchResults(
    matches: SearchMatches,
    tab: FilesTab,
    sort: SortOrder,
    /** The entry as the screen shows it, with a selection change that is still being saved. */
    shown: (Entry) -> Entry = { it },
): SearchResults {
    val rows = when (tab) {
        FilesTab.ALL -> matches.list.entries.map { FileRow(shown(it)) }
        FilesTab.ON_DEVICE -> matches.list.onDevice.map { FileRow(shown(it), onDeviceTab = true) }
    }
    return SearchResults(matches.query, sortRows(rows, sort))
}
