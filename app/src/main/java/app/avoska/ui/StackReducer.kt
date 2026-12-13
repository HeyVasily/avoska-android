package app.avoska.ui

import app.avoska.engine.Connection
import app.avoska.engine.Device
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.ListSource
import app.avoska.engine.SharedFolder

/** The engine state that navigation follows. */
internal data class NavState(
    /** Configured computers with their connection state. */
    val devices: List<Device>,
    /** Pending folder offers of configured computers. */
    val offers: List<FolderOffer>,
    val folders: List<SharedFolder>,
    /** The live configuration has been read, so [devices] and [folders] are Syncthing's. */
    val live: Boolean = true,
    /** Syncthing runs, so [offers] lists every pending offer. */
    val offersKnown: Boolean = true,
)

internal fun EngineStatus.navState() = NavState(
    devices = devices,
    offers = pendingOffers,
    folders = folders,
    live = listSource == ListSource.LIVE,
    offersKnown = connection is Connection.Online || connection == Connection.NoDevice,
)

fun startStack(status: EngineStatus): List<Screen> = reconcileStack(emptyList(), status)

internal fun reconcileStack(
    stack: List<Screen>,
    status: EngineStatus,
    selectedPasswordFolder: (Screen.FolderPassword) -> String? = { null },
): List<Screen> = reduceStack(stack, status.navState(), selectedPasswordFolder)

/**
 * The first-run pairing screens of [stack]: from Add a device or a wait screen at the bottom up to
 * Settings, which can open above them. Empty when the stack does not start with pairing.
 */
internal fun pairingScreens(stack: List<Screen>): List<Screen> {
    val bottom = stack.firstOrNull()
    return if (bottom == Screen.AddDevice || bottom is Screen.ConnectFolder) stack.takeWhile { it != Screen.Settings } else emptyList()
}

/**
 * First run: the computer whose wait screen [state] calls for. A computer with a pending offer
 * comes first, so its offer can be accepted there; otherwise the [current] one while it is
 * configured, then a connected one, then the first configured one. Null with no computer.
 */
internal fun awaitedDevice(state: NavState, current: String?): String? {
    val offering = state.devices.filter { device -> state.offers.any { it.deviceId == device.id } }
    if (offering.isNotEmpty()) {
        return (offering.firstOrNull { it.id == current } ?: offering.firstOrNull { it.connected } ?: offering.first()).id
    }
    return current?.takeIf { id -> state.devices.any { it.id == id } }
        ?: (state.devices.firstOrNull { it.connected } ?: state.devices.firstOrNull())?.id
}

/**
 * The back stack [state] calls for, given the user's [stack]. It is applied on start, on restore,
 * after every navigation and on every change of [state], so no screen outlives its reason.
 *
 * - A configured folder: Files, or the folder list for several; first-run pairing screens give way.
 * - No folder and a configured computer: the wait screen of [awaitedDevice], with the Folder
 *   password screen of one of its pending offers above it.
 * - No folder and no computer: Add a device, with My device ID above it.
 * - Settings and what opens from it stay above the home screen; a removed computer takes its wait
 *   and offer password screens with it.
 */
internal fun reduceStack(
    stack: List<Screen>,
    state: NavState,
    selectedPasswordFolder: (Screen.FolderPassword) -> String? = { null },
): List<Screen> {
    val ids = state.folders.map { it.id }.toSet()
    val devices = state.devices.map { it.id }.toSet()
    fun ofRemovedComputer(screen: Screen) = state.live && (
        (screen is Screen.ConnectFolder && screen.deviceId !in devices) ||
            (screen is Screen.FolderPassword && screen.forOffer && screen.deviceId !in devices)
        )
    val pairing = pairingScreens(stack)
    val above = stack.drop(pairing.size).filterNot(::ofRemovedComputer)
    if (ids.isEmpty()) {
        // A restored password form outside pairing keeps its place until the configuration is read.
        if (pairing.isEmpty() && above.any { it is Screen.FolderPassword && (it.forOffer || !state.live) }) return above
        val current = pairing.firstNotNullOfOrNull { (it as? Screen.ConnectFolder)?.deviceId }
        val device = awaitedDevice(state, current)
        val home = device?.let(Screen::ConnectFolder) ?: Screen.AddDevice
        val overlays = pairing.filter { screen ->
            when (screen) {
                Screen.DeviceId -> device == null
                Screen.NetworkServers -> true
                is Screen.FolderPassword -> screen.forOffer && screen.deviceId == device && (
                    !state.offersKnown || state.offers.any { it.folderId == screen.folderId && it.deviceId == screen.deviceId }
                    )
                else -> false
            }
        }
        val settings = if (pairing.isEmpty()) above.dropWhile { it != Screen.Settings } else above
        return (listOf(home) + overlays + settings).distinct()
    }
    val remaining = above.filter { screen ->
        when (screen) {
            is Screen.Files -> screen.folderId in ids
            is Screen.FolderPassword -> screen.forOffer || !state.live ||
                screen.folderId.isEmpty() || screen.folderId in ids ||
                state.folders.any { it.id == selectedPasswordFolder(screen) && screen.deviceId in it.deviceIds }
            else -> true
        }
    }
    val home = remaining.takeWhile { it == Screen.Folders || it is Screen.Files }
    val files = home.filterIsInstance<Screen.Files>()
    val root = if (ids.size == 1) files.ifEmpty { listOf(Screen.Files(ids.single())) } else listOf(Screen.Folders) + files
    return root + remaining.drop(home.size)
}
