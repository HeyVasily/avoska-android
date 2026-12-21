package app.avoska.transfer

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import app.avoska.engine.Decision
import app.avoska.engine.NetworkLevel
import app.avoska.engine.SyncLevels
import app.avoska.engine.TransferClass
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The default network. [key] names it with its addresses and routes: it changes when Android
 * switches the default network or the network's links change.
 */
data class NetworkState(val metered: Boolean, val roaming: Boolean, val key: String = "")

/** The one network constraint of a job for [this] level; null: any network, the session decides. */
fun NetworkLevel.capability(): Int? = when (this) {
    NetworkLevel.WIFI -> NET_CAPABILITY_NOT_METERED
    NetworkLevel.WIFI_MOBILE -> NET_CAPABILITY_NOT_ROAMING
    NetworkLevel.LOCAL, NetworkLevel.EVERYWHERE -> null
}

/**
 * The network a Sync job requires under [levels] and [decision]: the Changes level, any network
 * while the Sync can run local-only here, and Wi-Fi for Local only, where a computer is most
 * likely found.
 */
internal fun syncConstraint(levels: SyncLevels, decision: Decision): NetworkLevel = when {
    TransferClass.CHANGES in decision.internet -> levels.changes
    decision.passes.isNotEmpty() -> NetworkLevel.EVERYWHERE
    levels.changes == NetworkLevel.LOCAL -> NetworkLevel.WIFI
    else -> levels.changes
}

/**
 * The network automatic runs require: the Changes level. Null for Local only, which has no
 * network to wait for: no automatic run starts until it can find a local computer by itself.
 */
internal fun updateConstraint(levels: SyncLevels): NetworkLevel? = levels.changes.takeIf { it != NetworkLevel.LOCAL }

internal fun transferNetworkRequest(level: NetworkLevel): NetworkRequest =
    NetworkRequest.Builder().clearCapabilities().apply { level.capability()?.let(::addCapability) }.build()

/** Watches the default network, which carries the engine's unbound sockets. */
class TransferNetwork(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val mutable = MutableStateFlow(currentState())
    val state: StateFlow<NetworkState?> = mutable.asStateFlow()

    init {
        connectivity.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                private var current: Network? = null
                private var capabilities: NetworkCapabilities? = null
                private var link: LinkProperties? = null

                override fun onAvailable(network: Network) {
                    current = network
                    capabilities = null
                    link = null
                }

                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    if (network == current) {
                        this.capabilities = capabilities
                        mutable.value = capabilities.snapshot(network, link)
                    }
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    if (network == current) {
                        link = linkProperties
                        capabilities?.let { mutable.value = it.snapshot(network, linkProperties) }
                    }
                }

                override fun onLost(network: Network) {
                    if (network == current) {
                        current = null
                        capabilities = null
                        link = null
                        mutable.value = null
                    }
                }
            },
        )
    }

    fun currentState(): NetworkState? {
        val active = connectivity.activeNetwork ?: return null
        val capabilities = connectivity.getNetworkCapabilities(active) ?: return null
        return capabilities.snapshot(active, connectivity.getLinkProperties(active)).takeIf { connectivity.activeNetwork == active }
    }

    private fun NetworkCapabilities.snapshot(network: Network, link: LinkProperties?) = NetworkState(
        metered = !hasCapability(NET_CAPABILITY_NOT_METERED),
        roaming = !hasCapability(NET_CAPABILITY_NOT_ROAMING),
        key = networkKey(network.networkHandle, link),
    )
}

/**
 * Lets Syncthing hear local discovery from computers on the Wi-Fi network while a transfer runs.
 * Android filters multicast, and on some devices broadcast, to apps without it.
 */
internal fun Context.localDiscoveryLock(): HeldLock? =
    getSystemService(WifiManager::class.java)?.createMulticastLock("Avoska local discovery")?.let { lock ->
        lock.setReferenceCounted(false)
        lock.acquire()
        HeldLock(lock::release)
    }

/**
 * Runs [block] holding [lock]. A cancellation (a stop of the work) releases the lock at once,
 * while [block] may still clean up; otherwise the lock is released when [block] returns.
 */
internal suspend fun <T> holdingUntilStopped(lock: HeldLock?, block: suspend () -> T): T = coroutineScope {
    val work = async { block() }
    try {
        work.await()
    } finally {
        lock?.release()
    }
}

/** A lock released once, by whichever of the job's stop and its end comes first. */
internal class HeldLock(private val unlock: () -> Unit) {
    private val released = AtomicBoolean(false)

    fun release() {
        if (released.compareAndSet(false, true)) unlock()
    }
}

/** The default network's handle with its interface, addresses and routes, in a stable order. */
internal fun networkKey(handle: Long, link: LinkProperties?): String {
    if (link == null) return "$handle"
    val addresses = link.linkAddresses.map { "${it.address.hostAddress}/${it.prefixLength}" }.sorted()
    val routes = link.routes.map { "${it.destination}>${it.gateway?.hostAddress}@${it.`interface`}" }.sorted()
    return "$handle ${link.interfaceName} ${addresses.joinToString(",")} ${routes.joinToString(",")}"
}
