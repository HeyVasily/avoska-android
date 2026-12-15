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
import android.os.Build
import app.avoska.SyncNetwork
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.engine.PeerLinks
import app.avoska.engine.SyncNetworkBlock
import app.avoska.engine.SyncPolicy
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The default network. [key] names it with its addresses and routes: it changes when Android
 * switches the default network or the network's links change.
 */
data class NetworkState(val metered: Boolean, val roaming: Boolean, val key: String = "")

private fun SyncNetwork.requiredCapability(): Int? = when (this) {
    SyncNetwork.WIFI -> NET_CAPABILITY_NOT_METERED
    SyncNetwork.WIFI_AND_MOBILE -> NET_CAPABILITY_NOT_ROAMING
    SyncNetwork.ANY, SyncNetwork.OFF -> null
}

/**
 * Whether [setting] allows a sync to start on this default network. Wi-Fi also allows a metered
 * default network while a connected device has a local link ([links]): the Sync then runs in a
 * local-only session ([localLinksOnly]), which connects only over local networks and so uses no
 * mobile data.
 */
fun NetworkState?.block(setting: SyncNetwork, links: PeerLinks = PeerLinks.UNKNOWN): SyncNetworkBlock? = when {
    setting == SyncNetwork.OFF -> SyncNetworkBlock.OFF
    setting == SyncNetwork.WIFI && this?.metered != false && !(this != null && links == PeerLinks.LOCAL) ->
        SyncNetworkBlock.WIFI_ONLY
    this == null -> SyncNetworkBlock.NO_NETWORK
    setting == SyncNetwork.WIFI_AND_MOBILE && roaming -> SyncNetworkBlock.ROAMING
    else -> null
}

/** Whether a Sync on this network runs in a local-only session. */
fun NetworkState?.localLinksOnly(setting: SyncNetwork): Boolean =
    setting == SyncNetwork.WIFI && block(setting) != null

/**
 * The subnets an automatic run works in with [setting] on a metered network, known before Syncthing
 * runs: while the phone shares its connection ([tethering]), a computer can be on its hotspot or
 * cable. None when the [links] show that every connected one is reached over the internet.
 */
internal fun NetworkState?.updateSubnets(setting: SyncNetwork, links: PeerLinks, tethering: () -> List<String>): List<String> =
    if (setting == SyncNetwork.WIFI && this?.metered == true && links != PeerLinks.INTERNET) tethering() else emptyList()

private fun linksIn(subnets: List<String>) = if (subnets.isEmpty()) PeerLinks.NONE else PeerLinks.LOCAL

/** The policy for an automatic run now: its local-only session admits [subnets] alone, not the network the phone uses. */
internal fun NetworkState?.updatePolicy(setting: SyncNetwork, subnets: List<String>): SyncPolicy =
    syncPolicy(setting, linksIn(subnets)).let { if (it.localNetwork == null) it else it.copy(subnets = subnets) }

/** The network an automatic run requires, as [syncConstraint]. */
internal fun NetworkState?.updateConstraint(setting: SyncNetwork, subnets: List<String>): SyncNetwork =
    syncConstraint(setting, linksIn(subnets))

/**
 * The subnets over which the phone shares its connection, from those of its interfaces with a
 * [broadcast] address. The [own] ones carry networks the phone uses itself: mobile data, or a
 * computer's hotspot. A Wi-Fi Direct group or a cable without sharing is counted too: a run then
 * connects to nothing outside it.
 */
internal fun sharedSubnets(broadcast: Map<String, List<String>>, own: Collection<String?>): List<String> =
    (broadcast - own.filterNotNull().toSet()).values.flatten().sorted()

/**
 * The policy for a Sync now. A local-only session is bound to this network: a switch of the
 * default network or a change of its addresses or routes ends the run that holds it.
 */
internal fun NetworkState?.syncPolicy(setting: SyncNetwork, links: PeerLinks) = SyncPolicy(
    blocked = block(setting, links) != null,
    localNetwork = if (localLinksOnly(setting)) this?.key ?: "" else null,
)

/**
 * The network a Sync job requires. When a local device lets the Wi-Fi setting allow the current
 * metered network, the job takes any network, so it runs on it in a local-only session.
 */
fun NetworkState?.syncConstraint(setting: SyncNetwork, links: PeerLinks): SyncNetwork =
    if (setting == SyncNetwork.WIFI && block(setting) != null && block(setting, links) == null) SyncNetwork.ANY
    else setting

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

    /** The last read of [tethering] failed, and the log says so. */
    private val tetheringUnread = AtomicBoolean()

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

    /**
     * The IPv4 subnets over which the phone shares its connection now, as CIDR. Android tells apps
     * neither this nor when it changes, so it is read from the interfaces, as Syncthing finds its
     * local networks.
     */
    fun tethering(): List<String> = runCatching {
        val broadcast = NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp && !it.isPointToPoint }
            .associate { link ->
                link.name to link.interfaceAddresses.filter { it.broadcast != null && !it.address.isLinkLocalAddress }
                    .map { "${it.address.hostAddress}/${it.networkPrefixLength}" }
            }
        @Suppress("DEPRECATION") // The networks of this moment; a callback would report them later.
        val own = connectivity.allNetworks.filterNot(::isLocalNetwork).map { connectivity.getLinkProperties(it)?.interfaceName }
        sharedSubnets(broadcast, own)
    }.onSuccess { tetheringUnread.set(false) }.getOrElse {
        // Read again and again while a run works, from several threads: one entry until it can be read.
        if (it is Exception && tetheringUnread.compareAndSet(false, true)) DiagnosticLog.error("reading the phone's hotspot", it)
        emptyList()
    }

    /** From Android 15 on, the hotspot itself can be a network too. */
    private fun isLocalNetwork(network: Network): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
        connectivity.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_LOCAL_NETWORK) == true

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
