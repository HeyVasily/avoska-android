package app.avoska.ui.files

import app.avoska.Preferences
import app.avoska.engine.Connection
import app.avoska.engine.Device
import app.avoska.engine.EngineStatus
import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkWait
import app.avoska.engine.PasswordCheck
import app.avoska.engine.PhoneChange
import app.avoska.engine.SharedFolder
import app.avoska.engine.SyncFailure
import app.avoska.engine.SyncStatus
import app.avoska.engine.TransferPause

/** What keeps files from arriving or changes from leaving, for the status line, its sheet and the sync bar. */
sealed interface SyncReason {
    data object OfflineMode : SyncReason

    /** Syncthing did not start, or stopped; [serversUnreadable]: over the saved choice of servers. */
    data class EngineFailed(val serversUnreadable: Boolean) : SyncReason
    data object NoNetwork : SyncReason
    data object WaitingForWifi : SyncReason
    data object MeteredWifi : SyncReason
    data object Roaming : SyncReason
    data object LocalOnly : SyncReason
    data object NoComputers : SyncReason

    /** The phone has computers, and none of them has the folder any more. */
    data object FolderWithoutComputers : SyncReason
    data object Connecting : SyncReason

    /** The computer answered, and has not accepted the phone. */
    data class NotAccepted(val computer: Device) : SyncReason

    /** [localOnly]: without discovery servers and relays the app looks only on this network. */
    data class NotFound(val localOnly: Boolean) : SyncReason
    data class Password(val folder: SharedFolder, val computer: Device, val check: PasswordCheck) : SyncReason

    data class NotShared(val folder: SharedFolder, val computer: Device) : SyncReason
    data class FolderPaused(val folder: SharedFolder, val computer: Device) : SyncReason

    /** The user's Pause, or [stopped] Stop, holds back [pendingBytes] and [changes] from the phone. */
    data class HeldByUser(val stopped: Boolean, val pendingBytes: Long, val changes: Int) : SyncReason

    data class NoSpace(val missing: Long, val pendingBytes: Long, val freeBytes: Long) : SyncReason
    data class Failed(val failure: SyncFailure) : SyncReason

    /** [count] changes from the phone failed, [change] first. */
    data class ChangesFailed(val count: Int, val change: PhoneChange) : SyncReason
}

/** The name the user knows the computer by, or the start of its ID. */
internal val Device.shownName: String get() = name ?: id.substringBefore('-')

/** The computers that can bring [folderId]'s files; every computer without a folder of its own. */
internal fun EngineStatus.computersOf(folderId: String?): List<Device> {
    val ids = folders.firstOrNull { it.id == folderId }?.deviceIds ?: return devices
    return devices.filter { it.id in ids }
}

/**
 * The first thing that must go before anything can move, or null when nothing holds the sync back:
 * the phone's own switches, then the network, then the computers, then files. A later one often
 * cannot be judged before the earlier one is gone. For Files [folderId] is its folder; the folder
 * list has none and looks at every computer. [changes] are those from the phone.
 */
internal fun syncReason(
    status: EngineStatus,
    prefs: Preferences,
    folderId: String?,
    changes: List<PhoneChange> = emptyList(),
): SyncReason? {
    if (status.connection == Connection.Disabled) return SyncReason.OfflineMode
    if (status.connection is Connection.Failed) return SyncReason.EngineFailed(prefs.networkUnreadable)
    val run = status.shownRun
    val computers = status.computersOf(folderId)
    val online = computers.any { it.connected }
    val moving = run != null && !run.paused && !run.waitingForDevice && !run.starting
    // A download the user asked for goes over a network the setting does not allow.
    if (!(moving && status.connection is Connection.Online)) networkReason(status)?.let { return it }
    if (computers.isEmpty()) return if (status.devices.isEmpty()) SyncReason.NoComputers else SyncReason.FolderWithoutComputers
    if (!online) {
        if (status.connection == Connection.Connecting || status.settling) return SyncReason.Connecting
        computers.firstOrNull { it.awaitingApproval }?.let { return SyncReason.NotAccepted(it) }
        // Syncthing closes the connection over a folder password, so its computer never counts as connected.
        passwordReason(status, computers, folderId)?.let { return it }
        return SyncReason.NotFound(localOnly = prefs.networkServers.mode == NetworkMode.OFF)
    }
    if (folderId != null) folderReason(status, computers, folderId)?.let { return it }
    if (run != null && !run.paused) return null
    return workReason(status, run, prefs, changes)
}

