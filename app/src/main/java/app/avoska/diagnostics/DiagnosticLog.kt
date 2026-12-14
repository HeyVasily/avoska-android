package app.avoska.diagnostics

import android.util.Log
import app.avoska.engine.RestHttpError

/** Messages in this tag become part of the export. Pass only explicit diagnostic fields. */
internal object DiagnosticLog {
    const val TAG = "AvoskaDiag"

    fun info(message: String) {
        runCatching { Log.i(TAG, message) } // Android Log has no implementation in JVM tests.
    }

    fun error(operation: String, error: Exception) {
        val status = (error as? RestHttpError)?.let { " HTTP ${it.status}" }.orEmpty()
        info("Sync error during $operation: ${error.javaClass.simpleName}$status")
    }
}
