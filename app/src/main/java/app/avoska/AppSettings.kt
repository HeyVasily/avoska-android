package app.avoska

import android.util.Log
import app.avoska.backup.BackupSettings
import app.avoska.engine.DataUsed
import app.avoska.engine.FileRef
import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import app.avoska.engine.SyncKind
import app.avoska.engine.UserHold
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.time.YearMonth
import java.util.Properties

enum class SyncNetwork { OFF, WIFI, WIFI_AND_MOBILE, ANY }

/** The order of Files rows in every folder: name A to Z, size largest first, date newest first. */
enum class SortOrder { NAME, SIZE, DATE }

data class Preferences(
    val syncNetwork: SyncNetwork = SyncNetwork.WIFI,
    /** Periodic background runs; the sync network setting still decides whether anything downloads. */
    val backgroundSync: Boolean = true,
    val offlineMode: Boolean = false,
    val notificationPermissionAsked: Boolean = false,
    val networkServers: NetworkServers = NetworkServers(),
    /**
     * The saved network servers could not be read. Syncthing then does not start, with a visible
     * failure, rather than fall back to the public servers; saving a choice clears it.
     */
    val networkUnreadable: Boolean = false,
    val introducerOfferAnswered: Boolean = false,
    val sortOrder: SortOrder = SortOrder.NAME,
    /** Whether a video keeps playing when the screen turns off. */
    val playWithScreenOff: Boolean = true,
    /** The user's last Stop or Pause while it holds, also after the process ended. */
    val userHold: UserHold? = null,
    /** Approximate data used by syncing, per month. */
    val dataUsed: Map<YearMonth, DataUsed> = emptyMap(),
    /** Settings, computers and folders go to Android's backup while it is encrypted. */
    val backupToGoogle: Boolean = true,
    /** A restore or import added computers, which each have to accept the phone once; until the user saw it. */
    val restoreNotice: Boolean = false,
) {
    /** The bridge's network options; unreadable settings give options the bridge refuses. */
    fun networkJson(): String = if (networkUnreadable) UNREADABLE_NETWORK else networkServers.toJson()

    companion object {
        /** An option name the bridge rejects, so a start fails instead of using any servers. */
        const val UNREADABLE_NETWORK = "{\"unreadableNetworkSettings\":[]}"
    }
}

/**
 * User preferences that outlive the engine: the sync job reads them without starting Syncthing.
 * Kept in [file] (a small properties file) when given, and read in the constructor, so offline
 * mode holds from the first frame after the process is restarted. Without a file (tests, demo
 * scenes) they live in memory only.
 */
class AppSettings(private val file: File? = null) {
    private val mutable = MutableStateFlow(file?.let(::load) ?: Preferences())
    val preferences: StateFlow<Preferences> = mutable.asStateFlow()

    fun setSyncNetwork(network: SyncNetwork) = update { it.copy(syncNetwork = network) }
    fun setBackgroundSync(enabled: Boolean) = update { it.copy(backgroundSync = enabled) }
    fun setOfflineMode(enabled: Boolean) = update { it.copy(offlineMode = enabled) }
    fun setNetworkServers(servers: NetworkServers) =
        update { it.copy(networkServers = servers, networkUnreadable = false) }
    fun markNotificationPermissionAsked() = update { it.copy(notificationPermissionAsked = true) }

    fun setSortOrder(order: SortOrder) = update { it.copy(sortOrder = order) }

    fun setPlayWithScreenOff(enabled: Boolean) = update { it.copy(playWithScreenOff = enabled) }
    /** Unlike the other settings, the hold counts only once it is on disk: false leaves the old one. */
    @Synchronized
    fun setUserHold(hold: UserHold?): Boolean {
        if (!save(mutable.value.copy(userHold = hold))) return false
        mutable.update { it.copy(userHold = hold) }
        return true
    }

    fun answerIntroducerOffer() = update { it.copy(introducerOfferAnswered = true) }

    fun setBackupToGoogle(enabled: Boolean) = update { it.copy(backupToGoogle = enabled) }
    fun setRestoreNotice(shown: Boolean) = update { it.copy(restoreNotice = shown) }

