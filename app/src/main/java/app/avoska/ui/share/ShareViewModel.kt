package app.avoska.ui.share

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.avoska.engine.AddFilesResult
import app.avoska.engine.ChangeRefusal
import app.avoska.engine.Connection
import app.avoska.engine.CopyProgress
import app.avoska.engine.FileList
import app.avoska.engine.ListSource
import app.avoska.engine.NewFile
import app.avoska.engine.PhoneChanges
import app.avoska.engine.SharedFolder
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Why nothing can be added yet. */
enum class ShareBlock { NOTHING_SHARED, NO_FOLDER, OFFLINE, STARTING }

/** A shared item with the name it gets and why that name cannot be used. */
data class ShareItem(val name: String, val size: Long?, val problem: ChangeRefusal? = null)

/** The copy of one added item. */
data class ShareCopy(val name: String, val progress: CopyProgress?)

data class ShareUiState(
    /** The library's folders that take files from the phone. */
    val folders: List<SharedFolder> = emptyList(),
    val folderId: String? = null,
    /** The directory inside the folder, "" for its root. */
    val dir: String = "",
    /** The directories in [dir]. */
    val dirs: List<String> = emptyList(),
    val items: List<ShareItem> = emptyList(),
    val block: ShareBlock? = null,
    /** Why the last Add was refused as a whole, such as no space. */
    val refusal: ChangeRefusal? = null,
    /** A shared item could not be opened when Add was tapped. */
    val openFailed: Boolean = false,
    val adding: Boolean = false,
    /** Set once the items are queued: each item's copy, null once copied. */
    val copies: List<ShareCopy>? = null,
) {
    val folderLabel: String? get() = folders.firstOrNull { it.id == folderId }?.label
    val canAdd: Boolean get() = block == null && folderId != null && !adding && copies == null && items.all { it.problem == null }
}

/**
 * The share target: picks a folder, a directory and names for what another app shares, then adds
 * it. [read] reads the shared items away from the main thread, since a provider can be slow.
 */
class ShareViewModel(private val engine: SyncEngine, read: () -> List<SharedSource>) : ViewModel() {
    private data class Local(
        val folderId: String? = null,
        val dir: String = "",
        /** Null until the shared items are read. */
        val sources: List<SharedSource>? = null,
        val names: List<String> = emptyList(),
        val refusal: ChangeRefusal? = null,
        /** A shared item could not be opened at Add. */
        val openFailed: Boolean = false,
        val adding: Boolean = false,
        val ids: List<String>? = null,
    )

    private val local = MutableStateFlow(Local())

