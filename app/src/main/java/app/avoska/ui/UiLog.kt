package app.avoska.ui

import android.util.Log
import app.avoska.diagnostics.DiagnosticRedactor
import app.avoska.engine.EngineStatus
import app.avoska.engine.NetworkServers
import app.avoska.ui.pairing.peerState

/** Navigation and pairing events under the `AvoskaUi` tag. Device IDs appear as their first 7 characters. */
internal object UiLog {
    private const val TAG = "AvoskaUi"

    fun info(message: String) {
        // JVM unit tests run without Android's Log.
        runCatching { Log.i(TAG, message) }
    }

    fun shortId(deviceId: String): String = deviceId.take(7)

    /** [stack] without folder paths or full device IDs. */
    fun stack(stack: List<Screen>): String = stack.joinToString(" > ") { screen ->
        val name = when (screen) {
            is Screen.Files -> if (screen.fromStorage) "on-device" else "files"
            is Screen.ConnectFolder -> "connect-folder(${shortId(screen.deviceId)})"
            is Screen.FolderPassword -> "folder-password(${shortId(screen.deviceId)}${if (screen.forOffer) ", offer" else ""})"
            is Screen.LicenseDetail -> "license-detail"
            is Screen.AddDevice -> "add-device"
            is Screen.DeviceId -> "device-id"
            is Screen.NetworkServers -> "network-servers"
            else -> screen.route
        }
        if (screen.firstRun && screen != Screen.Computers) "first-run $name" else name
    }
}

/** The state navigation reads, for the log: why a screen was chosen. */
internal fun UiLog.state(status: EngineStatus, servers: NetworkServers = NetworkServers()): String {
    val computers = status.devices.joinToString(", ") { device ->
        val state = peerState(device, status.connection).name.lowercase()
        val seen = device.lastSeen?.let { " last seen $it" }.orEmpty()
        "${shortId(device.id)} $state$seen"
    }
    val redactor by lazy { DiagnosticRedactor.forState(servers, status) }
    val offers = status.pendingOffers.joinToString(", ") { "${redactor.label(it.folderId)} from ${shortId(it.deviceId)}" }
    val nav = status.navState()
    return "computers=${status.devices.size} [$computers], offers=${status.pendingOffers.size} [$offers], " +
        "folders=${status.folders.size}, config=${if (nav.live) "live" else status.listSource.name.lowercase()}, " +
        "offers ${if (nav.offersRead) "read" else "not read"}, connection=${status.connection::class.simpleName?.lowercase()}"
}

/** What changed for configured computers and their folder offers between [before] and [after]. */
internal fun peerChanges(before: EngineStatus, after: EngineStatus, servers: NetworkServers = NetworkServers()): List<String> {
    val changes = mutableListOf<String>()
    val configuredBefore = before.devices.map { it.id }.toSet()
    val configuredAfter = after.devices.map { it.id }.toSet()
    (configuredAfter - configuredBefore).forEach { changes += "computer ${UiLog.shortId(it)} configured" }
    (configuredBefore - configuredAfter).forEach { changes += "computer ${UiLog.shortId(it)} removed" }
    val wasConnected = before.devices.filter { it.connected }.map { it.id }.toSet()
    val isConnected = after.devices.filter { it.connected }.map { it.id }.toSet()
    (isConnected - wasConnected).forEach { changes += "computer ${UiLog.shortId(it)} connected" }
    (wasConnected - isConnected).forEach { changes += "computer ${UiLog.shortId(it)} disconnected" }
    val offersBefore = before.pendingOffers.map { it.folderId to it.deviceId }.toSet()
    val offersAfter = after.pendingOffers.map { it.folderId to it.deviceId }.toSet()
    val redactor by lazy { DiagnosticRedactor.forState(servers, before, after) }
    (offersAfter - offersBefore).forEach { (folder, device) ->
        changes += "offer of ${redactor.label(folder)} from ${UiLog.shortId(device)} appeared"
    }
    (offersBefore - offersAfter).forEach { (folder, device) ->
        changes += "offer of ${redactor.label(folder)} from ${UiLog.shortId(device)} disappeared"
    }
    return changes
}
