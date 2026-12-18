package app.avoska.ui.files

import app.avoska.engine.SyncEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Pull to refresh of [folderId]'s list, or of every folder's when null; one at a time. */
internal class ListRefresh(private val engine: SyncEngine, private val scope: CoroutineScope, private val folderId: String?) {
    private val running = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = running.asStateFlow()

    fun start() {
        if (!running.compareAndSet(expect = false, update = true)) return
        scope.launch {
            try {
                engine.refreshList(folderId)
            } finally {
                running.value = false
            }
        }
    }
}
