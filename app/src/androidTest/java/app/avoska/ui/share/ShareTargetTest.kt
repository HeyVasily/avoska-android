package app.avoska.ui.share

import android.content.Intent
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.avoska.engine.Connection
import app.avoska.engine.FileList
import app.avoska.engine.ListSource
import app.avoska.engine.Listing
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withTimeout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.engine.CachedStatus
import app.avoska.engine.Catalogue
import app.avoska.engine.Decision
import app.avoska.engine.IndexedFile
import app.avoska.engine.PhoneChange
import app.avoska.engine.PhoneChanges
import app.avoska.engine.RemoteIndex
import app.avoska.engine.RestSyncEngine
import app.avoska.engine.SelectionStore
import app.avoska.engine.SharedFolder
import app.avoska.engine.StagedFile
import app.avoska.engine.StatusCache
import app.avoska.engine.SyncthingProcess
import app.avoska.engine.SyncthingSession
import app.avoska.engine.TransferHost
import app.avoska.engine.TransferProgress
import app.avoska.engine.TransferRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

/**
 * Two files another app shares are both queued with their bytes, although the screen closes
 * right after Add and the sharing app's read permission ends then, before the second copy starts.
 */
@RunWith(AndroidJUnit4::class)
class ShareTargetTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "share-target-test").apply { deleteRecursively(); mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store = ViewModelStore()

    @After
    fun tearDown() {
        store.clear()
        scope.cancel()
        context.contentResolver.call(ForeignShareProvider.uri(""), "reset", null, null)
        root.deleteRecursively()
    }

    @Test
    fun sharedFilesAreQueuedWithTheirBytesWhenTheScreenClosesRightAfterAdd() {
        context.contentResolver.call(ForeignShareProvider.uri(""), "reset", null, null)
        val names = listOf("one.bin", "two.bin")
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("application/octet-stream")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(names.map(ForeignShareProvider::uri)))
        val changes = PhoneChanges(File(root, "changes.json"), File(root, "outbox"))
        val rest = engine(changes)
        // Connected and listed, as the screen needs before Add.
        val engine = object : SyncEngine by rest {
            override val status = MutableStateFlow(rest.status.value.copy(listSource = ListSource.LIVE, connection = Connection.Online(1, 1)))
            // After the engine has loaded the folder, as its own listing waits: the name checks read it once.
            override fun fileList(folderId: String, dir: String): Flow<FileList> =
                rest.fileList(folderId, dir).take(1).map { FileList(Listing.INDEXED, emptyList(), emptyList()) }
        }
        val share = ViewModelProvider.create(store, viewModelFactory {
            initializer { ShareViewModel(engine) { SharedSources.read(context, intent) } }
        })[ShareViewModel::class]

        runBlocking { withTimeout(TIMEOUT) { share.uiState.first { it.canAdd } } }
        assertEquals(names, share.uiState.value.items.map { it.name })
        share.add()
        // Done shows once the files are queued: the user leaves, and the read permission ends.
        runBlocking { withTimeout(TIMEOUT) { share.uiState.first { it.copies != null } } }
        context.contentResolver.call(ForeignShareProvider.uri(""), "revoke", null, null)
        store.clear()

        val deadline = System.nanoTime() + TIMEOUT * 1_000_000
        while (changes.changes.value.count { it.state == PhoneChange.State.QUEUED } < names.size) {
            check(rest.copies.value.values.none { it.failed }) { "a copy failed: ${rest.copies.value}" }
            check(System.nanoTime() < deadline) { "the copies did not finish: ${changes.changes.value}" }
            Thread.sleep(50)
        }
        for (name in names) {
            val entry = changes.changes.value.single { it.to == name }
            assertEquals(PhoneChange.Kind.NEW, entry.kind)
            assertArrayEquals(name, ForeignShareProvider.bytes(name), changes.outboxFile(entry.id).readBytes())
        }
    }

    private fun engine(changes: PhoneChanges): RestSyncEngine {
        val cache = StatusCache(File(root, "status.json"))
        cache.save(CachedStatus(PEER, emptyList(), listOf(SharedFolder(FOLDER, "Photos", 1, listOf(PEER)))))
        return RestSyncEngine(
            scope, NoProcess, File(root, "home"), File(root, "folders"), SelectionStore(File(root, "selection.json")),
            cache, Catalogue(File(root, "catalogue.json"), File(root, "library")), MutableStateFlow(Decision.ANYWHERE),
            transferHost = object : TransferHost {
                override fun schedule(request: TransferRequest, estimatedBytes: Long, attempt: String?) = false
                override fun enqueueUpdate() = Unit
                override fun resumeUpdate() = false
            },
            deviceName = "Test phone",
            changes = changes,
        )
    }

    /** Syncthing never runs here: the copy and the queue need none. */
    private object NoProcess : SyncthingProcess {
        override fun stagedFiles(target: File): List<StagedFile> = emptyList()
        override fun discardStaged(target: File, folderId: String, names: List<String>, orphans: Boolean) = emptyList<String>()
        override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession = throw IOException("not here")
        override fun validateNetwork(networkJson: String): String? = null
        override fun stop() = Unit
        override fun isRunning() = false
        override fun failure() = ""
        override fun readIndex(folderId: String, known: String?) = RemoteIndex("empty", emptyList()).takeUnless { it.revision == known }
        override fun globalFiles(folderId: String, names: List<String>): List<IndexedFile> = emptyList()
        override fun startDownload(folderId: String, names: List<String>, target: File): String = throw IOException("not here")
        override fun downloadProgress(id: String): TransferProgress = throw IOException("not here")
        override fun cancelDownload(id: String) = Unit
        override fun stagedBytes(target: File) = 0L
    }

    private companion object {
        const val FOLDER = "photos"
        const val TIMEOUT = 60_000L
        const val PEER = "L3WA3RA-ZVKBTPX-P3SL4BG-7WU4PDT-A4WHDEF-3VP7HLR-OCEJPG5-4D5FBAC"
    }
}
