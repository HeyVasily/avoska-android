package app.avoska.ui.common

import app.avoska.engine.SharedFolder
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncedAgoTest {
    @Test
    fun usesTheLargestWholeUnit() {
        assertEquals(Ago.JustNow, ago(-5_000))
        assertEquals(Ago.JustNow, ago(59_999))
        assertEquals(Ago.Minutes(1), ago(60_000))
        assertEquals(Ago.Minutes(59), ago(60 * 60_000L - 1))
        assertEquals(Ago.Hours(1), ago(60 * 60_000L))
        assertEquals(Ago.Hours(23), ago(24 * 60 * 60_000L - 1))
        assertEquals(Ago.Days(1), ago(24 * 60 * 60_000L))
        assertEquals(Ago.Days(40), ago(40 * 24 * 60 * 60_000L))
    }

    @Test
    fun theListsAgeReplacesTheSyncTimeUntilAComputerConfirmsTheList() {
        val folder = SharedFolder("media", "Media", deviceCount = 1, syncedAtMillis = 1_000, listConfirmedMillis = 2_000)
        assertEquals(FolderAge.ListFrom(2_000), folderAge(folder))
        assertEquals(FolderAge.Synced(1_000), folderAge(folder.copy(listCurrent = true)))
        assertEquals(FolderAge.Synced(1_000), folderAge(folder.copy(listConfirmedMillis = null)))
        assertEquals(null, folderAge(folder.copy(syncedAtMillis = null, listCurrent = true)))
    }
}