    /** Replaces the settings a backup carries with [restored]; the phone's own state stays. */
    fun restore(restored: BackupSettings) = update(restored::applyTo)

    fun addDataUsed(month: YearMonth, used: DataUsed) = update {
        it.copy(dataUsed = it.dataUsed + (month to (it.dataUsed[month] ?: DataUsed()) + used))
    }

    /**
     * Changes and writes under one lock, so each write has every change made before it and an
     * older snapshot never overwrites a newer one on disk.
     */
    @Synchronized
    private fun update(change: (Preferences) -> Preferences) {
        mutable.update(change)
        save(mutable.value)
    }

    /** Written synchronously: a few bytes, and a setting must not be lost if the process dies next. */
    private fun save(p: Preferences): Boolean {
        val target = file ?: return true
        return try {
            target.parentFile?.mkdirs()
            val tmp = File(target.path + ".tmp")
            tmp.outputStream().use { out ->
                Properties().apply {
                    setProperty(KEY_NETWORK, p.syncNetwork.name)
                    setProperty(KEY_BACKGROUND, p.backgroundSync.toString())
                    setProperty(KEY_OFFLINE, p.offlineMode.toString())
                    setProperty(KEY_NOTIFICATION, p.notificationPermissionAsked.toString())
                    setProperty(KEY_INTRODUCER_OFFER, p.introducerOfferAnswered.toString())
                    setProperty(KEY_SORT, p.sortOrder.name)
                    setProperty(KEY_PLAY_SCREEN_OFF, p.playWithScreenOff.toString())
                    setProperty(KEY_BACKUP, p.backupToGoogle.toString())
                    setProperty(KEY_RESTORE_NOTICE, p.restoreNotice.toString())
                    setProperty(KEY_HOLD, p.userHold?.let(::holdJson).orEmpty())
                    // Unreadable settings stay unreadable until the user chooses again.
                    setProperty(KEY_NETWORK_MODE, if (p.networkUnreadable) UNREADABLE else p.networkServers.mode.name)
                    setProperty(KEY_DISCOVERY, p.networkServers.discovery.joinToString("\n"))
                    setProperty(KEY_RELAYS, p.networkServers.relays.joinToString("\n"))
                    setProperty(KEY_STUN, p.networkServers.stun.joinToString("\n"))
                    setProperty(
                        KEY_DATA_USED,
                        p.dataUsed.entries.joinToString("\n") { (month, used) -> "$month ${used.local} ${used.internet}" },
                    )
                }.store(out, null)
                // On disk before the rename, so a power loss cannot leave an empty or partial file.
                out.fd.sync()
            }
            tmp.renameTo(target).also { if (!it) Log.w(TAG, "settings: could not replace ${target.name}") }
        } catch (e: Exception) {
            Log.w(TAG, "settings: not saved", e)
            false
        }
    }

