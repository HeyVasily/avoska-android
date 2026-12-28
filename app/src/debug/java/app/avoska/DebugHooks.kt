package app.avoska

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import app.avoska.backup.BackupDocument
import app.avoska.backup.BackupFile
import app.avoska.backup.BackupSettings
import app.avoska.backup.RestorePreview
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.DiagnosticText
import app.avoska.diagnostics.LogNotice
import app.avoska.diagnostics.TransferProblem
import app.avoska.engine.AddFilesResult
import app.avoska.engine.ChangeProblem
import app.avoska.engine.DataUsed
import app.avoska.engine.DemoData
import app.avoska.engine.DemoState
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.Device
import app.avoska.engine.EngineTrace
import app.avoska.engine.FileRef
import app.avoska.engine.FolderOffer
import app.avoska.engine.SharedFolder
import app.avoska.engine.TransferClass
import app.avoska.engine.NetworkWait
import app.avoska.engine.NetworkLevel
import app.avoska.engine.MB
import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import app.avoska.engine.NewFile
import app.avoska.engine.OpenTarget
import app.avoska.engine.PasswordCheck
import app.avoska.engine.PendingDevice
import app.avoska.engine.ServerList
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferResult
import app.avoska.open.OpenResult
import app.avoska.player.BackgroundVideo
import app.avoska.player.PlayerActivity
import app.avoska.player.putTarget
import app.avoska.probe.EngineProbe
import app.avoska.probe.EngineProbeMeasure
import app.avoska.ui.Screen
import app.avoska.ui.startStack
import app.avoska.ui.files.FileRow
import app.avoska.ui.files.FilesTab
import app.avoska.ui.files.FilesViewModel
import app.avoska.ui.files.MenuAction
import app.avoska.ui.files.OpenRequest
import app.avoska.ui.pairing.ScannedCode
import app.avoska.ui.pairing.SEARCH_MILLIS
import app.avoska.ui.pairing.SetupViewModel
import app.avoska.ui.settings.BackupDialog
import app.avoska.ui.settings.BackupFlowViewModel
import app.avoska.ui.settings.NetworkServersViewModel
import app.avoska.ui.settings.ResetDialog
import app.avoska.ui.settings.ResetViewModel
import app.avoska.ui.settings.SettingsItem
import app.avoska.ui.settings.SettingsViewModel
import app.avoska.ui.share.ShareActivity
import app.avoska.ui.share.ShareViewModel
import java.io.File
import java.io.FileOutputStream
import java.net.SocketTimeoutException
import java.time.Duration
import java.time.Instant
import java.time.YearMonth
import kotlin.io.path.createTempDirectory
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

    /** The backup agent also counts the local test transport's fake encryption (SettingsBackupAgentTest). */
    internal const val fakeBackupEncryption = true

    /** How long the setup of computers looks for one before it helps; a scene has no minute to wait. */
    internal var searchMillis = SEARCH_MILLIS
        private set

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

    /** Applied to the next Add to Avoska screen, then cleared. */
    private var shareAction: ((ShareViewModel) -> Unit)? = null

    /** Applied to the next Settings screen, then cleared. */
    private var settingsAction: ((SettingsViewModel) -> Unit)? = null

    /** Applied to the next screen that can save or restore a backup, then cleared. */
    private var backupAction: ((BackupFlowViewModel) -> Unit)? = null

    /** Applied to the next Settings screen, then cleared. */
    private var resetAction: ((ResetViewModel) -> Unit)? = null

    /** Applied to the setup of computers, then cleared. */
    private var setupAction: ((SetupViewModel) -> Unit)? = null

    /** A backup with a device ID, one the phone cannot use if [refused], that adds a desktop computer and its folder to the demo's. */
    private fun demoRestore(inUse: Boolean = true, refused: Boolean = false) = BackupDialog.Restore(
        RestorePreview(
            BackupFile(BackupDocument(BackupSettings.of(Preferences()), emptyList(), emptyList())), listOf("Desktop"), folders = 1,
            asksId = !refused, replacesId = inUse, idRefused = refused,
        ),
    )

    /** Applied to the next Discovery and relays screen, then cleared. */
    private var networkAction: ((NetworkServersViewModel) -> Unit)? = null

    val scenes = listOf(
        "files-tap-download", "files-metered-download", "files-partly-selected",
        "folders", "files", "files-first", "files-getting-list", "files-empty", "files-on-device", "files-syncing", "files-syncing-small", "files-menu", "files-menu-small", "files-search", "folders-search", "files-sort-menu", "files-remove", "files-offline", "files-no-player", "files-allow-installs",
        "files-delete", "files-rename", "files-changes", "files-changes-menu", "pending-changes", "files-request", "pending-request", "setup-request", "computer-rename", "computer-ignored", "files-folder-menu", "files-folder-download", "files-folder-delete", "share",
        "files-bar-mobile", "files-bar-mobile-small", "files-bar-large-wait", "files-bar-send", "files-bar-failed", "files-once", "files-once-both", "files-once-send", "files-once-roaming",
        "status-wifi", "status-not-found", "status-not-found-small", "status-folder-paused", "files-failed", "pending-changes-failed", "setup-not-found", "setup-not-found-small",
        "settings", "settings-backup", "backup-save", "backup-save-id", "backup-password", "backup-restore", "backup-restore-refused", "backup-restore-first", "settings-reset", "reset", "reset-confirm", "reset-small", "reset-confirm-small", "restore-notice", "changes-network", "large-network", "large-file-size", "data-used", "view-log", "network-servers", "network-servers-addresses", "network-servers-custom", "device-id", "add-device", "setup-waiting", "setup-folders", "setup-offers", "setup-scanner", "files-finish-setup", "files-selection-lost",
        "folder-password", "folder-password-wrong", "files-stale-list", "files-refreshing", "player", "player-bar",
        // Google Play and landing page screenshots (docs/store/) on StoreDemoData's mixed files.
        "store-files", "store-files-syncing", "store-files-on-device", "store-files-menu", "store-files-search", "store-share", "store-setup", "store-status",
    )

    /** Scenes run on the demo engine; without a scene the debug build uses real Syncthing. */
    fun wantsDemo(intent: Intent): Boolean = intent.getStringExtra(EXTRA) in scenes

    fun startStack(container: AppContainer, intent: Intent): List<Screen>? {
        val name = intent.getStringExtra(EXTRA)?.takeIf { it in scenes } ?: return null
        val engine = container.engine as? DemoSyncEngine ?: return null
        engine.autoAdvance = false
        if (name in listOf("add-device", "backup-restore-first", "folder-password")) {
            engine.status.value.folders.forEach { engine.removeFolder(it.id) }
        }
        engine.connectPendingDevices()
        if (name.startsWith("store-")) return storeStack(container, engine, name)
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
            "files-syncing", "files-syncing-small" -> files.also {
                engine.startSync()
                engine.advance(2_300 * MB)
            }
            "files-tap-download", "files-metered-download" -> files.also {
                val entry = runBlocking {
                    engine.fileList(DemoData.FOLDER_ID, "").first().entries.single { it.name == "Drone footage raw.mov" }
                }
                filesAction = { it.openFile(FileRow(entry), metered = name == "files-metered-download") }
            }
            "files-menu", "files-menu-small" -> files.also { filesAction = { it.showMenu(ref("Altai trip 2024.mp4")) } }
            "files-folder-menu" -> files.also { filesAction = { it.showMenu(ref("Series")) } }
            "files-folder-download" -> files.also { filesAction = { it.showMenu(ref("Courses")) } }
            // The bar on a network the levels keep work off, and the one-time question.
            "files-bar-mobile", "files-bar-mobile-small", "status-wifi", "files-once", "files-once-both" -> files.also {
                val waits = mapOf(TransferClass.CHANGES to NetworkWait.WIFI, TransferClass.LARGE to NetworkWait.WIFI)
                // Over mobile data the app connects to no computer until the user says so.
                if (!name.startsWith("files-once")) engine.reset(awayFrom(Duration.ofMinutes(25), Duration.ofHours(3), Duration.ofDays(12)))
                if (name == "files-once-both") {
                    // A 50 MB video added on the phone waits with the downloads.
                    engine.showNetwork(NetworkLevel.WIFI_MOBILE, waits, queuedChanges = 1, queuedSendBytes = 50_000_000L)
                } else {
                    engine.showNetwork(NetworkLevel.WIFI_MOBILE, waits)
                }
                if (name == "status-wifi") filesAction = { it.showStatus() }
                if (name.startsWith("files-once")) filesAction = { it.barAction() }
            }
            "files-once-roaming" -> files.also {
                engine.showNetwork(NetworkLevel.EVERYWHERE, mapOf(TransferClass.CHANGES to NetworkWait.NOT_ROAMING, TransferClass.LARGE to NetworkWait.NOT_ROAMING))
                filesAction = { it.refresh() }
            }
            "files-bar-large-wait" -> files.also {
                engine.showNetwork(NetworkLevel.WIFI_MOBILE, mapOf(TransferClass.LARGE to NetworkWait.WIFI))
            }
            "files-bar-send", "files-once-send" -> files.also {
                // Nothing to download: only the phone's changes wait.
                DemoData.files().filter { it.needsDownload }.forEach { engine.setKeep(it.ref, false) }
                val waits = if (name == "files-once-send") mapOf(TransferClass.CHANGES to NetworkWait.WIFI, TransferClass.LARGE to NetworkWait.WIFI) else emptyMap()
                engine.showNetwork(
                    NetworkLevel.WIFI_MOBILE.takeIf { waits.isNotEmpty() } ?: NetworkLevel.WIFI, waits, queuedChanges = 3,
                    // A 50 MB video added on the phone among them.
                    queuedSendBytes = if (name == "files-once-send") 50_000_000L else 0,
                )
                if (name == "files-once-send") filesAction = { it.barAction() }
            }
            "files-bar-failed" -> files.also { engine.showNetwork(NetworkLevel.WIFI, emptyMap(), failure = SyncFailure.CONNECTION_LOST) }
            // The computers were last seen a while ago, and one never connected; Background sync is off.
            "status-not-found", "status-not-found-small" -> files.also {
                engine.reset(awayFrom(Duration.ofHours(3), Duration.ofDays(12), null))
                container.settings.setBackgroundSync(false)
                filesAction = { it.showStatus() }
            }
            "status-folder-paused" -> files.also {
                val start = DemoData.initialState()
                engine.reset(
                    start.copy(
                        connecting = false,
                        devices = start.devices.map { it.copy(connected = it.id == DemoData.HOME_PC_ID, lastSeen = it.lastSeen ?: Instant.now().minus(Duration.ofDays(2))) },
                        folders = start.folders.map { it.copy(pausedOn = setOf(DemoData.HOME_PC_ID)) },
                    ),
                )
                filesAction = { it.showStatus() }
            }
            // A failed sync, and each reason a change from the phone is not sent for.
            "files-failed", "pending-changes-failed" -> {
                engine.renameFile(DemoData.FOLDER_ID, "Altai trip 2024.mp4", "Altai trip, August 2024.mp4")
                engine.deleteEverywhere(DemoData.FOLDER_ID, "Notes.pdf")
                engine.deleteEverywhere(DemoData.FOLDER_ID, "Series")
                engine.showNetwork(NetworkLevel.WIFI, emptyMap(), failure = SyncFailure.NOT_SENT)
                engine.failChange("Altai trip 2024.mp4", ChangeProblem(ChangeProblem.Reason.NO_SPACE, 3_100 * MB, 1_200 * MB))
                engine.failChange("Notes.pdf", ChangeProblem(ChangeProblem.Reason.NOT_CONFIRMED))
                if (name == "files-failed") files else files + Screen.PendingChanges
            }
            "files-search" -> files.also {
                filesAction = {
                    it.search.open()
                    it.search.type("co")
                }
            }
            "folders-search" -> listOf(Screen.Folders, Screen.Search()).also {
                filesAction = { it.search.type("co") }
            }
            "files-sort-menu" -> files.also { filesAction = { it.showSortMenu() } }
            "files-remove" -> files.also { filesAction = { it.requestRemove(ref("Altai trip 2024.mp4")) } }
            "files-delete", "files-rename", "files-folder-delete" -> files.also {
                val target = if (name == "files-folder-delete") "Series" else "Altai trip 2024.mp4"
                val entry = runBlocking {
                    engine.fileList(DemoData.FOLDER_ID, "").first().entries.single { it.name == target }
                }
                val action = if (name == "files-rename") MenuAction.RENAME else MenuAction.DELETE
                filesAction = { it.onMenuAction(FileRow(entry, changes = true), action) }
            }
            // Every kind of change in its row, with the strip under the tabs; its menu; the Pending changes screen.
            "files-changes", "files-changes-menu", "pending-changes" -> {
                engine.renameFile(
                    DemoData.FOLDER_ID, "Altai trip 2024.mp4",
                    "Altai trip, August 2024 - Chuya highway, Aktru glacier and the Katun valley.mp4",
                )
                engine.renameFile(DemoData.FOLDER_ID, "Notes.pdf", "Courses/Notes.pdf")
                engine.deleteEverywhere(DemoData.FOLDER_ID, "Series")
                runBlocking {
                    engine.addFiles(DemoData.FOLDER_ID, listOf(NewFile("Boarding pass.pdf", 2 * MB) { "".byteInputStream() }))
                    val failed = engine.addFiles(DemoData.FOLDER_ID, listOf(NewFile("Receipt.pdf", 1 * MB) { "".byteInputStream() }))
                    (failed as? AddFilesResult.Queued)?.ids?.forEach(engine::failCopy)
                }
                when (name) {
                    "files-changes-menu" -> filesAction = { it.showMenu(ref("Series")) }
                    "pending-changes" -> return files + Screen.PendingChanges
                }
                files
            }
            // A computer that added the phone by its ID: the strip, and the question above the changes.
            "files-request", "pending-request", "setup-request" -> {
                engine.reset(
                    DemoData.initialState().copy(
                        connecting = false,
                        pendingDevices = listOf(PendingDevice(DemoData.SCANNED_DEVICE_ID, "Office PC")),
                    ),
                )
                engine.deleteEverywhere(DemoData.FOLDER_ID, "Notes.pdf")
                when (name) {
                    "pending-request" -> files + Screen.PendingChanges
                    "setup-request" -> files + Screen.Computers
                    else -> files
                }
            }
            "computer-rename" -> settings.also {
                settingsAction = {
                    it.openItem(SettingsItem.Device(DemoData.HOME_PC_ID))
                    it.askRename()
                }
            }
            // A computer whose offer was ignored: its sheet undoes that.
            "computer-ignored" -> settings.also {
                engine.ignoreFolder(FolderOffer("videos", "Videos", DemoData.HOME_PC_ID))
                settingsAction = { it.openItem(SettingsItem.Device(DemoData.HOME_PC_ID)) }
            }
            // The share target, opened over the Files screen as another app would open it.
            "share" -> files.also {
                shareAction = {
                    it.selectFolder(DemoData.FOLDER_ID)
                    it.openDir("Series")
                }
                container.appContext.startActivity(
                    Intent(container.appContext, ShareActivity::class.java)
                        .setAction(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_SUBJECT, "Packing list")
                        .putExtra(Intent.EXTRA_TEXT, "Tent, stove, two maps")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            // The computers are not connected yet: the list is the one stored two hours ago.
            "files-stale-list", "files-refreshing" -> files.also {
                engine.status.value.devices.forEach { engine.setDeviceConnected(it.id, false) }
                engine.confirmList(DemoData.FOLDER_ID, System.currentTimeMillis() - 2 * 60 * 60_000L)
                if (name == "files-refreshing") filesAction = { it.refresh() }
            }
            "files-selection-lost" -> files.also { engine.loseSelection() }
            "files-offline" -> files.also { container.settings.setOfflineMode(true) }
            "files-no-player" -> files.also { filesAction = { it.showNoPlayer(ref("Conference talk.mp4")) } }
            // The built-in player over Files, paused at the start of the debug app's clip, with its controls.
            "player" -> files.also {
                val context = container.appContext
                val video = File(context.filesDir, "scenes/Altai trip 2024.mp4").apply { parentFile!!.mkdirs() }
                context.assets.open("clip.mp4").use { input -> video.outputStream().use(input::copyTo) }
                val extras = Intent().putTarget(OpenTarget(video, video.name)).extras!!
                context.startActivity(PlayerActivity.returnIntent(context, extras))
            }
            // Files with the bar of a video that plays on after its player closed.
            "player-bar" -> files.also {
                container.backgroundVideo.value = BackgroundVideo("Altai trip 2024.mp4", playing = true, Bundle.EMPTY)
            }
            "files-allow-installs" -> files.also {
                filesAction = { it.opened(OpenRequest(ref("Tools/Avoska.apk"), null), OpenResult.INSTALL_NOT_ALLOWED) }
            }
            "settings" -> settings
            "settings-backup", "backup-save", "backup-save-id", "backup-password", "backup-restore", "backup-restore-refused" -> settings.also {
                settingsAction = { it.revealBackup = true }
                val dialog = when (name) {
                    "backup-save" -> BackupDialog.Save(unsentChanges = false)
                    "backup-save-id" -> BackupDialog.Save(unsentChanges = true, withSecrets = true, password = "demo password")
                    "backup-password" -> BackupDialog.Password("demo password", wrong = true)
                    "backup-restore" -> demoRestore()
                    "backup-restore-refused" -> demoRestore(refused = true)
                    else -> null
                }
                backupAction = dialog?.let { { model -> model.show(it) } }
            }
            // dev/screenshots.sh takes the -small ones on a small screen with large text.
            "settings-reset", "reset", "reset-confirm", "reset-small", "reset-confirm-small" -> settings.also {
                settingsAction = { it.revealEnd = true }
                val dialog = when (name.removeSuffix("-small")) {
                    "reset" -> ResetDialog.Explain(unsent = 2, googleCopy = true, computers = true)
                    "reset-confirm" -> ResetDialog.Confirm()
                    else -> null
                }
                resetAction = dialog?.let { { model -> model.show(it) } }
            }
            // After a restore that added computers.
            "restore-notice" -> files.also { container.settings.setRestoreNotice(true) }
            "changes-network" -> settings + Screen.ChangesNetwork
            "large-network" -> settings + Screen.LargeNetwork
            "large-file-size" -> settings + Screen.LargeFileSize
            "data-used" -> (settings + Screen.DataUsed).also {
                val month = YearMonth.now()
                container.settings.addDataUsed(month, DataUsed(local = 3_400 * MB, internet = 182 * MB))
                container.settings.addDataUsed(month.minusMonths(1), DataUsed(local = 12_800 * MB, internet = 1_250 * MB))
                container.settings.addDataUsed(month.minusMonths(2), DataUsed(local = 0, internet = 640 * MB))
            }
            "view-log" -> (settings + Screen.ViewLog).also { logDemoEvents() }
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
            "add-device", "backup-restore-first" -> listOf(Screen.Computers).also {
                if (name == "backup-restore-first") backupAction = { it.show(demoRestore(inUse = false)) }
                // The first screen: no computer yet.
                runBlocking { engine.status.value.devices.forEach { engine.removeDevice(it.id) } }
                engine.showNearbyDevices(listOf(DemoData.SCANNED_DEVICE_ID))
            }
            "folder-password" -> {
                runBlocking { engine.addDevice(DemoData.SCANNED_DEVICE_ID, untrusted = true) }
                engine.connectPendingDevices()
                listOf(
                    Screen.Computers,
                    Screen.FolderPassword(DemoData.OFFERED_FOLDER_ID, DemoData.SCANNED_DEVICE_ID, forOffer = true, firstRun = true),
                )
            }
            "folder-password-wrong" -> {
                engine.showPasswordProblem(DemoData.LAPTOP_ID, PasswordCheck.WRONG)
                files
            }
            "setup-waiting", "setup-folders", "setup-offers", "files-finish-setup" -> setupStack(container, engine, name)
            // One computer is connected; the other was looked for as long as the app waits before it helps.
            "setup-not-found", "setup-not-found-small" -> listOf(Screen.Computers).also {
                searchMillis = 0
                val computers = listOf(Device(DemoData.HOME_PC_ID, "Home PC", connected = true), Device(DemoData.SCANNED_DEVICE_ID, null, connected = false))
                engine.reset(DemoData.initialState().copy(files = emptyMap(), devices = computers, folders = emptyList(), connecting = false))
                container.settings.updateSetup { Setup(computers.map { it.id }.toSet()) }
            }
            // The scanner after two codes; dev/screenshots.sh grants the camera.
            "setup-scanner" -> listOf(Screen.Computers).also {
                engine.reset(DemoData.initialState().copy(files = emptyMap(), devices = emptyList(), folders = emptyList(), connecting = false))
                setupAction = { model ->
                    model.openScanner()
                    model.onCode(ScannedCode.Id(DemoData.HOME_PC_ID))
                    model.onCode(ScannedCode.Id(DemoData.SCANNED_DEVICE_ID))
                }
            }
            else -> files
        }
    }

    /** The demo with no computer connected, each last [seen] so long ago, or never. */
    private fun awayFrom(vararg seen: Duration?, start: DemoState = DemoData.initialState()): DemoState {
        return start.copy(
            connecting = false,
            devices = start.devices.zip(seen) { device, ago -> device.copy(connected = false, lastSeen = ago?.let { Instant.now() - it }) },
        )
    }

    /**
     * Your computers with three added: one shares two folders ([name] past setup-waiting), one is
     * connected and one is still to accept the phone.
     */
    private fun setupStack(container: AppContainer, engine: DemoSyncEngine, name: String): List<Screen> {
        val folders = if (name == "store-setup") {
            listOf(SharedFolder(StoreDemoData.FOLDER_ID, StoreDemoData.FOLDER_LABEL, 1, listOf(DemoData.HOME_PC_ID)))
        } else listOf(
            SharedFolder(DemoData.OFFERED_FOLDER_ID, DemoData.OFFERED_FOLDER_LABEL, 1, listOf(DemoData.HOME_PC_ID)),
            SharedFolder("music", "Music", 1, listOf(DemoData.HOME_PC_ID)),
        ).takeIf { name != "setup-waiting" }.orEmpty()
        val laptop = Device(DemoData.LAPTOP_ID, "Laptop", connected = name != "setup-waiting", awaitingApproval = name == "setup-waiting")
        engine.reset(
            DemoData.initialState().copy(
                files = emptyMap(),
                devices = listOfNotNull(
                    Device(DemoData.HOME_PC_ID, "Home PC", connected = true), laptop,
                    // Without it the instruction is closed, and the folders are on the screen.
                    Device(DemoData.SCANNED_DEVICE_ID, null, connected = false, awaitingApproval = name != "setup-waiting")
                        .takeIf { name != "setup-folders" && name != "store-setup" },
                ),
                folders = folders,
                offers = listOf(
                    FolderOffer("documents", "Documents", DemoData.HOME_PC_ID, remoteEncrypted = true),
                    FolderOffer("videos", "Videos", DemoData.LAPTOP_ID),
                ).takeIf { name == "setup-offers" }.orEmpty(),
                removedFolders = setOf("videos"),
                connecting = false,
            ),
        )
        val computers = engine.status.value.devices.map { it.id }.toSet()
        container.settings.updateSetup { Setup(computers, filesOpened = name == "files-finish-setup") }
        return if (name == "files-finish-setup") listOf(Screen.Folders) else listOf(Screen.Computers)
    }

    /** The store scenes: the design scenes' screens over [StoreDemoData]. */
    private fun storeStack(container: AppContainer, engine: DemoSyncEngine, name: String): List<Screen> {
        engine.reset(StoreDemoData.initialState())
        val files = listOf(Screen.Files(StoreDemoData.FOLDER_ID))
        return when (name) {
            "store-files-syncing" -> files.also {
                engine.startSync()
                engine.advance(320 * MB)
            }
            "store-setup" -> setupStack(container, engine, name)
            "store-status" -> files.also {
                engine.reset(awayFrom(Duration.ofMinutes(25), Duration.ofHours(3), Duration.ofDays(12), start = StoreDemoData.initialState()))
                engine.showNetwork(NetworkLevel.WIFI_MOBILE, mapOf(TransferClass.CHANGES to NetworkWait.WIFI, TransferClass.LARGE to NetworkWait.WIFI))
                filesAction = { it.showStatus() }
            }
            "store-files-on-device" -> files.also { filesAction = { it.selectTab(FilesTab.ON_DEVICE) } }
            "store-files-menu" -> (files + Screen.Files(StoreDemoData.FOLDER_ID, "Tickets")).also {
                filesAction = { it.showMenu(FileRef(StoreDemoData.FOLDER_ID, StoreDemoData.MENU_FILE)) }
            }
            "store-files-search" -> files.also {
                filesAction = {
                    it.search.open()
                    it.search.type(StoreDemoData.SEARCH)
                }
            }
            // The share target over Files, as another app would open it.
            "store-share" -> files.also {
                shareAction = {
                    it.selectFolder(StoreDemoData.FOLDER_ID)
                    it.openDir("Tickets")
                }
                container.appContext.startActivity(
                    Intent(container.appContext, ShareActivity::class.java)
                        .setAction(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_SUBJECT, "Hotel booking")
                        .putExtra(Intent.EXTRA_TEXT, "Room 214, check-in from 15:00")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            else -> files
        }
    }

    /** Replaces this process's log with one that holds a few days of fixed events. */
    private fun logDemoEvents() {
        DiagnosticLog.open(createTempDirectory("demo-log").toFile())
        fun log(time: String, message: String, notice: LogNotice? = null) =
            DiagnosticLog.record(DiagnosticLog.TAG, message, Instant.parse(time).toEpochMilli(), notice)
        fun run(time: String, kind: SyncKind, result: TransferResult, problem: TransferProblem? = null) =
            log(time, DiagnosticText.outcome(kind, result, problem?.text), LogNotice.of(kind, result, problem))
        val pc = DiagnosticText.shortId(DemoData.HOME_PC_ID)
        val connected = LogNotice(LogNotice.Kind.CONNECTED, device = pc)
        log("2026-12-11T18:02:20Z", "Computer $pc connected", connected)
        run("2026-12-11T18:05:10Z", SyncKind.SYNC, TransferResult.Finished(1))
        run("2026-12-12T02:10:00Z", SyncKind.UPDATE, TransferResult.Failed(SyncFailure.CONNECTION_LOST))
        run("2026-12-13T02:11:00Z", SyncKind.UPDATE, TransferResult.Failed(SyncFailure.OUT_OF_SPACE))
        log(
            "2026-12-13T09:40:00Z", "Error during accepting a folder: RestHttpError HTTP 500",
            LogNotice(LogNotice.Kind.FOLDER_NOT_ADDED, reason = LogNotice.Reason.REFUSED, folder = "Photos", device = pc),
        )
        log("2026-12-14T02:08:00Z", "Computer $pc connected", connected)
        log("2026-12-14T02:09:00Z", "Computer $pc disconnected", LogNotice(LogNotice.Kind.DISCONNECTED, device = pc))
        run("2026-12-14T02:09:30Z", SyncKind.UPDATE, TransferResult.Failed(SyncFailure.OTHER), TransferProblem(SocketTimeoutException()))
        log(
            "2026-12-14T08:10:00Z", "Change from the phone not sent (rename): no-space",
            LogNotice(
                LogNotice.Kind.CHANGE_NOT_SENT, LogNotice.Subject.RENAME, LogNotice.Reason.NO_SPACE,
                DemoData.FOLDER_ID, amount = 3_100 * MB, free = 1_200 * MB,
            ),
        )
        run(
            "2026-12-14T08:12:00Z", SyncKind.SYNC, TransferResult.Failed(SyncFailure.NOT_SENT),
            TransferProblem("no computer could send a file", DemoData.FOLDER_ID),
        )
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

    fun onShareViewModel(viewModel: ShareViewModel) {
        shareAction?.invoke(viewModel)
        shareAction = null
    }

    fun onSettingsViewModel(viewModel: SettingsViewModel) {
        settingsAction?.invoke(viewModel)
        settingsAction = null
    }

    internal fun onSetupViewModel(viewModel: SetupViewModel) {
        setupAction?.invoke(viewModel)
        setupAction = null
    }

    fun onBackupFlowViewModel(viewModel: BackupFlowViewModel) {
        backupAction?.invoke(viewModel)
        backupAction = null
    }

    fun onResetViewModel(viewModel: ResetViewModel) {
        resetAction?.invoke(viewModel)
        resetAction = null
    }

    fun onFilesViewModel(viewModel: FilesViewModel) {
        filesAction?.invoke(viewModel)
        filesAction = null
        EngineProbeMeasure.filesOpened(viewModel)
    }
}
