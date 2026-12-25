package app.avoska.backup

import app.avoska.LegacySyncNetwork
import app.avoska.Preferences
import app.avoska.Sort
import app.avoska.engine.DeviceIds
import app.avoska.engine.Device
import app.avoska.engine.NetworkLevel
import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import app.avoska.engine.NetworkValidation
import app.avoska.engine.RestApi
import app.avoska.engine.SharedFolder
import app.avoska.engine.SyncLevels
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** The settings a backup carries; every other preference is the phone's own state. */
data class BackupSettings(
    val levels: SyncLevels,
    val backgroundSync: Boolean,
    val offlineMode: Boolean,
    val networkServers: NetworkServers,
    val sort: Sort,
    val playWithScreenOff: Boolean,
    val backupToGoogle: Boolean,
) {
    /** [p] with these settings in place of its own. */
    fun applyTo(p: Preferences): Preferences = p.copy(
        levels = levels.clamped(),
        backgroundSync = backgroundSync,
        offlineMode = offlineMode,
        networkServers = networkServers,
        networkUnreadable = false,
        sort = sort,
        playWithScreenOff = playWithScreenOff,
        backupToGoogle = backupToGoogle,
    )

    companion object {
        fun of(p: Preferences) = BackupSettings(
            p.levels, p.backgroundSync, p.offlineMode, p.networkServers, p.sort, p.playWithScreenOff, p.backupToGoogle,
        )
    }
}

/** [untrusted]: folders shared with it take a folder password. */
data class BackupComputer(val id: String, val name: String, val untrusted: Boolean = false)

/** A shared folder: the computers that share it without a folder password, and what the phone keeps. */
data class BackupFolder(val id: String, val label: String, val computers: List<String>, val keep: Map<String, Boolean>)

/**
 * The document of both backups, Google's and the saved file. It never holds the phone's identity,
 * addresses, folder passwords or any state of the phone's own; the secrets of an encrypted file
 * are [BackupSecrets].
 */
data class BackupDocument(
    val settings: BackupSettings,
    val computers: List<BackupComputer>,
    val folders: List<BackupFolder>,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("format", FORMAT)
        put("version", VERSION)
        put("settings", buildJsonObject {
            put("changesNetwork", settings.levels.changes.name)
            put("largeNetwork", settings.levels.large.name)
            put("largeFileBytes", settings.levels.largeBytes)
            put("backgroundSync", settings.backgroundSync)
            put("offlineMode", settings.offlineMode)
            put("networkServers", settings.networkServers.mode.name)
            put("discoveryServers", strings(settings.networkServers.discovery))
            put("relayServers", strings(settings.networkServers.relays))
            put("stunServers", strings(settings.networkServers.stun))
            put("sortOrder", settings.sort.order.name)
            if (settings.sort.reversed) put("sortReversed", true)
            put("playWithScreenOff", settings.playWithScreenOff)
            put("backupToGoogle", settings.backupToGoogle)
        })
        put("computers", JsonArray(computers.map { c ->
            buildJsonObject {
                put("id", c.id)
                put("name", c.name)
                if (c.untrusted) put("untrusted", true)
            }
        }))
        put("folders", JsonArray(folders.map { f ->
            buildJsonObject {
                put("id", f.id)
                put("label", f.label)
                put("computers", strings(f.computers))
                put("keep", keepJson(f.keep))
            }
        }))
    }

    /** The document of a plain file: without what the addresses of discovery and relay servers keep secret. */
    fun withoutServerSecrets(): BackupDocument = settings.networkServers.let { servers ->
        copy(settings = settings.copy(networkServers = servers.copy(
            discovery = servers.discovery.map(::publicAddress).distinct(), relays = servers.relays.map(::publicAddress).distinct(),
        )))
    }

    fun encode(): ByteArray = toJson().toString().toByteArray(Charsets.UTF_8)

    companion object {
        const val FORMAT = "avoska-settings"
        /** Version 2 has the network levels; version 1 had the single sync network setting. */
        const val VERSION = 2

        /** Far above any real phone's computers, folders and selection. */
        const val MAX_BYTES = 1 shl 20

        /**
         * The document built from the phone's stores, without [ownId] and without shares that
         * need a folder password; null when the settings could not be read. Folders that are
         * being removed, and folders no computer shares without a password, are left out.
         */
        fun of(
            prefs: Preferences,
            ownId: String,
            devices: List<Device>,
            folders: List<SharedFolder>,
            rules: (String) -> Map<String, Boolean>,
            removing: Set<String> = emptySet(),
        ): BackupDocument? {
            if (prefs.networkUnreadable) return null
            val computers = devices.filter { it.id != ownId }.map { BackupComputer(it.id, it.name.orEmpty(), it.untrusted) }
            val ids = computers.map { it.id }.toSet()
            return BackupDocument(
                BackupSettings.of(prefs),
                computers,
                folders.filter { it.id !in removing }.mapNotNull { f ->
                    val shared = f.deviceIds.filter { it in ids && it !in f.passwordDeviceIds }
                    if (shared.isEmpty()) null else BackupFolder(f.id, f.label, shared, rules(f.id))
                },
            )
        }

        /** The document in [bytes], checked whole; null when anything in it is not valid. */
        fun decode(bytes: ByteArray): BackupDocument? {
            if (bytes.size > MAX_BYTES) return null
            val root = runCatching { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) }.getOrNull() ?: return null
            return runCatching { parse(root) }.getOrNull()
        }

        /** [decode] of an already parsed document. */
        fun parse(root: JsonElement): BackupDocument? = runCatching {
            val doc = root as JsonObject
            require(doc.text("format") == FORMAT)
            val version = requireNotNull((doc["version"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull)
            require(version in 1..VERSION)
            val s = doc["settings"] as JsonObject
            val servers = NetworkServers(
                enumOf<NetworkMode>(s.text("networkServers")),
                s.list("discoveryServers"), s.list("relayServers"), s.list("stunServers"),
            )
            require(NetworkValidation.check(servers).isEmpty())
            // Version 1 maps as an upgrade of the phone's own settings does, without widening.
            val legacy = if (version == 1) s.text("syncNetwork").also { name ->
                require(name in listOf("OFF", "WIFI", "WIFI_AND_MOBILE", "ANY"))
            } else null
            val levels = if (legacy != null) LegacySyncNetwork.levels(legacy) else SyncLevels(
                changes = enumOf<NetworkLevel>(s.text("changesNetwork")),
                large = enumOf<NetworkLevel>(s.text("largeNetwork")),
                largeBytes = requireNotNull((s["largeFileBytes"] as JsonPrimitive).takeIf { !it.isString }?.content?.toLongOrNull()),
            ).also { require(it.large <= it.changes && it.largeBytes in SyncLevels.LARGE_SIZES) }
            val settings = BackupSettings(
                levels = levels,
                backgroundSync = s.flag("backgroundSync") && !LegacySyncNetwork.backgroundOff(legacy),
                offlineMode = s.flag("offlineMode"),
                networkServers = servers,
                // Files of earlier versions have no direction.
                sort = Sort(enumOf(s.text("sortOrder")), reversed = "sortReversed" in s && s.flag("sortReversed")),
                playWithScreenOff = s.flag("playWithScreenOff"),
                backupToGoogle = s.flag("backupToGoogle"),
            )
            val computers = (doc["computers"] as JsonArray).map { item ->
                val o = item as JsonObject
                BackupComputer(
                    requireNotNull(DeviceIds.normalize(o.text("id"))), o.text("name").also { require(it.length <= MAX_TEXT) },
                    // Files of earlier versions do not have it.
                    untrusted = "untrusted" in o && o.flag("untrusted"),
                )
            }
            require(computers.map { it.id }.toSet().size == computers.size)
            val ids = computers.map { it.id }.toSet()
            val folders = (doc["folders"] as JsonArray).map { item ->
                val o = item as JsonObject
                val id = o.folderId()
                val label = o.text("label").also { require(it.length <= MAX_TEXT) }
                val shared = o.list("computers").map { requireNotNull(DeviceIds.normalize(it)) }
                require(shared.isNotEmpty() && shared.all { it in ids })
                BackupFolder(id, label, shared.distinct(), o.keep())
            }
            require(folders.map { it.id }.toSet().size == folders.size)
            BackupDocument(settings, computers, folders)
        }.getOrNull()

        private fun JsonObject.flag(key: String): Boolean =
            requireNotNull((this[key] as JsonPrimitive).takeIf { !it.isString }?.booleanOrNull)

        private fun JsonObject.list(key: String): List<String> = (this[key] as JsonArray).map {
            (it as JsonPrimitive).also { p -> require(p.isString && p.content.length <= MAX_TEXT) }.content
        }

        private inline fun <reified E : Enum<E>> enumOf(name: String): E = enumValues<E>().first { it.name == name }
    }
}

