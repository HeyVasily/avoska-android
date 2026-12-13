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
 * The first-run pairing screens of [stack]: from its home screen at the bottom up to Settings,
 * which can open above them. Empty when the stack does not start with pairing.
 */
internal fun pairingScreens(stack: List<Screen>): List<Screen> {
    val bottom = stack.firstOrNull()
    val pairing = bottom == Screen.AddDevice || bottom == Screen.Computers || bottom is Screen.ConnectFolder
    return if (pairing) stack.takeWhile { it != Screen.Settings } else emptyList()
}

/**
 * First run: the computer whose offer pairing shows, or null without a pending offer. The
 * [current] one while it offers, then a connected one, then the first. While offers are not
 * known (Syncthing not running), the [current] one stays while it is configured.
 */
internal fun offeringDevice(state: NavState, current: String?): String? {
    if (!state.offersKnown) return current?.takeIf { id -> state.devices.any { it.id == id } }
    val offering = state.devices.filter { device -> state.offers.any { it.deviceId == device.id } }
    return (offering.firstOrNull { it.id == current } ?: offering.firstOrNull { it.connected } ?: offering.firstOrNull())?.id
}

/** The screen pairing shows for [state]. */
internal fun pairingHome(state: NavState, current: String?): Screen = when {
    state.devices.isEmpty() -> Screen.AddDevice
    else -> offeringDevice(state, current)?.let(Screen::ConnectFolder) ?: Screen.Computers
}

/**
 * The back stack [state] calls for, given the user's [stack]. It is applied on start, on restore,
 * after every navigation and on every change of [state], so no screen outlives its reason.
 *
 * - A configured folder: Files, or the folder list for several; first-run pairing screens give way.
 * - No folder and a computer with a pending offer: that computer's wait screen, where its offer
 *   is accepted automatically when eligible, with the Folder password screen of one of its
 *   offers above it.
 * - No folder, computers configured, no offer: the computers with their connection state, with
 *   Add a device and My device ID above it.
 * - No folder and no computer: Add a device, with My device ID above it.
 * - Screens above the home screen stay only if they were opened above that same screen.
 *   Discovery and relays, Settings and what opens from Settings stay above any home screen; a
 *   removed computer takes its wait and offer password screens with it.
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
        val home = pairingHome(state, current)
        val opened = pairing.indexOf(home).let { if (it < 0) emptyList() else pairing.drop(it + 1) }
        val overlays = opened.filter { screen ->
            when (screen) {
                Screen.NetworkServers -> true
                Screen.AddDevice -> home == Screen.Computers
                Screen.DeviceId -> home == Screen.AddDevice || home == Screen.Computers
                is Screen.FolderPassword -> home is Screen.ConnectFolder && screen.forOffer &&
                    screen.deviceId == home.deviceId && (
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
