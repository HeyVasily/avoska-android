package app.avoska.ui.files

import app.avoska.engine.Entry
import app.avoska.engine.EntryState
import app.avoska.engine.FileKind
import app.avoska.engine.FileRef
import app.avoska.engine.ListSource
import app.avoska.engine.Listing
import app.avoska.engine.RemoteEntry
import app.avoska.engine.listingForBrowse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilesListTest {
    private val row = FileRow(Entry(FileRef("media", "video.mkv"), FileKind.VIDEO, 1, 0, false, EntryState.NotSelected, 0, hasLocalCopy = false), null)

    @Test
    fun anIndexedFolderWithNoSharingDevicePointsToPairingWhenEmpty() {
        fun list(rows: List<FileRow>, source: ListSource = ListSource.LIVE, listing: Listing? = Listing.INDEXED) =
            filesList(FilesTab.ALL, source, true, listing, rows, null, false, withoutSharingDevice = true)
        assertEquals(FilesList.NoPeer(null), list(emptyList()))
        assertEquals(FilesList.Rows(listOf(row), selectHint = false), list(listOf(row)))
        assertEquals(FilesList.Offline, list(emptyList(), ListSource.OFFLINE, listing = null))
    }

    @Test
    fun tableUsesTheFirstMatchingRow() {
        assertEquals(FilesList.Removed, list(ListSource.LIVE, configured = false, rows = listOf(row)))
        assertEquals(FilesList.Rows(listOf(row), true), list(ListSource.OFFLINE, rows = listOf(row), nothingChosen = true))
        assertEquals(FilesList.Rows(listOf(row), false), list(ListSource.FAILED, rows = listOf(row)))
        assertEquals(FilesList.NothingKept, list(ListSource.STARTING, tab = FilesTab.ON_DEVICE))
        assertEquals(FilesList.Empty, list(ListSource.FAILED, listing = Listing.INDEXED))
        assertEquals(FilesList.Offline, list(ListSource.OFFLINE, listing = Listing.UNCONFIRMED))
        assertEquals(FilesList.Unavailable, list(ListSource.FAILED))
        assertEquals(FilesList.Getting(), list(ListSource.STARTING))
        assertEquals(FilesList.NoPeer(PEER), list(ListSource.LIVE, listing = Listing.UNCONFIRMED))
        assertEquals(FilesList.Getting(PEER), list(ListSource.LIVE, listing = Listing.UNCONFIRMED, connectedFor = 29.seconds))
        assertEquals(FilesList.Empty, list(ListSource.LIVE, listing = Listing.UNCONFIRMED, connectedFor = 30.seconds))
        assertEquals(FilesList.Unavailable, list(ListSource.LIVE, connectedFor = 30.seconds))
    }

    @Test
    fun savedReceiptAloneDoesNotMakeAnUnavailableListEmpty() {
        val listing = listingForBrowse(receipt = true, tree = null)
        assertNull(listing)
        assertEquals(FilesList.Offline, list(ListSource.OFFLINE, listing = listing))
        assertEquals(FilesList.Getting(), list(ListSource.STARTING, listing = listing))
        assertEquals(FilesList.Unavailable, list(ListSource.FAILED, listing = listing))
        assertEquals(Listing.INDEXED, listingForBrowse(receipt = true, tree = emptyList()))
        assertEquals(Listing.INDEXED, listingForBrowse(receipt = false, tree = listOf(RemoteEntry("video.mkv", false, 1, 0))))
        val newBrowse = listingForBrowse(receipt = false, tree = emptyList())
        assertEquals(FilesList.Getting(PEER), list(ListSource.LIVE, listing = newBrowse, connectedFor = 1.seconds))
    }

    @Test
    fun all864InputCombinationsRespectTheAvailabilityInvariants() {
        var count = 0
        for (tab in FilesTab.entries)
            for (source in ListSource.entries)
                for (configured in listOf(false, true))
                    for (listing in listOf(null, Listing.UNCONFIRMED, Listing.INDEXED))
                        for (rows in listOf(null, emptyList(), listOf(row)))
                            for (elapsed in listOf(null, 29.seconds, 30.seconds))
                                for (nothingChosen in listOf(false, true)) {
                                    val result = filesList(tab, source, configured, listing, rows, elapsed, nothingChosen, PEER)
                                    if (result is FilesList.Getting) {
                                        assertTrue(source == ListSource.STARTING ||
                                            (source == ListSource.LIVE && elapsed != null && elapsed < 30.seconds))
                                    }
                                    if (result == FilesList.Empty) assertTrue(listing != null)
                                    assertEquals(source == ListSource.LIVE && !configured, result == FilesList.Removed)
                                    count++
                                }
        assertEquals(864, count)
    }

    private fun list(
        source: ListSource,
        configured: Boolean = true,
        listing: Listing? = null,
        rows: List<FileRow>? = emptyList(),
        connectedFor: Duration? = null,
        tab: FilesTab = FilesTab.ALL,
        nothingChosen: Boolean = false,
    ) = filesList(tab, source, configured, listing, rows, connectedFor, nothingChosen, PEER)

    private companion object {
        const val PEER = "Office PC"
    }
}
