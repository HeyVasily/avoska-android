package app.avoska.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Instant

/*
 * Syncthing REST JSON to and from the engine's own types. Pure functions over JSON trees, so they
 * run in JVM tests; nothing from Syncthing leaks past this file and RestApi.
 */

data class ConfigDevice(
    val id: String,
    val name: String,
    val untrusted: Boolean = false,
    val introducer: Boolean = false,
    val introducedBy: String? = null,
    val ignoredFolders: List<IgnoredFolder> = emptyList(),
)

data class ConfigFolder(
    val id: String,
    val label: String,
    val path: String,
    val deviceIds: List<String>,
    val paused: Boolean = false,
    /** Devices this folder is shared with under a folder password. */
    val passwordDevices: Set<String> = emptySet(),
)

data class ConfigSnapshot(val devices: List<ConfigDevice>, val folders: List<ConfigFolder>)

/** A file or directory in a folder's global state, from /rest/db/browse. */
data class RemoteEntry(val path: String, val isDirectory: Boolean, val sizeBytes: Long, val modifiedMillis: Long)

private fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.str(key: String): String = this[key].string().orEmpty()

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.arr(key: String): JsonArray = this[key] as? JsonArray ?: JsonArray(emptyList())

private fun JsonObject.bool(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull ?: false

/** GET /rest/config. */
fun parseConfig(json: JsonElement): ConfigSnapshot {
    val root = json.jsonObject
    return ConfigSnapshot(
        devices = root.arr("devices").map { d ->
            val o = d.jsonObject
            ConfigDevice(
                o.str("deviceID"), computerName(o.str("name")), o.bool("untrusted"),
                o.bool("introducer"), o.str("introducedBy").ifEmpty { null },
                o.arr("ignoredFolders").map { it.jsonObject }
                    .map { f -> IgnoredFolder(f.str("id"), f.str("label").ifEmpty { f.str("id") }) },
            )
        },
        folders = root.arr("folders").map { f ->
            val o = f.jsonObject
            ConfigFolder(
                id = o.str("id"),
                label = o.str("label").ifEmpty { o.str("id") },
                path = o.str("path"),
                deviceIds = o.arr("devices").map { it.jsonObject.str("deviceID") },
                paused = o.bool("paused"),
                passwordDevices = o.arr("devices").map { it.jsonObject }
                    .filter { it.str("encryptionPassword").isNotEmpty() }.map { it.str("deviceID") }.toSet(),
            )
        },
    )
}

/** GET /rest/config: the folder passwords, by folder and device ID. Kept out of [ConfigSnapshot], which the app holds on to. */
internal fun parseFolderPasswords(json: JsonElement): Map<String, Map<String, String>> =
    json.jsonObject.arr("folders").map { it.jsonObject }.associate { f ->
        f.str("id") to f.arr("devices").map { it.jsonObject }
            .associate { it.str("deviceID") to it.str("encryptionPassword") }.filterValues { it.isNotEmpty() }
    }.filterValues { it.isNotEmpty() }

/** GET /rest/system/connections: the IDs of connected devices. */
fun parseConnectedDevices(json: JsonElement): Set<String> = parseConnections(json).keys

/**
 * GET /rest/system/connections: each connected device with Syncthing's `isLocal` for each of its
 * links, the primary first.
 */
internal fun parseConnections(json: JsonElement): Map<String, List<Boolean>> =
    json.jsonObject.obj("connections").orEmpty().mapNotNull { (id, value) ->
        val device = value as? JsonObject
        if (device == null || !device.bool("connected")) return@mapNotNull null
        // Without per-link details the top level mirrors the primary link.
        val primary = device.obj("primary") ?: device
        id to listOf(primary.bool("isLocal")) + device.arr("secondary").map { (it as? JsonObject)?.bool("isLocal") == true }
    }.toMap()

/**
 * How the connected devices are reached, from [parseConnections]: a hint whether a local-only
 * session would find a device. A wrong hint costs a wait, not data.
 */
internal fun peerLinksOf(connections: Map<String, List<Boolean>>): PeerLinks = when {
    connections.isEmpty() -> PeerLinks.NONE
    connections.values.any { links -> true in links } -> PeerLinks.LOCAL
    else -> PeerLinks.INTERNET
}

/** Where a connection to a peer goes. */
enum class ConnectionNetwork { LOCAL, INTERNET }

/** A relayed connection crosses the internet; others are local when Syncthing marks them as LAN. */
fun connectionNetwork(type: String, isLocal: Boolean): ConnectionNetwork =
    if (!type.startsWith("relay") && isLocal) ConnectionNetwork.LOCAL else ConnectionNetwork.INTERNET

/** One open connection to a peer, with the bytes it received and sent since [startedAt]. */
data class PeerConnection(
    val deviceId: String,
    val type: String,
    val address: String,
    val startedAt: String,
    val network: ConnectionNetwork,
    val bytes: Long,
) {
    /** The same key on two readings means the same connection, so its counter only grew. */
    val key: String get() = "$deviceId $type $address $startedAt"
}

/** GET /rest/system/connections: every connection of each connected device, primary and secondary. */
fun parsePeerConnections(json: JsonElement): List<PeerConnection> =
    json.jsonObject.obj("connections").orEmpty().flatMap { (deviceId, value) ->
        val device = value as? JsonObject
        if (device == null || !device.bool("connected")) return@flatMap emptyList()
        (listOfNotNull(device.obj("primary")) + device.arr("secondary").mapNotNull { it as? JsonObject }).map { c ->
            PeerConnection(
                deviceId = deviceId,
                type = c.str("type"),
                address = c.str("address"),
                startedAt = c.str("startedAt"),
                network = connectionNetwork(c.str("type"), c.bool("isLocal")),
                bytes = c.long("inBytesTotal") + c.long("outBytesTotal"),
            )
        }
    }

/** GET /rest/system/discovery. Empty cache records have no announced address. */
internal fun parseDiscoveryDeviceIds(json: JsonElement): List<String> =
    json.jsonObject.mapNotNull { (id, value) ->
        val entry = value as? JsonObject ?: return@mapNotNull null
        id.takeIf { DeviceIds.isValid(id) && entry.arr("addresses").any { !it.string().isNullOrBlank() } }
    }.sorted()

/** GET /rest/system/discovery: the addresses discovery knows for each device. */
internal fun parseDiscoveryAddresses(json: JsonElement): Map<String, List<String>> =
    json.jsonObject.mapNotNull { (id, value) ->
        val entry = value as? JsonObject ?: return@mapNotNull null
        id to entry.arr("addresses").mapNotNull { it.string()?.takeIf(String::isNotBlank) }
    }.toMap()

/** A direct link to a connected device: [dialed] when the phone opened it, so [address] is the device's listener. */
internal data class DirectLink(val scheme: String, val address: String, val dialed: Boolean)

/** GET /rest/system/connections: each connected device's direct links, without relayed ones. */
internal fun parseDirectLinks(json: JsonElement): Map<String, List<DirectLink>> =
    json.jsonObject.obj("connections").orEmpty().mapNotNull { (id, value) ->
        val device = value as? JsonObject
        if (device == null || !device.bool("connected")) return@mapNotNull null
        val links = listOf(device.obj("primary") ?: device) + device.arr("secondary").mapNotNull { it as? JsonObject }
        id to links.mapNotNull { link ->
            val (scheme, side) = link.str("type").split('-').takeIf { it.size == 2 } ?: return@mapNotNull null
            val address = link.str("address")
            if (scheme !in DIRECT_SCHEMES || address.isBlank()) null else DirectLink(scheme, address, side == "client")
        }
    }.toMap()

private val DIRECT_SCHEMES = setOf("tcp", "quic")

/**
 * The addresses to dial each device on next time, at most [MAX_KNOWN_ADDRESSES]: those of links the
 * phone dialed, and for a link the device opened, the addresses [discovered] for it on the same host,
 * since its own port is not the device's listener. Devices without one are left out.
 */
internal fun knownAddresses(links: Map<String, List<DirectLink>>, discovered: Map<String, List<String>>): Map<String, List<String>> =
    links.mapValues { (id, deviceLinks) ->
        deviceLinks.flatMap { link ->
            if (link.dialed) listOf("${link.scheme}://${link.address}")
            else discovered[id].orEmpty().filter { hostOf(it) == hostOf("${link.scheme}://${link.address}") }
        }.distinct().take(MAX_KNOWN_ADDRESSES)
    }.filterValues { it.isNotEmpty() }

private fun hostOf(address: String): String? =
    runCatching { java.net.URI(address).host?.removePrefix("[")?.removeSuffix("]") }.getOrNull()

internal const val MAX_KNOWN_ADDRESSES = 4

/** GET /rest/system/status: when each address whose last dial failed failed. */
internal fun parseFailedDials(json: JsonElement): Map<String, Instant> =
    json.jsonObject.obj("lastDialStatus").orEmpty().mapNotNull { (address, value) ->
        val dial = value as? JsonObject ?: return@mapNotNull null
        if (dial["error"].string() == null) return@mapNotNull null
        val failedAt = runCatching { java.time.OffsetDateTime.parse(dial.str("when")).toInstant() }.getOrNull()
        failedAt?.let { address to it }
    }.toMap()

/**
 * [known] without the addresses whose dial failed after the computer was [lastSeen]: a computer is
 * seen when it connects and disconnects, so a failure before its latest connection is outdated.
 * A computer left without an address is forgotten.
 */
internal fun withoutFailedDials(
    known: Map<String, List<String>>,
    failed: Map<String, Instant>,
    lastSeen: Map<String, Instant>,
): Map<String, List<String>> =
    known.mapValues { (id, addresses) ->
        addresses.filterNot { address -> failed[address]?.let { at -> lastSeen[id]?.let { at.isAfter(it) } ?: true } ?: false }
    }.filterValues { it.isNotEmpty() }

/** GET /rest/cluster/pending/devices. */
internal fun parsePendingDevices(json: JsonElement): List<PendingDevice> =
    json.jsonObject.map { (id, value) -> PendingDevice(id, computerName(value.jsonObject.str("name")).ifEmpty { id.substringBefore('-') }) }
        .sortedBy { it.id }

/** Syncthing's Ignore persists the peer in remoteIgnoredDevices. */
internal fun ignoreDeviceConfig(config: JsonObject, pending: JsonObject, id: String): JsonObject? {
    val ignored = config.arr("remoteIgnoredDevices")
    if (ignored.any { it.jsonObject.str("deviceID") == id }) return config
    val device = pending.obj(id) ?: return null
    val entry = JsonObject(device + ("deviceID" to JsonPrimitive(id)))
    return JsonObject(config + ("remoteIgnoredDevices" to JsonArray(ignored + entry)))
}

/** GET /rest/stats/device: when each device was last seen. Syncthing reports never as the Unix epoch. */
internal fun parseLastSeen(json: JsonElement): Map<String, Instant> =
    json.jsonObject.mapNotNull { (id, value) ->
        val text = (value as? JsonObject)?.str("lastSeen").orEmpty()
        val seen = runCatching { java.time.OffsetDateTime.parse(text).toInstant() }.getOrNull()
        seen?.takeIf { it.epochSecond > 0 }?.let { id to it }
    }.toMap()

/**
 * When [id] was last seen: from Syncthing's statistics once they were [read], where a missing
 * entry means never; before that from the startup [cached] value.
 */
internal fun lastSeenOf(read: Map<String, Instant>?, id: String, cached: Instant?): Instant? =
    if (read != null) read[id] else cached

/** GET /rest/cluster/pending/folders: one offer per folder and offering device. */
fun parsePendingFolders(json: JsonElement): List<FolderOffer> =
    json.jsonObject.flatMap { (folderId, value) ->
        value.jsonObject.obj("offeredBy").orEmpty().map { (deviceId, offer) ->
            val o = offer as? JsonObject ?: JsonObject(emptyMap())
            FolderOffer(
                folderId,
                o.str("label").ifEmpty { folderId },
                deviceId,
                remoteEncrypted = o.bool("remoteEncrypted"),
                receiveEncrypted = o.bool("receiveEncrypted"),
            )
        }
    }.sortedWith(compareBy({ it.label }, { it.deviceId }))

/**
 * GET /rest/db/browse without a prefix or level limit: the folder's whole global tree, flattened.
 * Symlinks are left out; the app only lists files and directories.
 */
fun parseTree(json: JsonElement): List<RemoteEntry> {
    val out = mutableListOf<RemoteEntry>()
    fun walk(items: JsonArray, prefix: String) {
        for (item in items) {
            val o = item as? JsonObject ?: continue
            val name = o.str("name")
            if (name.isEmpty()) continue
            val type = o.str("type").uppercase()
            val path = prefix + name
            val modified = parseTime(o.str("modTime"))
            when {
                "DIRECTORY" in type -> {
                    out += RemoteEntry(path, isDirectory = true, sizeBytes = 0, modifiedMillis = modified)
                    walk(o.arr("children"), "$path/")
                }
                "SYMLINK" in type -> Unit
                else -> out += RemoteEntry(path, isDirectory = false, sizeBytes = o.long("size"), modifiedMillis = modified)
            }
        }
    }
    walk(json as? JsonArray ?: JsonArray(emptyList()), "")
    return out
}

private fun JsonObject.long(key: String): Long = (this[key] as? JsonPrimitive)?.longOrNull ?: 0L

private fun parseTime(text: String): Long = runCatching { Instant.parse(text).toEpochMilli() }.getOrDefault(0L)

/**
 * GET /rest/events: the last event ID, the number of events that need a refresh, the folders whose
 * file lists changed, and the events about computers in their order ([PEER_EVENTS]).
 */
data class EventBatch(
    val lastId: Long,
    val count: Int,
    val changedFolders: Set<String>,
    val configChanged: Boolean,
    val peerEvents: List<SyncthingEvent> = emptyList(),
    val remoteIndexes: Map<String, Long> = emptyMap(),
    val discoveredDevices: Set<String> = emptySet(),
)

/** GET /rest/db/completion: whether the computer it was asked for shares the folder, or paused it. */
fun parseRemoteFolder(json: JsonElement): RemoteFolder = when ((json as? JsonObject)?.str("remoteState")) {
    "notSharing" -> RemoteFolder.NOT_SHARED
    "paused" -> RemoteFolder.PAUSED
    else -> RemoteFolder.SHARED
}

/** Connections, index exchanges and folder password failures ([EncryptionWatch]). */
private val PEER_EVENTS =
    setOf("DeviceConnected", "DeviceDisconnected", "ClusterConfigReceived", "RemoteIndexUpdated", "Failure")

private val INDEX_EVENTS = setOf("LocalIndexUpdated", "RemoteIndexUpdated", "FolderSummary")

fun parseEvents(json: JsonElement, since: Long): EventBatch {
    val discovered = mutableSetOf<String>()
    val events = json as? JsonArray ?: return EventBatch(since, 0, emptySet(), false)
    var last = since
    var count = 0
    val folders = mutableSetOf<String>()
    val remoteIndexes = mutableMapOf<String, Long>()
    var config = false
    val peerEvents = mutableListOf<SyncthingEvent>()
    for (e in events) {
        val o = e as? JsonObject ?: continue
        val id = o.long("id")
        last = maxOf(last, id)
        val type = o.str("type")
        if (type in WATCHED_EVENTS) count++
        if (type in INDEX_EVENTS) {
            o.obj("data")?.str("folder")?.takeIf { it.isNotEmpty() }?.let { folder ->
                folders.add(folder)
                if (type == "RemoteIndexUpdated") remoteIndexes.merge(folder, id, ::maxOf)
            }
        }
        if (type == "ConfigSaved") config = true
        if (type == "DeviceDiscovered") {
            o.obj("data")?.str("device")?.takeIf { it.isNotEmpty() }?.let(discovered::add)
        }
        if (type in PEER_EVENTS) {
            val data = o["data"]
            peerEvents += SyncthingEvent(
                type,
                device = (data as? JsonObject)?.let { it.str("id").ifEmpty { it.str("device") } }?.ifEmpty { null },
                text = data.string(),
                deviceName = (data as? JsonObject)?.str("deviceName")?.ifEmpty { null },
            )
        }
    }
    return EventBatch(last, count, folders, config, peerEvents, remoteIndexes, discovered)
}

/**
 * The event types that need a refresh. The app reads Syncthing's default subscription, which
 * buffers from the start, because a filtered one only sees events after its first request.
 */
val WATCHED_EVENTS = listOf(
    "ConfigSaved", "DeviceConnected", "DeviceDisconnected", "DevicePaused", "DeviceResumed",
    "PendingFoldersChanged", "PendingDevicesChanged", "LocalIndexUpdated", "RemoteIndexUpdated", "FolderSummary",
    // Tells which folders the computer shares and which it paused; see RemoteFolders.
    "ClusterConfigReceived",
)

/** PUT /rest/config/devices/{id}: a new device from the defaults, found through discovery. */
fun newDeviceConfig(defaults: JsonElement, deviceId: String): JsonObject =
    JsonObject(defaults.jsonObject + mapOf("deviceID" to JsonPrimitive(deviceId), "autoAcceptFolders" to JsonPrimitive(false)))

/**
 * PUT /rest/config/folders/{id} for an accepted offer: receive-only, shared with the offering
 * device, created paused. It is unpaused only after its ignores
 * are `*`, so accepting it downloads nothing. The folder holds files only during a change from
 * the phone, which scans exactly its paths: no watcher and no periodic rescans. Permissions are
 * ignored, so a library copy (0600) matches the computers' file, and Syncthing makes no conflict
 * copies in it. Its trash can keeps the phone's own file when a computer deletes it during a change.
 */
fun newFolderConfig(defaults: JsonElement, offer: FolderOffer, path: String, password: String? = null): JsonObject =
    folderConfig(defaults, offer.folderId, offer.label, path, listOf(folderDevice(offer.deviceId, password)))

/** [newFolderConfig] of a restored folder, shared with each of [deviceIds] without a folder password. */
fun newFolderConfig(defaults: JsonElement, id: String, label: String, path: String, deviceIds: List<String>): JsonObject =
    folderConfig(defaults, id, label, path, deviceIds.map { folderDevice(it, null) })

private fun folderConfig(defaults: JsonElement, id: String, label: String, path: String, devices: List<JsonObject>): JsonObject =
    JsonObject(
        defaults.jsonObject + mapOf(
            "id" to JsonPrimitive(id),
            "label" to JsonPrimitive(label),
            "path" to JsonPrimitive(path),
            "type" to JsonPrimitive("receiveonly"),
            "paused" to JsonPrimitive(true),
            "fsWatcherEnabled" to JsonPrimitive(false),
            "rescanIntervalS" to JsonPrimitive(0),
            "ignorePerms" to JsonPrimitive(true),
            "maxConflicts" to JsonPrimitive(0),
            "versioning" to JsonObject(mapOf("type" to JsonPrimitive("trashcan"), "cleanupIntervalS" to JsonPrimitive(0))),
            "devices" to JsonArray(devices),
        ),
    )

private fun folderDevice(deviceId: String, password: String?) = buildJsonObject {
    put("deviceID", deviceId)
    if (password != null) put("encryptionPassword", password)
}

/**
 * PATCH /rest/config/folders/{id} body that adds [deviceId] to the folder's devices and keeps the
 * ones it has (a PATCH replaces the whole list). With [password], the device's entry gets it as
 * its folder password, in the same write: Syncthing unshares a folder that an untrusted device
 * has without one.
 */
fun folderDevicesPatch(
    folder: JsonElement,
    deviceId: String,
    password: String? = null,
    requireExistingShare: Boolean = false,
): JsonObject {
    val devices = (folder.jsonObject["devices"] as? JsonArray).orEmpty()
    val known = devices.any { (it as? JsonObject)?.str("deviceID") == deviceId }
    if (requireExistingShare && !known) throw IOException("The folder is no longer shared with this device")
    val updated = devices.map { d ->
        val o = d as? JsonObject
        if (password != null && o?.str("deviceID") == deviceId) JsonObject(o + ("encryptionPassword" to JsonPrimitive(password))) else d
    }
    val added = if (known) updated else updated + folderDevice(deviceId, password)
    return buildJsonObject { put("devices", JsonArray(added)) }
}

/**
 * Whether [deviceId] can be marked untrusted without losing a folder: it is not yet, and every
 * folder shared with it has a password for it.
 */
fun canMarkUntrusted(config: ConfigSnapshot, deviceId: String): Boolean {
    val device = config.devices.firstOrNull { it.id == deviceId } ?: return false
    return !device.untrusted && config.folders.filter { deviceId in it.deviceIds }.all { deviceId in it.passwordDevices }
}

/** PATCH /rest/config/devices/{id} body that marks the device untrusted. */
fun untrustedDevicePatch(): JsonObject = buildJsonObject { put("untrusted", true) }

/** PATCH /rest/config/devices/{id} body that adds [offer] to the device's ignored folders. */
fun ignoreFolderPatch(device: JsonElement, offer: FolderOffer, now: Instant): JsonObject {
    val existing = (device.jsonObject["ignoredFolders"] as? JsonArray).orEmpty()
        .filter { (it as? JsonObject)?.str("id") != offer.folderId }
    val added = buildJsonObject {
        put("time", now.toString())
        put("id", offer.folderId)
        put("label", offer.label)
    }
    return buildJsonObject { put("ignoredFolders", JsonArray(existing + added)) }
}

/** PATCH /rest/config/devices/{id} body without [folderId] among the device's ignored folders; null when it is not there. */
fun stopIgnoringFolderPatch(device: JsonElement, folderId: String): JsonObject? {
    val existing = (device.jsonObject["ignoredFolders"] as? JsonArray).orEmpty()
    val left = existing.filter { (it as? JsonObject)?.str("id") != folderId }
    return if (left.size == existing.size) null else buildJsonObject { put("ignoredFolders", JsonArray(left)) }
}

private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
