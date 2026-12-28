package app.avoska

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import app.avoska.diagnostics.DiagnosticLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

class AvoskaApp : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration = Configuration.Builder()
        .setJobSchedulerJobIdRange(1000, 100_000)
        // Runs wait for WorkManager on Dispatchers.Default, where its own work would otherwise queue
        // behind them: on a phone with two cores two such runs would wait forever.
        .setTaskExecutor(Dispatchers.IO.asExecutor())
        .build()

    /** Before the content providers and any store, also in the process of the backup agent. */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        AppReset.resume(base)
    }

    override fun onCreate() {
        super.onCreate()
        DiagnosticLog.open(filesDir)
    }

    private var created: AppContainer? = null

    /**
     * The object graph, created once on first use; [demo] only matters then (see [AppContainer]).
     * Synchronized rather than `by lazy`, which cannot take [demo]: two threads never build two
     * graphs (two engines would each start Syncthing).
     */
    @Synchronized
    fun container(demo: Boolean = false): AppContainer = created ?: run {
        DebugHooks.containerCreated(this)
        AppContainer(this, demo).also { created = it }
    }
}
