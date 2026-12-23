package app.avoska.ui

import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.DiagnosticRedactor
import app.avoska.diagnostics.DiagnosticText
import app.avoska.diagnostics.DiagnosticText.field
import app.avoska.engine.EngineStatus
import app.avoska.engine.NetworkServers
import app.avoska.Setup
import app.avoska.engine.Connection
import app.avoska.engine.Device

/** Navigation events under the `AvoskaUi` tag, which View log leaves out. Device IDs appear as their first 7 characters. */
internal object UiLog {
    private const val TAG = "AvoskaUi"

    fun info(message: String) = DiagnosticLog.record(TAG, message)

    fun shortId(deviceId: String): String = DiagnosticText.shortId(deviceId)

    /** [stack] without folder paths or full device IDs. */
    fun stack(stack: List<Screen>): String = stack.joinToString(" > ") { screen ->
        val name = when (screen) {
            is Screen.Files -> if (screen.fromStorage) "on-device" else "files"
            is Screen.FolderPassword -> "folder-password(${shortId(screen.deviceId)}${if (screen.forOffer) ", offer" else ""})"
            is Screen.LicenseDetail -> "license-detail"
            is Screen.DeviceId -> "device-id"
            is Screen.NetworkServers -> "network-servers"
            else -> screen.route
        }
        if (screen.firstRun) "first-run $name" else name
    }
}

/** A computer's connection, for the log and the report. */
internal fun peerState(device: Device, connection: Connection): String = when {
    device.connected -> "connected"
    device.awaitingApproval -> "awaiting approval"
    connection == Connection.Connecting -> "connecting"
    else -> "offline"
}

/** The state navigation reads, for the log: why a screen was chosen. */
internal fun UiLog.state(status: EngineStatus, setup: Setup?, servers: NetworkServers = NetworkServers()): String {
    val computers = status.devices.joinToString(", ") { device ->
        val state = peerState(device, status.connection)
        val seen = device.lastSeen?.let { " last seen $it" }.orEmpty()
        "${shortId(device.id)} $state$seen"
    }
    val redactor by lazy { DiagnosticRedactor.forState(servers, status) }
    val offers = status.pendingOffers.joinToString(", ") { "${field(redactor.label(it.folderId))} from ${shortId(it.deviceId)}" }
    val nav = status.navState(setup)
    val setupState = setup?.let { ", setup of ${it.computers.joinToString(", ", transform = ::shortId)}${if (it.filesOpened) " in files" else ""}" }.orEmpty()
    return "computers=${status.devices.size} [$computers], offers=${status.pendingOffers.size} [$offers], " +
        "folders=${status.folders.size}, config=${if (nav.live) "live" else status.listSource.name.lowercase()}, " +
        "offers ${if (nav.offersRead) "read" else "not read"}, connection=${status.connection::class.simpleName?.lowercase()}$setupState"
}

/** What pairing changed between [before] and [after]. The engine logs the connections. */
internal fun peerChanges(before: EngineStatus, after: EngineStatus, servers: NetworkServers = NetworkServers()): List<String> {
    val changes = mutableListOf<String>()
    val configuredBefore = before.devices.map { it.id }.toSet()
    val configuredAfter = after.devices.map { it.id }.toSet()
    (configuredAfter - configuredBefore).forEach { changes += "Computer ${field(UiLog.shortId(it))} added" }
    (configuredBefore - configuredAfter).forEach { changes += "Computer ${field(UiLog.shortId(it))} removed" }
    val offersBefore = before.pendingOffers.map { it.folderId to it.deviceId }.toSet()
    val offersAfter = after.pendingOffers.map { it.folderId to it.deviceId }.toSet()
    val redactor by lazy { DiagnosticRedactor.forState(servers, before, after) }
    (offersAfter - offersBefore).forEach { (folder, device) ->
        changes += "Folder ${field(redactor.label(folder))} offered by ${field(UiLog.shortId(device))}"
    }
    (offersBefore - offersAfter).forEach { (folder, device) ->
        changes += "Offer of folder ${field(redactor.label(folder))} from ${field(UiLog.shortId(device))} ended"
    }
    return changes
}
