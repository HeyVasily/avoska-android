package app.avoska.transfer

import app.avoska.SyncNetwork
import app.avoska.engine.PeerLinks
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncNetworkBlock
import app.avoska.engine.SyncPolicy
import app.avoska.engine.TransferPause
import app.avoska.engine.TransferResult
import org.junit.Assert.assertEquals
import org.junit.Test

class TransferNetworkTest {
    @Test
    fun usesMeteringAndRoamingOnTheDefaultNetwork() {
        val networks = listOf(
            null,
            NetworkState(metered = false, roaming = false), // Unmetered Wi-Fi
            NetworkState(metered = true, roaming = false), // Metered Wi-Fi
            NetworkState(metered = true, roaming = false), // Home cellular
            NetworkState(metered = true, roaming = true),
        )
        val expected = mapOf(
            SyncNetwork.OFF to List(5) { SyncNetworkBlock.OFF },
            SyncNetwork.WIFI to listOf(
                SyncNetworkBlock.WIFI_ONLY, null, SyncNetworkBlock.WIFI_ONLY, SyncNetworkBlock.WIFI_ONLY, SyncNetworkBlock.WIFI_ONLY,
            ),
            SyncNetwork.WIFI_AND_MOBILE to listOf(SyncNetworkBlock.NO_NETWORK, null, null, null, SyncNetworkBlock.ROAMING),
            SyncNetwork.ANY to listOf(SyncNetworkBlock.NO_NETWORK, null, null, null, null),
        )
        for ((setting, allowed) in expected) {
            assertEquals(setting.name, allowed, networks.map { it.block(setting) })
        }
    }

    @Test
    fun wifiSettingUsesMeteringEvenForARoamingNetwork() {
        val network = NetworkState(metered = false, roaming = true)
        assertEquals(null, network.block(SyncNetwork.WIFI))
        assertEquals(SyncNetworkBlock.ROAMING, network.block(SyncNetwork.WIFI_AND_MOBILE))
    }

    @Test
    fun wifiAllowsAMeteredNetworkWhileEveryConnectionIsLocal() {
        val hotspotOnMobileData = NetworkState(metered = true, roaming = false)
        val expected = mapOf(
            PeerLinks.UNKNOWN to SyncNetworkBlock.WIFI_ONLY,
            PeerLinks.NONE to SyncNetworkBlock.WIFI_ONLY,
            PeerLinks.LOCAL to null,
            PeerLinks.INTERNET to SyncNetworkBlock.WIFI_ONLY,
        )
        for ((links, block) in expected) {
            assertEquals(links.name, block, hotspotOnMobileData.block(SyncNetwork.WIFI, links))
        }
        val roaming = NetworkState(metered = true, roaming = true)
        assertEquals(null, roaming.block(SyncNetwork.WIFI, PeerLinks.LOCAL))
    }

    @Test
    fun localConnectionsNeedADefaultNetwork() {
        val none: NetworkState? = null
        assertEquals(SyncNetworkBlock.WIFI_ONLY, none.block(SyncNetwork.WIFI, PeerLinks.LOCAL))
        assertEquals(SyncNetwork.WIFI, none.syncConstraint(SyncNetwork.WIFI, PeerLinks.LOCAL))
    }

    @Test
    fun otherSettingsIgnoreConnections() {
        val networks = listOf(
            null,
            NetworkState(metered = false, roaming = false),
            NetworkState(metered = true, roaming = false),
            NetworkState(metered = true, roaming = true),
        )
        for (setting in listOf(SyncNetwork.OFF, SyncNetwork.WIFI_AND_MOBILE, SyncNetwork.ANY)) {
            for (network in networks) {
                for (links in PeerLinks.entries) {
                    assertEquals("$setting $network $links", network.block(setting), network.block(setting, links))
                    assertEquals("$setting $network $links", setting, network.syncConstraint(setting, links))
                }
            }
        }
    }

