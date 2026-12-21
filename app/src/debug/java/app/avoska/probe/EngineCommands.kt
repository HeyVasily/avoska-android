package app.avoska.probe

import app.avoska.AppSettings
import app.avoska.engine.AddDeviceResult
import app.avoska.engine.AddFilesResult
import app.avoska.engine.ChangeRefusal
import app.avoska.engine.NewFile
import app.avoska.engine.DeviceIds
import app.avoska.engine.FileRef
import app.avoska.engine.NetworkLevel
import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import app.avoska.engine.SyncEngine
import app.avoska.transfer.updateConstraint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Debug-only app actions for the resilience suite (dev/resilience): each command calls the engine
 * or settings method that the app's screens call for the same action, so a test drives the app
 * without tapping. [EngineCommandProvider] exposes them to the shell.
 */
internal class EngineCommands(
    private val engine: SyncEngine,
    private val settings: AppSettings,
    /** Allows or holds automatic runs, as the Changes level does; for end-to-end cases of the Sync button. */
    private val automaticSync: (Boolean) -> Unit = {},
    /** Does what a due background period of the named tier does; true when it started a run. */
    private val backgroundPeriod: suspend (String) -> Boolean = { false },
    /** Makes the second try that a periodic run armed at its start due in so many seconds; false when none is armed. */
    private val secondTry: suspend (Long) -> Boolean = { false },
    /**
     * Holds every later change from the phone after the named stage of the bridge's switch; "" holds
     * none and lets a held change go on. The hold lives in the app process: a restart drops it.
     */
    private val changeHold: suspend (String) -> Unit = {},
) {
    /** What a command did: [ok] is the engine's own answer, [detail] says why it is false. */
    data class Result(val ok: Boolean, val detail: String = "")

    suspend fun run(method: String, args: Map<String, String>): Result {
        fun arg(name: String) = requireNotNull(args[name]?.takeIf { it.isNotEmpty() }) { "$method needs $name" }
        fun ref() = FileRef(arg("folder"), arg("path"))
        return when (method) {
            // FilesViewModel.toggleKeep and confirmRemove end in the same setKeep call.
            "select" -> saved(withContext(Dispatchers.IO) { engine.setKeep(ref(), true) })
            "deselect" -> saved(withContext(Dispatchers.IO) { engine.setKeep(ref(), false) })
            // FilesViewModel.sync.
            "sync" -> if (engine.startSync()) Result(true) else Result(false, "the sync did not start")
            "stop" -> Result(true).also { engine.stopSync() }
            "resume" -> if (engine.resumeSync()) Result(true) else Result(false, "nothing to resume, or it cannot download")
            // The Sync changes on and Download large files on screens (SyncLevelsViewModel).
            "syncLevels" -> {
                fun level(name: String) = NetworkLevel.entries.firstOrNull { it.name == arg(name) }
                val changes = level("changes")
                val large = level("large")
                when {
                    changes == null || large == null -> Result(false, "not one of ${NetworkLevel.entries.joinToString()}")
                    large > changes -> Result(false, "large files cannot go wider than changes")
                    else -> Result(true).also {
                        settings.setChangesLevel(changes)
                        settings.setLargeLevel(large)
                    }
                }
            }
            "automaticSync" -> when {
                arg("enabled") != "true" -> Result(true).also { automaticSync(false) }
                updateConstraint(settings.preferences.value.levels) == null -> Result(false, "automatic runs need a network level above Local only")
                else -> Result(true).also { automaticSync(true) }
            }
            "backgroundPeriod" -> if (backgroundPeriod(arg("tier"))) Result(true)
                else Result(false, "no run started: background sync off, nothing selected, or no such tier")
            "secondTry" -> if (secondTry(arg("seconds").toLong())) Result(true) else Result(false, "no second try is armed")
            "privateNetworkServers" -> Result(true).also {
                settings.setNetworkServers(NetworkServers(NetworkMode.CUSTOM, listOf(arg("discovery")), listOf(arg("relay"))))
            }
            // AddDeviceViewModel and ConnectFolderViewModel (PairingViewModels.kt).
            "addDevice" -> when (val id = DeviceIds.normalize(arg("device"))) {
                null -> Result(false, "not a device ID")
                else -> when (val result = engine.addDevice(id)) {
                    AddDeviceResult.Added -> Result(true)
                    else -> Result(false, result.toString())
                }
            }
            "acceptFolder" -> {
                val folder = arg("folder")
                val device = arg("device")
                val offer = engine.status.value.pendingOffers.firstOrNull { it.folderId == folder && it.deviceId == device }
                if (offer == null) Result(false, "no offer of $folder from $device") else if (engine.acceptFolder(offer)) Result(true) else Result(false, "folder acceptance failed")
            }
            // Changes from the phone: the share target's addFiles and the file menu's calls.
            "addFile" -> {
                val size = arg("size").toLong()
                val seed = arg("seed")
                when (val result = engine.addFiles(arg("folder"), listOf(NewFile(arg("path"), size) { generated(seed, size) }))) {
                    is AddFilesResult.Queued -> Result(true)
                    is AddFilesResult.Refused -> Result(false, result.refusals.toString())
                }
            }
            "renameFile" -> refused(withContext(Dispatchers.IO) { engine.renameFile(arg("folder"), arg("path"), arg("to")) })
            "deleteEverywhere" -> refused(withContext(Dispatchers.IO) { engine.deleteEverywhere(arg("folder"), arg("path")) })
            "holdChanges" -> held(arg("stage"))
            "releaseChanges" -> held("")
            else -> throw IllegalArgumentException("unknown command $method")
        }
    }

    private suspend fun held(stage: String) = try {
        changeHold(stage)
        Result(true)
    } catch (e: Exception) {
        Result(false, e.message.orEmpty())
    }

    private fun saved(saved: Boolean) = if (saved) Result(true) else Result(false, "the selection was not saved")
    private fun refused(refusal: ChangeRefusal?) = if (refusal == null) Result(true) else Result(false, refusal.name)

    /**
     * [size] bytes for [seed]: SHA-256 of "seed:0", "seed:1", … one after another, as the
     * resilience harness computes them (dev/resilience/scenario.py, `phone_bytes`).
     */
    private fun generated(seed: String, size: Long): java.io.InputStream {
        val out = java.io.ByteArrayOutputStream(size.toInt())
        var block = 0
        while (out.size() < size) {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest("$seed:${block++}".toByteArray())
            out.write(digest, 0, minOf(digest.size.toLong(), size - out.size()).toInt())
        }
        return out.toByteArray().inputStream()
    }
}
