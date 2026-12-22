package app.avoska.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** Flow 9, Discovery and relays: which global discovery, relay and STUN servers Syncthing uses. */
enum class NetworkMode { PUBLIC, OFF, CUSTOM }

/**
 * The saved choice. Custom lists replace Syncthing's public servers; an empty list turns its
 * service off. Local discovery on the same network stays on in every mode.
 */
data class NetworkServers(
    val mode: NetworkMode = NetworkMode.PUBLIC,
    val discovery: List<String> = emptyList(),
    val relays: List<String> = emptyList(),
    val stun: List<String> = emptyList(),
) {
    /** The bridge's `networkJSON` (engine/README.md, Network options). */
    fun toJson(): String = when (mode) {
        NetworkMode.PUBLIC -> ""
        NetworkMode.OFF -> servers(emptyList(), emptyList(), emptyList())
        NetworkMode.CUSTOM -> servers(discovery, relays, stun)
    }

    private fun servers(discovery: List<String>, relays: List<String>, stun: List<String>): String = JsonObject(
        linkedMapOf(
            "discoveryServers" to JsonArray(discovery.map(::JsonPrimitive)),
            "relayServers" to JsonArray(relays.map(::JsonPrimitive)),
            "stunServers" to JsonArray(stun.map(::JsonPrimitive)),
        ),
    ).toString()

    companion object {
        const val MAX_ENTRIES = 8

        /** One entry per line; blank lines and surrounding spaces do not count. */
        fun lines(text: String): List<String> = text.lines().map(String::trim).filter(String::isNotEmpty)
    }
}

/** Why a custom list cannot be saved, per list. The bridge has the last word at Save. */
enum class ServerProblem { SCHEME, DUPLICATE, TOO_MANY }

enum class ServerList { DISCOVERY, RELAYS, STUN }

object NetworkValidation {
    /** The first problem of each list that has one. */
    fun check(servers: NetworkServers): Map<ServerList, ServerProblem> = buildMap {
        if (servers.mode != NetworkMode.CUSTOM) return@buildMap
        mapOf(
            ServerList.DISCOVERY to servers.discovery,
            ServerList.RELAYS to servers.relays,
            ServerList.STUN to servers.stun,
        ).forEach { (list, entries) -> problem(list, entries)?.let { put(list, it) } }
    }

    /** Custom with every list empty is Off; the screen asks to choose Off instead. */
    fun isEmptyCustom(servers: NetworkServers): Boolean =
        servers.mode == NetworkMode.CUSTOM && servers.discovery.isEmpty() && servers.relays.isEmpty() && servers.stun.isEmpty()

    private fun problem(list: ServerList, entries: List<String>): ServerProblem? = when {
        entries.size > NetworkServers.MAX_ENTRIES -> ServerProblem.TOO_MANY
        entries.size != entries.toSet().size -> ServerProblem.DUPLICATE
        entries.any { !wellFormed(list, it) } -> ServerProblem.SCHEME
        else -> null
    }

    private fun wellFormed(list: ServerList, entry: String): Boolean = when (list) {
        ServerList.DISCOVERY -> entry.startsWith("https://") || entry.startsWith("http://")
        ServerList.RELAYS -> listOf("relay://", "dynamic+https://", "dynamic+http://").any(entry::startsWith)
        ServerList.STUN -> !entry.contains("://") && entry.substringAfterLast(':', "").toIntOrNull() != null &&
            entry.substringBeforeLast(':').isNotEmpty()
    }
}

/**
 * The network options a Syncthing session runs with, or null when none should run: the app is
 * in the background with no transfer holding it, or offline mode is on. A change restarts it.
 */
internal fun sessionOptions(visible: Boolean, offline: Boolean, holds: Int, applied: String): String? =
    applied.takeIf { !offline && (visible || holds > 0) }

/**
 * [options] for a local-only session: the bridge turns servers and NAT off and limits every
 * device to [subnets], or to all local networks when that is null.
 */
