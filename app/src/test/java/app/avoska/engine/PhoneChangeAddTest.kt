package app.avoska.engine

import app.avoska.transfer.NetworkState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Files shared from another app: queued as new files, copied into the outbox, refused by name. */
class PhoneChangeAddTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private fun changes() = PhoneChanges(File(tmp.root, "changes.json"), File(tmp.root, "outbox"))

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun sharedFilesAreCopiedAndQueuedAsNewFiles() {
        val changes = changes()
        val engine = engine(changes)
        val video = ByteArray(3 * 1024 * 1024 + 17) { (it % 251).toByte() }
        val result = runBlocking {
            engine.addFiles(FOLDER, listOf(
                NewFile("Clips/a.mp4", video.size.toLong()) { video.inputStream() },
                NewFile("Clips/b.txt", null) { "text".byteInputStream() },
            ))
        }
        val ids = (result as AddFilesResult.Queued).ids
        awaitTrue { changes.changes.value.all { it.state == PhoneChange.State.QUEUED } && engine.copies.value.isEmpty() }
        assertEquals(listOf("Clips/a.mp4", "Clips/b.txt"), changes.changes.value.map { it.to })
        assertEquals(listOf(video.size.toLong(), 4L), changes.changes.value.map { it.size })
        assertArrayEquals(video, changes.outboxFile(ids[0]).readBytes())
        assertEquals("text", changes.outboxFile(ids[1]).readText())
        assertTrue("no part file is left", changes.outbox.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        assertEquals(2, engine.status.value.queuedChanges)
    }

    @Test
    fun aLargeSharedFileCountsAsWaitingWhereLargeFilesWaitForWiFi() {
        val changes = changes()
        val mobile = NetworkState(metered = true, roaming = false, key = "mobile")
        val levels = SyncLevels(NetworkLevel.WIFI_MOBILE, NetworkLevel.WIFI, SyncLevels.LARGE_SIZES.first())
        val engine = engine(changes, decision = decide(levels, mobile, local = false))
        val video = ByteArray(2_000_000)
        runBlocking {
            engine.addFiles(FOLDER, listOf(
                NewFile("Clips/a.mp4", video.size.toLong()) { video.inputStream() },
                NewFile("Clips/b.txt", null) { "text".byteInputStream() },
            ))
        }
        awaitTrue { engine.status.value.queuedChanges == 2 }
        assertEquals(1 to video.size.toLong(), engine.status.value.let { it.waitingChanges to it.waitingSendBytes })
    }

    @Test
    fun aTakenOrInvalidNameRefusesTheWholeShare() {
        val changes = changes()
        val catalogue = Catalogue(File(tmp.root, "catalogue.json"), File(tmp.root, "library"))
        checkNotNull(catalogue.localPath(FileRef(FOLDER, "Film.mkv"))).apply { parentFile?.mkdirs(); writeText("film") }
        catalogue.put(FOLDER, FileIdentity("Film.mkv", 4, "2026-01-01T00:00:00Z", "v1", "hash"))
        catalogue.flush()
        val engine = engine(changes, catalogue)
        awaitTrue { engine.newFileRefusal(FOLDER, "film.MKV") != null }
        fun add(vararg names: String) = runBlocking { engine.addFiles(FOLDER, names.map { NewFile(it, 1) { "x".byteInputStream() } }) }

        assertEquals(AddFilesResult.Refused(listOf(null, ChangeRefusal.NAME_TAKEN)), add("new.mkv", "film.MKV"))
        assertEquals(AddFilesResult.Refused(listOf(ChangeRefusal.INVALID_NAME, ChangeRefusal.INVALID_NAME)), add(" lead.mkv", "a?.mkv"))
        assertEquals(AddFilesResult.Refused(listOf(null, ChangeRefusal.NAME_TAKEN)), add("same.mkv", "Same.mkv"))
        assertEquals(ChangeRefusal.NAME_TAKEN, engine.newFileRefusal(FOLDER, "Film.mkv/inside.mkv"))
        assertTrue(changes.changes.value.isEmpty())
        // A queued file takes its name too.
        assertTrue(add("new.mkv") is AddFilesResult.Queued)
        assertEquals(ChangeRefusal.NAME_TAKEN, engine.newFileRefusal(FOLDER, "NEW.mkv"))
        // Syncthing composes names, so a decomposed one is the same name and is queued composed.
        assertTrue(add("Cafe\u0301.txt") is AddFilesResult.Queued)
        assertEquals("Caf\u00e9.txt", changes.changes.value.last().to)
        assertEquals(ChangeRefusal.NAME_TAKEN, engine.newFileRefusal(FOLDER, "cafe\u0301.txt"))
    }

    @Test
    fun aFailedOrCancelledCopyLeavesNothingQueued() {
        val changes = changes()
        val engine = engine(changes)
        val failed = runBlocking {
            engine.addFiles(FOLDER, listOf(NewFile("broken.mp4", 10) { throw IOException("revoked") }))
        } as AddFilesResult.Queued
        awaitTrue { engine.copies.value[failed.ids.single()]?.failed == true }
        assertTrue(changes.changes.value.isEmpty())
        // The failure stays, with its place, until it is dismissed.
        assertEquals("broken.mp4", engine.copies.value.getValue(failed.ids.single()).path)
        assertTrue(runBlocking { engine.cancelChange(failed.ids.single()) })
        assertTrue(engine.copies.value.isEmpty())

        val reading = CountDownLatch(1)
        val endless = object : InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int { reading.countDown(); Thread.sleep(5); return len }
        }
        val cancelled = runBlocking { engine.addFiles(FOLDER, listOf(NewFile("endless.mp4", null) { endless })) } as AddFilesResult.Queued
        assertTrue(reading.await(10, TimeUnit.SECONDS))
        assertTrue(runBlocking { engine.cancelChange(cancelled.ids.single()) })
        awaitTrue { cancelled.ids.single() !in engine.copies.value }
        assertTrue(changes.changes.value.isEmpty())
        awaitTrue { changes.outbox.listFiles().orEmpty().isEmpty() }
    }

    @Test
    fun aStartDropsACopyAStopInterrupted() {
        val changes = changes()
        val entry = changes.add(PhoneChange("", FOLDER, PhoneChange.Kind.NEW, to = "half.mp4", state = PhoneChange.State.COPYING)).getOrThrow()
        changes.partFile(entry.id).apply { parentFile?.mkdirs(); writeText("half") }

        val restarted = changes()
        engine(restarted)
        awaitTrue { restarted.changes.value.isEmpty() }
        assertFalse(restarted.partFile(entry.id).exists())
    }

    private fun awaitTrue(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "the engine did not get there" }
            Thread.sleep(20)
        }
    }

    private fun engine(
        changes: PhoneChanges,
        catalogue: Catalogue = Catalogue(File(tmp.root, "catalogue.json"), File(tmp.root, "library")),
        decision: Decision = Decision.ANYWHERE,
    ): RestSyncEngine {
        val cache = StatusCache(File(tmp.root, "status.json"))
        cache.save(CachedStatus(PEER, emptyList(), listOf(SharedFolder(FOLDER, "Photos", 1, listOf(PEER)))))
        return RestSyncEngine(
            scope, NoProcess, File(tmp.root, "home"), File(tmp.root, "folders"), SelectionStore(File(tmp.root, "selection.json")),
            cache, catalogue, MutableStateFlow(decision),
            transferHost = object : TransferHost {
                override fun schedule(request: TransferRequest, estimatedBytes: Long, attempt: String?) = false
                override fun enqueueUpdate() = Unit
                override fun resumeUpdate() = false
            },
            deviceName = "Test phone",
            changes = changes,
        )
    }

    /** Syncthing never runs here. */
    private object NoProcess : SyncthingProcess {
        override fun stagedFiles(target: File): List<StagedFile> = emptyList()
        override fun discardStaged(target: File, folderId: String, names: List<String>, orphans: Boolean) = emptyList<String>()
        override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession = throw IOException("not here")
        override fun validateNetwork(networkJson: String): String? = null
        override fun stop() = Unit
        override fun isRunning() = false
        override fun failure() = ""
        override fun readIndex(folderId: String, known: String?) = remoteIndex(emptyList(), known)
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
