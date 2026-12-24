package app.avoska.backup

import app.avoska.engine.SyncthingProcess
import java.io.File
import java.nio.file.Files

/**
 * The phone's identity in Syncthing's [home]: the only code in the app that reads or replaces it. One
 * lock covers the app and its backup agent, so neither sees a pair that is being replaced.
 */
class IdentityStore(private val home: File, private val restore: PendingRestore) {
    /**
     * The identity Syncthing runs with; null before its first start, and while a restore still
     * has one to install, since a kill can have left the files half replaced.
     */
    fun read(): DeviceIdentity? = synchronized(LOCK) {
        if (restore.exists() && restore.read().let { it == null || it.secrets?.identity != null }) return null
        runCatching {
            val (cert, key) = listOf("cert.pem", "key.pem").map { name ->
                File(home, name).also { require(it.length() in 1..DeviceIdentity.MAX_PEM) }.readText()
            }
            DeviceIdentity(cert, key)
        }.getOrNull()
    }

    /**
     * The phone certainly has no identity: no file of it and no pending restore. False also when that
     * cannot be told.
     */
    fun isAbsent(): Boolean = synchronized(LOCK) {
        restore.isAbsent() && listOf("cert.pem", "key.pem").all { Files.notExists(File(home, it).toPath()) }
    }

    /**
     * Installs the identity of a pending restore, if it has one; only while Syncthing is stopped.
     * [done] gets the new device ID, or null when the pair is not valid and the phone keeps its
     * own; then the restore forgets it. A failure throws and keeps it: Syncthing must not start
     * before this has run again.
     */
    internal fun installPending(process: SyncthingProcess, done: (String?) -> Unit) {
        synchronized(LOCK) {
            val identity = restore.read()?.secrets?.identity ?: return
            val id = process.identityId(identity)?.let { process.installIdentity(home, identity) }
            done(id)
            restore.identityDone(identity, installed = id != null)
        }
    }

    private companion object {
        val LOCK = Any()
    }
}