internal fun localOnlyOptions(options: String, subnets: List<String>? = null): String {
    val saved = if (options.isEmpty()) JsonObject(emptyMap()) else Json.parseToJsonElement(options).jsonObject
    val local = buildMap {
        put("localOnly", JsonPrimitive(true))
        if (subnets != null) put("localNetworks", JsonArray(subnets.map(::JsonPrimitive)))
    }
    return JsonObject(saved + local).toString()
}

/**
 * The options of a session: local-only ones while the [held] session needs them, or without a hold
 * while the visible app's [mode] ([Decision.session]) does.
 */
internal fun sessionNetworkOptions(applied: String, held: HeldSession?, mode: SessionMode = SessionMode.INTERNET): String =
    if ((held?.mode ?: mode) == SessionMode.LOCAL) localOnlyOptions(applied, held?.subnets) else applied

/**
 * The run that took the first hold, and the session its pass chose: an internet one, or a
 * local-only one bound to the default network [networkKey] it started on, admitting only
 * [subnets] when the probe heard the computer there (null: every local network).
 */
internal data class HeldSession(
    val kind: SyncKind,
    val mode: SessionMode = SessionMode.INTERNET,
    val networkKey: String? = null,
    val subnets: List<String>? = null,
)

/**
 * Whether a run of [kind] may transfer under [decision]. Download now ignores the levels. The run
 * that holds the session keeps it only while the decision allows that session: a local-only one on
 * the same default network (a local-only run outlasts its local link), an internet one while the
 * levels allow changes on the network. Otherwise it ends with a network pause, and the next run
 * picks its passes afresh. Other runs need a pass.
 */
internal fun transferGate(kind: SyncKind, offline: Boolean, held: HeldSession?, decision: Decision): TransferPause? =
    when {
        offline -> TransferPause.OFFLINE
        kind == SyncKind.SINGLE_DOWNLOAD -> null
        held?.kind == kind -> TransferPause.NETWORK.takeIf {
            when (held.mode) {
                SessionMode.LOCAL -> held.networkKey != (decision.networkKey ?: "")
                SessionMode.INTERNET -> TransferClass.CHANGES !in decision.internet
            }
        }
        decision.passes.isEmpty() -> TransferPause.NETWORK
        else -> null
    }

/** Saved options replace the applied ones only while no transfer holds the session (C21). */
internal fun appliedOptions(wanted: String, holds: Int, applied: String): String = if (holds == 0) wanted else applied

/**
 * The servers Syncthing uses in Public mode, as the pinned Syncthing defines them. The bridge
 * test and NetworkSettingsTest both compare engine/bridge/testdata/public-servers.json, so these
 * lists cannot drift from Syncthing's.
 */
object PublicServers {
    val discovery = listOf(
        "https://discovery-lookup.syncthing.net/v2/?noannounce",
        "https://discovery-announce-v4.syncthing.net/v2/?nolookup",
        "https://discovery-announce-v6.syncthing.net/v2/?nolookup",
    )

    /** The relay pool: Syncthing picks relays from the list this address returns. */
    val relays = listOf("dynamic+https://relays.syncthing.net/endpoint")

    /** Used after the STUN servers that syncthing.net names in DNS. */
    val stun = listOf(
        "stun.counterpath.com:3478",
        "stun.hitv.com:3478",
        "stun.internetcalls.com:3478",
        "stun.miwifi.com:3478",
        "stun.schlund.de:3478",
        "stun.sipgate.net:3478",
        "stun.voip.aebc.com:3478",
        "stun.voipbuster.com:3478",
        "stun.voipstunt.com:3478",
    )

    /**
     * The web address a server address opens in a browser: http and https addresses themselves,
     * the https address of a relay pool. Null for relay and STUN addresses, which are no web pages.
     */
    fun linkTarget(address: String): String? = when {
        address.startsWith("https://") || address.startsWith("http://") -> address
        address.startsWith("dynamic+https://") || address.startsWith("dynamic+http://") -> address.removePrefix("dynamic+")
        else -> null
    }
}
