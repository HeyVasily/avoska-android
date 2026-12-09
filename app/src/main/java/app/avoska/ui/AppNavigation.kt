package app.avoska.ui

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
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
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.flow.Flow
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
import app.avoska.ui.settings.SyncNetworkScreen
import app.avoska.ui.settings.SyncNetworkViewModel

/** Navigation keys. Each one is a screen; [route] is its saved form. */
sealed interface Screen {
    val route: String

    /** Files at [dir] ("" is the root) of the shared folder [folderId]. */
    data class Files(val folderId: String, val dir: String = "") : Screen {
        override val route get() = listOf("files", folderId, dir).joinToString(SEPARATOR)
    }

    data object Folders : Screen { override val route = "folders" }
    data object Settings : Screen { override val route = "settings" }
    data object OpenSourceLicenses : Screen { override val route = "open-source-licenses" }

    data class LicenseDetail(val componentId: String) : Screen {
        override val route get() = listOf("license-detail", componentId).joinToString(SEPARATOR)
    }

    data object SyncNetwork : Screen { override val route = "sync-network" }
    data object NetworkServers : Screen { override val route = "network-servers" }
    data object DeviceId : Screen { override val route = "device-id" }

    /**
     * The folder password for [deviceId]: of [folderId], or of a folder the user picks when it is
     * empty; [forOffer] accepts the device's offer of [folderId] with it.
     */
    data class FolderPassword(val folderId: String, val deviceId: String, val forOffer: Boolean) : Screen {
        override val route get() = listOf("folder-password", deviceId, forOffer, folderId).joinToString(SEPARATOR)
    }

    data class AddDevice(val firstLaunch: Boolean) : Screen {
        override val route get() = listOf("add-device", firstLaunch).joinToString(SEPARATOR)
    }

    data class ConnectFolder(val deviceId: String, val firstLaunch: Boolean) : Screen {
        override val route get() = listOf("connect-folder", deviceId, firstLaunch).joinToString(SEPARATOR)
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
                "files" -> Files(parts[1], parts[2])
                "add-device" -> AddDevice(parts[1].toBoolean())
                "connect-folder" -> ConnectFolder(parts[1], parts[2].toBoolean())
                OpenSourceLicenses.route -> OpenSourceLicenses
                "license-detail" -> LicenseDetail(parts[1])
                Folders.route -> Folders
                Settings.route -> Settings
                SyncNetwork.route -> SyncNetwork
                NetworkServers.route -> NetworkServers
                DeviceId.route -> DeviceId
                else -> error("Unknown route $route")
            }
        }
    }
}

fun startStack(status: EngineStatus): List<Screen> = reconcileStack(emptyList(), status)

internal fun reconcileStack(
    stack: List<Screen>,
    status: EngineStatus,
    allowStartupRedirect: Boolean = true,
): List<Screen> {
    val ids = status.folders.map { it.id }.toSet()
    val firstRun = stack.firstOrNull() == Screen.AddDevice(firstLaunch = true)
    if (firstRun && (!allowStartupRedirect || ids.none { it in status.startupFolders })) return stack
    if (ids.isEmpty()) {
        val add = Screen.AddDevice(firstLaunch = true)
        val awaited = status.awaitedDeviceId ?: status.devices.firstOrNull()?.id
        return if (awaited == null) listOf(add) else listOf(add, Screen.ConnectFolder(awaited, firstLaunch = true))
    }
    val remaining = (if (firstRun) emptyList() else stack).filter { screen ->
        when (screen) {
            is Screen.Files -> screen.folderId in ids
            is Screen.FolderPassword -> screen.forOffer || screen.folderId.isEmpty() || screen.folderId in ids
            else -> true
        }
    }
    val home = remaining.takeWhile { it == Screen.Folders || it is Screen.Files }
    val files = home.filterIsInstance<Screen.Files>()
    val root = if (ids.size == 1) files.ifEmpty { listOf(Screen.Files(ids.single())) } else listOf(Screen.Folders) + files
    return root + remaining.drop(home.size)
}

internal suspend fun Flow<EngineStatus>.filesWhenConfigured(folderId: String, deviceId: String): Screen.Files {
    first { status -> status.folders.any { it.id == folderId && deviceId in it.deviceIds } }
    return Screen.Files(folderId)
}

private fun backStackSaver(
    reconcile: (List<Screen>) -> List<Screen>,
): Saver<SnapshotStateList<Screen>, Any> = listSaver(
    save = { stack -> stack.map { it.route } },
    restore = { routes -> mutableStateListOf<Screen>().apply { addAll(reconcile(routes.map(Screen::fromRoute))) } },
)

/**
 * Navigation 3 with a plain list as the back stack, saved as route strings so it survives
 * configuration changes without kotlinx.serialization.
 */
@Composable
fun AppNavigation(container: AppContainer, startStack: List<Screen>, onExit: () -> Unit) {
    AppNavigation(container.engine, container.settings, startStack, onExit, container.notificationDenials)
}

