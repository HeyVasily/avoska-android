package app.avoska.engine

import app.avoska.syncthing.bridge.Bridge
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import java.io.File

/** A running Syncthing: where its REST API listens and who it is. */
class SyncthingSession(private val readApiAddress: () -> String, val apiKey: String, val deviceId: String) {
    constructor(apiAddress: String, apiKey: String, deviceId: String) : this({ apiAddress }, apiKey, deviceId)

    val apiAddress: String get() = readApiAddress()
}

/** Starts and stops Syncthing. Blocking calls; one instance per process. */
internal interface SyncthingProcess : Staging {
    /** Starts Syncthing with these network options (empty: the public servers). Throws if it cannot start. */
    fun start(home: File, networkJson: String, deviceName: String): SyncthingSession

    /** Null when Syncthing would accept the network options, otherwise why not. */
    fun validateNetwork(networkJson: String): String?

    fun stop()

    /** False once Syncthing has stopped, also when it stopped by itself; [failure] then says why. */
    fun isRunning(): Boolean

    fun failure(): String

    fun globalTree(folderId: String): List<RemoteEntry>
    fun globalFiles(folderId: String, names: List<String>): List<IndexedFile>
    /** A [sync] download follows [setLocalOnly]; other downloads use any connection. */
    fun startDownload(folderId: String, names: List<String>, target: File, sync: Boolean): String

    /** While on, sync downloads request blocks only from devices Syncthing reaches over local links. */
    fun setLocalOnly(on: Boolean)
    fun downloadProgress(id: String): TransferProgress
    fun cancelDownload(id: String)
    fun stagedBytes(target: File): Long
}

/** The real Syncthing, in this process through the gomobile bridge (engine/bridge). */
internal object BridgeProcess : SyncthingProcess {
    override fun start(home: File, networkJson: String, deviceName: String): SyncthingSession {
        Bridge.start(home.absolutePath, networkJson, deviceName)
        val apiKey = Bridge.apiKey()
        return SyncthingSession({ Bridge.apiAddressForKey(apiKey) }, apiKey, Bridge.deviceID())
    }

    override fun validateNetwork(networkJson: String): String? = try {
        Bridge.validateNetwork(networkJson)
        null
    } catch (e: Exception) {
        e.message ?: e.toString()
    }

    override fun stop() = Bridge.stop()

    override fun isRunning(): Boolean = Bridge.running()

    override fun failure(): String = Bridge.failure()

    override fun globalTree(folderId: String): List<RemoteEntry> =
        parseTree(Json.parseToJsonElement(Bridge.globalTree(folderId, "", -1)))

    override fun globalFiles(folderId: String, names: List<String>): List<IndexedFile> =
        Json.parseToJsonElement(Bridge.globalFiles(folderId, namesJson(names))).jsonArray.map { row ->
            val item = row.jsonObject
            val name = item.text("name")
            val state = when (item.text("state")) {
                "file" -> IndexState.FILE
                "deleted" -> IndexState.DELETED
                "absent" -> IndexState.ABSENT
                else -> IndexState.OTHER
            }
            IndexedFile(name, state, if (state == IndexState.FILE) {
                FileIdentity(name, item.getValue("size").jsonPrimitive.long, item.text("modTime"), item.text("version"), item.text("blocksHash"))
            } else null)
        }

    override fun startDownload(folderId: String, names: List<String>, target: File, sync: Boolean): String =
        Bridge.startDownload(folderId, namesJson(names), target.absolutePath, sync)

    override fun setLocalOnly(on: Boolean) = Bridge.setLocalOnly(on)

    override fun downloadProgress(id: String): TransferProgress {
        val result = Json.parseToJsonElement(Bridge.downloadProgress(id)).jsonObject
        val files = result.getValue("files").jsonArray.map { row ->
            val item = row.jsonObject
            TransferFileProgress(
                name = item.text("name"),
                bytesDone = item.number("bytesDone"),
                bytesTotal = item.number("bytesTotal"),
                completed = item.getValue("completed").jsonPrimitive.booleanOrNull == true,
                blocksHash = item.text("blocksHash"),
                modTime = item.text("modTime"),
                version = item.text("version"),
                blocksReused = item.number("blocksReused").toInt(),
                blocksFetched = item.number("blocksFetched").toInt(),
            )
        }
        return TransferProgress(state = result.text("state"), reason = result.text("reason"), files = files)
    }

    override fun cancelDownload(id: String) = Bridge.cancelDownload(id)

    override fun stagedBytes(target: File): Long = Bridge.stagedBytes(target.absolutePath).toLong()

    override fun stagedFiles(target: File): List<StagedFile> =
        Json.parseToJsonElement(Bridge.stagedFiles(target.absolutePath)).jsonArray.map { row ->
            val item = row.jsonObject
            StagedFile(item.text("folder"), item.text("name"), item.number("bytes"),
                item["busy"]?.jsonPrimitive?.booleanOrNull == true)
        }

    override fun discardStaged(target: File, folderId: String, names: List<String>, orphans: Boolean): List<String> {
        val result = Json.parseToJsonElement(Bridge.discardStaged(target.absolutePath, folderId, namesJson(names), orphans)).jsonObject
        return result["busy"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
    }

    private fun namesJson(names: List<String>) = JsonArray(names.map(::JsonPrimitive)).toString()
    private fun JsonObject.text(name: String) = this[name]?.jsonPrimitive?.content.orEmpty()
    private fun JsonObject.number(name: String) = this[name]?.jsonPrimitive?.longOrNull ?: 0L
}
