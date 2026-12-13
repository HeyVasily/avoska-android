package app.avoska.ui

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import app.avoska.AppContainer
import app.avoska.AppSettings
import app.avoska.DebugHooks
import app.avoska.R
import app.avoska.engine.Connection
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import app.avoska.ui.files.FoldersScreen
import app.avoska.ui.files.FoldersViewModel
import app.avoska.ui.files.FilesScreen
import app.avoska.ui.files.FilesViewModel
import app.avoska.ui.pairing.AddDeviceScreen
import app.avoska.ui.pairing.AddDeviceViewModel
import app.avoska.ui.pairing.ComputersScreen
import app.avoska.ui.pairing.ConnectFolderScreen
import app.avoska.ui.pairing.ConnectFolderViewModel
import app.avoska.ui.pairing.DeviceRequests
import app.avoska.ui.pairing.DeviceRequestsViewModel
import app.avoska.ui.settings.DeviceIdScreen
import app.avoska.ui.settings.DeviceIdViewModel
import app.avoska.ui.settings.FolderPasswordScreen
import app.avoska.ui.settings.FolderPasswordViewModel
import app.avoska.ui.settings.LicenseDetailScreen
import app.avoska.ui.settings.OpenSourceLicensesScreen
import app.avoska.ui.settings.NetworkServersScreen
import app.avoska.ui.settings.NetworkServersViewModel
import app.avoska.ui.settings.SettingsScreen
import app.avoska.ui.settings.SettingsViewModel
import app.avoska.ui.settings.DataUsedScreen
import app.avoska.ui.settings.DataUsedViewModel
import app.avoska.ui.settings.SyncNetworkScreen
import app.avoska.ui.settings.SyncNetworkViewModel

/** Navigation keys. Each one is a screen; [route] is its saved form. */
sealed interface Screen {
    val route: String

    /** Files at [dir] ("" is the root) of the shared folder [folderId]. */
    data class Files(val folderId: String, val dir: String = "", val fromStorage: Boolean = false) : Screen {
        override val route get() = listOf(if (fromStorage) "on-device" else "files", folderId, dir).joinToString(SEPARATOR)
    }

    data object Folders : Screen { override val route = "folders" }
    data object StorageFolders : Screen { override val route = "storage-folders" }
    data object Settings : Screen { override val route = "settings" }
    data object OpenSourceLicenses : Screen { override val route = "open-source-licenses" }

    data class LicenseDetail(val componentId: String) : Screen {
        override val route get() = listOf("license-detail", componentId).joinToString(SEPARATOR)
    }

    data object SyncNetwork : Screen { override val route = "sync-network" }
    data object NetworkServers : Screen { override val route = "network-servers" }
    data object DeviceId : Screen { override val route = "device-id" }
    data object DataUsed : Screen { override val route = "data-used" }

    /**
     * The folder password for [deviceId]: of [folderId], or of a folder the user picks when it is
     * empty; [forOffer] accepts the device's offer of [folderId] with it.
     */
    data class FolderPassword(val folderId: String, val deviceId: String, val forOffer: Boolean) : Screen {
        override val route get() = listOf("folder-password", deviceId, forOffer, folderId).joinToString(SEPARATOR)
    }

    data object AddDevice : Screen { override val route = "add-device" }

    /** Pairing with computers configured and no offer: the computers and what to do next. */
    data object Computers : Screen { override val route = "computers" }

    data class ConnectFolder(val deviceId: String) : Screen {
        override val route get() = listOf("connect-folder", deviceId).joinToString(SEPARATOR)
    }

