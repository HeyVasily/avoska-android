package app.avoska.transfer

import android.Manifest
import android.app.job.JobScheduler
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import app.avoska.AvoskaApp
import app.avoska.MainActivity
import app.avoska.engine.NetworkLevel
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferPhase
import app.avoska.engine.deliverPendingBroadcasts
import app.avoska.engine.goHome
import app.avoska.engine.waitUntil
import app.avoska.probe.EngineProbe
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/** The open app's automatic run is a user-initiated job, which Android's background time does not limit after Home. */
@RunWith(AndroidJUnit4::class)
class AutomaticSyncThenHomeTest {
    @Test
    fun theOpenAppsAutomaticRunGoesOnAfterHomeUntilStop() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as AvoskaApp
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val container = app.container()
        val transfers = requireNotNull(container.transfers)
        val scheduler = app.getSystemService(JobScheduler::class.java)
        var open = true
        val host = AndroidTransferHost(app, updateNetwork = { NetworkLevel.EVERYWHERE }, visible = { open })
        fun job() = scheduler.getPendingJob(UpdateJobService.JOB_ID)
        fun works() = WorkManager.getInstance(app).getWorkInfosForUniqueWork(UPDATES).get(30, TimeUnit.SECONDS).filterNot { it.state.isFinished }
        fun running() = transfers.state.value.let { it.phase == TransferPhase.RUNNING && it.request?.kind == SyncKind.UPDATE }
        fun checks() = EngineProbe.process.snapshot().getValue("transfer").jsonObject.getValue("checks").jsonPrimitive.long
        val previous = container.settings.preferences.value.levels
        container.settings.setChangesLevel(NetworkLevel.EVERYWHERE)
        container.settings.setLargeLevel(NetworkLevel.EVERYWHERE)
        deliverPendingBroadcasts()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitUntil("sync network allowed", 30_000) { container.engine.status.value.changesWait == null }
                scenario.onActivity { host.enqueueUpdate() }
                waitUntil("the automatic run works", 30_000) { running() }
                check(job()?.isUserInitiated == true) { "the run is not a user-initiated job" }
                check(works().isEmpty()) { "WorkManager has a second run: ${works()}" }
                scenario.goHome()
                open = false
                val before = checks()
                waitUntil("the run goes on after Home", 30_000) { checks() >= before + 3 || !running() }
                check(running() && job() != null) { "the run stopped after Home: ${transfers.state.value}" }
                // The offers after Home keep it and add no second run.
                host.enqueueUpdate()
                check(works().isEmpty()) { "an offer after Home added a run: ${works()}" }
                check(transfers.stop(SyncKind.UPDATE))
                waitUntil("Stop ends the run and its job", 30_000) { !running() && job() == null }
            }
        } finally {
            transfers.stop(SyncKind.UPDATE)
            scheduler.cancel(UpdateJobService.JOB_ID)
            // Lifts the Stop for the tests that follow.
            transfers.backgroundRunDue()
            container.settings.setChangesLevel(previous.changes)
            container.settings.setLargeLevel(previous.large)
        }
    }
}
