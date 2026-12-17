package app.avoska.ui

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
    /** [devices] and [folders] are Syncthing's configuration, not the startup cache. */
    val live: Boolean = true,
    /** Syncthing's pending offers were read in this session, so [offers] lists every one. */
    val offersRead: Boolean = true,
    /** Folders being removed on this device, which are gone before the configuration shows it. */
    val removing: Set<String> = emptySet(),
)

internal fun EngineStatus.navState() = NavState(
    devices = devices,
    offers = pendingOffers,
    folders = folders,
    // The engine reads the configuration together with the offers.
    live = listSource == ListSource.LIVE || offersRead,
    offersRead = offersRead,
    removing = removingFolders,
)

/** The folder the user picked on the password form [screen], which its key does not hold. */
internal data class PasswordSelection(val screen: Screen.FolderPassword, val folderId: String)

/** What the user did on open forms, which the screen keys do not hold. */
internal data class FormInputs(
    val selection: PasswordSelection? = null,
    /** Password forms that submitted: their accept decides what follows, not the offer list. */
    val submitted: Set<Screen.FolderPassword> = emptySet(),
)

/** A computer added on the screen with route [origin]; its wait screen opens there once published. */
internal data class PendingWait(val deviceId: String, val origin: String)

/**
 * The wait of [pending] to open now, if any, and the ones still outstanding. A wait opens once the
 * configuration has its computer and its origin is on top; it ends when its origin leaves [stack].
 */
internal fun nextWait(pending: List<PendingWait>, stack: List<Screen>, devices: List<Device>): Pair<PendingWait?, List<PendingWait>> {
    val outstanding = pending.filter { wait -> stack.any { it.route == wait.origin } }
    val open = outstanding.firstOrNull { wait ->
        stack.last().route == wait.origin && devices.any { it.id == wait.deviceId }
    }
    return open to outstanding.filter { it != open }
}

fun startStack(status: EngineStatus): List<Screen> = reconcileStack(emptyList(), status)

internal fun reconcileStack(
    stack: List<Screen>,
    status: EngineStatus,
    inputs: FormInputs = FormInputs(),
): List<Screen> = reduceStack(stack, status.navState(), inputs)

/**
 * First run: the computer whose offer pairing shows, or null without a pending offer. The
 * [current] one while it offers, then a connected one, then the first. Until the offers are
 * read, the [current] one stays unless the configuration shows it removed.
 */
internal fun offeringDevice(state: NavState, current: String?): String? {
    if (!state.offersRead) return current?.takeIf { id -> !state.live || state.devices.any { it.id == id } }
    val offering = state.devices.filter { device -> state.offers.any { it.deviceId == device.id } }
    return (offering.firstOrNull { it.id == current } ?: offering.firstOrNull { it.connected } ?: offering.firstOrNull())?.id
}

/** The screen pairing shows for [state]. */
internal fun pairingHome(state: NavState, current: String?): Screen =
    offeringDevice(state, current)?.let { Screen.ConnectFolder(it, firstRun = true) }
        ?: if (state.devices.isEmpty()) Screen.AddDevice(firstRun = true) else Screen.Computers

/**
 * Whether the offer form [screen] can still accept its offer: the computer offers the folder
 * with a password, or the offer is not read yet. A form that [submitted] stays while its folder
 * is shared with the computer, so its accept can finish and open the folder.
 */
private fun offerFormValid(screen: Screen.FolderPassword, state: NavState, submitted: Boolean): Boolean {
    val device = state.devices.firstOrNull { it.id == screen.deviceId }
    if (state.live && device == null) return false
    if (submitted && state.folders.any { it.id == screen.folderId && screen.deviceId in it.deviceIds }) return true
    if (!state.offersRead) return true
    val offer = state.offers.firstOrNull { it.folderId == screen.folderId && it.deviceId == screen.deviceId } ?: return false
    return !offer.receiveEncrypted && (offer.remoteEncrypted || device?.untrusted == true)
}

