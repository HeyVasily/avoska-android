package app.avoska.ui

import app.avoska.Setup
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
    /** The user sets up computers and has not gone on to Files: Your computers is the home screen. */
    val setupHome: Boolean = false,
)

internal fun EngineStatus.navState(setup: Setup? = null) = NavState(
    devices = devices,
    offers = pendingOffers,
    folders = folders,
    // The engine reads the configuration together with the offers.
    live = listSource == ListSource.LIVE || offersRead,
    offersRead = offersRead,
    removing = removingFolders,
    setupHome = setup?.filesOpened == false,
)

/** The folder the user picked on the password form [screen], which its key does not hold. */
internal data class PasswordSelection(val screen: Screen.FolderPassword, val folderId: String)

/** What the user did on open forms, which the screen keys do not hold. */
internal data class FormInputs(
    val selection: PasswordSelection? = null,
    /** Password forms that submitted: their accept decides what follows, not the offer list. */
    val submitted: Set<Screen.FolderPassword> = emptySet(),
)

fun startStack(status: EngineStatus, setup: Setup? = null): List<Screen> = reconcileStack(emptyList(), status, setup)

internal fun reconcileStack(
    stack: List<Screen>,
    status: EngineStatus,
    setup: Setup? = null,
    inputs: FormInputs = FormInputs(),
): List<Screen> = reduceStack(stack, status.navState(setup), inputs)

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
 * The bottom screen follows the state: Your computers without a folder and until the user leaves
 * an open setup for Files; otherwise Files, or the folder list for several folders.
 *
 * Every other screen of [stack] stays, in order, while the state still supports it:
 * - The screens opened from Your computers ([Screen.firstRun]) while it is below them, the password
 *   form also only while its offer is there or, once it submitted, its folder.
 * - Files and the storage list while their folder exists. Until the live configuration is read, a
 *   folder or computer missing from the cache counts as there, except a folder being removed on
 *   this device.
 * - Your computers, Settings and the rest always.
 */
internal fun reduceStack(stack: List<Screen>, state: NavState, inputs: FormInputs = FormInputs()): List<Screen> {
    val ids = state.folders.map { it.id }.toSet()
    val computersHome = ids.isEmpty() || state.setupHome
    // As the bottom screen it gives way to the one the state calls for. When it becomes the home
    // screen while open above Files, it stays on the screen and what was below it goes.
    val openAt = stack.lastIndexOf(Screen.Computers)
    val above = if (openAt == 0 || (openAt > 0 && computersHome)) stack.drop(openAt + 1) else stack
    val fromComputers = if (computersHome) above.toSet() else above.dropWhile { it != Screen.Computers }.toSet()
    val kept = above.filter { screen ->
        (!screen.firstRun || screen in fromComputers) && when (screen) {
            is Screen.FolderPassword -> passwordFormValid(screen, state, inputs)
            // A startup cache can lack a folder: only the live configuration or a running removal shows it gone.
            is Screen.Files -> screen.folderId in ids || (!state.live && screen.folderId !in state.removing)
            Screen.StorageFolders, is Screen.Search -> ids.isNotEmpty() || (!state.live && state.removing.isEmpty())
            Screen.Folders -> !computersHome
            else -> true
        }
    }.distinct()
    if (computersHome) return listOf(Screen.Computers) + kept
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
