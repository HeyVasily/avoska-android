package app.avoska.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

private fun pendingAcceptFile(dir: File) = File(dir, ".stfolder/avoska-pending-accept")

internal fun hasPendingFolderAccept(folder: ConfigFolder): Boolean = pendingAcceptFile(File(folder.path)).exists()

/** Records which peer to reconcile before sending a write that can leave the folder paused. */
internal fun savePendingFolderAccept(dir: File, deviceId: String) {
    val pending = pendingAcceptFile(dir)
    val tmp = File(pending.parentFile, "${pending.name}.tmp")
    FileOutputStream(tmp).use { out ->
        out.write(deviceId.toByteArray(Charsets.UTF_8))
        out.fd.sync()
    }
    if (!tmp.renameTo(pending)) throw IOException("could not save the pending folder accept")
}

internal fun acceptNewFolder(
    api: RestApi,
    offer: FolderOffer,
    dir: File,
    password: String?,
) {
    val defaults = api.get("rest", "config", "defaults", "folder")
    prepareFolderDir(dir)
    savePendingFolderAccept(dir, offer.deviceId)
    val putError = try {
        api.put("rest", "config", "folders", offer.folderId, body = newFolderConfig(defaults, offer, dir.absolutePath, password))
        null
    } catch (e: IOException) {
        // The server can apply the write before the response reaches us.
        e
    }

    val config = parseConfig(api.get("rest", "config"))
    val folder = config.folders.firstOrNull {
        it.id == offer.folderId && it.paused && File(it.path).absoluteFile == dir.absoluteFile &&
            offer.deviceId in it.deviceIds && (password == null || offer.deviceId in it.passwordDevices)
    } ?: throw (putError ?: IOException("the accepted folder is missing from the config"))
    finishFolderAccept(api, config, folder)
}

/** Reconciles trust from a committed accept, then finishes the folder setup. */
internal fun finishFolderAccept(api: RestApi, config: ConfigSnapshot, folder: ConfigFolder) {
    val dir = File(folder.path)
    val pending = pendingAcceptFile(dir)
    val deviceId = pending.takeIf { it.exists() }?.readText()
    if (deviceId != null) {
        if (!folder.paused) setFolderPaused(api, folder.id, true)
        reconcileAcceptedFolderTrust(api, config, folder, deviceId)
    }
    prepareFolderDir(dir)
    api.post(
        "rest", "db", "ignores",
        query = mapOf("folder" to folder.id),
        body = buildJsonObject { put("ignore", JsonArray(listOf(JsonPrimitive("*")))) },
    )
    try {
        // A successful unpause saves the entire config, including any trust change already in memory.
        setFolderPaused(api, folder.id, false)
        if (deviceId != null && !pending.delete()) throw IOException("could not clear the pending folder accept")
    } catch (e: IOException) {
        // A failed save can still unpause the live folder. Restore its pause and retry with the marker.
        try {
            setFolderPaused(api, folder.id, true)
        } catch (pauseError: IOException) {
            e.addSuppressed(pauseError)
        }
        throw e
    }
}

private fun setFolderPaused(api: RestApi, id: String, paused: Boolean) {
    api.patch("rest", "config", "folders", id, body = buildJsonObject { put("paused", paused) })
}

internal fun reconcileAcceptedFolderTrust(api: RestApi, config: ConfigSnapshot, folder: ConfigFolder, deviceId: String) {
    // Syncthing unshares folders without a password when a device becomes untrusted.
    if (deviceId in folder.passwordDevices && canMarkUntrusted(config, deviceId)) {
        api.patch("rest", "config", "devices", deviceId, body = untrustedDevicePatch())
    }
}

private fun prepareFolderDir(dir: File) {
    File(dir, ".stfolder").mkdirs()
    File(dir, ".stignore").writeText("*\n")
}

/**
 * Whether a manual accept of [offer] with [password] still matches Syncthing's [config] and
 * [pending] offers. A new share needs the computer's current offer of the folder: one that keeps
 * the phone's copy readable and takes a password exactly when one comes. An existing share of the
 * computer is accepted again only to finish an [unfinished] accept or when it already has the same
 * password state, so a stale form cannot change its password or the computer's trust.
 */
internal fun manualAcceptAllowed(
    config: ConfigSnapshot,
    pending: List<FolderOffer>,
    offer: FolderOffer,
    password: String?,
    unfinished: (ConfigFolder) -> Boolean = { false },
): Boolean {
    val device = config.devices.firstOrNull { it.id == offer.deviceId } ?: return false
    val withPassword = !password.isNullOrEmpty()
    config.folders.firstOrNull { it.id == offer.folderId && offer.deviceId in it.deviceIds }?.let { share ->
        return unfinished(share) || (offer.deviceId in share.passwordDevices) == withPassword
    }
    val current = pending.firstOrNull { it.folderId == offer.folderId && it.deviceId == offer.deviceId } ?: return false
    val needsPassword = current.remoteEncrypted || device.untrusted
    return !current.receiveEncrypted && needsPassword == withPassword
}
