package app.avoska.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.runtime.CompositionLocalProvider
import app.avoska.ui.files.PendingChangesScreen
import app.avoska.ui.files.PendingChangesViewModel
import app.avoska.AppContainer
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.Diagnostics
import app.avoska.diagnostics.DiagnosticsReport
import app.avoska.AppSettings
import app.avoska.backup.SettingsBackup
import app.avoska.DebugHooks
import app.avoska.R
import app.avoska.ResetOutcome
import app.avoska.engine.Connection
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.TransferClass
import app.avoska.engine.OpenTarget
import app.avoska.engine.SyncEngine
import app.avoska.open.DownloadsSaver
import app.avoska.player.PlayerActivity
import app.avoska.player.WithPlaybackBar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import app.avoska.ui.files.FoldersScreen
import app.avoska.ui.files.FoldersViewModel
import app.avoska.ui.files.FilesScreen
import app.avoska.ui.files.FilesViewModel
import app.avoska.ui.pairing.CameraScanner
import app.avoska.ui.pairing.ComputersScreen
import app.avoska.ui.pairing.DeviceRequests
import app.avoska.ui.pairing.DeviceRequestsViewModel
import app.avoska.ui.pairing.Scanner
import app.avoska.ui.pairing.SetupViewModel
import app.avoska.ui.pairing.shownRequests
import app.avoska.ui.settings.DeviceIdScreen
import app.avoska.ui.settings.DeviceIdViewModel
import app.avoska.ui.settings.FolderPasswordScreen
import app.avoska.ui.settings.FolderPasswordViewModel
import app.avoska.ui.settings.LicenseDetailScreen
import app.avoska.ui.settings.OpenSourceLicensesScreen
import app.avoska.ui.settings.NetworkServersScreen
import app.avoska.ui.settings.NetworkServersViewModel
import app.avoska.ui.settings.RestoreNoticeDialog
import app.avoska.ui.settings.SettingsScreen
import app.avoska.ui.settings.SettingsViewModel
import app.avoska.ui.settings.BackupFlow
import app.avoska.ui.settings.BackupFlowViewModel
import app.avoska.ui.settings.ResetFlow
import app.avoska.ui.settings.ResetViewModel
import app.avoska.ui.settings.DataUsedScreen
import app.avoska.ui.settings.DataUsedViewModel
import app.avoska.ui.settings.LargeFileSizeScreen
import app.avoska.ui.settings.NetworkLevelScreen
import app.avoska.ui.settings.SyncLevelsViewModel
import app.avoska.ui.settings.ViewLogScreen

/** Navigation keys. Each one is a screen; [route] is its saved form. */
sealed interface Screen {
    val route: String

    /**
     * Opened from Your computers rather than from Settings or a folder. It stays while Your computers
     * is below it; the same screen from Settings is a different key, so both can be in the stack.
     */
    val firstRun: Boolean get() = false

    /** Files at [dir] ("" is the root) of the shared folder [folderId]. */
    data class Files(val folderId: String, val dir: String = "", val fromStorage: Boolean = false) : Screen {
        override val route get() = listOf(if (fromStorage) "on-device" else "files", folderId, dir).joinToString(SEPARATOR)
    }

    /** The search of every shared folder from the folder list; [onDevice] starts it on On device. */
    data class Search(val onDevice: Boolean = false) : Screen {
        override val route get() = if (onDevice) "search-on-device" else "search"
    }

    data object Folders : Screen { override val route = "folders" }
    data object StorageFolders : Screen { override val route = "storage-folders" }
    data object Settings : Screen { override val route = "settings" }
    data object ViewLog : Screen { override val route = "view-log" }
    data object OpenSourceLicenses : Screen { override val route = "open-source-licenses" }

    data class LicenseDetail(val componentId: String) : Screen {
        override val route get() = listOf("license-detail", componentId).joinToString(SEPARATOR)
    }

    data object ChangesNetwork : Screen { override val route = "changes-network" }
    data object LargeNetwork : Screen { override val route = "large-network" }
    data object LargeFileSize : Screen { override val route = "large-file-size" }

    data class NetworkServers(override val firstRun: Boolean = false) : Screen {
        override val route get() = firstRunRoute(firstRun, "network-servers")
    }

