package app.avoska.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StatusCacheTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun roundTripsDevicesAndFoldersAndToleratesMissingOrBadFiles() {
        val file = File(tmp.root, "status.json")
        val cache = StatusCache(file)
        assertNull(cache.load())
        val status = CachedStatus(
            thisDeviceId = DemoData.THIS_DEVICE_ID,
            thisDeviceName = "Test phone",
            indexedFolders = setOf("e2e-media"),
            devices = listOf(Device(DemoData.SCANNED_DEVICE_ID, "Test computer", connected = false, lastSeen = java.time.Instant.parse("2026-12-13T08:30:00Z")), Device("X", null, connected = false)),
            folders = listOf(
                SharedFolder("e2e-media", "Test media", deviceCount = 1, syncedAtMillis = 1_765_000_000_000, listConfirmedMillis = 1_765_000_060_000),
                SharedFolder("books", "Books", deviceCount = 1),
            ),
            lastSyncMillis = 1_764_000_000_000,
            knownAddresses = mapOf(DemoData.SCANNED_DEVICE_ID to listOf("tcp://192.168.1.20:22000", "quic://192.168.1.20:22000")),
        )
        cache.save(status)
        assertEquals(status, StatusCache(file).load())
        file.writeText("[]")
        assertNull(StatusCache(file).load())
    }
}
