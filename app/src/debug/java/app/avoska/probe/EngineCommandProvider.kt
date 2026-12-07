package app.avoska.probe

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import app.avoska.AvoskaApp
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Debug-only app actions ([EngineCommands]) for the resilience suite, for callers that hold
 * `android.permission.DUMP`, as the shell does:
 *
 * `adb shell content call --uri content://app.avoska.e2e.command --method sync`
 * `... --method select --extra folder:s:<id> --extra path:s:<path>`
 *
 * It answers `ok` and `detail`. Commands run on the main thread, where the screens call the
 * engine. A provider's permission does not cover `call`, so the provider checks the caller itself.
 */
class EngineCommandProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = checkNotNull(context)
        if (context.checkCallingPermission(Manifest.permission.DUMP) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("the engine commands need ${Manifest.permission.DUMP}")
        }
        val args = extras?.keySet().orEmpty().associateWith { extras?.getString(it).orEmpty() }
        val app = context.applicationContext as AvoskaApp
        val task = FutureTask {
            val container = app.container()
            EngineCommands(container.engine, container.settings).run(method, args)
        }
        Handler(Looper.getMainLooper()).post(task)
        val result = try {
            task.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
        return Bundle().apply {
            putBoolean("ok", result.ok)
            putString("detail", result.detail)
        }
    }

    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    private companion object {
        const val TIMEOUT_SECONDS = 20L
    }
}