    companion object {
        private const val SEPARATOR = "\n"

        fun fromRoute(route: String): Screen {
            // At most three or four parts, so a newline inside a name stays in the last one.
            if (route.startsWith("folder-password$SEPARATOR")) {
                val p = route.split(SEPARATOR, limit = 4)
                return FolderPassword(p[3], p[1], p[2].toBoolean())
            }
            val parts = route.split(SEPARATOR, limit = 3)
            return when (parts[0]) {
                "files", "on-device" -> Files(parts[1], parts[2], fromStorage = parts[0] == "on-device")
                AddDevice.route -> AddDevice
                Computers.route -> Computers
                "connect-folder" -> ConnectFolder(parts[1])
                OpenSourceLicenses.route -> OpenSourceLicenses
                "license-detail" -> LicenseDetail(parts[1])
                Folders.route -> Folders
                StorageFolders.route -> StorageFolders
                Settings.route -> Settings
                SyncNetwork.route -> SyncNetwork
                NetworkServers.route -> NetworkServers
                DeviceId.route -> DeviceId
                DataUsed.route -> DataUsed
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
    AppNavigation(container.engine, container.settings, startStack, onExit, container.notificationDenials, container::isNetworkMetered)
}

@Composable
internal fun AppNavigation(
    engine: SyncEngine,
    settings: AppSettings,
    startStack: List<Screen>,
    onExit: () -> Unit,
    notificationDenials: Flow<Unit> = emptyFlow(),
    isNetworkMetered: () -> Boolean? = { false },
) {
    val status by engine.status.collectAsStateWithLifecycle()
    // Keep the entry key stable for the form's SavedStateHandle. Store its target separately
    // so the stack can reconcile it even before the restored form has been composed.
    var passwordSelection by rememberSaveable { mutableStateOf<List<String>?>(null) }
    fun reconcile(stack: List<Screen>) = reconcileStack(stack, engine.status.value) { screen ->
        passwordSelection?.takeIf { it[0] == screen.route }?.get(1)
    }
    val backStack = rememberSaveable(saver = backStackSaver(::reconcile) { UiLog.state(engine.status.value) }) {
        val start = reconcile(startStack)
        UiLog.info("start stack ${UiLog.stack(start)} for state ${UiLog.state(engine.status.value)}")
        mutableStateListOf<Screen>().apply { addAll(start) }
    }
    val requests = viewModel { DeviceRequestsViewModel(engine) }
    val requestAction by requests.actions.collectAsStateWithLifecycle()
    val context = LocalContext.current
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
    /** The wait screen for a computer just added: during pairing it becomes the awaited one. */
    fun openWait(deviceId: String): Boolean {
        val screen = Screen.ConnectFolder(deviceId)
        if (engine.status.value.folders.isNotEmpty()) return push(screen)
        replaceStack(reconcile(listOf(screen)))
        return true
    }
    fun openSettings() { push(Screen.Settings) }
    fun openFolder(id: String) {
        val current = engine.status.value
        if (current.folders.any { it.id == id }) replaceStack(reconcileStack(listOf(Screen.Files(id)), current))
    }
    fun openWhenConfigured(offer: FolderOffer) { pendingOffer = listOf(offer.folderId, offer.deviceId) }

    // Navigation follows the state: the reducer runs on every change of what it reads.
    LaunchedEffect(status.navState()) {
        val next = reconcile(backStack)
        if (next != backStack.toList()) UiLog.info("state ${UiLog.state(engine.status.value)} calls for ${UiLog.stack(next)}")
        replaceStack(next)
    }

    LaunchedEffect(backStack) {
        snapshotFlow { UiLog.stack(backStack.toList()) }.drop(1).collect { UiLog.info("stack $it") }
    }

    LaunchedEffect(engine) {
        var previous = engine.status.value
        engine.status.collect { current ->
            peerChanges(previous, current).forEach(UiLog::info)
            previous = current
        }
    }

    LaunchedEffect(requestAction.addedId, requestAction.addedFrom) {
        val id = requestAction.addedId ?: return@LaunchedEffect
        if (backStack.lastOrNull()?.route == requestAction.addedFrom) openWait(id)
        requests.consumeAdded()
    }

    LaunchedEffect(origin, pendingOffer) {
        val (folderId, deviceId) = pendingOffer ?: return@LaunchedEffect
        val files = engine.status.filesWhenConfigured(folderId, deviceId)
        if (backStack.lastOrNull() == origin) {
            pendingOffer = null
            val below = backStack.getOrNull(backStack.lastIndex - 1)
            val fromSettingsConfirmation = origin is Screen.FolderPassword &&
                below is Screen.ConnectFolder && below !in pairingScreens(backStack)
            if (fromSettingsConfirmation) pop() else openFolder(files.folderId)
        }
    }

    NavDisplay(
        backStack = backStack,
        onBack = { pop() },
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        entryProvider = { key ->
            NavEntry(key) {
                val active = backStack.lastOrNull() == key
                // Pairing screens of the first run; the same screens opened from Settings are not.
                val firstLaunch = key in pairingScreens(backStack)
                val pairingSettings = (::openSettings).takeIf { firstLaunch }
                // The bottom screen has no back arrow; Back from it leaves the app.
                val home = backStack.firstOrNull() == key
                val retryStart = (engine::retryEngineStart).takeIf { firstLaunch && status.connection is Connection.Failed }
                val openDiscovery: (() -> Unit)? = if (retryStart != null && preferences.networkUnreadable) {
                    { push(Screen.NetworkServers) }
                } else null
                val deviceRequests: @Composable () -> Unit = {
                    DeviceRequests(requests, active, key.route)
                }
                when (key) {
                    Screen.Folders, Screen.StorageFolders -> FoldersScreen(
                        viewModel = viewModel { FoldersViewModel(engine, settings) },
                        onOpenFolder = { push(Screen.Files(it, fromStorage = key == Screen.StorageFolders)) },
                        onBack = if (key == Screen.StorageFolders) { { pop() } } else null,
                        onOpenSettings = ::openSettings,
                        onOpenNetworkServers = { push(Screen.NetworkServers) },
                        onSyncNetwork = { push(Screen.SyncNetwork) },
                        onAccepted = { if (backStack.lastOrNull() == key) openWhenConfigured(it) },
                        onFolderPassword = { folder, device, offer -> push(Screen.FolderPassword(folder, device, offer)) },
                        active = active,
                        notificationDenials = notificationDenials,
                    )
                    is Screen.Files -> FilesScreen(
                        viewModel = viewModel {
                            FilesViewModel(engine, settings, key.folderId, key.dir, isNetworkMetered, fromStorage = key.fromStorage)
                                .also(DebugHooks::onFilesViewModel)
                        },
                        onBack = if (key.dir.isEmpty() && backStack.firstOrNull() == key) null else { { pop() } },
                        onAccepted = { if (backStack.lastOrNull() == key) openWhenConfigured(it) },
                        active = active,
                        onOpenFolder = { dir ->
                            if (engine.status.value.folders.any { it.id == key.folderId }) push(key.copy(dir = dir))
                        },
                        onOpenSettings = ::openSettings,
                        onOpenNetworkServers = { push(Screen.NetworkServers) },
                        onSyncNetwork = { push(Screen.SyncNetwork) },
                        notificationDenials = notificationDenials,
                        onFolderPassword = { folderId, deviceId, forOffer -> push(Screen.FolderPassword(folderId, deviceId, forOffer)) },
                    )
                    Screen.Settings -> SettingsScreen(
                        viewModel = viewModel { SettingsViewModel(engine, settings) },
                        onBack = { pop() },
                        onOpenFolder = ::openFolder,
                        onAddDevice = { push(Screen.AddDevice) },
                        deviceRequests = deviceRequests,
                        onSyncNetwork = { push(Screen.SyncNetwork) },
                        onStorage = { storageScreen(engine.status.value)?.let(::push) },
                        onDataUsed = { push(Screen.DataUsed) },
                        onNetworkServers = { push(Screen.NetworkServers) },
                        onShowDeviceId = { push(Screen.DeviceId) },
                        onOpenSourceLicenses = { push(Screen.OpenSourceLicenses) },
                        onFolderPassword = { deviceId -> push(Screen.FolderPassword("", deviceId, forOffer = false)) },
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
                        // During pairing the configured folder itself opens Files.
                        onAccepted = { if (!firstLaunch && backStack.lastOrNull() == key) openWhenConfigured(it) },
                        active = active,
                        onTurnOffOffline = turnOffOffline,
                        onRetryStart = engine::retryEngineStart,
                        onOpenDiscovery = if (preferences.networkUnreadable) ({ push(Screen.NetworkServers) }) else null,
                        onFolderSelected = { id -> passwordSelection = listOf(key.route, id) },
                    )
                    Screen.SyncNetwork -> SyncNetworkScreen(viewModel { SyncNetworkViewModel(settings) }, onBack = { pop() })
                    Screen.DataUsed -> DataUsedScreen(viewModel { DataUsedViewModel(settings) }, onBack = { pop() })
                    Screen.NetworkServers -> NetworkServersScreen(
                        viewModel {
                            NetworkServersViewModel(settings, engine::validateNetwork, engine.status.map { it.networkPending })
                                .also(DebugHooks::onNetworkServersViewModel)
                        },
                        onBack = { pop() },
                    )
                    Screen.DeviceId -> DeviceIdScreen(
                        viewModel { DeviceIdViewModel(engine) },
                        onBack = { pop() },
                        firstLaunch = firstLaunch,
                        active = active,
                        deviceRequests = deviceRequests,
                        onOpenSettings = pairingSettings,
                    )
                    Screen.Computers -> ComputersScreen(
                        status = status,
                        active = active,
                        onAddComputer = { push(Screen.AddDevice) },
                        onOpenSettings = ::openSettings,
                        deviceRequests = deviceRequests,
                        onTurnOffOffline = turnOffOffline.takeIf { preferences.offlineMode },
                        onRetryStart = retryStart,
                        onOpenDiscovery = openDiscovery,
                    )
                    Screen.AddDevice -> AddDeviceScreen(
                        viewModel = viewModel { AddDeviceViewModel(engine) },
                        firstLaunch = firstLaunch,
                        onBack = { pop() }.takeUnless { home },
                        onAdded = {
                            requests.clearFailure(it)
                            backStack.lastOrNull() == key && openWait(it)
                        },
                        deviceRequests = { untrusted -> DeviceRequests(requests, active, key.route, untrusted) },
                        onOpenSettings = pairingSettings,
                        active = active,
                        onShowDeviceId = { push(Screen.DeviceId) },
                        onTurnOffOffline = turnOffOffline.takeIf { firstLaunch && preferences.offlineMode },
                        onRetryStart = retryStart,
                        onOpenDiscovery = openDiscovery,
                    )
                    is Screen.ConnectFolder -> ConnectFolderScreen(
                        viewModel = viewModel { ConnectFolderViewModel(engine, key.deviceId, firstLaunch) },
                        firstLaunch = firstLaunch,
                        // The first-run wait screen is the home screen while its computer offers a folder.
                        onBack = { pop() }.takeUnless { home },
                        onUseAnotherId = { replaceStack(reconcile(backStack)) },
                        onOpenSettings = pairingSettings,
                        active = active,
                        onDone = {
                            val settingsIndex = backStack.indexOfLast { it == Screen.Settings }
                            if (settingsIndex >= 0) replaceStack(backStack.take(settingsIndex + 1)) else pop()
                        },
                        onOfferPassword = { push(Screen.FolderPassword(it.folderId, it.deviceId, forOffer = true)) },
                        onTurnOffOffline = turnOffOffline.takeIf { firstLaunch && preferences.offlineMode },
                        onRetryStart = retryStart,
                        onOpenDiscovery = openDiscovery,
                    )
                }
            }
        },
    )
}