    data class DeviceId(override val firstRun: Boolean = false) : Screen {
        override val route get() = firstRunRoute(firstRun, "device-id")
    }

    data object DataUsed : Screen { override val route = "data-used" }

    /** Every change from the phone that no computer has confirmed. */
    data object PendingChanges : Screen { override val route = "pending-changes" }

    /**
     * The folder password for [deviceId]: of [folderId], or of a folder the user picks when it is
     * empty; [forOffer] accepts the device's offer of [folderId] with it.
     */
    data class FolderPassword(
        val folderId: String,
        val deviceId: String,
        val forOffer: Boolean,
        override val firstRun: Boolean = false,
    ) : Screen {
        override val route get() = firstRunRoute(firstRun, listOf("folder-password", deviceId, forOffer, folderId).joinToString(SEPARATOR))
    }

    /** The computers, their folders and the ways to add more: the only screen that sets up computers. */
    data object Computers : Screen { override val route = "computers" }

    companion object {
        private const val SEPARATOR = "\n"
        private const val FIRST_RUN = "first-run"

        private fun firstRunRoute(firstRun: Boolean, route: String) = if (firstRun) "$FIRST_RUN$SEPARATOR$route" else route

        fun fromRoute(route: String): Screen {
            if (route.startsWith("$FIRST_RUN$SEPARATOR")) {
                return when (val screen = fromRoute(route.removePrefix("$FIRST_RUN$SEPARATOR"))) {
                    is DeviceId -> screen.copy(firstRun = true)
                    is NetworkServers -> screen.copy(firstRun = true)
                    Computers -> Computers
                    is FolderPassword -> screen.copy(firstRun = true)
                    else -> error("Unknown route $route")
                }
            }
            // At most three or four parts, so a newline inside a name stays in the last one.
            if (route.startsWith("folder-password$SEPARATOR")) {
                val p = route.split(SEPARATOR, limit = 4)
                return FolderPassword(p[3], p[1], p[2].toBoolean())
            }
            val parts = route.split(SEPARATOR, limit = 3)
            return when (parts[0]) {
                "search", "search-on-device" -> Search(onDevice = parts[0] == "search-on-device")
                "files", "on-device" -> Files(parts[1], parts[2], fromStorage = parts[0] == "on-device")
                // Earlier versions saved Add a device and the wait for a computer as screens of their own.
                Computers.route, "add-device", "connect-folder" -> Computers
                ViewLog.route -> ViewLog
                OpenSourceLicenses.route -> OpenSourceLicenses
                "license-detail" -> LicenseDetail(parts[1])
                Folders.route -> Folders
                StorageFolders.route -> StorageFolders
                Settings.route -> Settings
                ChangesNetwork.route -> ChangesNetwork
                LargeNetwork.route -> LargeNetwork
                LargeFileSize.route -> LargeFileSize
                "network-servers" -> NetworkServers()
                "device-id" -> DeviceId()
                DataUsed.route -> DataUsed
                PendingChanges.route -> PendingChanges
                else -> error("Unknown route $route")
            }
        }
    }
}

internal fun storageScreen(status: EngineStatus): Screen? = when (status.folders.size) {
    0 -> null
    1 -> Screen.Files(status.folders.single().id, fromStorage = true)
    else -> Screen.StorageFolders
}

internal suspend fun Flow<EngineStatus>.filesWhenConfigured(folderId: String, deviceId: String): Screen.Files {
    first { status -> status.folders.any { it.id == folderId && deviceId in it.deviceIds } }
    return Screen.Files(folderId)
}

private fun backStackSaver(
    reconcile: (List<Screen>) -> List<Screen>,
    describeState: () -> String,
): Saver<SnapshotStateList<Screen>, Any> = listSaver(
    save = { stack -> stack.map { it.route } },
    restore = { routes ->
        val restored = reconcile(routes.map(Screen::fromRoute))
        UiLog.info("restored stack ${UiLog.stack(restored)} for state ${describeState()}")
        mutableStateListOf<Screen>().apply { addAll(restored) }
    },
)

/**
 * Navigation 3 with a plain list as the back stack, saved as route strings so it survives
 * configuration changes without kotlinx.serialization.
 */
