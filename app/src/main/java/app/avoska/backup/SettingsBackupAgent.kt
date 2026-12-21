package app.avoska.backup

import android.app.backup.BackupAgent
import android.app.backup.BackupDataInput
import android.app.backup.BackupDataOutput
import android.os.ParcelFileDescriptor
import android.util.Log
import app.avoska.DebugHooks
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Android's key-value backup of the settings document: one gzipped entity. Backup is the only
 * writer of Google's copy, and writes only while Android encrypts it on the device (or moves it
 * straight to a new phone). Restore only saves the document as a pending restore; the app applies
 * it at its next start.
 */
class SettingsBackupAgent : BackupAgent() {
    override fun onBackup(oldState: ParcelFileDescriptor?, data: BackupDataOutput, newState: ParcelFileDescriptor) {
        val source = BackupSource(filesDir)
        val flags = data.transportFlags
        val encrypted = flags and FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED != 0 ||
            DebugHooks.fakeBackupEncryption && flags and FAKE_ENCRYPTION != 0
        val transfer = flags and FLAG_DEVICE_TO_DEVICE_TRANSFER != 0
        // A transfer to a new phone always carries the whole document, whatever the last state says.
        val old = oldState?.takeUnless { transfer }
            ?.let { runCatching { FileInputStream(it.fileDescriptor).readBytes().toString(Charsets.UTF_8) }.getOrNull() }.orEmpty()
        val enabled = source.enabled()
        val step = backupStep(enabled, transportProtected(encrypted, transfer), old, source::read)
        when (step) {
            BackupStep.Delete -> data.writeEntityHeader(KEY, -1)
            is BackupStep.Write -> {
                val packed = gzip(step.document)
                data.writeEntityHeader(KEY, packed.size)
                data.writeEntityData(packed, packed.size)
            }
            is BackupStep.Keep -> Unit
        }
        FileOutputStream(newState.fileDescriptor).use { it.write(step.state.toByteArray(Charsets.UTF_8)) }
        Log.i(TAG, "backup: ${step::class.simpleName}, flags $flags")
        val record = BackupRecord(File(filesDir, RECORD_FILE))
        nextRecord(record.read(), enabled, step, encrypted, transfer, System.currentTimeMillis())?.let(record::record)
    }

    override fun onRestore(data: BackupDataInput, appVersionCode: Int, newState: ParcelFileDescriptor) {
        while (data.readNextHeader()) {
            if (data.key != KEY || data.dataSize <= 0 || data.dataSize > BackupDocument.MAX_BYTES) {
                data.skipEntityData()
                continue
            }
            val packed = ByteArray(data.dataSize)
            data.readEntityData(packed, 0, packed.size)
            val document = runCatching { gunzip(packed) }.getOrNull()?.let(BackupDocument::decode)
            if (document == null) {
                Log.w(TAG, "restore: the backup is not valid")
                continue
            }
            runCatching { BackupSource(filesDir).pending.write(document, localApplied = false) }
                .onFailure { Log.w(TAG, "restore: not saved", it) }
        }
    }

    private companion object {
        const val TAG = "AvoskaBackup"
        const val KEY = "settings"

        /**
         * BackupAgent.FLAG_FAKE_CLIENT_SIDE_ENCRYPTION_ENABLED (hidden): Android's local test
         * transport sets it in place of the real flag when told to fake encryption.
         */
        const val FAKE_ENCRYPTION = 1 shl 31

        fun gzip(bytes: ByteArray): ByteArray =
            ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

        /** At most [BackupDocument.MAX_BYTES] unpacked; a larger document is not valid anyway. */
        fun gunzip(bytes: ByteArray): ByteArray = GZIPInputStream(bytes.inputStream()).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                if (out.size() > BackupDocument.MAX_BYTES) break
            }
            out.toByteArray()
        }
    }
}

/** Where the outcome of backup runs is kept, beside the settings. */
internal const val RECORD_FILE = "backup-record.properties"
