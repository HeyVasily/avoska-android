package app.avoska.diagnostics

import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * The app's event log, kept on the phone and copied to logcat. Its messages become part of the
 * exported report, and those in [TAG] also show in View log. Pass only explicit diagnostic
 * fields, wrapped in [DiagnosticText.field] when their text comes from outside the app.
 */
internal object DiagnosticLog {
    const val TAG = "AvoskaDiag"
    internal val writer = Executors.newSingleThreadExecutor { Thread(it, "diagnostics").apply { isDaemon = true } }
        .asCoroutineDispatcher()

    /** Navigation has its own store, so that it never displaces the events of View log. */
    private class Stores(val events: EventStore, val navigation: EventStore)
    @Volatile private var stores: Stores? = null

    /** Redacts the device IDs and servers the app knows when an event happens. */
    @Volatile var redactor: () -> DiagnosticRedactor = { DiagnosticRedactor.generic }

    /** Keeps events in [directory] from now on; before this they only go to logcat. */
    fun open(directory: File) {
        stores = Stores(
            EventStore(File(directory, "events.log")),
            EventStore(File(directory, "navigation.log"), fileBytes = LOG_LIMIT),
        )
    }

    fun info(message: String, notice: LogNotice? = null) = record(TAG, message, notice = notice)

    fun error(operation: String, error: Exception, notice: LogNotice? = null) =
        info("Error during $operation: ${DiagnosticText.reason(error)}", notice)

    fun record(tag: String, message: String, millis: Long = System.currentTimeMillis(), notice: LogNotice? = null) {
        val safe = redactor().event(message) ?: return
        runCatching { Log.i(tag, DiagnosticText.plain(safe)) } // Android Log has no implementation in JVM tests.
        val target = stores?.let { if (tag == TAG) it.events else it.navigation } ?: return
        writer.executor.execute {
            try {
                target.append(DiagnosticEvent(millis, tag, safe, notice))
            } catch (e: IOException) {
                runCatching { Log.w(TAG, "Could not keep an event: ${e.javaClass.simpleName}") }
            }
        }
    }

    /** Waits until every event recorded before this call is on disk, also in a cancelled coroutine. */
    suspend fun flush() = withContext(NonCancellable + writer) {}

    /**
     * Runs a worker's [work]: an error that ends it is logged, and so is what [interrupted] says about
     * a cancellation at any point. Its events are on disk when this returns.
     */
    suspend fun <T> worker(operation: String, interrupted: () -> Pair<String, LogNotice?>? = { null }, work: suspend () -> T): T = try {
        work()
    } catch (e: CancellationException) {
        interrupted()?.let { (message, notice) -> info(message, notice) }
        throw e
    } catch (e: Exception) {
        error(operation, e)
        throw e
    } finally {
        // Android may end the process as soon as a worker returns.
        flush()
    }

    /** Every event recorded before this call that is still kept, oldest first. */
    @Throws(IOException::class)
    suspend fun events(): List<DiagnosticEvent> = withContext(writer) {
        stores?.let { it.events.read() + it.navigation.read() }.orEmpty().sortedBy { it.millis }
    }
}
