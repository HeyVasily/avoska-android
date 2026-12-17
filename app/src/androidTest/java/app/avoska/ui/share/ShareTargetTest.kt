package app.avoska.ui.share

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.engine.AddFilesResult
import app.avoska.engine.CachedStatus
import app.avoska.engine.Catalogue
import app.avoska.engine.IndexedFile
import app.avoska.engine.NewFile
import app.avoska.engine.PhoneChange
import app.avoska.engine.PhoneChanges
import app.avoska.engine.RemoteEntry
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

/** Another app's content URI, shared to Avoska, is queued as a new file with the same bytes. */
@RunWith(AndroidJUnit4::class)
class ShareTargetTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "share-target-test").apply { deleteRecursively(); mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var shared: Uri? = null

    @After
    fun tearDown() {
        scope.cancel()
        shared?.let { context.contentResolver.delete(it, null, null) }
        root.deleteRecursively()
    }

    @Test
    fun aSharedContentUriIsQueuedAsANewFileWithItsBytes() {
        val bytes = ByteArray(2 * 1024 * 1024 + 5) { (it * 31 % 256).toByte() }
        val name = "avoska-share-${System.nanoTime()}.bin"
        val uri = checkNotNull(context.contentResolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, name) },
        )).also { shared = it }
        checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(bytes) }
        val intent = Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, uri)

        val source = SharedSources.read(context, intent).single()
        assertEquals(name, source.name)
        val changes = PhoneChanges(File(root, "changes.json"), File(root, "outbox"))
        val result = runBlocking { engine(changes).addFiles(FOLDER, listOf(NewFile("Inbox/${source.name}", source.size, source.open))) }
        val id = (result as AddFilesResult.Queued).ids.single()

        val deadline = System.nanoTime() + 30_000_000_000L
        while (changes.get(id)?.state != PhoneChange.State.QUEUED) {
            check(System.nanoTime() < deadline) { "the copy did not finish" }
            Thread.sleep(50)
        }
        assertEquals(PhoneChange.Kind.NEW, changes.get(id)?.kind)
        assertEquals("Inbox/$name", changes.get(id)?.to)
        assertArrayEquals(bytes, changes.outboxFile(id).readBytes())
    }

    private fun engine(changes: PhoneChanges): RestSyncEngine {
        val cache = StatusCache(File(root, "status.json"))
        cache.save(CachedStatus(PEER, emptyList(), listOf(SharedFolder(FOLDER, "Photos", 1, listOf(PEER)))))
        return RestSyncEngine(
            scope, NoProcess, File(root, "home"), File(root, "folders"), SelectionStore(File(root, "selection.json")),
            cache, Catalogue(File(root, "catalogue.json"), File(root, "library")), MutableStateFlow(null),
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
        override fun globalTree(folderId: String): List<RemoteEntry> = emptyList()
        override fun globalFiles(folderId: String, names: List<String>): List<IndexedFile> = emptyList()
        override fun startDownload(folderId: String, names: List<String>, target: File): String = throw IOException("not here")
        override fun downloadProgress(id: String): TransferProgress = throw IOException("not here")
        override fun cancelDownload(id: String) = Unit
        override fun stagedBytes(target: File) = 0L
    }

    private companion object {
        const val FOLDER = "photos"
        const val PEER = "L3WA3RA-ZVKBTPX-P3SL4BG-7WU4PDT-A4WHDEF-3VP7HLR-OCEJPG5-4D5FBAC"
    }
}
