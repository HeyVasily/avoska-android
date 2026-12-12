package app.avoska

import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppSettingsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun introducerOfferDecisionSurvivesRestart() {
        val file = File(tmp.root, "settings.properties")
        AppSettings(file).answerIntroducerOffer()
        assertTrue(AppSettings(file).preferences.value.introducerOfferAnswered)
    }

    @Test
    fun sortOrderSurvivesRestartAndAnUnknownOneFallsBackToName() {
        val file = File(tmp.root, "settings.properties")
        AppSettings(file).setSortOrder(SortOrder.SIZE)
        assertEquals(SortOrder.SIZE, AppSettings(file).preferences.value.sortOrder)
        file.writeText(file.readText().replace("sortOrder=SIZE", "sortOrder=COLOUR"))
        assertEquals(SortOrder.NAME, AppSettings(file).preferences.value.sortOrder)
    }

    @Test
    fun settingsSurviveARestartAndBadFilesFallBackToDefaults() {
        val file = File(tmp.root, "settings.properties")
        assertEquals(Preferences(), AppSettings(file).preferences.value)
        AppSettings(file).apply {
            setOfflineMode(true)
            setSyncNetwork(SyncNetwork.ANY)
        }
        assertEquals(Preferences(SyncNetwork.ANY, offlineMode = true), AppSettings(file).preferences.value)
        val custom = NetworkServers(
            NetworkMode.CUSTOM,
            discovery = listOf("https://d1.example.org", "https://d2.example.org"),
            stun = listOf("s.example.org:3478"),
        )
        AppSettings(file).setNetworkServers(custom)
        assertEquals(custom, AppSettings(file).preferences.value.networkServers)
        file.writeText("syncNetwork=NOPE\nofflineMode=maybe\nnetworkServers=OFF\n")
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
