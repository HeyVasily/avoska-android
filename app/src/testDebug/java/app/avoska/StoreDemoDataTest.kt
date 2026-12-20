package app.avoska

import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.EntryState
import app.avoska.engine.MB
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StoreDemoDataTest {
    @Test
    fun storeScenesShowEveryKindOfFolderAndSyncTheIsoFirst() = runBlocking {
        val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false)
        engine.reset(StoreDemoData.initialState())
        val folder = StoreDemoData.FOLDER_ID
        assertEquals(listOf(folder), engine.status.value.folders.map { it.id })

        val root = engine.fileList(folder, "").first().entries.map { it.name }.toSet()
        assertEquals(setOf("Apps", "Books", "Conferences", "Distributions", "Movies", "Podcasts", "Tickets"), root)
        val menuFile = engine.fileList(folder, "Tickets").first().entries.single { it.ref.path == StoreDemoData.MENU_FILE }
        assertEquals(EntryState.OnDevice, menuFile.state)

        assertTrue(engine.startSync())
        engine.advance(320 * MB)
        val iso = engine.fileList(folder, "Distributions").first().entries.single { it.ref.path == StoreDemoData.SYNCING }
        assertEquals(EntryState.Downloading(320 * MB, 790 * MB), iso.state)
    }
}
