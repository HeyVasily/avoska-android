package app.avoska.probe

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import app.avoska.AvoskaApp
import app.avoska.syncthing.bridge.Bridge
import app.avoska.transfer.BackgroundWorker
import app.avoska.transfer.UpdateRun
import app.avoska.transfer.UpdateTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.TimeUnit

/**
 * Debug-only app actions ([EngineCommands]) for the resilience suite, for callers that hold
 * `android.permission.DUMP`, as the shell does:
 *
 * `adb shell content call --uri content://app.avoska.e2e.command --method sync`
 * `... --method select --extra folder:s:<id> --extra path:s:<path>`
 * `... --method holdChanges --extra stage:s:switch`, `... --method releaseChanges`
 *
 * It answers `ok` and `detail`. Commands run on the main thread, where the screens call the
 * engine; select and deselect, as the screens do, call it on an IO thread. A provider's permission does not cover `call`, so the provider checks the caller itself.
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
        val result = runBlocking {
            withTimeout(TIMEOUT_SECONDS * 1_000) {
                withContext(Dispatchers.Main) {
                    val container = app.container()
                    EngineCommands(
                        container.engine,
                        container.settings,
                        automaticSync = { enabled -> container.transfers?.setUpdatesEnabled(enabled) },
                        backgroundPeriod = { name ->
                            val tier = UpdateTier.entries.firstOrNull { it.name == name && it != UpdateTier.AUTOMATIC }
                            // A charging run as if 4 hours had passed since the last sync: it may use the internet.
                            tier != null && withContext(Dispatchers.Default) { container.startPeriod(UpdateRun(tier), internet = true) }
                        },
                        secondTry = { seconds -> withContext(Dispatchers.Default) { hastenSecondTry(context, seconds) } },
                        changeHold = { stage ->
                            withContext(Dispatchers.IO) {
                                Bridge.setChangeHoldForTest(stage)
                                if (stage.isEmpty()) Bridge.resumeChangeForTest("")
                            }
                        },
                    ).run(method, args)
                }
            }
        }
        return Bundle().apply {
            putBoolean("ok", result.ok)
            putString("detail", result.detail)
        }
    }

    /** The same work with a shorter delay: Android still decides on its own when to run it. */
    private fun hastenSecondTry(context: Context, seconds: Long): Boolean {
        val work = WorkManager.getInstance(context)
        val name = UpdateTier.CHARGE.again
        val armed = work.getWorkInfosForUniqueWork(name).get().singleOrNull { !it.state.isFinished } ?: return false
        val sooner = OneTimeWorkRequestBuilder<BackgroundWorker>().setInitialDelay(seconds, TimeUnit.SECONDS)
            .apply { armed.tags.forEach(::addTag) }
        work.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, sooner.build()).result.get()
        return true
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