@Composable
internal fun AppNavigation(
    engine: SyncEngine,
    settings: AppSettings,
    startStack: List<Screen>,
    onExit: () -> Unit,
    notificationDenials: Flow<Unit> = emptyFlow(),
) {
    val status by engine.status.collectAsStateWithLifecycle()
    var pairingInteracted by rememberSaveable { mutableStateOf(false) }
    fun reconcile(stack: List<Screen>) = reconcileStack(stack, engine.status.value, allowStartupRedirect = !pairingInteracted)
    val backStack = rememberSaveable(saver = backStackSaver(::reconcile)) {
        mutableStateListOf<Screen>().apply { addAll(reconcile(startStack)) }
    }
    fun keepPairing() {
        if (backStack.firstOrNull() == Screen.AddDevice(firstLaunch = true)) pairingInteracted = true
    }
    val context = LocalContext.current
    LaunchedEffect(status.removalFailed) {
        if (status.removalFailed) Toast.makeText(context, R.string.message_remove_failed, Toast.LENGTH_LONG).show()
    }
    val preferences by settings.preferences.collectAsStateWithLifecycle()
    val turnOffOffline = { keepPairing(); settings.setOfflineMode(false) }
    val origin = backStack.lastOrNull()
    var pendingOffer by rememberSaveable(origin) { mutableStateOf<List<String>?>(null) }
    fun push(screen: Screen) = backStack.add(screen)
    fun pop() {
        keepPairing()
        if (backStack.size > 1) backStack.removeAt(backStack.lastIndex) else onExit()
    }
    fun replaceStack(next: List<Screen>) {
        if (backStack != next) {
            backStack.clear()
            backStack.addAll(next)
        }
    }
    fun openFolder(id: String) {
        val current = engine.status.value
        if (current.folders.any { it.id == id }) replaceStack(reconcileStack(listOf(Screen.Files(id)), current))
    }
    fun openWhenConfigured(offer: FolderOffer) { pendingOffer = listOf(offer.folderId, offer.deviceId) }

    LaunchedEffect(status.folders.map { it.id }, status.startupFolders) {
        replaceStack(reconcile(backStack))
    }

    LaunchedEffect(origin, pendingOffer) {
        val (folderId, deviceId) = pendingOffer ?: return@LaunchedEffect
        val files = engine.status.filesWhenConfigured(folderId, deviceId)
        if (backStack.lastOrNull() == origin) {
            pendingOffer = null
            openFolder(files.folderId)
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
                when (key) {
                    Screen.Folders -> FoldersScreen(
                        viewModel = viewModel { FoldersViewModel(engine, settings) },
                        onOpenFolder = { push(Screen.Files(it)) },
                        onOpenSettings = { push(Screen.Settings) },
                        onAccepted = { if (backStack.lastOrNull() == key) openWhenConfigured(it) },
                        onFolderPassword = { folder, device, offer -> push(Screen.FolderPassword(folder, device, offer)) },
                        active = active,
                        notificationDenials = notificationDenials,
                    )
                    is Screen.Files -> FilesScreen(
                        viewModel = viewModel {
                            FilesViewModel(engine, settings, key.folderId, key.dir).also(DebugHooks::onFilesViewModel)
                        },
                        onBack = if (key.dir.isEmpty() && backStack.firstOrNull() == key) null else { { pop() } },
                        onAccepted = { if (backStack.lastOrNull() == key) openWhenConfigured(it) },
                        active = active,
                        onOpenFolder = { dir ->
                            if (engine.status.value.folders.any { it.id == key.folderId }) push(Screen.Files(key.folderId, dir))
                        },
                        onOpenSettings = { push(Screen.Settings) },
                        notificationDenials = notificationDenials,
                        onFolderPassword = { folderId, deviceId, forOffer -> push(Screen.FolderPassword(folderId, deviceId, forOffer)) },
                    )
                    Screen.Settings -> SettingsScreen(
                        viewModel = viewModel { SettingsViewModel(engine, settings) },
                        onBack = { pop() },
                        onOpenFolder = ::openFolder,
                        onAddDevice = { push(Screen.AddDevice(firstLaunch = false)) },
                        onSyncNetwork = { push(Screen.SyncNetwork) },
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
                        viewModel = viewModel { FolderPasswordViewModel(engine, key.folderId, key.deviceId, key.forOffer) },
                        onBack = { pop() },
                        onAccepted = { if (backStack.lastOrNull() == key) openWhenConfigured(it) },
                        active = active,
                    )
                    Screen.SyncNetwork -> SyncNetworkScreen(viewModel { SyncNetworkViewModel(settings) }, onBack = { pop() })
                    Screen.NetworkServers -> NetworkServersScreen(
                        viewModel {
                            NetworkServersViewModel(settings, engine::validateNetwork, engine.status.map { it.networkPending })
                                .also(DebugHooks::onNetworkServersViewModel)
                        },
                        onBack = { pop() },
                    )
                    Screen.DeviceId -> DeviceIdScreen(viewModel { DeviceIdViewModel(engine) }, onBack = { pop() })
                    is Screen.AddDevice -> AddDeviceScreen(
                        viewModel = viewModel { AddDeviceViewModel(engine) },
                        firstLaunch = key.firstLaunch,
                        onBack = { pop() },
                        onAdded = { backStack.lastOrNull() == key && push(Screen.ConnectFolder(it, key.firstLaunch)) },
                        active = active,
                        onShowDeviceId = { push(Screen.DeviceId) },
                        onInteraction = ::keepPairing,
                        onTurnOffOffline = turnOffOffline.takeIf { key.firstLaunch && preferences.offlineMode },
                    )
                    is Screen.ConnectFolder -> ConnectFolderScreen(
                        viewModel = viewModel { ConnectFolderViewModel(engine, key.deviceId, key.firstLaunch) },
                        firstLaunch = key.firstLaunch,
                        onBack = { pop() },
                        onAccepted = { if (backStack.lastOrNull() == key) openWhenConfigured(it) },
                        active = active,
                        onDone = {
                            // Back to where Add device was opened, normally Settings.
                            backStack.removeAll { it is Screen.ConnectFolder || it is Screen.AddDevice }
                        },
                        onOfferPassword = { push(Screen.FolderPassword(it.folderId, it.deviceId, forOffer = true)) },
                        onInteraction = ::keepPairing,
                        onTurnOffOffline = turnOffOffline.takeIf { key.firstLaunch && preferences.offlineMode },
                    )
                }
            }
        },
    )
}
