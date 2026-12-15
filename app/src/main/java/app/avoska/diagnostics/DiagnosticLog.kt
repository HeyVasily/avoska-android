package app.avoska.diagnostics

import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * The app's event log, kept on the phone and copied to logcat. Its messages become part of the
 * exported report, and those in [TAG] also show in View log. Pass only explicit diagnostic fields.
 */
internal object DiagnosticLog {
    const val TAG = "AvoskaDiag"
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "diagnostics").apply { isDaemon = true } }
        .asCoroutineDispatcher()
    @Volatile private var store: EventStore? = null

    /** Keeps events in [directory] from now on; before this they only go to logcat. */
    fun open(directory: File) {
        store = EventStore(File(directory, "events.log"))
    }

    fun info(message: String) = record(TAG, message)

    fun error(operation: String, error: Exception) = info("Error during $operation: ${DiagnosticText.reason(error)}")

    fun record(tag: String, message: String, millis: Long = System.currentTimeMillis()) {
        runCatching { Log.i(tag, message) } // Android Log has no implementation in JVM tests.
        val target = store ?: return
        writer.executor.execute {
            try {
                target.append(DiagnosticEvent(millis, tag, message))
            } catch (e: IOException) {
                runCatching { Log.w(TAG, "Could not keep an event: ${e.javaClass.simpleName}") }
            }
        }
    }

    /** Every event recorded before this call that is still kept, oldest first. */
    @Throws(IOException::class)
    suspend fun events(): List<DiagnosticEvent> = withContext(writer) { store?.read().orEmpty() }
}
