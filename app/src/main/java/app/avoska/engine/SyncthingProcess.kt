package app.avoska.engine

import app.avoska.backup.DeviceIdentity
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

    /** The device ID of [identity], or null when Syncthing could not load the pair. Needs no running Syncthing. */
    fun identityId(identity: DeviceIdentity): String? = throw UnsupportedOperationException("identities")

    /**
     * Gives the stopped Syncthing in [home] the [identity] and returns its device ID; everything else
     * in the home stays. After a failure or a kill it has to run again before a start.
     */
    fun installIdentity(home: File, identity: DeviceIdentity): String = throw UnsupportedOperationException("identities")

    /**
     * Moves the files of a deletion cut short from Syncthing's folder back to the library, while
     * Syncthing is stopped. Throws when one cannot go back, or the bridge cannot read its journal.
     */
    fun restoreMoved(home: File): Unit = throw UnsupportedOperationException("changes from the phone")

    fun stop()

    /** False once Syncthing has stopped, also when it stopped by itself; [failure] then says why. */
    fun isRunning(): Boolean

    fun failure(): String

    /**
     * The list of [folderId], or null when the index still is at the revision [known]. Throws
     * unless the list is whole.
     */
    fun readIndex(folderId: String, known: String?): RemoteIndex?
    fun globalFiles(folderId: String, names: List<String>): List<IndexedFile>
    fun startDownload(folderId: String, names: List<String>, target: File): String
    fun downloadProgress(id: String): TransferProgress
    fun cancelDownload(id: String)
    fun stagedBytes(target: File): Long

    /**
     * Starts the switch for [change] in [folderId], with [source] the outbox file of a new file
     * or the library copy of a renamed or deleted one; returns the job ID. Throws when the bridge
     * refuses it.
     */
    /** [sources]: each file's content, in the order of [PhoneChange.moves], or the new file's alone. */
    fun startChange(folderId: String, change: PhoneChange, sources: List<File>): String =
        throw UnsupportedOperationException("changes from the phone")
    fun changeProgress(id: String): ChangeProgress = throw UnsupportedOperationException("changes from the phone")
    fun cancelChange(id: String): Unit = throw UnsupportedOperationException("changes from the phone")

    /**
     * Hands local discovery the direct addresses each computer last connected on, by device ID, so
     * the next dial tries them; the computers' configured addresses stay as they are.
     */
    fun announceKnown(addresses: Map<String, List<String>>) = Unit

    /** Dials every computer that is not connected now; a connected one is left alone. */
    fun dialNow() = Unit

    /**
     * With Syncthing stopped, listens for local discovery of the computers [deviceIds] for up to
     * [timeoutMillis] and returns each one heard with the phone's subnets it was heard on. Throws
     * while Syncthing runs; a start ends it early.
     */
    fun probeLocal(deviceIds: List<String>, timeoutMillis: Long): Map<String, List<String>> = emptyMap()
}

/**
 * A change's progress in the bridge. [state]: running, applied, superseded, refused, cancelled
 * or failed; [partial]: a superseded rename whose new name is the phone's; [result]: the
 * destination's index entry when applied, [results] each new file's of a directory rename.
 */
