package app.avoska.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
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
    val awaitedDeviceId: String? = null,
    val indexedFolders: Set<String> = emptySet(),
)

internal data class PairingIntent(val deviceId: String, val untrusted: Boolean)

class StatusCache(private val file: File) {
    private val pendingFile = File(file.path + ".pairing")

    internal fun loadPairing(): PairingIntent? {
        if (!pendingFile.exists()) return null
        return runCatching {
            val value = Json.parseToJsonElement(pendingFile.readText()).jsonObject
            val id = (value["id"] as? JsonPrimitive)?.contentOrNull
            val untrusted = (value["untrusted"] as? JsonPrimitive)?.booleanOrNull
            if (id == null || untrusted == null) null else PairingIntent(id, untrusted)
        }.getOrNull()
    }

    internal fun savePairing(intent: PairingIntent) {
        write(pendingFile, buildJsonObject {
            put("id", intent.deviceId)
            put("untrusted", intent.untrusted)
        }.toString())
    }

    internal fun clearPairing() {
        if (!pendingFile.delete() && pendingFile.exists()) throw IOException("Could not clear the pairing intent")
    }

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
    put("awaitedDeviceId", s.awaitedDeviceId)
    put("indexedFolders", JsonArray(s.indexedFolders.map(::JsonPrimitive)))
    put("devices", JsonArray(s.devices.map { d -> buildJsonObject { put("id", d.id); put("name", d.name) } }))
    put(
        "folders",
        JsonArray(s.folders.map { f -> buildJsonObject { put("id", f.id); put("label", f.label); put("deviceCount", f.deviceCount) } }),
    )
}.toString()

internal fun decodeStatus(text: String): CachedStatus {
    val root = Json.parseToJsonElement(text).jsonObject
    fun JsonObject.s(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    return CachedStatus(
        thisDeviceId = root.s("thisDeviceId").orEmpty(),
        thisDeviceName = root.s("thisDeviceName").orEmpty(),
        awaitedDeviceId = root.s("awaitedDeviceId"),
        indexedFolders = (root["indexedFolders"] as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.contentOrNull
        }.toSet(),
        devices = (root["devices"] as? JsonArray).orEmpty().map {
            val o = it.jsonObject
            Device(o.s("id").orEmpty(), o.s("name"), connected = false)
        },
        folders = (root["folders"] as? JsonArray).orEmpty().map {
            val o = it.jsonObject
            SharedFolder(o.s("id").orEmpty(), o.s("label").orEmpty(), (o["deviceCount"] as? JsonPrimitive)?.intOrNull ?: 0)
        },
    )
}