    private companion object {
        const val TAG = "AvoskaSettings"
        const val KEY_NETWORK = "syncNetwork"
        const val KEY_BACKGROUND = "backgroundSync"
        const val KEY_OFFLINE = "offlineMode"
        const val KEY_INTRODUCER_OFFER = "introducerOfferAnswered"
        const val KEY_NOTIFICATION = "notificationPermissionAsked"
        const val KEY_SORT = "sortOrder"
        const val KEY_PLAY_SCREEN_OFF = "playWithScreenOff"
        const val KEY_BACKUP = "backupToGoogle"
        const val KEY_RESTORE_NOTICE = "restoreNotice"
        const val KEY_HOLD = "userHold"
        const val KEY_NETWORK_MODE = "networkServers"
        const val KEY_DISCOVERY = "discoveryServers"
        const val KEY_RELAYS = "relayServers"
        const val KEY_STUN = "stunServers"
        const val KEY_DATA_USED = "dataUsed"

        const val UNREADABLE = "UNREADABLE"

        fun holdJson(hold: UserHold): String = buildJsonObject {
            put("kind", hold.kind.name)
            put("paused", hold.paused)
            put("files", buildJsonArray {
                hold.refs.forEach { ref ->
                    add(buildJsonArray { add(JsonPrimitive(ref.folderId)); add(JsonPrimitive(ref.path)) })
                }
            })
        }.toString()

        fun hold(text: String): UserHold? = runCatching {
            val root = Json.parseToJsonElement(text).jsonObject
            UserHold(
                kind = SyncKind.valueOf(root.getValue("kind").jsonPrimitive.content),
                paused = root.getValue("paused").jsonPrimitive.content.toBooleanStrict(),
                refs = root.getValue("files").jsonArray.map { ref ->
                    FileRef(ref.jsonArray[0].jsonPrimitive.content, ref.jsonArray[1].jsonPrimitive.content)
                },
            )
        }.getOrNull()

        /** Lines of "2026-12 <local bytes> <internet bytes>"; a line that does not read is skipped. */
        fun dataUsed(text: String): Map<YearMonth, DataUsed> = text.lines().mapNotNull { line ->
            val parts = line.trim().split(' ')
            if (parts.size != 3) return@mapNotNull null
            val month = runCatching { YearMonth.parse(parts[0]) }.getOrNull() ?: return@mapNotNull null
            val local = parts[1].toLongOrNull() ?: return@mapNotNull null
            val internet = parts[2].toLongOrNull() ?: return@mapNotNull null
            month to DataUsed(local, internet)
        }.toMap()

        fun load(file: File): Preferences? = runCatching {
            if (!file.exists()) return null
            val props = Properties().apply { file.inputStream().use(::load) }
            val defaults = Preferences()
            // Every save writes the key, so a file without it or with an unknown value is unreadable
            // (for example truncated): nothing says which servers the user chose.
            val mode = props.getProperty(KEY_NETWORK_MODE)
            val knownMode = mode?.let { name -> NetworkMode.entries.firstOrNull { it.name == name } }
            Preferences(
                syncNetwork = props.getProperty(KEY_NETWORK)
                    ?.let { name -> SyncNetwork.entries.firstOrNull { it.name == name } } ?: defaults.syncNetwork,
                backgroundSync = props.getProperty(KEY_BACKGROUND)?.toBooleanStrictOrNull() ?: defaults.backgroundSync,
                offlineMode = props.getProperty(KEY_OFFLINE)?.toBooleanStrictOrNull() ?: defaults.offlineMode,
                notificationPermissionAsked = props.getProperty(KEY_NOTIFICATION)?.toBooleanStrictOrNull() ?: false,
                networkUnreadable = knownMode == null,
                introducerOfferAnswered = props.getProperty(KEY_INTRODUCER_OFFER).toBoolean(),
                sortOrder = props.getProperty(KEY_SORT)
                    ?.let { name -> SortOrder.entries.firstOrNull { it.name == name } } ?: defaults.sortOrder,
                playWithScreenOff = props.getProperty(KEY_PLAY_SCREEN_OFF)?.toBooleanStrictOrNull() ?: defaults.playWithScreenOff,
                backupToGoogle = props.getProperty(KEY_BACKUP)?.toBooleanStrictOrNull() ?: defaults.backupToGoogle,
                restoreNotice = props.getProperty(KEY_RESTORE_NOTICE).toBoolean(),
                userHold = props.getProperty(KEY_HOLD)?.let(::hold),
                dataUsed = dataUsed(props.getProperty(KEY_DATA_USED).orEmpty()),
                networkServers = NetworkServers(
                    mode = knownMode ?: NetworkMode.OFF,
                    discovery = NetworkServers.lines(props.getProperty(KEY_DISCOVERY).orEmpty()),
                    relays = NetworkServers.lines(props.getProperty(KEY_RELAYS).orEmpty()),
                    stun = NetworkServers.lines(props.getProperty(KEY_STUN).orEmpty()),
                ),
            )
        }.getOrElse {
            // The file is there but cannot be read: nothing says which servers the user chose.
            Preferences(networkUnreadable = true, networkServers = NetworkServers(NetworkMode.OFF))
        }
    }
}
