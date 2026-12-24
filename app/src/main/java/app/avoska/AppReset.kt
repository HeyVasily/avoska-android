package app.avoska

import android.app.ActivityManager
import android.app.NotificationManager
import android.app.backup.BackupManager
import android.app.job.JobScheduler
import android.content.Context
import android.os.Process
import android.util.Log
import app.avoska.backup.ResetRecord
import java.io.File
import java.nio.file.Files

/** How a reset the user asked for went. */
enum class ResetOutcome {
    /** Android clears the data and ends the process. */
    STARTED,

    /** Android refused, and everything is as it was. */
    UNCHANGED,

    /** Android refused, and the marker could not be taken back: the next process start resets. */
    AT_NEXT_START,
}

/**
 * Reset Avoska: Android stops the app and clears its data, which it does not do in one step. A
 * [marker] outside the data that goes first therefore repeats a clear that was cut short at the next
 * process start, before anything reads the stores.
 */
internal class AppReset(private val marker: File, private val phone: Phone) {
    interface Phone {
        /** Whether this installation's data was cleared by a reset, for the backup agent; outlives the clear. */
        var wasReset: Boolean

        /** Asks Android for a backup run, which replaces the old copy. */
        fun requestBackup()

        /** Android stops the app and clears its data; false when it refuses. */
        fun clear(): Boolean

        /** Deletes the data from inside the app; throws when some of it stays. */
        fun deleteData()
    }

    /** Starts the reset; returns when it failed, or just before the process ends. */
    fun start(): ResetOutcome {
        var before = false
        val cleared = runCatching {
            before = phone.wasReset
            write(1)
            phone.wasReset = true
            phone.requestBackup()
            phone.clear()
        }.onFailure { Log.w(TAG, "not cleared: ${it.javaClass.simpleName}") }.getOrDefault(false)
        if (cleared) return ResetOutcome.STARTED
        if (!removeMarker()) return ResetOutcome.AT_NEXT_START
        runCatching { phone.wasReset = before }
        return ResetOutcome.UNCHANGED
    }

    /**
     * Finishes an interrupted reset. Android clears again for the first [PLATFORM_TRIES] tries; then the
     * app deletes its data itself and goes on as after a first install, so it never closes at every
     * start. False: Android is clearing, and this process must not go on.
     */
    fun resume(): Boolean {
        if (!marker.exists()) return true
        val text = runCatching { marker.readText() }.getOrNull()
        if (text == "") {
            marker.delete()
            return true
        }
        // A marker that cannot be read or counted up could repeat forever.
        val tries = text?.toIntOrNull() ?: PLATFORM_TRIES
        Log.i(TAG, "an interrupted reset goes on after $tries tries")
        runCatching {
            phone.wasReset = true
            phone.requestBackup()
        }.onFailure { Log.w(TAG, "the backup does not know: ${it.javaClass.simpleName}") }
        if (tries < PLATFORM_TRIES && runCatching { write(tries + 1); phone.clear() }.getOrDefault(false)) return false
        phone.deleteData()
        if (!removeMarker()) Log.w(TAG, "the marker stays: the next start resets again")
        return true
    }

    /** Deletes the marker, or empties one that cannot be deleted: an empty marker asks for nothing. */
    private fun removeMarker(): Boolean {
        if (marker.delete() || !marker.exists()) return true
        return runCatching { marker.outputStream().use { it.fd.sync() } }.isSuccess
    }

    private fun write(tries: Int) {
        val tmp = File(marker.path + ".tmp")
        tmp.outputStream().use {
            it.write(tries.toString().toByteArray())
            it.fd.sync()
        }
        check(tmp.renameTo(marker))
    }

    companion object {
        private const val TAG = "AvoskaReset"

        /** The user's own clear and one repeat. */
        const val PLATFORM_TRIES = 2

        /** Android clears device-protected storage last, so the marker goes after the app's data. */
        fun of(context: Context) =
            AppReset(File(context.createDeviceProtectedStorageContext().filesDir, "reset"), AndroidPhone(context))

        /** Finishes an interrupted reset at a process start; ends the process while Android clears. */
        fun resume(context: Context) {
            if (of(context).resume()) return
            Process.killProcess(Process.myPid())
            while (true) Thread.sleep(1000)
        }
    }
}

private class AndroidPhone(private val context: Context) : AppReset.Phone {
    override var wasReset: Boolean
        get() = ResetRecord.isSet(context)
        set(value) = ResetRecord.set(context, value)

    override fun requestBackup() = BackupManager(context).dataChanged()

    override fun clear(): Boolean = context.getSystemService(ActivityManager::class.java).clearApplicationUserData()

    override fun deleteData() {
        context.getSystemService(JobScheduler::class.java).cancelInAllNamespaces()
        context.getSystemService(NotificationManager::class.java).cancelAll()
        deleteAppData(context.dataDir)
    }
}

/** Empties the app's [data] directory. The caches' own directories stay: Android made them, for their quota. */
internal fun deleteAppData(data: File) {
    for (entry in checkNotNull(data.listFiles())) when (entry.name) {
        "lib" -> Unit
        "cache", "code_cache" -> checkNotNull(entry.listFiles()).forEach(::deleteTree)
        else -> deleteTree(entry)
    }
}

private fun deleteTree(file: File) {
    if (!Files.isSymbolicLink(file.toPath())) file.listFiles()?.forEach(::deleteTree)
    Files.delete(file.toPath())
}
