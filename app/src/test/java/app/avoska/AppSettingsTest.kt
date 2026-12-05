package app.avoska

import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppSettingsTest {
    @get:Rule
    val tmp = TemporaryFolder()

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
        file.writeText("syncNetwork=NOPE\nofflineMode=maybe\nnetworkServers=SOMETIMES\n")
        assertEquals(Preferences(), AppSettings(file).preferences.value)
    }
}
