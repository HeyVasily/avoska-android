package app.avoska.probe

import app.avoska.AppSettings
import app.avoska.SyncNetwork
import app.avoska.engine.AddDeviceResult
import app.avoska.engine.DeviceIds
import app.avoska.engine.FileRef
import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import app.avoska.engine.SyncEngine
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
    /** Allows or holds automatic runs, as the sync network setting does; for end-to-end cases of the Sync button. */
    private val automaticSync: (Boolean) -> Unit = {},
    /** Does what a due background period of the named tier does; true when it started a run. */
    private val backgroundPeriod: suspend (String) -> Boolean = { false },
    /** Makes the second try that a periodic run armed at its start due in so many seconds; false when none is armed. */
    private val secondTry: suspend (Long) -> Boolean = { false },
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
            // FilesViewModel.sync: no Sync while the sync network setting is Off.
            "sync" -> when {
                settings.preferences.value.syncNetwork == SyncNetwork.OFF -> Result(false, "the sync network setting is Off")
                engine.startSync() -> Result(true)
                else -> Result(false, "the sync did not start")
            }
            "stop" -> Result(true).also { engine.stopSync() }
            "resume" -> if (engine.resumeSync()) Result(true) else Result(false, "nothing to resume, or it cannot download")
            // The sync network choice of the settings screen (SettingsViewModels.kt).
            "syncNetwork" -> when (val network = SyncNetwork.entries.firstOrNull { it.name == arg("network") }) {
                null -> Result(false, "not one of ${SyncNetwork.entries.joinToString()}")
                else -> Result(true).also { settings.setSyncNetwork(network) }
            }
            "automaticSync" -> when {
                arg("enabled") != "true" -> Result(true).also { automaticSync(false) }
                settings.preferences.value.syncNetwork == SyncNetwork.OFF -> Result(false, "the sync network setting is Off")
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
            else -> throw IllegalArgumentException("unknown command $method")
        }
    }

    private fun saved(saved: Boolean) = if (saved) Result(true) else Result(false, "the selection was not saved")
}
