package app.avoska.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.TimeSource

class DemoSyncEngineTest {
    private val engine = DemoSyncEngine(CoroutineScope(Dispatchers.Unconfined), autoAdvance = false).apply {
        connectPendingDevices()
    }
    private val status get() = engine.status.value
    private fun ref(path: String) = FileRef(DemoData.FOLDER_ID, path)
    private fun entry(path: String): Entry = runBlocking {
        engine.fileList(DemoData.FOLDER_ID, ref(path).parent).first().entries.single { it.ref.path == path }
    }

    private fun downloading(path: String) = entry(path).state is EntryState.Downloading

    private val family = ref("Family archive 1998.mkv")
    private val conference = ref("Conference talk.mp4")
    private val drone = ref("Drone footage raw.mov")

    @Test
    fun untrustedComputerCannotBecomeAnIntroducer() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        assertEquals(AddDeviceResult.Added, engine.addDevice(peer, untrusted = true))
        assertFalse(engine.setIntroducer(peer, true))
        assertFalse(status.devices.single { it.id == peer }.introducer)
    }

    @Test
    fun removingAFolderEndsItsRunAndFreesItsCopiesAndParts() = runBlocking {
        assertTrue(engine.startSync())
        engine.advance(MB)
        val before = status
        val removed = DemoData.FOLDER_ID
        assertNull(engine.folderRemovalBytes(removed).first())
        engine.pauseSync()
        val bytes = requireNotNull(engine.folderRemovalBytes(removed).first())
        assertTrue(engine.removeFolder(removed))
        assertEquals(listOf("books"), status.folders.map { it.id })
        assertNull(status.sync)
        assertEquals(before.freeBytes + bytes, status.freeBytes)
        assertTrue(engine.fileList(removed, "").first().entries.isEmpty())
    }

    @Test
    fun removingADeviceKeepsItsFoldersAndLocalData() = runBlocking {
        val before = status
        val sizes = before.folders.associate { it.id to engine.folderRemovalBytes(it.id).first() }
        assertTrue(engine.removeDevice(DemoData.HOME_PC_ID))
        assertFalse(status.devices.any { it.id == DemoData.HOME_PC_ID })
        assertEquals(sizes, status.folders.associate { it.id to engine.folderRemovalBytes(it.id).first() })
        assertTrue(status.folders.single { it.id == "books" }.deviceIds.isEmpty())
        assertEquals(before.onDeviceBytes, status.onDeviceBytes)
    }

    @Test
    fun offlineDeviceRemovalLeavesTheConfigurationAlone() = runBlocking {
        engine.setOffline(true)
        val before = status
        assertFalse(engine.removeDevice(DemoData.HOME_PC_ID))
        assertEquals(before, status)
    }

    @Test
    fun automaticAcceptanceAndDeviceRemovalFollowTheMutationOrder() = runBlocking {
        val peer = DemoData.SCANNED_DEVICE_ID
        val offer = FolderOffer("media", "Media", peer)
        val initial = DemoData.initialState().copy(
            devices = listOf(Device(peer, "Computer", connected = true)),
            folders = emptyList(),
            offers = listOf(offer),
            connecting = false,
        )
        for (acceptFirst in listOf(false, true)) {
            val mutating = CountDownLatch(1)
            val release = CountDownLatch(1)
            val clock = object : TimeSource {
                override fun markNow() = TimeSource.Monotonic.markNow().also {
                    // The clock is read under the mutation lock, before the state is published.
                    mutating.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
            val demo = DemoSyncEngine(this, initial, autoAdvance = false, clock = clock)
            val accept = FutureTask { runBlocking { demo.acceptFolderAutomatically(offer) } }
            val remove = FutureTask { runBlocking { demo.removeDevice(peer) } }
            val first = thread(isDaemon = true, block = if (acceptFirst) accept::run else remove::run)
            try {
                assertTrue(mutating.await(10, TimeUnit.SECONDS))
                val second = thread(isDaemon = true, block = if (acceptFirst) remove::run else accept::run)
                val threads = ManagementFactory.getThreadMXBean()
                withTimeout(5_000) {
                    while (threads.getThreadInfo(second.id)?.lockOwnerId != first.id) delay(1)
                }
            } finally {
                release.countDown()
            }
            val expected = if (acceptFirst) AutomaticFolderAcceptResult.Accepted else AutomaticFolderAcceptResult.OfferChanged(0)
            assertEquals(expected, accept.get(10, TimeUnit.SECONDS))
            assertTrue(remove.get(10, TimeUnit.SECONDS))
            assertTrue(demo.status.value.devices.isEmpty())
            assertEquals(if (acceptFirst) listOf(offer.folderId) else emptyList(), demo.status.value.folders.map { it.id })
            assertTrue(demo.status.value.folders.all { it.deviceIds.isEmpty() })
        }
    }

    @Test
    fun demoDataMatchesTheMockups() {
        assertEquals(6_800 * MB, status.pendingBytes)
        assertEquals(14_200 * MB, entry("Series").sizeBytes)
        assertEquals(FileKind.FOLDER, entry("Series").kind)
        assertEquals(Connection.Online(connected = 2, total = 3), status.connection)
    }

    @Test
    fun deselectingAFolderDeletesEveryLocalCopyInsideAndFreesSpace() {
        engine.setKeep(ref("Series"), false)
        assertEquals(EntryState.NotSelected, entry("Series").state)
        assertEquals(0L, entry("Series").localBytes)
        assertEquals(41 * GB + 14_200 * MB, status.freeBytes)
        assertEquals(EntryState.OnDevice, entry("Altai trip 2024.mp4").state)
    }

    @Test
    fun syncDownloadsSelectedFilesInOrderAndEnds() {
        assertTrue(engine.startSync())
        assertTrue(downloading(family.path))
        engine.advance(5_600 * MB)
        assertEquals(EntryState.OnDevice, entry(family.path).state)
        assertTrue(downloading(conference.path))
        engine.advance(1_200 * MB)
        assertNull(status.sync)
        assertEquals(0L, status.pendingBytes)
        // Only the new file uses space; the outdated copy is replaced in place.
        assertEquals(41 * GB - 5_600 * MB, status.freeBytes)
    }

    @Test
    fun stopKeepsPartialDownloads() {
        engine.startSync()
        engine.advance(1_000 * MB)
        engine.stopSync()
        assertNull(status.sync)
        assertEquals(5_800 * MB, status.pendingBytes)
    }

    @Test
    fun syncDoesNotStartOffline() {
        engine.setOffline(true)
        assertFalse(engine.startSync())
        assertNull(status.sync)
        assertEquals(Connection.Disabled, status.connection)
    }

    @Test
    fun resumeWaitsForAConnection() {
        engine.startSync()
        engine.pauseSync()
        engine.setOffline(true)
        assertFalse(engine.resumeSync())
        assertTrue(status.sync!!.paused)
        engine.setOffline(false)
        assertEquals(Connection.Connecting, status.connection)
        assertFalse(engine.resumeSync())
        assertTrue(status.sync!!.paused)
        engine.connectPendingDevices()
        assertTrue(engine.resumeSync())
        assertFalse(status.sync!!.paused)
    }

    @Test
    fun goingOfflinePausesARunningSync() {
        engine.startSync()
        engine.setOffline(true)
        assertTrue(status.sync!!.paused)
    }

    @Test
    fun downloadNowFetchesOnlyThatFile() {
        assertNotNull(engine.downloadNow(drone))
        val sync = status.sync!!
        assertEquals(SyncKind.SINGLE_DOWNLOAD, sync.kind)
        assertEquals(1, sync.fileCount)
        assertTrue(downloading(drone.path))
        engine.advance(12_800 * MB)
        assertNull(status.sync)
        assertEquals(EntryState.Waiting(queued = false), entry(family.path).state)
        assertEquals(EntryState.OnDevice, entry(drone.path).state)
    }

    @Test
    fun downloadNowLeavesAPausedSyncPaused() {
        engine.startSync()
        engine.advance(1_000 * MB)
        engine.pauseSync()
        val syncId = status.sync!!.id
        val download = engine.downloadNow(drone)
        assertNotNull(download)
        assertEquals(SyncKind.SINGLE_DOWNLOAD, status.sync?.kind)
        assertEquals(download, status.sync!!.id)
        assertTrue(download != syncId)
        assertFalse(status.sync!!.paused)
        engine.advance(12_800 * MB)
        // The single download ended; the sync is back, still paused and untouched.
        val sync = status.sync!!
        assertEquals(syncId, sync.id)
        assertEquals(SyncKind.SYNC, sync.kind)
        assertTrue(sync.paused)
        assertEquals(1_000 * MB, sync.doneBytes)
        assertEquals(EntryState.Downloading(1_000 * MB, 5_600 * MB), entry(family.path).state)
    }

    @Test
    fun aPausedDownloadReplacedByAnotherKeepsWaitingInTheSetAsideSync() {
        val courses = ref("Courses/Kotlin basics.mp4")
        engine.startSync()
        engine.pauseSync()
        engine.downloadNow(drone)
        engine.advance(1_000 * MB)
        engine.pauseSync()
        assertNotNull(engine.downloadNow(courses))
        // The paused drone download stays selected with its partial bytes, queued in the paused sync.
        assertTrue(entry(drone.path).keep)
        assertEquals(EntryState.Waiting(queued = true), entry(drone.path).state)
        engine.advance(2_900 * MB)
        val sync = status.sync!!
        assertEquals(SyncKind.SYNC, sync.kind)
        assertTrue(sync.paused)
        assertEquals(3, sync.fileCount)
        assertEquals(1_000 * MB, sync.doneBytes)
    }

    @Test
    fun aPausedDownloadReplacedByAnotherEndsAsATransferWhetherOrNotASyncIsSetAside() {
        val courses = ref("Courses/Kotlin basics.mp4")
        val first = engine.downloadNow(drone)!!
        engine.pauseSync()
        assertNotNull(engine.downloadNow(courses))
        assertFalse(present(first))

        engine.stopSync() // the courses download
        engine.stopSync() // the set-aside drone download
        assertTrue(engine.startSync())
        val sync = status.sync!!.id
        engine.pauseSync()
        val second = engine.downloadNow(drone)!!
        engine.pauseSync()
        assertNotNull(engine.downloadNow(courses))
        assertFalse(present(second))
        assertTrue("the set-aside sync keeps its ID", present(sync))
    }

    private fun present(id: Long) = runBlocking { engine.transferPresent(id).first() }

    @Test
    fun downloadNowDuringARunningSyncFetchesThatFileFirst() {
        engine.startSync()
        // The tap joins the running sync: it gets the sync's ID.
        assertEquals(status.sync!!.id, engine.downloadNow(drone))
        assertEquals(SyncKind.SYNC, status.sync?.kind)
        assertTrue(downloading(drone.path))
    }

    @Test
    fun downloadNowChangesNothingWhenItCannotStart() {
        engine.setOffline(true)
        assertNull(engine.downloadNow(drone))
        assertFalse(entry(drone.path).keep)
        engine.setOffline(false)
        assertNull(engine.downloadNow(drone)) // still connecting
        assertFalse(entry(drone.path).keep)
        assertNull(engine.downloadNow(ref("Notes.pdf"))) // already on the device
    }

    @Test
    fun pairingAddsTheDeviceAndItsFolderOffer() = runBlocking {
        engine.addDevice(DemoData.SCANNED_DEVICE_ID)
        assertFalse(status.devices.single { it.id == DemoData.SCANNED_DEVICE_ID }.connected)
        engine.connectPendingDevices()
        assertTrue(status.devices.single { it.id == DemoData.SCANNED_DEVICE_ID }.connected)
        val offer = status.pendingOffers.single()
        assertEquals(DemoData.SCANNED_DEVICE_ID, offer.deviceId)
        engine.acceptFolder(offer)
        assertTrue(status.folders.any { it.id == offer.folderId })
        assertTrue(status.pendingOffers.isEmpty())
    }
}
