package app.avoska.ui

import android.util.Log
import app.avoska.engine.EngineStatus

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
        when (screen) {
            is Screen.Files -> if (screen.fromStorage) "on-device" else "files"
            is Screen.ConnectFolder -> "connect-folder(${shortId(screen.deviceId)})"
            is Screen.FolderPassword -> "folder-password(${shortId(screen.deviceId)}${if (screen.forOffer) ", offer" else ""})"
            is Screen.LicenseDetail -> "license-detail"
            else -> screen.route
        }
    }
}

/** What changed for configured computers and their folder offers between [before] and [after]. */
internal fun peerChanges(before: EngineStatus, after: EngineStatus): List<String> {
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
    (offersAfter - offersBefore).forEach { (folder, device) -> changes += "offer of $folder from ${UiLog.shortId(device)} appeared" }
    (offersBefore - offersAfter).forEach { (folder, device) -> changes += "offer of $folder from ${UiLog.shortId(device)} disappeared" }
    return changes
}
