package app.avoska.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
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

/**
 * Creates the folder of [offer] under [dataRoot], or adds the offering computer to a folder that
 * others share. [read] reads Syncthing's config without the folders being removed.
 */
internal fun addFolderShare(api: RestApi, offer: FolderOffer, dataRoot: File, password: String?, read: () -> ConfigSnapshot) {
    var before = read()
    before.folders.firstOrNull { it.id == offer.folderId && needsAcceptRecovery(it, dataRoot) }?.let {
        finishFolderAccept(api, before, it)
        before = read()
    }
    val existing = before.folders.firstOrNull { it.id == offer.folderId }
    if (existing == null) {
        acceptNewFolder(api, offer, File(dataRoot, folderDirName(offer.folderId)), password)
        return
    }

    // The target share gets its password in this write. A saved pause lets recovery
    // finish the trust change if the response or the process is lost.
    val pauseForTrust = !password.isNullOrEmpty() && !existing.paused &&
        isManagedFolder(existing, dataRoot) &&
        canMarkUntrusted(before.copy(folders = before.folders - existing), offer.deviceId)
    if (pauseForTrust) savePendingFolderAccept(File(existing.path), offer.deviceId)
    writeFolderDevice(api, offer.folderId, offer.deviceId, password, pauseForTrust)
    val config = read()
    val folder = config.folders.firstOrNull { it.id == offer.folderId && offer.deviceId in it.deviceIds }
        ?: throw IOException("the accepted folder is missing from the config")
    if (folder.paused && isManagedFolder(folder, dataRoot)) {
        finishFolderAccept(api, config, folder)
    } else {
        reconcileAcceptedFolderTrust(api, config, folder, offer.deviceId)
    }
}

/**
 * Shares [folderId] with [deviceId], with [password] in the same write. The device's trust is
 * left as it is, as in stock Syncthing: a password on the folder's device entry is enough to
 * receive from a device that holds the folder encrypted. [writing] runs before the write, if one is needed.
 */
internal fun writeFolderDevice(
    api: RestApi,
    folderId: String,
    deviceId: String,
    password: String?,
    pauseForTrust: Boolean = false,
    requireExistingShare: Boolean = false,
    writing: () -> Unit = {},
): Boolean {
    val folder = api.get("rest", "config", "folders", folderId)
    val patch = folderDevicesPatch(folder, deviceId, password, requireExistingShare)
    val changed = patch["devices"] != folder.jsonObject["devices"]
    if (!changed && !pauseForTrust) return false
    val body = if (pauseForTrust) JsonObject(patch + ("paused" to JsonPrimitive(true))) else patch
    writing()
    api.patch("rest", "config", "folders", folderId, body = body)
    return true
}

internal fun needsAcceptRecovery(folder: ConfigFolder, dataRoot: File): Boolean =
    isManagedFolder(folder, dataRoot) && (folder.paused || hasPendingFolderAccept(folder))

internal fun isManagedFolder(folder: ConfigFolder, dataRoot: File): Boolean =
    File(folder.path).absoluteFile.parentFile == dataRoot.absoluteFile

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

internal fun prepareFolderDir(dir: File) {
    File(dir, ".stfolder").mkdirs()
    File(dir, ".stignore").writeText("*\n")
}

/** Whether an accept of [folder] from [deviceId] was interrupted between its write and the end of its setup. */
internal fun isAcceptInterrupted(folder: ConfigFolder, deviceId: String): Boolean =
    pendingAcceptFile(File(folder.path)).let { it.exists() && it.readText() == deviceId }

/**
 * Accepts a [folder] already shared with the offering computer. The share and the computer's trust
 * stay as configured; an [interrupted] accept of this share finishes its own setup.
 */
internal fun acceptExistingShare(api: RestApi, config: ConfigSnapshot, folder: ConfigFolder, interrupted: Boolean) {
    if (interrupted) finishFolderAccept(api, config, folder)
    // Changes nothing: it saves a share whose earlier write reached the running config but not the disk.
    else api.patch("rest", "config", "folders", folder.id, body = JsonObject(emptyMap()))
}

/**
 * Whether a manual accept of [offer] with [password] can create a share, by Syncthing's [config]
 * and [pending] offers: the computer offers the folder now, keeps the phone's copy readable, and
 * the offer takes a password exactly when one comes.
 */
internal fun newShareAllowed(config: ConfigSnapshot, pending: List<FolderOffer>, offer: FolderOffer, password: String?): Boolean {
    val device = config.devices.firstOrNull { it.id == offer.deviceId } ?: return false
    val current = pending.firstOrNull { it.folderId == offer.folderId && it.deviceId == offer.deviceId } ?: return false
    val needsPassword = current.remoteEncrypted || device.untrusted
    return !current.receiveEncrypted && needsPassword == !password.isNullOrEmpty()
}

/** The folders the phone may have before an offer that adds one more is no longer accepted by itself. */
const val AUTOMATIC_FOLDER_LIMIT = 64

/**
 * Why [offer] is asked, or null when nothing speaks against accepting it without a question: the
 * rule of the engine, the screens and the demo. [inUse]: whether the phone's folder of this ID is
 * in use, null when there is none; [folders]: how many the phone has.
 */
internal fun askedBecause(offer: FolderOffer, untrusted: Boolean, removed: Set<String>, inUse: Boolean?, folders: Int): String? = when {
    untrusted -> "the computer is untrusted"
    offer.remoteEncrypted -> "the computer holds the folder encrypted"
    offer.receiveEncrypted -> "the computer would store the phone's copy encrypted"
    offer.folderId in removed -> "the folder was removed before"
    // The join adds the computer's files to a list the user already keeps files of.
    inUse == true -> "the folder is in use"
    inUse == null && folders >= AUTOMATIC_FOLDER_LIMIT -> "the phone has $AUTOMATIC_FOLDER_LIMIT folders"
    else -> null
}

/**
 * Whether [offer] may be accepted without a question ([askedBecause]), by Syncthing's [config], [pending] offers
 * and [connected] computers. The caller vouches that the user set up the computer.
 */
internal fun automaticAcceptAllowed(
    config: ConfigSnapshot,
    pending: List<FolderOffer>,
    connected: Set<String>,
    offer: FolderOffer,
    removed: Set<String>,
    dataRoot: File,
    inUse: (String) -> Boolean,
): Boolean {
    val device = config.devices.firstOrNull { it.id == offer.deviceId } ?: return false
    if (offer.deviceId !in connected) return false
    // The same folder and computer, with the label and flags the user could see.
    if (offer !in pending) return false
    val folder = config.folders.firstOrNull { it.id == offer.folderId }
    if (folder != null && !isManagedFolder(folder, dataRoot)) return false
    return askedBecause(offer, device.untrusted, removed, folder?.let { inUse(it.id) }, config.folders.size) == null
}
