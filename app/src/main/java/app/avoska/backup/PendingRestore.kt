package app.avoska.backup

import app.avoska.AppSettings
import app.avoska.engine.CachedStatus
import app.avoska.engine.Device
import app.avoska.engine.SelectionStore
import app.avoska.engine.SharedFolder
import app.avoska.engine.StatusCache
import app.avoska.engine.writeAtomicJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * A restore or import that has not finished: the document, and whether its local part (settings
 * and selection) is applied. The engine adds its computers and folders once it is, then clears it.
 * Reads and writes take one lock, so a clear never removes a newer restore.
 */
class PendingRestore(private val file: File) {
    data class Pending(val document: BackupDocument, val localApplied: Boolean)

    @Synchronized
    fun read(): Pending? = runCatching {
        if (!file.exists() || file.length() > BackupDocument.MAX_BYTES * 2L) return null
        val root = Json.parseToJsonElement(file.readText()) as JsonObject
        val document = BackupDocument.parse(root.getValue("document")) ?: return null
        Pending(document, (root["local"] as? JsonPrimitive)?.booleanOrNull == true)
    }.getOrNull()

    fun exists(): Boolean = file.exists()

    @Synchronized
    fun write(document: BackupDocument, localApplied: Boolean) = writeAtomicJson(file, buildJsonObject {
        put("local", localApplied)
        put("document", document.toJson())
    })

    @Synchronized
    fun clear() {
        file.delete()
    }

    /** Clears the restore only while it is still [applied]; a restore saved meanwhile stays. */
    @Synchronized
    fun clearIf(applied: Pending): Boolean = (read() == applied).also { if (it) file.delete() }
}

/**
 * Applies the local part of [document]: replaces the settings and restores the selection of each
 * folder the phone does not have ([hasFolder]). Without a [cache] file, it seeds one with the
 * computers and folders, so the app opens on Files before Syncthing adds them. Returns whether
 * the document adds a computer the phone does not have ([hasComputer]); the restore notice then shows.
 */
internal fun applyLocalRestore(
    document: BackupDocument,
    settings: AppSettings,
    selection: SelectionStore,
    hasFolder: (String) -> Boolean,
    hasComputer: (String) -> Boolean,
    cache: StatusCache? = null,
): Boolean {
    settings.restore(document.settings)
    for (folder in document.folders) {
        if (!hasFolder(folder.id)) selection.restore(folder.id, folder.keep)
    }
    if (cache != null && cache.load() == null) {
        runCatching {
            cache.save(CachedStatus(
                thisDeviceId = "",
                devices = document.computers.map { Device(it.id, it.name.ifBlank { null }, connected = false) },
                folders = document.folders.map { SharedFolder(it.id, it.label, it.computers.size, deviceIds = it.computers) },
            ))
        }
    }
    val added = document.computers.any { !hasComputer(it.id) }
    if (added) settings.setRestoreNotice(true)
    return added
}
