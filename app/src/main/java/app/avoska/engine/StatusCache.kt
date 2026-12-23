package app.avoska.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException

/**
 * The last known device ID, devices and folders, so the app opens on the right screen (Files, not
 * pairing) before Syncthing has started, and in offline mode. The file list itself is not cached
 * yet: that is a follow-up.
 */
data class CachedStatus(
    val thisDeviceId: String,
    val devices: List<Device>,
    val folders: List<SharedFolder>,
    val thisDeviceName: String = "",
    val indexedFolders: Set<String> = emptySet(),
    /** When a run last finished a sync, whichever folders it covered; the fallback period counts from it. */
    val lastSyncMillis: Long? = null,
    /** Direct addresses each computer last connected on, by device ID; dialed first at the next start. */
    val knownAddresses: Map<String, List<String>> = emptyMap(),
)

class StatusCache(private val file: File) {
    fun load(): CachedStatus? = runCatching {
        if (!file.exists()) return null
        decodeStatus(file.readText())
    }.getOrNull()

    fun save(status: CachedStatus) = write(file, encodeStatus(status))

    private fun write(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.path + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) throw IOException("Could not replace ${target.name}")
    }
}

internal fun encodeStatus(s: CachedStatus): String = buildJsonObject {
    put("thisDeviceId", s.thisDeviceId)
    put("thisDeviceName", s.thisDeviceName)
    put("indexedFolders", JsonArray(s.indexedFolders.map(::JsonPrimitive)))
    s.lastSyncMillis?.let { put("lastSync", it) }
    if (s.knownAddresses.isNotEmpty()) {
        put("addresses", JsonObject(s.knownAddresses.mapValues { (_, list) -> JsonArray(list.map(::JsonPrimitive)) }))
    }
    put("devices", JsonArray(s.devices.map { d ->
        buildJsonObject {
            put("id", d.id)
            put("name", d.name)
            if (d.untrusted) put("untrusted", true)
            put("introducer", d.introducer)
            put("introducedBy", d.introducedBy)
            put("lastSeen", d.lastSeen?.toString())
        }
    }))
    put(
        "folders",
        JsonArray(s.folders.map { f -> buildJsonObject {
            put("id", f.id)
            put("label", f.label)
            put("deviceCount", f.deviceCount)
            if (f.deviceIds.isNotEmpty()) put("deviceIds", JsonArray(f.deviceIds.map(::JsonPrimitive)))
            if (f.passwordDeviceIds.isNotEmpty()) put("passwordDevices", JsonArray(f.passwordDeviceIds.map(::JsonPrimitive)))
            f.syncedAtMillis?.let { put("syncedAt", it) }
            f.listConfirmedMillis?.let { put("listedAt", it) }
        } }),
    )
}.toString()

internal fun decodeStatus(text: String): CachedStatus {
    val root = Json.parseToJsonElement(text).jsonObject
    fun JsonObject.s(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    return CachedStatus(
        thisDeviceId = root.s("thisDeviceId").orEmpty(),
        thisDeviceName = root.s("thisDeviceName").orEmpty(),
        indexedFolders = (root["indexedFolders"] as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.contentOrNull
        }.toSet(),
        lastSyncMillis = (root["lastSync"] as? JsonPrimitive)?.longOrNull,
        knownAddresses = (root["addresses"] as? JsonObject).orEmpty().mapValues { (_, list) ->
            (list as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        }.filterValues { it.isNotEmpty() },
        devices = (root["devices"] as? JsonArray).orEmpty().map {
            val o = it.jsonObject
            Device(
                o.s("id").orEmpty(), o.s("name"), connected = false,
                untrusted = (o["untrusted"] as? JsonPrimitive)?.booleanOrNull == true,
                introducer = (o["introducer"] as? JsonPrimitive)?.booleanOrNull == true,
                introducedBy = o.s("introducedBy"),
                lastSeen = o.s("lastSeen")?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() },
            )
        },
        folders = (root["folders"] as? JsonArray).orEmpty().map {
            val o = it.jsonObject
            SharedFolder(
                o.s("id").orEmpty(), o.s("label").orEmpty(), (o["deviceCount"] as? JsonPrimitive)?.intOrNull ?: 0,
                deviceIds = (o["deviceIds"] as? JsonArray).orEmpty().mapNotNull { id -> (id as? JsonPrimitive)?.contentOrNull },
                passwordDeviceIds = (o["passwordDevices"] as? JsonArray).orEmpty().mapNotNull { id -> (id as? JsonPrimitive)?.contentOrNull }.toSet(),
                syncedAtMillis = (o["syncedAt"] as? JsonPrimitive)?.longOrNull,
                listConfirmedMillis = (o["listedAt"] as? JsonPrimitive)?.longOrNull,
            )
        },
    )
}
