package app.avoska.engine

import app.avoska.engine.NetworkLevel.EVERYWHERE
import app.avoska.engine.NetworkLevel.LOCAL
import app.avoska.engine.NetworkLevel.WIFI
import app.avoska.engine.NetworkLevel.WIFI_MOBILE
import app.avoska.engine.TransferClass.CHANGES
import app.avoska.engine.TransferClass.LARGE
import app.avoska.transfer.NetworkState
import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkLevelsTest {
    private val wifi = NetworkState(metered = false, roaming = false, key = "wifi")
    private val meteredWifi = NetworkState(metered = true, roaming = false, key = "metered")
    private val roaming = NetworkState(metered = true, roaming = true, key = "roaming")
    private val all = setOf(CHANGES, LARGE)

    @Test
    fun eachClassGoesOverTheInternetOnTheNetworksItsLevelAllows() {
        val defaults = SyncLevels()
        val networks = listOf(null, wifi, meteredWifi, roaming)
        assertEquals(
            listOf(emptySet(), all, setOf(CHANGES), emptySet()),
            networks.map { decide(defaults, it, local = false).internet },
        )
        // Unmetered roaming Wi-Fi counts by its metering, as before.
        assertEquals(all, decide(defaults, NetworkState(metered = false, roaming = true), local = false).internet)
        assertEquals(all, decide(SyncLevels(EVERYWHERE, EVERYWHERE), roaming, local = false).internet)
        assertEquals(emptySet<TransferClass>(), decide(SyncLevels(LOCAL, LOCAL), wifi, local = false).internet)
    }

    @Test
    fun aLocalComputerCarriesEverythingTheInternetCannot() {
        val defaults = SyncLevels()
        val local = Pass(SessionMode.LOCAL, all)
        // Everything allowed: one internet pass, the computer's local link is used within it.
        assertEquals(listOf(Pass(SessionMode.INTERNET, all)), decide(defaults, wifi, local = true).passes)
        // Large files held back on mobile data: they go local first, changes then over the internet.
        assertEquals(listOf(local, Pass(SessionMode.INTERNET, setOf(CHANGES))), decide(defaults, meteredWifi, local = true).passes)
        // Nothing allowed over the internet, or no network at all: local only.
        assertEquals(listOf(local), decide(defaults, roaming, local = true).passes)
        assertEquals(listOf(local), decide(defaults, null, local = true).passes)
        assertEquals(emptyList<Pass>(), decide(defaults, roaming, local = false).passes)
    }

    @Test
    fun theVisibleAppRunsAnInternetSessionOnlyWhereChangesMayUseIt() {
        val defaults = SyncLevels()
        assertEquals(SessionMode.INTERNET, decide(defaults, meteredWifi, local = false).session)
        assertEquals(SessionMode.LOCAL, decide(defaults, roaming, local = true).session)
        assertEquals(SessionMode.LOCAL, decide(SyncLevels(LOCAL, LOCAL), wifi, local = false).session)
    }

    @Test
    fun aWaitNamesWhatTheClassNeeds() {
        val defaults = SyncLevels()
        assertEquals(mapOf(LARGE to NetworkWait.WIFI), decide(defaults, meteredWifi, local = false).waits)
        assertEquals(mapOf(CHANGES to NetworkWait.NOT_ROAMING, LARGE to NetworkWait.WIFI), decide(defaults, roaming, local = false).waits)
        assertEquals(mapOf(CHANGES to NetworkWait.NO_NETWORK, LARGE to NetworkWait.NO_NETWORK), decide(defaults, null, local = false).waits)
        assertEquals(mapOf(CHANGES to NetworkWait.LOCAL, LARGE to NetworkWait.LOCAL), decide(SyncLevels(LOCAL, LOCAL), wifi, local = false).waits)
        // A local computer leaves nothing waiting.
        assertEquals(emptyMap<TransferClass, NetworkWait>(), decide(defaults, roaming, local = true).waits)
    }

    @Test
    fun anOverrideHoldsOnlyOnItsNetworkAndLargeBringsChanges() {
        val levels = SyncLevels(LOCAL, LOCAL)
        val large = Override(setOf(LARGE), networkKey = "metered", transferId = 1)
        assertEquals(all, decide(levels, meteredWifi, local = false, large).internet)
        assertEquals(emptySet<TransferClass>(), decide(levels, wifi, local = false, large).internet)
        assertEquals(emptySet<TransferClass>(), decide(levels, null, local = false, large).internet)
    }

    @Test
    fun aFileIsLargeByItsFullSizeOverTheThreshold() {
        val threshold = SyncLevels.DEFAULT_LARGE_BYTES
        assertEquals(CHANGES, classOf(threshold, threshold))
        assertEquals(LARGE, classOf(threshold + 1, threshold))
        val add = PhoneChange("1", "f", PhoneChange.Kind.NEW, to = "a.mkv", size = threshold + 1)
        assertEquals(LARGE, classOf(add, threshold))
        // Deletes and renames carry no content.
        assertEquals(CHANGES, classOf(add.copy(kind = PhoneChange.Kind.RENAME, from = "b.mkv"), threshold))
        assertEquals(CHANGES, classOf(add.copy(kind = PhoneChange.Kind.DELETE, from = "a.mkv", to = null), threshold))
    }

    @Test
    fun theNetworkLevelsAreOrderedAndClampedSoLargeNeverGoesWider() {
        assertEquals(listOf(LOCAL, WIFI, WIFI_MOBILE, EVERYWHERE), NetworkLevel.entries.sorted())
        assertEquals(SyncLevels(WIFI, WIFI), SyncLevels(WIFI, EVERYWHERE).clamped())
        assertEquals(SyncLevels.DEFAULT_LARGE_BYTES, SyncLevels(largeBytes = 7).clamped().largeBytes)
    }

    @Test
    fun aRequestLimitsThePassesToItsClassesAndWithoutTheInternetToLocalOnes() {
        val passes = decide(SyncLevels(), meteredWifi, local = true).passes
        val changesOnly = TransferRequest(SyncKind.UPDATE, classes = setOf(CHANGES))
        assertEquals(
            listOf(Pass(SessionMode.LOCAL, setOf(CHANGES)), Pass(SessionMode.INTERNET, setOf(CHANGES))),
            requestPasses(passes, changesOnly),
        )
        assertEquals(listOf(Pass(SessionMode.LOCAL, all)), requestPasses(passes, TransferRequest(SyncKind.UPDATE, internet = false)))
        // Large files only where the internet carries changes alone: nothing for the internet pass.
        assertEquals(listOf(Pass(SessionMode.LOCAL, setOf(LARGE))), requestPasses(passes, TransferRequest(SyncKind.UPDATE, classes = setOf(LARGE))))
    }
}
