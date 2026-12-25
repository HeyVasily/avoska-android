package app.avoska

import app.avoska.backup.BackupSettings
import app.avoska.engine.DataUsed
import app.avoska.engine.FileRef
import app.avoska.engine.NetworkLevel
import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncLevels
import app.avoska.engine.UserHold
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.YearMonth
import kotlin.concurrent.thread

class AppSettingsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun monthlyDataUsedAddsUpAndSurvivesRestart() {
        val file = File(tmp.root, "settings.properties")
        val december = YearMonth.of(2026, 12)
        val november = YearMonth.of(2026, 11)
        AppSettings(file).apply {
            addDataUsed(november, DataUsed(local = 5, internet = 7))
            addDataUsed(december, DataUsed(local = 100, internet = 1))
            addDataUsed(december, DataUsed(local = 20, internet = 2))
        }
        val expected = mapOf(november to DataUsed(5, 7), december to DataUsed(120, 3))
        assertEquals(expected, AppSettings(file).preferences.value.dataUsed)
        file.appendText("dataUsed=2026-10 1 2\\nnot a month 1 2\\n2026-09 x 2\n")
        assertEquals(mapOf(YearMonth.of(2026, 10) to DataUsed(1, 2)), AppSettings(file).preferences.value.dataUsed)
    }

    @Test
    fun aWriterWaitingForTheFileNeverRevertsANewerChange() {
        val file = File(tmp.root, "settings.properties")
        val settings = AppSettings(file)
        val month = YearMonth.of(2026, 12)
        // Writes take the settings' own lock; holding it parks the usage writer at the write.
        val usageWriter = synchronized(settings) {
            val writer = thread { settings.addDataUsed(month, DataUsed(local = 1, internet = 2)) }
            val deadline = System.nanoTime() + 10_000_000_000L
            while (writer.state != Thread.State.BLOCKED) {
                assertTrue("the usage writer did not wait for the settings lock", System.nanoTime() < deadline)
                Thread.yield()
            }
            // The user turns Offline mode on meanwhile (the lock is reentrant for this thread).
            settings.setOfflineMode(true)
            writer
        }
        usageWriter.join()
        val reopened = AppSettings(file).preferences.value
        assertTrue("the older snapshot did not overwrite Offline mode", reopened.offlineMode)
        assertEquals(DataUsed(local = 1, internet = 2), reopened.dataUsed[month])
        assertEquals(settings.preferences.value, reopened)
    }

    @Test
    fun theSetupSurvivesARestartAndARestoreAndEndsWithItsLastComputer() {
        val file = File(tmp.root, "settings.properties")
        AppSettings(file).updateSetup { Setup.adding(it, "A", hasFolders = false) }
        assertEquals(Setup(setOf("A")), AppSettings(file).preferences.value.setup)
        AppSettings(file).updateSetup { Setup.restoring(it, setOf("B"), keptId = true) }
        AppSettings(file).updateSetup { it?.copy(doneAt = mapOf("A" to 1_798_000_000_000)) }
        assertEquals(mapOf("A" to 1_798_000_000_000), AppSettings(file).preferences.value.setup?.doneAt)
        AppSettings(file).updateSetup { it?.copy(doneAt = emptyMap()) }
        val both = Setup(setOf("A", "B"), unseen = setOf("B"), keptId = true)
        assertEquals(both, AppSettings(file).preferences.value.setup)

        AppSettings(file).restore(BackupSettings.of(Preferences()))
        assertEquals(both, AppSettings(file).preferences.value.setup)
        AppSettings(file).updateSetup { Setup.adding(it?.copy(filesOpened = true), "C", hasFolders = true) }
        assertEquals(
            Setup(setOf("A", "B", "C"), unseen = setOf("B"), filesOpened = true),
            AppSettings(file).preferences.value.setup,
        )

        AppSettings(file).updateSetup { it?.without(setOf("A", "B", "C")) }
        assertEquals(null, AppSettings(file).preferences.value.setup)
        AppSettings(file).updateSetup { Setup.adding(it, "A", hasFolders = true) }
        assertTrue(AppSettings(file).preferences.value.setup?.filesOpened == true)
        file.appendText("setup={\n")
        assertEquals(null, AppSettings(file).preferences.value.setup)
    }

    @Test
    fun videosKeepPlayingWithTheScreenOffUntilTurnedOff() {
        val file = File(tmp.root, "settings.properties")
        assertTrue(AppSettings(file).preferences.value.playWithScreenOff)
        AppSettings(file).setPlayWithScreenOff(false)
        assertFalse(AppSettings(file).preferences.value.playWithScreenOff)
    }

    @Test
    fun introducerOfferDecisionSurvivesRestart() {
        val file = File(tmp.root, "settings.properties")
        AppSettings(file).answerIntroducerOffer()
        assertTrue(AppSettings(file).preferences.value.introducerOfferAnswered)
    }

    @Test
    fun sortSurvivesRestartAndAnUnknownOrderFallsBackToName() {
        val file = File(tmp.root, "settings.properties")
        for (sort in listOf(Sort(SortOrder.SIZE, reversed = true), Sort(SortOrder.SIZE))) {
            AppSettings(file).setSort(sort)
            assertEquals(sort, AppSettings(file).preferences.value.sort)
        }
        file.writeText(file.readText().replace("sortOrder=SIZE", "sortOrder=COLOUR"))
        assertEquals(Sort(), AppSettings(file).preferences.value.sort)
    }

    @Test
    fun settingsSurviveARestartAndBadFilesFallBackToDefaults() {
        val file = File(tmp.root, "settings.properties")
        assertEquals(Preferences(), AppSettings(file).preferences.value)
        val hold = UserHold(SyncKind.SINGLE_DOWNLOAD, paused = true, listOf(FileRef("films", "Été/\"a\" = b\\n.mkv")))
        AppSettings(file).apply {
            setOfflineMode(true)
            setChangesLevel(NetworkLevel.EVERYWHERE)
            setBackgroundSync(false)
            assertTrue(setUserHold(hold))
        }
        assertEquals(
            Preferences(
                SyncLevels(NetworkLevel.EVERYWHERE, NetworkLevel.WIFI), backgroundSync = false, offlineMode = true, userHold = hold,
            ),
            AppSettings(file).preferences.value,
        )
        val custom = NetworkServers(
            NetworkMode.CUSTOM,
            discovery = listOf("https://d1.example.org", "https://d2.example.org"),
            stun = listOf("s.example.org:3478"),
        )
        AppSettings(file).setNetworkServers(custom)
        assertEquals(custom, AppSettings(file).preferences.value.networkServers)
        file.writeText("changesNetwork=NOPE\nlargeNetwork=NOPE\nlargeFileBytes=7\nofflineMode=maybe\nbackgroundSync=maybe\nnetworkServers=OFF\n")
        assertEquals("invalid values fall back to the defaults", Preferences(networkServers = NetworkServers(NetworkMode.OFF)), AppSettings(file).preferences.value)
        // A truncated file has no network choice: fail closed, never the public servers.
        for (truncated in listOf("", "syncNetwork=WIFI\n")) {
            file.writeText(truncated)
            val prefs = AppSettings(file).preferences.value
            assertTrue(prefs.networkUnreadable)
            assertEquals(Preferences.UNREADABLE_NETWORK, prefs.networkJson())
        }
    }

    @Test
    fun theOldSyncNetworkSettingUpgradesWithoutWidening() {
        val file = File(tmp.root, "settings.properties")
        val upgrades = mapOf(
            "OFF" to (SyncLevels(NetworkLevel.LOCAL, NetworkLevel.LOCAL) to false),
            "WIFI" to (SyncLevels(NetworkLevel.WIFI, NetworkLevel.WIFI) to true),
            "WIFI_AND_MOBILE" to (SyncLevels(NetworkLevel.WIFI_MOBILE, NetworkLevel.WIFI_MOBILE) to true),
            "ANY" to (SyncLevels(NetworkLevel.EVERYWHERE, NetworkLevel.EVERYWHERE) to true),
        )
        for ((old, expected) in upgrades) {
            file.writeText("syncNetwork=$old\nbackgroundSync=true\nnetworkServers=PUBLIC\n")
            val prefs = AppSettings(file).preferences.value
            assertEquals(old, expected, prefs.levels to prefs.backgroundSync)
        }
        // A file of an earlier version without the key had the old default, Wi-Fi.
        file.writeText("networkServers=PUBLIC\n")
        assertEquals(SyncLevels(NetworkLevel.WIFI, NetworkLevel.WIFI), AppSettings(file).preferences.value.levels)
        // Saved once, the new keys win over the old one.
        AppSettings(file).setChangesLevel(NetworkLevel.EVERYWHERE)
        file.appendText("syncNetwork=OFF\n")
        assertEquals(SyncLevels(NetworkLevel.EVERYWHERE, NetworkLevel.WIFI), AppSettings(file).preferences.value.levels)
    }

    @Test
    fun largeFilesNeverGoWiderThanChanges() {
        val file = File(tmp.root, "settings.properties")
        val settings = AppSettings(file)
        settings.setLargeLevel(NetworkLevel.EVERYWHERE)
        assertEquals(SyncLevels(NetworkLevel.WIFI_MOBILE, NetworkLevel.WIFI_MOBILE), settings.preferences.value.levels)
        // Lowering Changes lowers Large with it; raising it again leaves Large where it is.
        settings.setChangesLevel(NetworkLevel.LOCAL)
        settings.setChangesLevel(NetworkLevel.EVERYWHERE)
        assertEquals(SyncLevels(NetworkLevel.EVERYWHERE, NetworkLevel.LOCAL), settings.preferences.value.levels)
        settings.setLargeBytes(3)
        assertEquals(SyncLevels.DEFAULT_LARGE_BYTES, settings.preferences.value.levels.largeBytes)
        // A file edited to a wider Large is clamped on load.
        file.writeText(file.readText().replace("changesNetwork=EVERYWHERE", "changesNetwork=WIFI").replace("largeNetwork=LOCAL", "largeNetwork=EVERYWHERE"))
        assertEquals(SyncLevels(NetworkLevel.WIFI, NetworkLevel.WIFI), AppSettings(file).preferences.value.levels)
    }

    @Test
    fun anUnreadableNetworkChoiceNeverFallsBackToThePublicServers() {
        val file = File(tmp.root, "settings.properties")
        AppSettings(file).setNetworkServers(NetworkServers(NetworkMode.OFF))
        file.writeText(file.readText().replace("networkServers=OFF", "networkServers=SOMETIMES"))
        val unreadable = AppSettings(file)
        assertTrue(unreadable.preferences.value.networkUnreadable)
        // The bridge refuses these options, so Syncthing does not start with any servers.
        assertEquals(Preferences.UNREADABLE_NETWORK, unreadable.preferences.value.networkJson())
        // Another setting saved meanwhile keeps it unreadable; a new choice clears it.
        unreadable.setOfflineMode(true)
        assertTrue(AppSettings(file).preferences.value.networkUnreadable)
        unreadable.setNetworkServers(NetworkServers())
        assertFalse(AppSettings(file).preferences.value.networkUnreadable)
        assertEquals("", AppSettings(file).preferences.value.networkJson())
    }
}
