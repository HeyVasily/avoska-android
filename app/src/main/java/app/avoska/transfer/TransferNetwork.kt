package app.avoska.transfer

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import app.avoska.SyncNetwork
import app.avoska.engine.SyncNetworkBlock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NetworkState(val metered: Boolean, val roaming: Boolean)

private fun SyncNetwork.requiredCapability(): Int? = when (this) {
    SyncNetwork.WIFI -> NET_CAPABILITY_NOT_METERED
    SyncNetwork.WIFI_AND_MOBILE -> NET_CAPABILITY_NOT_ROAMING
    SyncNetwork.ANY, SyncNetwork.OFF -> null
}

fun NetworkState?.block(setting: SyncNetwork): SyncNetworkBlock? = when {
    setting == SyncNetwork.OFF -> SyncNetworkBlock.OFF
    setting == SyncNetwork.WIFI && this?.metered != false -> SyncNetworkBlock.WIFI_ONLY
    this == null -> SyncNetworkBlock.NO_NETWORK
    setting == SyncNetwork.WIFI_AND_MOBILE && roaming -> SyncNetworkBlock.ROAMING
    else -> null
}

internal fun transferNetworkRequest(setting: SyncNetwork): NetworkRequest {
    require(setting != SyncNetwork.OFF)
    return NetworkRequest.Builder().clearCapabilities().apply {
        setting.requiredCapability()?.let(::addCapability)
    }.build()
}

/** Watches the default network, which carries the engine's unbound sockets. */
class TransferNetwork(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val mutable = MutableStateFlow(currentState())
    val state: StateFlow<NetworkState?> = mutable.asStateFlow()

    init {
        connectivity.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                private var current: Network? = null

                override fun onAvailable(network: Network) {
                    current = network
                }

                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    if (network == current) {
                        mutable.value = capabilities.snapshot()
                    }
                }

                override fun onLost(network: Network) {
                    if (network == current) {
                        current = null
                        mutable.value = null
                    }
                }
            },
        )
    }

    fun currentState(): NetworkState? {
        val active = connectivity.activeNetwork ?: return null
        val capabilities = connectivity.getNetworkCapabilities(active) ?: return null
        return capabilities.snapshot().takeIf { connectivity.activeNetwork == active }
    }

    private fun NetworkCapabilities.snapshot() = NetworkState(
        metered = !hasCapability(NET_CAPABILITY_NOT_METERED),
        roaming = !hasCapability(NET_CAPABILITY_NOT_ROAMING),
    )
}

/**
 * Lets Syncthing hear local discovery from computers on the Wi-Fi network while a transfer runs.
 * Android filters multicast, and on some devices broadcast, to apps without it.
 */
internal fun Context.localDiscoveryLock(): WifiManager.MulticastLock? =
    getSystemService(WifiManager::class.java)?.createMulticastLock("Avoska local discovery")
