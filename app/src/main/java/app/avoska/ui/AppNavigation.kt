package app.avoska.ui

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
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
import app.avoska.engine.Device
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.ListSource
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
import app.avoska.ui.pairing.ConnectFolderScreen
import app.avoska.ui.pairing.ConnectFolderViewModel
import app.avoska.ui.pairing.DeviceRequests
import app.avoska.ui.pairing.DeviceRequestsViewModel
import app.avoska.ui.pairing.FirstRunOffers
import app.avoska.ui.pairing.FolderOffersViewModel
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

fun startStack(status: EngineStatus): List<Screen> = reconcileStack(emptyList(), status)

/**
 * The first-run pairing screens of [stack]: from Add a device at the bottom up to Settings, which
 * opens above them. Empty when the stack does not start with Add a device.
 */
internal fun pairingScreens(stack: List<Screen>): List<Screen> =
    if (stack.firstOrNull() == Screen.AddDevice) stack.takeWhile { it != Screen.Settings } else emptyList()

/**
 * The computer whose wait screen pairing shows: one with a folder offer, else a connected one,
 * else the first configured one.
 */
internal fun awaitedDevice(status: EngineStatus, among: List<Device> = status.devices): String? {
    val offering = status.pendingOffers.map { it.deviceId }.toSet()
    return (among.firstOrNull { it.id in offering } ?: among.firstOrNull { it.connected } ?: among.firstOrNull())?.id
}

/**
 * Flow 1: while pairing shows Add a device or My device ID, a configured computer that starts
 * offering a folder or connects between [before] and [after] brings its wait screen back, so the
 * offer can be accepted there automatically. Returns that computer, or null.
 */
internal fun returningWait(stack: List<Screen>, before: EngineStatus, after: EngineStatus): String? {
    if (after.folders.isNotEmpty() || (stack != listOf(Screen.AddDevice) && stack != listOf(Screen.AddDevice, Screen.DeviceId))) {
        return null
    }
    val offered = before.pendingOffers.map { it.deviceId }.toSet()
    val connected = before.devices.filter { it.connected }.map { it.id }.toSet()
    // A computer added just now opens its wait screen through Add.
    val configured = before.devices.map { it.id }.toSet()
    val fresh = after.devices.filter { device ->
        device.id in configured && (
            (device.connected && device.id !in connected) ||
                (device.id !in offered && after.pendingOffers.any { it.deviceId == device.id })
            )
    }
    return awaitedDevice(after, fresh)
}

