package app.avoska.transfer

import app.avoska.SyncNetwork
import app.avoska.engine.SyncNetworkBlock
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
}