@Composable
fun AppNavigation(container: AppContainer, startStack: List<Screen>, onExit: () -> Unit) {
    val video by container.backgroundVideo.collectAsStateWithLifecycle()
    val context = LocalContext.current
    WithPlaybackBar(
        video,
        onReturn = { context.startActivity(PlayerActivity.returnIntent(context, it.extras)) },
        onPlayOrPause = { container.playOrPause() },
        onStop = { container.stopPlayback() },
    ) {
        AppNavigation(
            container.engine, container.settings, startStack, onExit, container.notificationDenials, container::isNetworkMetered,
            appScope = container.appScope,
            backup = container.backup,
            reset = container.reset,
            openRequests = container.openRequests,
        )
    }
}

@Composable
internal fun AppNavigation(
    engine: SyncEngine,
    settings: AppSettings,
    startStack: List<Screen>,
    onExit: () -> Unit,
    notificationDenials: Flow<Unit> = emptyFlow(),
    isNetworkMetered: () -> Boolean? = { false },
    shareDiagnostics: suspend (Context, DiagnosticsReport) -> Boolean = { context, report ->
        Diagnostics.share(context, report)
    },
    /** Work that outlives the screens, such as Save to Downloads. */
    appScope: CoroutineScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Default) },
    backup: SettingsBackup = remember(engine, settings) { SettingsBackup(settings, engine) },
    /** Reset Avoska…; see [AppContainer.reset]. */
    reset: () -> ResetOutcome = { ResetOutcome.UNCHANGED },
    scanner: Scanner = CameraScanner,
    /** Taps on the notification of requests. */
    openRequests: Flow<Unit> = emptyFlow(),
) {
    val status by engine.status.collectAsStateWithLifecycle()
    // Keep the entry key stable for the form's SavedStateHandle. Store its target separately
    // so the stack can reconcile it even before the restored form has been composed.
    var passwordSelection by rememberSaveable { mutableStateOf<List<String>?>(null) }
    // Routes of password forms that submitted; their accept decides what follows.
    var submittedForms by rememberSaveable { mutableStateOf(emptyList<String>()) }
    fun reconcile(stack: List<Screen>, snapshot: EngineStatus = engine.status.value): List<Screen> {
        val selection = passwordSelection?.let { (route, folderId) ->
            (Screen.fromRoute(route) as? Screen.FolderPassword)?.let { PasswordSelection(it, folderId) }
        }
        val submitted = submittedForms.mapNotNull { Screen.fromRoute(it) as? Screen.FolderPassword }.toSet()
        return reconcileStack(stack, snapshot, settings.preferences.value.setup, FormInputs(selection, submitted))
    }
    fun describeState() = settings.preferences.value.let { UiLog.state(engine.status.value, it.setup, it.networkServers) }
    val backStack = rememberSaveable(saver = backStackSaver({ reconcile(it) }, ::describeState)) {
        val start = reconcile(startStack)
        UiLog.info("start stack ${UiLog.stack(start)} for state ${describeState()}")
        mutableStateListOf<Screen>().apply { addAll(start) }
    }
    val requests = viewModel { DeviceRequestsViewModel(engine) }
    val setup = viewModel { SetupViewModel(engine, settings, searchMillis = DebugHooks.searchMillis).also(DebugHooks::onSetupViewModel) }
    val requestAction by requests.actions.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // The view models outlive the activity, so they hold the application's context.
    val appContext = context.applicationContext
    // In the app's scope: leaving the screen does not stop the copy, only its message.
    val saveToDownloads: (OpenTarget, (Boolean) -> Unit) -> Unit = { target, done ->
        appScope.launch { done(DownloadsSaver.save(appContext, target.file, target.name) != null) }
    }
    LaunchedEffect(status.removalFailed) {
        if (status.removalFailed) Toast.makeText(context, R.string.message_remove_failed, Toast.LENGTH_LONG).show()
    }
    val preferences by settings.preferences.collectAsStateWithLifecycle()
    val turnOffOffline = { settings.setOfflineMode(false) }
    val origin = backStack.lastOrNull()
    var pendingOffer by rememberSaveable(origin) { mutableStateOf<List<String>?>(null) }
    fun replaceStack(next: List<Screen>) {
        if (backStack != next) {
            backStack.clear()
            backStack.addAll(next)
            if (next.none { it.route == passwordSelection?.firstOrNull() }) passwordSelection = null
            submittedForms = submittedForms.filter { route -> next.any { it.route == route } }
        }
    }
    /**
     * Opens [screen] as far as the state allows; one already in the stack comes back to the top,
     * since keys are unique. Returns whether [screen] is on top.
     */
    fun push(screen: Screen): Boolean {
        val index = backStack.indexOf(screen)
        val next = if (index >= 0) backStack.take(index + 1) else {
            if (screen is Screen.FolderPassword) passwordSelection = null
            backStack + screen
        }
        replaceStack(reconcile(next))
        return backStack.lastOrNull() == screen
    }
    fun pop() {
        if (backStack.size > 1) {
            val removed = backStack.last()
            if (removed is Screen.FolderPassword) passwordSelection = null
            replaceStack(reconcile(backStack.dropLast(1)))
        } else onExit()
    }
    fun openSettings() { push(Screen.Settings) }
    fun openFolder(id: String) {
        val current = engine.status.value
        if (current.folders.any { it.id == id }) replaceStack(reconcile(listOf(Screen.Files(id)), current))
    }
    fun openWhenConfigured(offer: FolderOffer) { pendingOffer = listOf(offer.folderId, offer.deviceId) }

    // Navigation follows the state: the reducer runs on every change of what it reads.
    LaunchedEffect(status.navState(preferences.setup)) {
        val next = reconcile(backStack)
        if (next != backStack.toList()) UiLog.info("state ${describeState()} calls for ${UiLog.stack(next)}")
        replaceStack(next)
    }

    LaunchedEffect(backStack) {
        snapshotFlow { UiLog.stack(backStack.toList()) }.drop(1).collect { UiLog.info("stack $it") }
    }

    LaunchedEffect(engine) {
        var previous = engine.status.value
        engine.status.collect { current ->
            peerChanges(previous, current, settings.preferences.value.networkServers).forEach(DiagnosticLog::info)
            previous = current
        }
    }

    // A computer added from its request is set up like any other, on Your computers.
    LaunchedEffect(requestAction.addedId) {
        val id = requestAction.addedId ?: return@LaunchedEffect
        requests.consumeAdded()
        UiLog.info("computer ${UiLog.shortId(id)} added from its request")
        setup.added(id)
        push(Screen.Computers)
    }

    LaunchedEffect(openRequests) { openRequests.collect { push(Screen.Computers) } }

    // The setup goes on wherever the user is, and only while the app is on the screen.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(setup, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { setup.acceptOffers() }
    }
    val settingUp = Screen.Computers in backStack
    LaunchedEffect(setup, settingUp) { setup.prune(onScreen = settingUp) }
    fun openFiles() {
        setup.openFiles()
        replaceStack(reconcile(emptyList()))
    }
    val setupState by setup.uiState.collectAsStateWithLifecycle()
    val opensFiles = setupState.opensFiles && backStack.toList() == listOf(Screen.Computers)
    LaunchedEffect(opensFiles, lifecycle) {
        if (!opensFiles) return@LaunchedEffect
        // Not under a system dialog, such as the one for the camera.
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(1_000L)
            UiLog.info("the only computer is ready")
            openFiles()
        }
    }
    LaunchedEffect(setup, origin) { if (origin != Screen.Computers) setup.left() }

    LaunchedEffect(origin, pendingOffer) {
        val (folderId, deviceId) = pendingOffer ?: return@LaunchedEffect
        val files = engine.status.filesWhenConfigured(folderId, deviceId)
        if (backStack.lastOrNull() == origin) {
            pendingOffer = null
            if (origin?.firstRun == true) pop() else openFolder(files.folderId)
        }
    }

    SharedTransitionLayout {
        CompositionLocalProvider(LocalSharedTransitionScope provides this) {
            NavDisplay(
                backStack = backStack,
                onBack = { pop() },
                transitionSpec = zoomIn(),
                popTransitionSpec = zoomOut(),
                predictivePopTransitionSpec = predictiveZoomOut(),
                entryDecorators = listOf(
                    rememberSaveableStateHolderNavEntryDecorator(),
                    rememberViewModelStoreNavEntryDecorator(),
                ),
                sharedTransitionScope = this,
                entryProvider = { key ->
                    NavEntry(key, metadata = if (key == Screen.PendingChanges) containerTransformMetadata() else emptyMap()) {
                        val active = backStack.lastOrNull() == key
                        // Opened from Your computers; the same screens opened from Settings are not.
                        val firstLaunch = key.firstRun
                        // The bottom screen has no back arrow; Back from it leaves the app.
                        val home = backStack.firstOrNull() == key
                        // Your computers as the home screen is the way to Settings, with the screens opened from it.
                        val setupSettings = (::openSettings).takeIf {
                            (firstLaunch || key == Screen.Computers) && backStack.firstOrNull() == Screen.Computers
                        }
                        val retryStart = (engine::retryEngineStart).takeIf { status.connection is Connection.Failed }
                        val openDiscovery: (() -> Unit)? = if (retryStart != null && preferences.networkUnreadable) {
                            { push(Screen.NetworkServers(firstRun = true)) }
                        } else null
                        val deviceRequests: @Composable () -> Unit = { DeviceRequests(requests, active) }
                        val connectRequests = shownRequests(status, requestAction).size
                        // The strip of changes and the Pending changes screen above it share their bounds, no other
                        // pair. Kept from the first composition, so the key outlasts the entry while Back animates.
                        val changesKey = remember { pendingChangesKey(key, backStack.toList()) }
                        // A setup needs the computers' lists on any network.
                        if (key == Screen.Computers) HoldChanges(engine, active)
                        CompositionLocalProvider(LocalPendingChangesKey provides changesKey) {
                            when (key) {
                                Screen.Folders, Screen.StorageFolders -> FoldersScreen(
                                    viewModel = viewModel { FoldersViewModel(engine, settings, setup.accepts) },
                                    onOpenFolder = { push(Screen.Files(it, fromStorage = key == Screen.StorageFolders)) },
                                    onSearch = { push(Screen.Search(onDevice = key == Screen.StorageFolders)) },
                                    onBack = if (key == Screen.StorageFolders) { { pop() } } else null,
                                    onOpenSettings = ::openSettings,
                                    onOpenNetworkServers = { push(Screen.NetworkServers()) },
                                    onSyncNetwork = { push(Screen.ChangesNetwork) },
                                    onLargeNetwork = { push(Screen.LargeNetwork) },
                                    onAccepted = { if (backStack.lastOrNull() == key) openWhenConfigured(it) },
                                    onFolderPassword = { folder, device, offer -> push(Screen.FolderPassword(folder, device, offer)) },
                                    onOpenChanges = { push(Screen.PendingChanges) },
                                    connectRequests = connectRequests,
                                    onFinishSetup = { push(Screen.Computers) },
                                    onViewLog = { push(Screen.ViewLog) },
                                    onStorage = { if (key != Screen.StorageFolders) storageScreen(engine.status.value)?.let(::push) },
                                    active = active,
                                    notificationDenials = notificationDenials,
                                )
                                is Screen.Files -> FilesScreen(
                                    viewModel = viewModel {
                                        FilesViewModel(
                                            engine, settings, key.folderId, key.dir, isNetworkMetered, fromStorage = key.fromStorage,
                                            saveToDownloads = saveToDownloads, setupAccepts = setup.accepts,
                                        ).also(DebugHooks::onFilesViewModel)
                                    },
                                    onBack = if (key.dir.isEmpty() && backStack.firstOrNull() == key) null else { { pop() } },
                                    onAccepted = { if (backStack.lastOrNull() == key) openWhenConfigured(it) },
                                    active = active,
                                    onOpenFolder = { folderId, dir ->
                                        if (engine.status.value.folders.any { it.id == folderId }) push(key.copy(folderId = folderId, dir = dir))
                                    },
                                    onOpenSettings = ::openSettings,
                                    onOpenNetworkServers = { push(Screen.NetworkServers()) },
                                    onSyncNetwork = { push(Screen.ChangesNetwork) },
                                    onLargeNetwork = { push(Screen.LargeNetwork) },
                                    notificationDenials = notificationDenials,
                                    onFolderPassword = { folderId, deviceId, forOffer -> push(Screen.FolderPassword(folderId, deviceId, forOffer)) },
                                    onOpenChanges = { push(Screen.PendingChanges) },
                                    connectRequests = connectRequests,
                                    onFinishSetup = { push(Screen.Computers) },
                                    onViewLog = { push(Screen.ViewLog) },
                                )
                                is Screen.Search -> FilesScreen(
                                    viewModel = viewModel {
                                        FilesViewModel(
                                            engine, settings, folderId = "", dir = "", isNetworkMetered,
                                            fromStorage = key.onDevice, searchOnly = true, saveToDownloads = saveToDownloads,
                                            setupAccepts = setup.accepts,
                                        ).also(DebugHooks::onFilesViewModel)
                                    },
                                    onBack = { pop() },
                                    active = active,
                                    onOpenFolder = { folderId, dir ->
                                        if (engine.status.value.folders.any { it.id == folderId }) {
                                            push(Screen.Files(folderId, dir, fromStorage = key.onDevice))
                                        }
                                    },
                                    onOpenSettings = ::openSettings,
                                    onOpenNetworkServers = { push(Screen.NetworkServers()) },
                                    onSyncNetwork = { push(Screen.ChangesNetwork) },
                                    onLargeNetwork = { push(Screen.LargeNetwork) },
                                    onFolderPassword = { folderId, deviceId, forOffer -> push(Screen.FolderPassword(folderId, deviceId, forOffer)) },
                                    onOpenChanges = { push(Screen.PendingChanges) },
                                    onFinishSetup = { push(Screen.Computers) },
                                    onViewLog = { push(Screen.ViewLog) },
                                    notificationDenials = notificationDenials,
                                )
                                Screen.Settings -> {
                                    val backupFlow = viewModel { BackupFlowViewModel(backup).also(DebugHooks::onBackupFlowViewModel) }
                                    val resetFlow = viewModel { ResetViewModel(engine, backup, reset).also(DebugHooks::onResetViewModel) }
                                    // Save backup… starts from the reset dialog too, which comes back after it.
                                    val saving by backupFlow.dialog.collectAsStateWithLifecycle()
                                    if (saving == null) ResetFlow(resetFlow, onSaveBackup = backupFlow::startSave)
                                    BackupFlow(backupFlow)
                                    SettingsScreen(
                                        viewModel = viewModel { SettingsViewModel(engine, settings, backup).also(DebugHooks::onSettingsViewModel) },
                                        onBack = { pop() },
                                        onOpenFolder = ::openFolder,
                                        onAddDevice = { push(Screen.Computers) },
                                        deviceRequests = deviceRequests,
                                        onChangesNetwork = { push(Screen.ChangesNetwork) },
                                        onLargeNetwork = { push(Screen.LargeNetwork) },
                                        onLargeFileSize = { push(Screen.LargeFileSize) },
                                        onStorage = { storageScreen(engine.status.value)?.let(::push) },
                                        onDataUsed = { push(Screen.DataUsed) },
                                        onNetworkServers = { push(Screen.NetworkServers()) },
                                        onShowDeviceId = { push(Screen.DeviceId()) },
                                        onOpenSourceLicenses = { push(Screen.OpenSourceLicenses) },
                                        onViewLog = { push(Screen.ViewLog) },
                                        collectDiagnostics = {
                                            val snapshot = engine.status.value
                                            Diagnostics.collect(
                                                context, engine, snapshot, settings.preferences.value,
                                                UiLog.stack(reconcile(backStack, snapshot)), isNetworkMetered(),
                                            )
                                        },
                                        shareDiagnostics = { report -> shareDiagnostics(context, report) },
                                        onSaveBackup = backupFlow::startSave,
                                        onRestoreBackup = backupFlow::startRestore,
                                        onReset = resetFlow::start,
                                        onFolderPassword = { deviceId -> push(Screen.FolderPassword("", deviceId, forOffer = false)) },
                                    )
                                }
                                Screen.ViewLog -> ViewLogScreen(
                                    loadEvents = { Diagnostics.recentEvents(engine.status.value, settings.preferences.value) },
                                    status = status,
                                    onBack = { pop() },
                                )
                                Screen.OpenSourceLicenses -> OpenSourceLicensesScreen(
                                    onBack = { pop() },
                                    onOpenLicense = { push(Screen.LicenseDetail(it)) },
                                )
                                is Screen.LicenseDetail -> LicenseDetailScreen(key.componentId, onBack = { pop() })
                                is Screen.FolderPassword -> FolderPasswordScreen(
                                    viewModel = viewModel {
                                        FolderPasswordViewModel(engine, key.folderId, key.deviceId, key.forOffer, createSavedStateHandle())
                                    },
                                    onBack = { pop() },
                                    // One opened from Your computers returns there.
                                    onAccepted = { if (backStack.lastOrNull() == key) openWhenConfigured(it) },
                                    active = active,
                                    onTurnOffOffline = turnOffOffline,
                                    onRetryStart = engine::retryEngineStart,
                                    onOpenDiscovery = if (preferences.networkUnreadable) ({ push(Screen.NetworkServers(firstLaunch)) }) else null,
                                    onFolderSelected = { id -> passwordSelection = listOf(key.route, id) },
                                    onSubmitted = { submittedForms = (submittedForms + key.route).distinct() },
                                    onOpenSettings = setupSettings,
                                )
                                Screen.ChangesNetwork -> NetworkLevelScreen(
                                    viewModel { SyncLevelsViewModel(settings) }, TransferClass.CHANGES, onBack = { pop() },
                                )
                                Screen.LargeNetwork -> NetworkLevelScreen(
                                    viewModel { SyncLevelsViewModel(settings) }, TransferClass.LARGE, onBack = { pop() },
                                )
                                Screen.LargeFileSize -> LargeFileSizeScreen(viewModel { SyncLevelsViewModel(settings) }, onBack = { pop() })
                                Screen.DataUsed -> DataUsedScreen(viewModel { DataUsedViewModel(settings) }, onBack = { pop() })
                                Screen.PendingChanges -> PendingChangesScreen(
                                    viewModel { PendingChangesViewModel(engine) }, onBack = { pop() },
                                    deviceRequests = deviceRequests.takeIf { connectRequests > 0 },
                                )
                                is Screen.NetworkServers -> NetworkServersScreen(
                                    viewModel {
                                        NetworkServersViewModel(settings, engine::validateNetwork, engine.status.map { it.networkPending })
                                            .also(DebugHooks::onNetworkServersViewModel)
                                    },
                                    onBack = { pop() },
                                    onOpenSettings = setupSettings,
                                )
                                is Screen.DeviceId -> DeviceIdScreen(
                                    viewModel { DeviceIdViewModel(engine) },
                                    onBack = { pop() },
                                    firstLaunch = firstLaunch,
                                    active = active,
                                    deviceRequests = deviceRequests,
                                    onOpenSettings = setupSettings,
                                )
                                Screen.Computers -> {
                                    val backupFlow = viewModel {
                                        BackupFlowViewModel(backup, startsSetup = true).also(DebugHooks::onBackupFlowViewModel)
                                    }
                                    BackupFlow(backupFlow, firstRun = true)
                                    ComputersScreen(
                                        viewModel = setup,
                                        onBack = { pop() }.takeUnless { home },
                                        onOpenFiles = ::openFiles,
                                        onShowDeviceId = { push(Screen.DeviceId(firstRun = true)) },
                                        onOfferPassword = { folder, device ->
                                            push(Screen.FolderPassword(folder, device, forOffer = true, firstRun = true))
                                        },
                                        active = active,
                                        onOpenSettings = setupSettings,
                                        onRestoreBackup = backupFlow::startRestore,
                                        onTurnOffOffline = turnOffOffline.takeIf { preferences.offlineMode },
                                        onRetryStart = retryStart,
                                        onOpenDiscovery = openDiscovery,
                                        deviceRequests = deviceRequests,
                                        scanner = scanner,
                                    )
                                }
                            }
                        }
                    }
                },
            )
        }
    }
    if (preferences.restoreNotice) {
        RestoreNoticeDialog(
            onShowDeviceId = {
                settings.setRestoreNotice(false)
                push(Screen.DeviceId())
            },
            onDismiss = { settings.setRestoreNotice(false) },
        )
    }
}

/** Allows changes on the current network while this screen is shown ([SyncEngine.holdChanges]). */
@Composable
private fun HoldChanges(engine: SyncEngine, active: Boolean) {
    DisposableEffect(engine, active) {
        val release = if (active) engine.holdChanges() else null
        onDispose { release?.invoke() }
    }
}
