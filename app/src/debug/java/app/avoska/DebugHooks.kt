package app.avoska

import android.content.Context
import android.content.Intent
import android.provider.Settings
import app.avoska.engine.DataUsed
import app.avoska.engine.DemoData
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.EngineTrace
import app.avoska.engine.FileRef
import app.avoska.engine.MB
import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import app.avoska.engine.PasswordCheck
import app.avoska.engine.ServerList
import app.avoska.probe.EngineProbe
import app.avoska.ui.Screen
import app.avoska.ui.startStack
import app.avoska.ui.files.FileRow
import app.avoska.ui.files.FilesTab
import app.avoska.ui.files.FilesViewModel
import app.avoska.ui.settings.NetworkServersViewModel
import java.io.File
import java.io.FileOutputStream
import java.time.YearMonth
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * Debug-only scenes: fixed demo states for screenshots, opened with
 * `adb shell am start -n app.avoska/.MainActivity --es scene <name>` (see dev/screenshots.sh).
 * A scene must start a fresh process (force-stop first): the process then runs the demo engine
 * instead of Syncthing. Scenes stop the demo simulation so the state holds still.
 */
object DebugHooks {
    private const val EXTRA = "scene"

    /** Engine events for the end-to-end test's state probe (app.avoska.probe.EngineProbeProvider). */
    internal val engineTrace: EngineTrace get() = EngineProbe.process

    /**
     * Records the device's boot count before the object graph is built, through which every read
     * and repair of stored files goes. The resilience suite's reboot snapshot reads it, so it
     * also learns of a process that has ended since (docs/verification.md).
     */
    fun containerCreated(context: Context) {
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
        FileOutputStream(File(context.noBackupFilesDir, "debug-storage-boot")).use { out ->
            out.write("$boot\n".toByteArray())
            out.fd.sync()
        }
    }

    /** Applied to the next Files screen, then cleared. */
    private var filesAction: ((FilesViewModel) -> Unit)? = null

    /** Applied to the next Discovery and relays screen, then cleared. */
    private var networkAction: ((NetworkServersViewModel) -> Unit)? = null

    val scenes = listOf(
        "files-tap-download", "files-metered-download", "files-partly-selected",
        "folders", "files", "files-first", "files-getting-list", "files-empty", "files-on-device", "files-syncing", "files-menu", "files-remove", "files-offline", "files-no-player",
        "settings", "sync-network", "data-used", "network-servers", "network-servers-addresses", "network-servers-custom", "device-id", "add-device", "pairing-waiting", "folder-offer", "settings-folder-offer",
        "folder-password", "folder-password-wrong",
    )

    /** Scenes run on the demo engine; without a scene the debug build uses real Syncthing. */
    fun wantsDemo(intent: Intent): Boolean = intent.getStringExtra(EXTRA) in scenes

