package app.avoska.probe

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Process
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.FileNotFoundException
import kotlin.concurrent.thread

/**
 * Debug-only, read-only view of [EngineProbe.process] for the end-to-end test, guarded by
 * `android.permission.DUMP`, which the shell holds:
 *
 * - `adb shell content read --uri content://app.avoska.e2e/state`: the snapshot as JSON, with the
 *   answering process's `pid`;
 * - `.../await?after=<seq>&boot=<boot>&timeout=<ms>`: blocks until `seq` passes `after` or the
 *   process has another `boot`, at most `timeout` ms (default 10 s, at most 60 s), then answers
 *   the snapshot.
 *
 * - `.../measure?reset=<0|1>` and `.../read?folder=<id>&live=<0|1>`: [EngineProbeMeasure], which
 *   works in a process that started while `files/debug-measure` exists.
 *
 * While `files/debug-hold-session` exists, no decision to start Syncthing is acted on.
 *
 * The answer is written to a pipe from its own thread, so a waiting reader holds no binder thread.
 */
class EngineProbeProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        val context = checkNotNull(context)
        EngineProbe.process.openRequestHistory(File(context.noBackupFilesDir, "engine-probe-download-requests.jsonl"))
        val hold = File(context.filesDir, "debug-hold-session")
        EngineProbe.process.startHeld = hold::exists
        if (File(context.filesDir, "debug-measure").exists()) EngineProbeMeasure.start()
        return true
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read-only: $uri")
        val probe = EngineProbe.process
        val answer: () -> String = when (uri.path) {
            "/state" -> { -> withPid(probe.snapshot()) }
            "/await" -> {
                val after = uri.getQueryParameter("after")?.toLongOrNull() ?: -1L
                val boot = uri.getQueryParameter("boot")?.takeIf { it.isNotEmpty() }
                val timeout = (uri.getQueryParameter("timeout")?.toLongOrNull() ?: DEFAULT_TIMEOUT_MILLIS)
                    .coerceIn(0L, MAX_TIMEOUT_MILLIS);
                { withPid(probe.await(after, boot, timeout)) }
            }
            "/measure" -> { -> withPid(EngineProbeMeasure.snapshot(reset = uri.getQueryParameter("reset") == "1")) }
            "/read" -> {
                val files = checkNotNull(context).filesDir
                val folder = uri.getQueryParameter("folder") ?: throw FileNotFoundException("no folder: $uri")
                val live = uri.getQueryParameter("live") == "1";
                { withPid(EngineProbeMeasure.readFolder(files, folder, live)) }
            }
            else -> throw FileNotFoundException("unknown path: $uri")
        }
        val (read, write) = ParcelFileDescriptor.createPipe()
        thread(name = "EngineProbe answer") {
            ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                runCatching { out.write((answer() + "\n").toByteArray()) }
            }
        }
        return read
    }

    /** The snapshot with the answering process's `pid`, which scripts compare with `pidof`. */
    private fun withPid(snapshot: JsonObject) = JsonObject(snapshot + ("pid" to JsonPrimitive(Process.myPid()))).toString()

    override fun getType(uri: Uri) = "application/json"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    private companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 10_000L
        const val MAX_TIMEOUT_MILLIS = 60_000L
    }
}