    @Test
    fun syncJobTakesAnyNetworkOnlyWhenLocalConnectionsAllowIt() {
        val metered = NetworkState(metered = true, roaming = false)
        val unmetered = NetworkState(metered = false, roaming = false)
        assertEquals(SyncNetwork.ANY, metered.syncConstraint(SyncNetwork.WIFI, PeerLinks.LOCAL))
        for (links in listOf(PeerLinks.UNKNOWN, PeerLinks.NONE, PeerLinks.INTERNET)) {
            assertEquals(links.name, SyncNetwork.WIFI, metered.syncConstraint(SyncNetwork.WIFI, links))
        }
        // An unmetered network satisfies the Wi-Fi request whatever the connections.
        for (links in PeerLinks.entries) {
            assertEquals(links.name, SyncNetwork.WIFI, unmetered.syncConstraint(SyncNetwork.WIFI, links))
        }
    }

    @Test
    fun syncDownloadsUseOnlyLocalLinksWhereTheWifiSettingNeedsThem() {
        val metered = NetworkState(metered = true, roaming = false)
        val unmetered = NetworkState(metered = false, roaming = false)
        assertEquals(true, metered.localLinksOnly(SyncNetwork.WIFI))
        assertEquals(true, null.localLinksOnly(SyncNetwork.WIFI))
        assertEquals(false, unmetered.localLinksOnly(SyncNetwork.WIFI))
        for (setting in SyncNetwork.entries - SyncNetwork.WIFI) {
            assertEquals(setting.name, false, metered.localLinksOnly(setting))
        }
    }

    @Test
    fun aLocalOnlyPolicyNamesTheNetworkItIsBoundTo() {
        val metered = NetworkState(metered = true, roaming = false, key = "100 wlan0 192.168.1.5/24")
        assertEquals(SyncPolicy(blocked = false, localNetwork = metered.key), metered.syncPolicy(SyncNetwork.WIFI, PeerLinks.LOCAL))
        assertEquals(SyncPolicy(blocked = true, localNetwork = metered.key), metered.syncPolicy(SyncNetwork.WIFI, PeerLinks.INTERNET))
        assertEquals(SyncPolicy(blocked = false), metered.syncPolicy(SyncNetwork.ANY, PeerLinks.INTERNET))
        val unmetered = metered.copy(metered = false)
        assertEquals(SyncPolicy(blocked = false), unmetered.syncPolicy(SyncNetwork.WIFI, PeerLinks.INTERNET))
    }

    /** What an automatic run outside the charging tier does, decided before Syncthing starts. */
    @Test
    fun anAutomaticRunOnTheWifiSettingWorksLocallyWhileThePhoneSharesItsConnection() {
        val mobile = NetworkState(metered = true, roaming = true, key = "101 rmnet0")
        val wifi = NetworkState(metered = false, roaming = false, key = "100 wlan0")
        val normal = SyncPolicy(blocked = false)
        val hotspot = listOf("192.168.43.1/24")
        // The session admits the hotspot alone, not the network the phone itself uses.
        val local = SyncPolicy(blocked = false, localNetwork = mobile.key, subnets = hotspot)
        val waits = SyncNetwork.WIFI to SyncPolicy(blocked = true, localNetwork = mobile.key, subnets = emptyList())
        fun decide(network: NetworkState?, setting: SyncNetwork, links: PeerLinks, tethering: List<String>) =
            network.updateSubnets(setting, links) { tethering }
                .let { network.updateConstraint(setting, it) to network.updatePolicy(setting, it) }

        for (links in PeerLinks.entries) {
            // Without tethering it waits for an unmetered network, also on a computer's metered hotspot.
            assertEquals(waits, decide(mobile, SyncNetwork.WIFI, links, emptyList()))
            // Computers reached over the internet alone are no reason for a local-only session.
            val shared = if (links == PeerLinks.INTERNET) waits else SyncNetwork.ANY to local
            assertEquals(links.name, shared, decide(mobile, SyncNetwork.WIFI, links, hotspot))
        }
        // Elsewhere tethering changes nothing.
        for (tethering in listOf(emptyList(), hotspot)) {
            val links = PeerLinks.LOCAL
            assertEquals(SyncNetwork.WIFI to normal, decide(wifi, SyncNetwork.WIFI, links, tethering))
            assertEquals(
                SyncNetwork.WIFI to SyncPolicy(blocked = true, localNetwork = "", subnets = emptyList()),
                decide(null, SyncNetwork.WIFI, links, tethering),
            )
            assertEquals(SyncNetwork.ANY to normal, decide(mobile, SyncNetwork.ANY, links, tethering))
            assertEquals(SyncNetwork.WIFI_AND_MOBILE to SyncPolicy(blocked = true), decide(mobile, SyncNetwork.WIFI_AND_MOBILE, links, tethering))
            assertEquals(SyncNetwork.OFF to SyncPolicy(blocked = true), decide(mobile, SyncNetwork.OFF, links, tethering))
        }
        // The charging tier needs an unmetered network, tethering or not.
        assertEquals(TransferPause.NETWORK, UpdateTier.PERIODIC.pause(mobile))
    }