    fun startStack(container: AppContainer, intent: Intent): List<Screen>? {
        val name = intent.getStringExtra(EXTRA)?.takeIf { it in scenes } ?: return null
        val engine = container.engine as? DemoSyncEngine ?: return null
        engine.autoAdvance = false
        if (name in listOf("add-device", "folder-password", "pairing-waiting", "folder-offer")) {
            engine.status.value.folders.forEach { engine.removeFolder(it.id) }
        }
        engine.connectPendingDevices()
        val files = listOf(Screen.Files(DemoData.FOLDER_ID))
        val settings = files + Screen.Settings
        fun ref(path: String) = FileRef(DemoData.FOLDER_ID, path)
        return when (name) {
            "folders" -> listOf(Screen.Folders)
            "files-first" -> files.also {
                DemoData.files().filter { it.keep }.forEach { engine.setKeep(it.ref, false) }
            }
            "files-getting-list", "files-empty" -> {
                engine.status.value.folders.forEach { engine.removeFolder(it.id) }
                runBlocking {
                    engine.addDevice(DemoData.SCANNED_DEVICE_ID)
                    engine.connectPendingDevices()
                    engine.acceptFolder(engine.status.value.pendingOffers.single())
                }
                if (name == "files-empty") engine.receiveIndex(DemoData.OFFERED_FOLDER_ID)
                startStack(engine.status.value)
            }
            "files-partly-selected" -> files.also { engine.setKeep(ref("Courses/Kotlin basics.mp4"), true) }
            "files-on-device" -> files.also { filesAction = { it.selectTab(FilesTab.ON_DEVICE) } }
            "files-syncing" -> files.also {
                engine.startSync()
                engine.advance(2_300 * MB)
            }
            "files-tap-download", "files-metered-download" -> files.also {
                val entry = runBlocking {
                    engine.fileList(DemoData.FOLDER_ID, "").first().entries.single { it.name == "Drone footage raw.mov" }
                }
                filesAction = { it.openFile(FileRow(entry), metered = name == "files-metered-download") }
            }
            "files-menu" -> files.also { filesAction = { it.showMenu(ref("Conference talk.mp4")) } }
            "files-remove" -> files.also { filesAction = { it.requestRemove(ref("Altai trip 2024.mp4")) } }
            "files-offline" -> files.also { container.settings.setOfflineMode(true) }
            "files-no-player" -> files.also { filesAction = { it.showNoPlayer(ref("Conference talk.mp4")) } }
            "settings" -> settings
            "sync-network" -> settings + Screen.SyncNetwork
            "data-used" -> (settings + Screen.DataUsed).also {
                val month = YearMonth.now()
                container.settings.addDataUsed(month, DataUsed(local = 3_400 * MB, internet = 182 * MB))
                container.settings.addDataUsed(month.minusMonths(1), DataUsed(local = 12_800 * MB, internet = 1_250 * MB))
                container.settings.addDataUsed(month.minusMonths(2), DataUsed(local = 0, internet = 640 * MB))
            }
            "network-servers" -> settings + Screen.NetworkServers()
            "network-servers-addresses" -> (settings + Screen.NetworkServers()).also { networkAction = { it.toggleAddresses() } }
            "network-servers-custom" -> (settings + Screen.NetworkServers()).also {
                container.settings.setNetworkServers(
                    NetworkServers(
                        NetworkMode.CUSTOM,
                        discovery = listOf("https://discovery.example.org:8443/?id=MFZWI3D-BONSGYC-YLTMRWG-C43ENR5-QXGZDMM-FZWI3DP-BONSGYY-LTMRWAD"),
                        relays = listOf("relay://relay.example.org:22067/?id=MFZWI3D-BONSGYC-YLTMRWG-C43ENR5-QXGZDMM-FZWI3DP-BONSGYY-LTMRWAD"),
                    ),
                )
                // A STUN line without its port shows the error under the field.
                networkAction = {
                    it.edit(ServerList.STUN, "stun.example.org")
                    it.save()
                }
            }
            "device-id" -> settings + Screen.DeviceId()
            "add-device" -> listOf(Screen.AddDevice(firstRun = true)).also {
                // With a computer configured, pairing opens its wait screen.
                runBlocking { engine.status.value.devices.forEach { engine.removeDevice(it.id) } }
                engine.showNearbyDevices(listOf(DemoData.SCANNED_DEVICE_ID))
            }
            "folder-password" -> {
                runBlocking { engine.addDevice(DemoData.SCANNED_DEVICE_ID, untrusted = true) }
                engine.connectPendingDevices()
                listOf(
                    Screen.ConnectFolder(DemoData.SCANNED_DEVICE_ID, firstRun = true),
                    Screen.FolderPassword(DemoData.OFFERED_FOLDER_ID, DemoData.SCANNED_DEVICE_ID, forOffer = true, firstRun = true),
                )
            }
            "folder-password-wrong" -> {
                engine.showPasswordProblem(DemoData.LAPTOP_ID, PasswordCheck.WRONG)
                files
            }
            "settings-folder-offer" -> {
                runBlocking { engine.addDevice(DemoData.SCANNED_DEVICE_ID) }
                engine.connectPendingDevices()
                settings + listOf(Screen.AddDevice(), Screen.ConnectFolder(DemoData.SCANNED_DEVICE_ID))
            }
            "pairing-waiting", "folder-offer" -> {
                runBlocking { engine.addDevice(DemoData.SCANNED_DEVICE_ID, untrusted = name == "folder-offer") }
                if (name == "folder-offer") engine.connectPendingDevices()
                listOf(Screen.ConnectFolder(DemoData.SCANNED_DEVICE_ID, firstRun = true))
            }
            else -> files
        }
    }

    /**
     * The end-to-end test's subtitle observation: with `files/debug-subtitles-extra` present, a
     * video also carries VLC's `subtitles_location` extra with the first subtitle's content URI.
     */
    fun decorateOpen(context: Context, intent: Intent) {
        if (File(context.filesDir, "debug-resilience-viewer").exists()) {
            intent.setClassName("app.avoska.test", "app.avoska.open.ResilienceViewerActivity")
        }
        if (!File(context.filesDir, SUBTITLE_EXTRA_MARKER).exists()) return
        val clip = intent.clipData ?: return
        if (clip.itemCount > 1) intent.putExtra("subtitles_location", clip.getItemAt(1).uri.toString())
    }

    private const val SUBTITLE_EXTRA_MARKER = "debug-subtitles-extra"

    fun onNetworkServersViewModel(viewModel: NetworkServersViewModel) {
        networkAction?.invoke(viewModel)
        networkAction = null
    }

    fun onFilesViewModel(viewModel: FilesViewModel) {
        filesAction?.invoke(viewModel)
        filesAction = null
    }
}