private fun networkReason(status: EngineStatus): SyncReason? = when (status.changesWait) {
    null -> null
    NetworkWait.NO_NETWORK -> SyncReason.NoNetwork
    NetworkWait.LOCAL -> SyncReason.LocalOnly
    NetworkWait.WIFI -> if (status.onWifi) SyncReason.MeteredWifi else SyncReason.WaitingForWifi
    NetworkWait.NOT_ROAMING -> SyncReason.Roaming
}

/** Why [folderId] does not sync with the connected [computers]; null when one of them can serve it. */
private fun folderReason(status: EngineStatus, computers: List<Device>, folderId: String): SyncReason? {
    val connected = computers.filter { it.connected }
    val folder = status.folders.firstOrNull { it.id == folderId } ?: return null
    val serving = connected.filter { it.password == null && it.id !in folder.notSharedBy && it.id !in folder.pausedOn }
    // Syncthing answers in a moment: until then nothing says that files can come.
    if (serving.isNotEmpty()) return SyncReason.Connecting.takeIf { serving.all { it.id in folder.sharingUnknown } }
    return passwordReason(status, connected, folderId)
        ?: connected.firstOrNull { it.id in folder.notSharedBy }?.let { SyncReason.NotShared(folder, it) }
        ?: connected.firstOrNull { it.id in folder.pausedOn }?.let { SyncReason.FolderPaused(folder, it) }
}

/** Syncthing names only the computer of a refused password: without [folderId] a folder with a password is meant. */
private fun passwordReason(status: EngineStatus, computers: List<Device>, folderId: String?): SyncReason.Password? {
    val computer = computers.firstOrNull { it.password != null } ?: return null
    val shared = status.folders.filter { computer.id in it.deviceIds }
    val folder = shared.firstOrNull { it.id == folderId }
        ?: shared.firstOrNull { computer.id in it.passwordDeviceIds } ?: shared.firstOrNull() ?: return null
    return SyncReason.Password(folder, computer, checkNotNull(computer.password))
}

/** With a computer connected and nothing running: what keeps the waiting files and changes back. */
private fun workReason(status: EngineStatus, run: SyncStatus?, prefs: Preferences, changes: List<PhoneChange>): SyncReason? {
    val waits = status.hasPendingFiles || status.queuedChanges > 0
    val paused = prefs.userHold?.paused == true ||
        (run != null && run.pauseReason != TransferPause.NETWORK && run.pauseReason != TransferPause.OFFLINE)
    if (paused && (waits || run != null)) return SyncReason.HeldByUser(stopped = false, status.pendingBytes, status.queuedChanges)
    if (prefs.userHold != null && waits) return SyncReason.HeldByUser(stopped = true, status.pendingBytes, status.queuedChanges)
    val missing = if (status.hasPendingFiles) (status.spaceRequired - status.freeBytes).coerceAtLeast(0) else 0
    if (missing > 0) return SyncReason.NoSpace(missing, status.pendingBytes, status.freeBytes)
    // Without the list the app does not know what waits.
    status.failure?.takeIf { waits || it == SyncFailure.LIST_UNREAD }?.let { return SyncReason.Failed(it) }
    val failed = changes.filter { it.notSent }
    return failed.firstOrNull()?.let { SyncReason.ChangesFailed(failed.size, it) }
}
