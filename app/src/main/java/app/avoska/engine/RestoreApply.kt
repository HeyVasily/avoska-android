package app.avoska.engine

import app.avoska.backup.BackupDocument
import app.avoska.backup.PasswordFolder
import app.avoska.backup.PendingRestore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.IOException

internal data class RestoreResult(val computers: Int, val folders: Int, val passwords: Boolean = false)

/**
 * Adds the computers and folders of the pending restore whose local part is applied, and whose
 * identity the engine has installed, then clears it unless a newer restore was saved meanwhile.
 * Null when nothing waits; a failure throws and keeps it.
 */
internal fun restorePending(api: RestApi, pending: PendingRestore, ownId: String, dataRoot: File, skip: Set<String>): RestoreResult? {
    val restore = pending.read()?.takeIf { it.localApplied && it.secrets?.identity == null } ?: return null
    val result = applyRestore(api, restore.document, ownId, dataRoot, skip, restore.secrets?.passwordFolders.orEmpty())
    pending.clearIf(restore)
    return result
}

/**
 * Adds the computers and folders of [document] that Syncthing's config does not have, and changes
 * nothing it has: an existing computer, folder or share stays as it is. [ownId] and the folders in
 * [skip] (being removed) are left out. A folder goes in as an accepted one does: paused, ignores
 * `*`, then unpaused, so it downloads nothing; an interrupted one is finished by the accept
 * recovery. The shares of [passwordFolders] go in after those, as accepts with a password, also into
 * a folder the phone has; a share it has keeps its own password. Repeating it after a failure or a
 * completed run adds only what is still missing.
 */
internal fun applyRestore(
    api: RestApi,
    document: BackupDocument,
    ownId: String,
    dataRoot: File,
    skip: Set<String>,
    passwordFolders: List<PasswordFolder> = emptyList(),
): RestoreResult {
    var config = parseConfig(api.get("rest", "config"))
    val computers = document.computers.filter { c -> c.id != ownId && config.devices.none { it.id == c.id } }
    if (computers.isNotEmpty()) {
        val defaults = api.get("rest", "config", "defaults", "device")
        for (c in computers) {
            val device = JsonObject(newDeviceConfig(defaults, c.id) + mapOf("name" to JsonPrimitive(c.name), "untrusted" to JsonPrimitive(c.untrusted)))
            api.put("rest", "config", "devices", c.id, body = device)
        }
        config = parseConfig(api.get("rest", "config"))
    }
    val known = config.devices.map { it.id }.toSet() - ownId
    // An untrusted computer gets a folder only with its password.
    val trusted = known - config.devices.filter { it.untrusted }.map { it.id }.toSet()
    val folders = document.folders
        .filter { f -> f.id !in skip && config.folders.none { it.id == f.id } }
        .map { it to it.computers.filter(trusted::contains) }
        .filter { (_, shared) -> shared.isNotEmpty() }
    if (folders.isNotEmpty()) {
        val defaults = api.get("rest", "config", "defaults", "folder")
        for ((f, shared) in folders) {
            val dir = File(dataRoot, folderDirName(f.id))
            prepareFolderDir(dir)
            api.put("rest", "config", "folders", f.id, body = newFolderConfig(defaults, f.id, f.label, dir.absolutePath, shared))
            val written = parseConfig(api.get("rest", "config"))
            val folder = written.folders.firstOrNull { it.id == f.id }
                ?: throw IOException("the restored folder is missing from the config")
            finishFolderAccept(api, written, folder)
        }
    }
    var added = folders.size
    fun current() = parseConfig(api.get("rest", "config")).let { c -> c.copy(folders = c.folders.filterNot { it.id in skip }) }
    for (f in passwordFolders.filter { it.id !in skip }) for (share in f.shares.filter { it.computer in known }) {
        val existing = current().folders.firstOrNull { it.id == f.id }
        if (existing != null && share.computer in existing.deviceIds) continue
        addFolderShare(api, FolderOffer(f.id, f.label, share.computer), dataRoot, share.password, ::current)
        if (existing == null) added++
    }
    return RestoreResult(computers.size, added, passwordFolders.isNotEmpty())
}