    @Test
    fun onlyAnInterfaceThatCarriesNoNetworkOfThePhoneSharesItsConnection() {
        val wlan = "wlan0" to listOf("192.168.1.5/24")
        val mobile = "eth0" to listOf("10.0.2.15/24")
        val cable = "rndis0" to listOf("192.168.42.1/24")
        val none = emptyList<String>()
        assertEquals(wlan.second, sharedSubnets(mapOf(wlan), own = listOf("rmnet0")))
        // The Wi-Fi network the phone uses stays out of the session beside a cable or a Wi-Fi Direct group.
        assertEquals(cable.second, sharedSubnets(mapOf(wlan, cable), own = listOf("wlan0", null)))
        assertEquals(none, sharedSubnets(emptyMap(), own = listOf("rmnet0")))
        // A client of a computer's hotspot, with mobile data connected or a VPN as the default network.
        assertEquals(none, sharedSubnets(mapOf(wlan, mobile), own = listOf("wlan0", "eth0")))
        assertEquals(none, sharedSubnets(mapOf(wlan), own = listOf("tun0", "wlan0")))
    }

    @Test
    fun onlyARefusedRestrictionCancelsTheSyncJob() {
        assertEquals(true, refusalCancelsSyncJob(syncJobRefusal(SyncNetwork.WIFI)))
        assertEquals(true, refusalCancelsSyncJob(syncJobRefusal(SyncNetwork.WIFI_AND_MOBILE)))
        // A refused loosening keeps the stricter job, which retries on its own network.
        assertEquals(false, refusalCancelsSyncJob(syncJobRefusal(SyncNetwork.ANY)))
        assertEquals(false, refusalCancelsSyncJob(SyncJobRefresh.KEPT))
        assertEquals(false, refusalCancelsSyncJob(SyncJobRefresh.REPLACED))
    }

    @Test
    fun aRefusalIsClassifiedByTheConstraintItAttempted() {
        // The setting moved to Wi-Fi after the refresh tried "any network": the refusal still
        // keeps the installed job, as the attempted loosening asked; the next refresh restricts it.
        val refused = syncJobRefusal(SyncNetwork.ANY)
        assertEquals(SyncJobRefresh.REFUSED_ANY, refused)
        assertEquals(false, refusalCancelsSyncJob(refused))
        // The setting moved to any network after the refresh tried Wi-Fi: the refused restriction
        // still cancels the job, whose constraint the setting no longer matches.
        assertEquals(true, refusalCancelsSyncJob(syncJobRefusal(SyncNetwork.WIFI)))
    }

    @Test
    fun aSyncStartAfterTheRefusalEndsWithoutARetryOrANotification() {
        val network = TransferResult.Paused(TransferPause.NETWORK)
        assertEquals(SyncJobEnd.REFUSED, syncJobEnd(SyncKind.SYNC, network, shown = true, refused = true))
        assertEquals(SyncJobEnd.RETRY, syncJobEnd(SyncKind.SYNC, network, shown = true, refused = false))
        assertEquals(SyncJobEnd.REPORT, syncJobEnd(SyncKind.SYNC, TransferResult.Finished(1), shown = true, refused = false))
        // The refusal concerns the Sync only.
        assertEquals(SyncJobEnd.REPORT, syncJobEnd(SyncKind.SINGLE_DOWNLOAD, TransferResult.Finished(1), shown = false, refused = true))
        assertEquals(SyncJobEnd.QUIET, syncJobEnd(SyncKind.SINGLE_DOWNLOAD, network, shown = false, refused = true))
        assertEquals(SyncJobEnd.REPORT, syncJobEnd(SyncKind.SINGLE_DOWNLOAD, network, shown = true, refused = false))
    }
}
