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
import java.nio.file.Files

/**
 * A restore that has not finished: the document, the [secrets] of an encrypted file or Google's copy
 * of the identity, and whether the local part (settings and selection) is applied. The engine
 * installs the identity before it starts Syncthing, then adds the computers and folders once the
 * local part is applied, and clears the restore. [idInstalled]: the identity left [secrets] for the phone. Reads and writes take one lock, also between
 * the app and its backup agent, so finishing a step never removes a newer restore.
 */
class PendingRestore(private val file: File) {
    data class Pending(
        val document: BackupDocument,
        val localApplied: Boolean,
        val secrets: BackupSecrets? = null,
        val idInstalled: Boolean = false,
    )

    fun read(): Pending? = synchronized(LOCK) {
        runCatching {
            if (!file.exists() || file.length() > BackupDocument.MAX_BYTES * 2L) return null
            val root = Json.parseToJsonElement(file.readText()) as JsonObject
            val document = BackupDocument.parse(root.getValue("document")) ?: return null
            val secrets = root["secrets"]?.let { BackupSecrets.parse(it as JsonObject, document) }
            fun flag(key: String) = (root[key] as? JsonPrimitive)?.booleanOrNull == true
            Pending(document, flag("local"), secrets, flag("idInstalled"))
        }.getOrNull()
    }

    fun exists(): Boolean = file.exists()

    /** Certainly no restore; false also when that cannot be told. */
    fun isAbsent(): Boolean = Files.notExists(file.toPath())

    fun write(document: BackupDocument, localApplied: Boolean, secrets: BackupSecrets? = null) =
        write(Pending(document, localApplied, secrets))

    private fun write(restore: Pending) = synchronized(LOCK) {
        writeAtomicJson(file, buildJsonObject {
            put("local", restore.localApplied)
            put("document", restore.document.toJson())
            restore.secrets?.let { put("secrets", it.toJson()) }
            if (restore.idInstalled) put("idInstalled", true)
        })
    }

    /** The local part of [document] is applied; a restore saved meanwhile stays as it is. */
    fun localApplied(document: BackupDocument) = synchronized(LOCK) {
        read()?.takeIf { it.document == document }?.let { write(it.copy(localApplied = true)) }
    }

    /** [identity] is [installed] or refused; a restore saved meanwhile with another one stays as it is. */
    fun identityDone(identity: DeviceIdentity, installed: Boolean) = synchronized(LOCK) {
        read()?.takeIf { it.secrets?.identity == identity }?.let { restore ->
            val rest = restore.secrets?.copy(identity = null)?.takeIf { it.passwordFolders.isNotEmpty() }
            write(restore.copy(secrets = rest, idInstalled = installed))
        }
    }

    fun clear() = synchronized(LOCK) {
        file.delete()
        // What a write cut short left; it can hold secrets.
        File(file.path + ".tmp").delete()
        Unit
    }

    /** Clears the restore only while it is still [applied]; a restore saved meanwhile stays. */
    fun clearIf(applied: Pending): Boolean = synchronized(LOCK) { (read() == applied).also { if (it) clear() } }

    private companion object {
        val LOCK = Any()
    }
}

/**
 * Applies the local part of [document]: replaces the settings and restores the selection of each
 * folder the phone does not have ([hasFolder]), or of every folder while its own selection is lost,
 * those of [secrets] included. Without a [cache] file,
 * it seeds one with the computers and folders, so the app opens on Files before Syncthing adds
 * them. The restore notice then shows if a computer has to accept the phone: with a new ID each one
 * the document adds ([hasComputer]), with the previous one ([keepsId]) those the phone had before
 * ([hadComputers]), which know it under the ID it gives up. Returns whether it shows.
 */
internal fun applyLocalRestore(
    document: BackupDocument,
    settings: AppSettings,
    selection: SelectionStore,
    hasFolder: (String) -> Boolean,
    hasComputer: (String) -> Boolean,
    cache: StatusCache? = null,
    secrets: BackupSecrets? = null,
    keepsId: Boolean = secrets?.identity != null,
    hadComputers: Boolean = false,
): Boolean {
    settings.restore(document.settings)
    val keeps = document.folders.associate { it.id to it.keep } + secrets?.passwordFolders.orEmpty().associate { it.id to it.keep }
    for ((id, keep) in keeps) {
        if (!hasFolder(id) || selection.lost.value) selection.restore(id, keep)
    }
    if (cache != null && cache.load() == null) {
        runCatching {
            cache.save(CachedStatus(
                thisDeviceId = "",
                devices = document.computers.map { Device(it.id, it.name.ifBlank { null }, connected = false, untrusted = it.untrusted) },
                folders = document.folders.map { SharedFolder(it.id, it.label, it.computers.size, deviceIds = it.computers) },
            ))
        }
    }
    // Your computers says it for the computers a setup waits for.
    val inSetup = settings.preferences.value.setup?.unseen.orEmpty()
    val notice = if (keepsId) hadComputers else document.computers.any { !hasComputer(it.id) && it.id !in inSetup }
    if (notice) settings.setRestoreNotice(true)
    return notice
}