    init {
        viewModelScope.launch {
            val sources = withContext(Dispatchers.IO) { read() }
            local.update { it.copy(sources = sources, names = sources.map { s -> s.name }) }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val listing = local.map { it.folderId to it.dir }.distinctUntilChanged().flatMapLatest { (folderId, dir) ->
        if (folderId == null) flowOf(null) else engine.fileList(folderId, dir).map<FileList, FileList?> { it }.onStart { emit(null) }
    }

    val uiState: StateFlow<ShareUiState> = combine(engine.status, listing, local, engine.phoneChanges, engine.copies) { status, list, ui, _, copies ->
        val sources = ui.sources
        val folders = status.folders.filter { it.takesChanges }
        val folderId = ui.folderId?.takeIf { id -> folders.any { it.id == id } } ?: folders.singleOrNull()?.id
        if (folderId != ui.folderId && ui.ids == null) local.update { it.copy(folderId = folderId, dir = "") }
        val block = when {
            sources == null -> ShareBlock.STARTING
            sources.isEmpty() -> ShareBlock.NOTHING_SHARED
            status.connection == Connection.Disabled -> ShareBlock.OFFLINE
            status.listSource != ListSource.LIVE -> ShareBlock.STARTING
            folders.isEmpty() -> ShareBlock.NO_FOLDER
            folderId != null && list == null -> ShareBlock.STARTING
            else -> null
        }
        // Names are checked only until the items are added; the copies' progress then changes alone.
        val check = folderId != null && block == null && ui.ids == null && !ui.adding
        val items = sources.orEmpty().mapIndexed { i, source ->
            ShareItem(ui.names[i], source.size, if (check) problem(checkNotNull(folderId), ui, i) else null)
        }
        ShareUiState(
            folders = folders,
            folderId = folderId,
            dir = if (folderId == ui.folderId) ui.dir else "",
            dirs = list?.entries.orEmpty().filter { it.isFolder }.map { it.name }.sortedWith(String.CASE_INSENSITIVE_ORDER),
            items = items,
            block = block,
            refusal = ui.refusal,
            openFailed = ui.openFailed,
            adding = ui.adding,
            copies = ui.ids?.mapIndexed { i, id -> ShareCopy(ui.names[i], copies[id]) },
        )
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, ShareUiState(block = ShareBlock.STARTING))

    private fun problem(folderId: String, ui: Local, index: Int): ChangeRefusal? {
        val name = ui.names[index]
        if ('/' in name) return ChangeRefusal.INVALID_NAME
        val folded = ui.names.map(PhoneChanges::foldCase)
        if (folded.indexOf(folded[index]) != index) return ChangeRefusal.NAME_TAKEN
        return engine.newFileRefusal(folderId, path(ui.dir, name))
    }

    fun selectFolder(id: String) = local.update { if (it.ids != null || it.adding) it else it.copy(folderId = id, dir = "", refusal = null) }

    fun openDir(name: String) = local.update { if (it.ids != null || it.adding) it else it.copy(dir = path(it.dir, name), refusal = null) }

    fun upDir() = local.update { if (it.ids != null || it.adding) it else it.copy(dir = it.dir.substringBeforeLast('/', ""), refusal = null) }

    fun rename(index: Int, name: String) =
        local.update { if (it.ids != null || it.adding) it else it.copy(names = it.names.toMutableList().also { names -> names[index] = name }, refusal = null) }

    /**
     * Opens every shared item, then adds them. An open item stays readable after this screen
     * closes and Android takes back the read permission the sharing app gave it, so later copies
     * in the queue do not fail. Leaving the screen does not stop it once started.
     */
    fun add() {
        val state = uiState.value
        val folderId = state.folderId ?: return
        if (!state.canAdd) return
        val ui = local.value
        val sources = ui.sources ?: return
        // A second tap before the first one's answer adds nothing.
        var started = false
        local.update { current ->
            started = !current.adding && current.ids == null
            if (started) current.copy(adding = true, refusal = null, openFailed = false) else current
        }
        if (!started) return
        viewModelScope.launch(NonCancellable) {
            val opened = mutableListOf<java.io.InputStream>()
            val files = try {
                withContext(Dispatchers.IO) {
                    sources.mapIndexed { i, source ->
                        val input = source.open().also(opened::add)
                        NewFile(path(ui.dir, ui.names[i]), source.size, discard = { runCatching { input.close() } }) { input }
                    }
                }
            } catch (e: Exception) {
                opened.forEach { runCatching { it.close() } }
                local.update { it.copy(adding = false, openFailed = true) }
                return@launch
            }
            val result = try {
                engine.addFiles(folderId, files)
            } catch (e: Exception) {
                AddFilesResult.Refused(files.map { ChangeRefusal.STORAGE })
            }
            when (result) {
                is AddFilesResult.Queued -> local.update { it.copy(adding = false, ids = result.ids) }
                // Item problems show by themselves; a refusal of the whole batch shows on its own.
                // Nothing is copied then: the opened items are closed here too.
                is AddFilesResult.Refused -> {
                    opened.forEach { stream -> runCatching { stream.close() } }
                    val refusal = result.refusals.firstOrNull { r -> r != null && r != ChangeRefusal.NAME_TAKEN && r != ChangeRefusal.INVALID_NAME }
                    local.update { it.copy(adding = false, refusal = refusal) }
                }
            }
        }
    }

    private companion object {
        fun path(dir: String, name: String) = if (dir.isEmpty()) name else "$dir/$name"
    }
}