data class ChangeProgress(
    val state: String,
    /** The running stage; a computer's progress counts only in `confirm`. */
    val stage: String = "",
    /** When superseded or refused: the paths whose global entry is the phone's result. */
    val mine: List<String> = emptyList(),
    val reason: String = "",
    val error: String = "",
    /** Of a failure: its stage and the errors behind it, without the names of files. */
    val cause: String = "",
    /** Of the reason no-space, when known before a copy began. */
    val spaceNeeded: Long = 0,
    val spaceFree: Long = 0,
    val partial: Boolean = false,
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    val result: FileIdentity? = null,
    val results: List<FileIdentity> = emptyList(),
    /** Old directories of an applied directory change that the confirming computer kept. */
    val keptDirs: List<String> = emptyList(),
)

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

    // The bridge names no reason: the pair is not valid.
    override fun identityId(identity: DeviceIdentity): String? =
        runCatching { Bridge.identityID(identity.cert, identity.key) }.getOrNull()

    override fun installIdentity(home: File, identity: DeviceIdentity): String =
        Bridge.installIdentity(home.absolutePath, identity.cert, identity.key)

    override fun restoreMoved(home: File) = Bridge.restoreMoved(home.absolutePath)

    override fun stop() = Bridge.stop()

    override fun isRunning(): Boolean = Bridge.running()

    override fun failure(): String = Bridge.failure()

    override fun readIndex(folderId: String, known: String?): RemoteIndex? {
        val list = Bridge.readIndex(folderId, known.orEmpty())
        return if (list.unchanged()) null else RemoteIndex.read(list.revision(), list.count(), list::next)
    }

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

    override fun startDownload(folderId: String, names: List<String>, target: File): String =
        Bridge.startDownload(folderId, namesJson(names), target.absolutePath)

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

    override fun startChange(folderId: String, change: PhoneChange, sources: List<File>): String {
        val request = JsonObject(buildMap {
            put("id", JsonPrimitive(change.id))
            put("kind", JsonPrimitive(change.kind.name.lowercase(java.util.Locale.ROOT)))
            change.from?.let { put("from", JsonPrimitive(it)) }
            change.to?.let { put("to", JsonPrimitive(it)) }
            put("phones", JsonArray(change.phoneIds.map(::JsonPrimitive)))
            if (change.directory) {
                require(sources.size == change.files.size)
                put("directory", JsonPrimitive(true))
                put("files", JsonArray(change.files.zip(sources) { name, source ->
                    JsonObject(mapOf("name" to JsonPrimitive(name), "source" to JsonPrimitive(source.absolutePath)))
                }))
                put("dirs", JsonArray(change.dirs.map(::JsonPrimitive)))
            } else {
                put("source", JsonPrimitive(sources.single().absolutePath))
            }
        })
        return Bridge.startChange(folderId, request.toString())
    }

    override fun changeProgress(id: String): ChangeProgress {
        val item = Json.parseToJsonElement(Bridge.changeProgress(id)).jsonObject
        val result = (item["result"] as? JsonObject)?.let { r ->
            // The bridge names the destination by the request; the caller fills the name in.
            FileIdentity("", r.number("size"), r.text("modTime"), r.text("version"), r.text("blocksHash"))
        }
        val results = (item["results"] as? JsonArray)?.map { row ->
            val r = row.jsonObject
            FileIdentity(r.text("name"), r.number("size"), r.text("modTime"), r.text("version"), r.text("blocksHash"))
        }.orEmpty()
        return ChangeProgress(
            state = item.text("state"),
            stage = item.text("stage"),
            mine = (item["mine"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty(),
            reason = item.text("reason"),
            error = item.text("error"),
            cause = item.text("cause"),
            spaceNeeded = item.number("spaceNeeded"),
            spaceFree = item.number("spaceFree"),
            partial = item["partial"]?.jsonPrimitive?.booleanOrNull == true,
            bytesDone = item.number("bytesDone"),
            bytesTotal = item.number("bytesTotal"),
            result = result,
            results = results,
            keptDirs = (item["keptDirs"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty(),
        )
    }

    override fun cancelChange(id: String) = Bridge.cancelChange(id)

    override fun announceKnown(addresses: Map<String, List<String>>) =
        Bridge.announceKnown(JsonObject(addresses.mapValues { (_, list) -> JsonArray(list.map(::JsonPrimitive)) }).toString())

    override fun dialNow() = Bridge.dialNow()

    override fun probeLocal(deviceIds: List<String>, timeoutMillis: Long): Map<String, List<String>> =
        Json.parseToJsonElement(Bridge.probeLocal(namesJson(deviceIds), timeoutMillis)).jsonObject
            .mapValues { (_, list) -> list.jsonArray.map { it.jsonPrimitive.content } }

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