internal fun reconcileStack(
    stack: List<Screen>,
    status: EngineStatus,
    selectedPasswordFolder: (Screen.FolderPassword) -> String? = { null },
): List<Screen> {
    val ids = status.folders.map { it.id }.toSet()
    val live = status.listSource == ListSource.LIVE
    val devices = status.devices.map { it.id }.toSet()
    // A removed computer takes its wait screen and its offer's password screen with it; during
    // pairing, as Use another ID does, that returns to the form.
    fun removed(screen: Screen) = live && (
        (screen is Screen.ConnectFolder && screen.deviceId !in devices) ||
            (screen is Screen.FolderPassword && screen.forOffer && screen.deviceId !in devices)
        )
    val waitRemoved = pairingScreens(stack).any { it is Screen.ConnectFolder && removed(it) }
    val kept = (if (waitRemoved) listOf(Screen.AddDevice) + stack.drop(pairingScreens(stack).size) else stack)
        .filterNot(::removed)
    val pairing = pairingScreens(kept)
    val firstRun = pairing.isNotEmpty()
    if (ids.isEmpty()) {
        if (firstRun || kept.any { it is Screen.FolderPassword && (it.forOffer || !live) }) return kept
        val device = awaitedDevice(status)
        return if (device == null) listOf(Screen.AddDevice) else listOf(Screen.AddDevice, Screen.ConnectFolder(device))
    }
    if (firstRun && kept.any { it is Screen.FolderPassword && it.forOffer }) return kept
    // Pairing is complete: its wait screen gives way to Files, and so does everything under an open
    // Settings. An open Add a device or My device ID stays, with Files beneath it.
    val completedPairing = firstRun && (pairing.size < kept.size || pairing.any { it is Screen.ConnectFolder })
    val remaining = (if (completedPairing) kept.drop(pairing.size) else kept).filter { screen ->
        when (screen) {
            is Screen.Files -> screen.folderId in ids
            is Screen.FolderPassword -> screen.forOffer || status.listSource != ListSource.LIVE ||
                screen.folderId.isEmpty() || screen.folderId in ids ||
                status.folders.any { it.id == selectedPasswordFolder(screen) && screen.deviceId in it.deviceIds }
            else -> true
        }
    }
    val home = remaining.takeWhile { it == Screen.Folders || it is Screen.Files }
    val files = home.filterIsInstance<Screen.Files>()
    val root = if (ids.size == 1) files.ifEmpty { listOf(Screen.Files(ids.single())) } else listOf(Screen.Folders) + files
    return root + remaining.drop(home.size)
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
): Saver<SnapshotStateList<Screen>, Any> = listSaver(
    save = { stack -> stack.map { it.route } },
    restore = { routes ->
        val restored = reconcile(routes.map(Screen::fromRoute))
        UiLog.info("restored stack ${UiLog.stack(restored)}")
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
    val backStack = rememberSaveable(saver = backStackSaver(::reconcile)) {
        val start = reconcile(startStack)
        UiLog.info("start stack ${UiLog.stack(start)}")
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
    /** Opens [screen]; one already in the stack comes back to the top, since keys are unique. */
    fun push(screen: Screen): Boolean {
        val index = backStack.indexOf(screen)
        if (index >= 0) {
            replaceStack(backStack.take(index + 1))
            return true
        }
        if (screen is Screen.FolderPassword) passwordSelection = null
        return backStack.add(screen)
    }
    fun pop() {
        if (backStack.size > 1) {
            val removed = backStack.removeAt(backStack.lastIndex)
            if (removed is Screen.FolderPassword) {
                passwordSelection = null
                replaceStack(reconcile(backStack))
            }
        } else onExit()
    }
    fun openSettings() { push(Screen.Settings) }
    fun openFolder(id: String) {
        val current = engine.status.value
        if (current.folders.any { it.id == id }) replaceStack(reconcileStack(listOf(Screen.Files(id)), current))
    }
    fun openWhenConfigured(offer: FolderOffer) { pendingOffer = listOf(offer.folderId, offer.deviceId) }

    LaunchedEffect(status.folders.map { it.id }, status.devices.map { it.id }, status.listSource == ListSource.LIVE) {
        replaceStack(reconcile(backStack))
    }

    LaunchedEffect(backStack) {
        snapshotFlow { UiLog.stack(backStack.toList()) }.drop(1).collect { UiLog.info("stack $it") }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(engine, lifecycle) {
        var previous = engine.status.value
        engine.status.collect { current ->
            peerChanges(previous, current).forEach(UiLog::info)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                returningWait(backStack.toList(), previous, current)?.let { id ->
                    UiLog.info("computer ${UiLog.shortId(id)} offers a folder or connected: back to its wait screen")
                    replaceStack(listOf(Screen.AddDevice, Screen.ConnectFolder(id)))
                }
            }
            previous = current
        }
    }

    LaunchedEffect(requestAction.addedId, requestAction.addedFrom) {
        val id = requestAction.addedId ?: return@LaunchedEffect
        if (backStack.lastOrNull()?.route == requestAction.addedFrom) push(Screen.ConnectFolder(id))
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
                val retryStart = (engine::retryEngineStart).takeIf { firstLaunch && status.connection is Connection.Failed }
                val openDiscovery: (() -> Unit)? = if (retryStart != null && preferences.networkUnreadable) {
                    { push(Screen.NetworkServers) }
                } else null
                val deviceRequests: @Composable () -> Unit = {
                    DeviceRequests(requests, active, key.route)
                }
                val offerCards: @Composable () -> Unit = {
                    FirstRunOffers(
                        viewModel { FolderOffersViewModel(engine) },
                        visible = firstLaunch,
                        active = active,
                        onAccepted = { if (backStack.lastOrNull() == key) openWhenConfigured(it) },
                        onFolderPassword = { push(Screen.FolderPassword(it.folderId, it.deviceId, forOffer = true)) },
                    )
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
                        onAccepted = { if (backStack.lastOrNull() == key) openWhenConfigured(it) },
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
                        offers = offerCards,
                        onOpenSettings = pairingSettings,
                    )
                    Screen.AddDevice -> AddDeviceScreen(
                        viewModel = viewModel { AddDeviceViewModel(engine) },
                        firstLaunch = firstLaunch,
                        onBack = { pop() },
                        onAdded = {
                            requests.clearFailure(it)
                            backStack.lastOrNull() == key && push(Screen.ConnectFolder(it))
                        },
                        deviceRequests = { untrusted -> DeviceRequests(requests, active, key.route, untrusted) },
                        offers = offerCards,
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
                        onBack = { pop() },
                        onUseAnotherId = { if (backStack.lastOrNull() == key) replaceStack(listOf(Screen.AddDevice)) },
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
