package app.avoska.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException

internal fun acceptNewFolder(
    api: RestApi,
    offer: FolderOffer,
    dir: File,
    password: String?,
    passwordSaved: (String) -> Unit,
) {
    val defaults = api.get("rest", "config", "defaults", "folder")
    prepareFolderDir(dir)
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
    if (password != null) passwordSaved(offer.deviceId)
    finishFolderAccept(api, config, folder)
}

/** Reconciles trust from a committed accept, then finishes the folder setup. */
internal fun finishFolderAccept(api: RestApi, config: ConfigSnapshot, folder: ConfigFolder) {
    for (deviceId in folder.passwordDevices) {
        reconcileAcceptedFolderTrust(api, config, folder, deviceId)
    }
    prepareFolderDir(File(folder.path))
    api.post(
        "rest", "db", "ignores",
        query = mapOf("folder" to folder.id),
        body = buildJsonObject { put("ignore", JsonArray(listOf(JsonPrimitive("*")))) },
    )
    api.patch("rest", "config", "folders", folder.id, body = buildJsonObject { put("paused", false) })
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
