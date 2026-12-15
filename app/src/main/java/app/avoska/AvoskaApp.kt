package app.avoska

import android.app.Application
import androidx.work.Configuration
import app.avoska.diagnostics.DiagnosticLog

class AvoskaApp : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration = Configuration.Builder()
        .setJobSchedulerJobIdRange(1000, 100_000)
        .build()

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
    fun container(demo: Boolean = false): AppContainer = created ?: AppContainer(this, demo).also { created = it }
}