// Shared with the secrets of an encrypted file (BackupFile). The readers throw on anything not valid.
internal const val MAX_TEXT = 1024
private const val MAX_PATH = 4096

/**
 * What Syncthing reads from the query of a discovery or relay server's address, without the token. Any
 * other parameter can be a secret of its server.
 */
private val PUBLIC_PARAMETERS = setOf("id", "insecure", "noannounce", "nolookup")

/** [address] without a user name, a password, a fragment and every parameter but [PUBLIC_PARAMETERS]. */
internal fun publicAddress(address: String): String {
    val scheme = address.substringBefore("://", "")
    val rest = address.substringBefore('#').removePrefix("$scheme://")
    val end = rest.indexOfAny(charArrayOf('/', '?')).takeIf { it >= 0 } ?: rest.length
    val host = rest.substring(0, end).substringAfterLast('@')
    val path = rest.substring(end).substringBefore('?')
    val query = rest.substringAfter('?', "").split('&').filter { it.substringBefore('=') in PUBLIC_PARAMETERS && ';' !in it }
    return "$scheme://$host$path" + if (query.isEmpty()) "" else query.joinToString("&", "?")
}

private fun strings(values: List<String>) = JsonArray(values.map(::JsonPrimitive))

internal fun keepJson(keep: Map<String, Boolean>) = JsonObject(keep.toSortedMap().mapValues { JsonPrimitive(it.value) })

internal fun JsonObject.text(key: String): String =
    (this[key] as JsonPrimitive).also { require(it.isString) }.content

internal fun JsonObject.folderId(): String =
    text("id").also { id -> require(RestApi.isPathSegment(id) && id.length <= MAX_TEXT && id.none { it.isISOControl() }) }

internal fun JsonObject.keep(): Map<String, Boolean> = (this["keep"] as JsonObject).mapValues { (path, value) ->
    require(path.length <= MAX_PATH && !path.startsWith("/") && path.none { it == '\u0000' })
    requireNotNull((value as JsonPrimitive).takeIf { !it.isString }?.booleanOrNull)
}
