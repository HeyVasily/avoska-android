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
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
    val adding: Boolean = false,
    /** Set once the items are queued: each item's copy, null once copied. */
    val copies: List<ShareCopy>? = null,
) {
    val folderLabel: String? get() = folders.firstOrNull { it.id == folderId }?.label
    val canAdd: Boolean get() = block == null && folderId != null && !adding && copies == null && items.all { it.problem == null }
}

/** The share target: picks a folder, a directory and names for what another app shares, then adds it. */
class ShareViewModel(private val engine: SyncEngine, private val sources: List<SharedSource>) : ViewModel() {
    private data class Local(
        val folderId: String? = null,
        val dir: String = "",
        val names: List<String>,
        val refusal: ChangeRefusal? = null,
        val adding: Boolean = false,
        val ids: List<String>? = null,
    )

    private val local = MutableStateFlow(Local(names = sources.map { it.name }))

    @OptIn(ExperimentalCoroutinesApi::class)
    private val listing = local.map { it.folderId to it.dir }.distinctUntilChanged().flatMapLatest { (folderId, dir) ->
        if (folderId == null) flowOf(null) else engine.fileList(folderId, dir).map<FileList, FileList?> { it }.onStart { emit(null) }
    }

    val uiState: StateFlow<ShareUiState> = combine(engine.status, listing, local, engine.phoneChanges, engine.copies) { status, list, ui, _, copies ->
        val folders = status.folders.filter { it.takesChanges }
        val folderId = ui.folderId?.takeIf { id -> folders.any { it.id == id } } ?: folders.singleOrNull()?.id
        if (folderId != ui.folderId && ui.ids == null) local.update { it.copy(folderId = folderId, dir = "") }
        val block = when {
            sources.isEmpty() -> ShareBlock.NOTHING_SHARED
            status.connection == Connection.Disabled -> ShareBlock.OFFLINE
            status.listSource != ListSource.LIVE -> ShareBlock.STARTING
            folders.isEmpty() -> ShareBlock.NO_FOLDER
            folderId != null && list == null -> ShareBlock.STARTING
            else -> null
        }
        val items = sources.mapIndexed { i, source ->
            val name = ui.names[i]
            ShareItem(name, source.size, if (folderId == null || block != null) null else problem(folderId, ui, i))
        }
        ShareUiState(
            folders = folders,
            folderId = folderId,
            dir = if (folderId == ui.folderId) ui.dir else "",
            dirs = list?.entries.orEmpty().filter { it.isFolder }.map { it.name }.sortedWith(String.CASE_INSENSITIVE_ORDER),
            items = items,
            block = block,
            refusal = ui.refusal,
            adding = ui.adding,
            copies = ui.ids?.mapIndexed { i, id -> ShareCopy(ui.names[i], copies[id]) },
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ShareUiState(items = sources.map { ShareItem(it.name, it.size) }))

    private fun problem(folderId: String, ui: Local, index: Int): ChangeRefusal? {
        val name = ui.names[index]
        if ('/' in name) return ChangeRefusal.INVALID_NAME
        val folded = ui.names.map(PhoneChanges::foldCase)
        if (folded.indexOf(folded[index]) != index) return ChangeRefusal.NAME_TAKEN
        return engine.newFileRefusal(folderId, path(ui.dir, name))
    }

    fun selectFolder(id: String) = local.update { if (it.ids != null) it else it.copy(folderId = id, dir = "", refusal = null) }

    fun openDir(name: String) = local.update { if (it.ids != null) it else it.copy(dir = path(it.dir, name), refusal = null) }

    fun upDir() = local.update { if (it.ids != null) it else it.copy(dir = it.dir.substringBeforeLast('/', ""), refusal = null) }

    fun rename(index: Int, name: String) =
        local.update { if (it.ids != null) it else it.copy(names = it.names.toMutableList().also { names -> names[index] = name }, refusal = null) }

    fun add() {
        val state = uiState.value
        val folderId = state.folderId ?: return
        if (!state.canAdd) return
        val ui = local.value
        local.update { it.copy(adding = true, refusal = null) }
        viewModelScope.launch {
            val files = sources.mapIndexed { i, source -> NewFile(path(ui.dir, ui.names[i]), source.size, source.open) }
            when (val result = engine.addFiles(folderId, files)) {
                is AddFilesResult.Queued -> local.update { it.copy(adding = false, ids = result.ids) }
                // Item problems show by themselves; a refusal of the whole batch shows on its own.
                is AddFilesResult.Refused -> local.update {
                    it.copy(adding = false, refusal = result.refusals.firstOrNull { r -> r != null && r != ChangeRefusal.NAME_TAKEN && r != ChangeRefusal.INVALID_NAME })
                }
            }
        }
    }

    private companion object {
        fun path(dir: String, name: String) = if (dir.isEmpty()) name else "$dir/$name"
    }
}