/** Whether the folder password form [screen] has a folder of its computer to edit. */
private fun passwordFormValid(screen: Screen.FolderPassword, state: NavState, inputs: FormInputs): Boolean {
    if (screen.forOffer) return offerFormValid(screen, state, screen in inputs.submitted)
    if (!state.live) return true
    if (state.devices.none { it.id == screen.deviceId }) return false
    val shared = state.folders.filter { screen.deviceId in it.deviceIds }.map { it.id }
    val selected = inputs.selection?.takeIf { it.screen == screen }?.folderId
    return if (screen.folderId.isEmpty()) shared.isNotEmpty() else screen.folderId in shared || selected in shared
}

/**
 * The back stack [state] calls for, given the user's [stack]. It is applied on start, on restore,
 * after every navigation and on every change of [state], so no screen outlives its reason.
 *
 * The bottom screen follows the state:
 * - A configured folder: Files, or the folder list for several.
 * - No folder and a computer with a pending offer: that computer's wait screen, where its offer
 *   is accepted automatically when eligible.
 * - No folder, computers configured, no offer: the computers with their connection state.
 * - No folder and no computer: Add a device.
 *
 * Every other screen of [stack] stays, in order, while the state still supports it:
 * - Pairing screens ([Screen.firstRun]) only while no folder is configured: Add a device above the
 *   computers, My device ID above the computers or Add a device, and the password form of a
 *   pending offer of any configured computer. Discovery and relays stays above any bottom screen.
 * - Files and the storage list while their folder exists, a wait screen while its computer is
 *   configured, and a password form while its offer is there or, once it submitted, its folder.
 *   Until the live configuration is read, a folder or computer missing from the cache counts as
 *   there, except a folder being removed on this device.
 * - Settings and the rest always.
 */
internal fun reduceStack(stack: List<Screen>, state: NavState, inputs: FormInputs = FormInputs()): List<Screen> {
    val ids = state.folders.map { it.id }.toSet()
    val devices = state.devices.map { it.id }.toSet()
    val bottom = stack.firstOrNull()
    // A pairing bottom screen gives way to the one the state calls for.
    val above = if (bottom?.firstRun == true && bottom !is Screen.NetworkServers) stack.drop(1) else stack
    val home = if (ids.isEmpty()) pairingHome(state, (bottom as? Screen.ConnectFolder)?.takeIf { it.firstRun }?.deviceId) else null
    val kept = above.filter { screen ->
        when (screen) {
            Screen.Computers -> false
            is Screen.AddDevice -> !screen.firstRun || home == Screen.Computers
            is Screen.DeviceId -> !screen.firstRun || home == Screen.Computers || home is Screen.AddDevice
            is Screen.ConnectFolder -> !screen.firstRun && (!state.live || screen.deviceId in devices)
            is Screen.FolderPassword -> (!screen.firstRun || home != null) && passwordFormValid(screen, state, inputs)
            // A startup cache can lack a folder: only the live configuration or a running removal shows it gone.
            is Screen.Files -> screen.folderId in ids || (!state.live && screen.folderId !in state.removing)
            Screen.StorageFolders, is Screen.Search -> ids.isNotEmpty() || (!state.live && state.removing.isEmpty())
            Screen.Folders -> home == null
            else -> true
        }
    }
    if (home != null) return (listOf(home) + kept).distinct()
    val base = kept.takeWhile { it == Screen.Folders || it is Screen.Files }
    val files = base.filterIsInstance<Screen.Files>()
    val root = if (ids.size == 1) {
        // A subfolder or another folder's files, opened from a search, never become the bottom screen.
        val first = files.firstOrNull()
        val home = Screen.Files(ids.single(), fromStorage = first?.fromStorage == true)
        if (first?.folderId == home.folderId && first.dir.isEmpty()) files else listOf(home) + files
    } else listOf(Screen.Folders) + files
    return root + kept.drop(base.size)
}
