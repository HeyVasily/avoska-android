package app.avoska

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.avoska.engine.BridgeProcess
import app.avoska.engine.Catalogue
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.EngineStatus
import app.avoska.engine.GoCrashLog
import app.avoska.engine.PeerLinks
import app.avoska.engine.RestSyncEngine
import app.avoska.engine.SelectionStore
import app.avoska.engine.StatusCache
import app.avoska.engine.SyncEngine
import app.avoska.engine.SyncNetworkBlock
import app.avoska.engine.SyncPolicy
import app.avoska.transfer.AndroidTransferHost
import app.avoska.transfer.BackgroundChange
import app.avoska.transfer.SyncJobRefresh
import app.avoska.transfer.TransferNetwork
import app.avoska.transfer.TransferNotifications
import app.avoska.transfer.UpdateTier
import app.avoska.transfer.backgroundScheduled
import app.avoska.transfer.block
import app.avoska.transfer.refusalCancelsSyncJob
import app.avoska.transfer.syncConstraint
import app.avoska.transfer.syncPolicy
import app.avoska.transfer.updateWaitingNotice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.time.YearMonth

/**
 * Manual dependency injection: the app's single object graph. [demo] swaps the real engine for
 * the in-memory demo, which only debug screenshot scenes ask for.
 */
class AppContainer(context: Context, demo: Boolean) {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val appContext = context.applicationContext

    // Demo scenes start from defaults every time; the real app keeps the user's settings.
    val settings = if (demo) AppSettings() else AppSettings(File(context.filesDir, "settings.properties"))
    // Activity starts, stops and user transfer results are handled on the main thread.
    internal var visibleActivities = 0
    internal var requestNotificationPermission: () -> Unit = {}
    private val notice = Channel<Unit>(Channel.CONFLATED)
    internal val notificationDenials = notice.receiveAsFlow()
    internal fun notificationsDenied() { notice.trySend(Unit) }
    private val transferNetwork = if (demo) null else TransferNetwork(context)
    internal fun isNetworkMetered(): Boolean? = if (transferNetwork == null) false else transferNetwork.currentState()?.metered
    private val network = transferNetwork?.state
    /** How the running Syncthing reaches its connected devices; the engine publishes it. */
    private val peerLinks = MutableStateFlow(PeerLinks.UNKNOWN)
    internal val networkBlock: StateFlow<SyncNetworkBlock?> = if (network == null) MutableStateFlow(null) else {
        combine(network, settings.preferences, peerLinks) { state, prefs, links -> state.block(prefs.syncNetwork, links) }
            .stateIn(appScope, SharingStarted.Eagerly, network.value.block(settings.preferences.value.syncNetwork))
    }
    /** The network setting's demand on a Sync, read from the current network, setting and links. */
    private fun syncPolicy(): SyncPolicy =
        if (network == null) SyncPolicy(blocked = false)
        else network.value.syncPolicy(settings.preferences.value.syncNetwork, peerLinks.value)
    /** The network the Sync job requires now. */
    internal fun syncConstraint(): SyncNetwork =
        network?.value.syncConstraint(settings.preferences.value.syncNetwork, peerLinks.value)

    /** Gives a waiting Sync job the network it requires now. */
    internal fun refreshSyncJob(): SyncJobRefresh =
        host?.refreshSyncConstraint(syncConstraint(), transfers?.syncWaiting() == true) ?: SyncJobRefresh.KEPT
    private val host = if (demo) null else AndroidTransferHost(context, ::syncConstraint) {
        context.mainExecutor.execute { requestNotificationPermission() }
    }.apply { updateConstraints(settings.preferences.value.syncNetwork) }
    private val real = if (demo) null else realEngine(context)
    val engine: SyncEngine = real ?: DemoSyncEngine(appScope)
    internal val transfers get() = real?.transfers

    init {
        // Offline mode is a preference; the engine only follows it. The stored value is applied
        // before the app can become visible, so Syncthing never starts in offline mode.
        engine.setOffline(settings.preferences.value.offlineMode)
        transfers?.setUpdatesEnabled(settings.preferences.value.syncNetwork != SyncNetwork.OFF)
        if (host?.hasScheduledSync() == true && settings.preferences.value.syncNetwork != SyncNetwork.OFF) {
            transfers?.restoreWaitingSync()
        }
        appScope.launch {
            settings.preferences.map { it.offlineMode }.distinctUntilChanged().collect(engine::setOffline)
        }
        appScope.launch(Dispatchers.Main.immediate) {
            settings.preferences.map { it.syncNetwork }.distinctUntilChanged().collect {
                host?.updateConstraints(it)
                transfers?.setUpdatesEnabled(it != SyncNetwork.OFF)
                if (it == SyncNetwork.OFF) transfers?.stopSync()
            }
        }
        // Background periods follow the switch and the sync network setting.
        if (host != null) appScope.launch(Dispatchers.Main.immediate) {
            var change = BackgroundChange.START
            settings.preferences.map { it.backgroundSync to it.syncNetwork }.distinctUntilChanged().collect { (enabled, network) ->
                host.scheduleBackground(enabled, network, change)
                change = BackgroundChange.SETTING
            }
        }
        // A finished sync starts the 12 hours of the fallback period again.
        if (host != null) appScope.launch {
            var last = lastSynced(engine.status.value) ?: Long.MIN_VALUE
            engine.status.map(::lastSynced).distinctUntilChanged().collect { synced ->
                if (synced != null && synced > last) {
                    last = synced
                    val prefs = settings.preferences.value
                    host.scheduleBackground(prefs.backgroundSync, prefs.syncNetwork, BackgroundChange.SYNCED)
                }
            }
        }
        // A refused loosening keeps the stricter job and is tried again on the next change. A refused
        // tightening leaves no job that could run on a network the setting does not allow.
        val waiting = transfers?.syncWaitingForNetwork
        if (network != null && waiting != null) appScope.launch(Dispatchers.Main.immediate) {
            combine(network, settings.preferences, peerLinks, waiting) { _, _, _, _ -> }.collect {
                if (refusalCancelsSyncJob(refreshSyncJob())) {
                    transfers?.syncNotRescheduled()
                }
            }
        }
        if (transfers != null) appScope.launch(Dispatchers.Main.immediate) {
            val notifications = TransferNotifications(context)
            notifications.createChannel()
            transfers?.syncWaitingForNetwork?.collect(notifications::waitingForNetwork)
        }
        // Syncthing runs while any activity is visible; the process lifecycle ignores rotation.
        appScope.launch(Dispatchers.Main.immediate) {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) = engine.setAppVisible(true)
                    override fun onStop(owner: LifecycleOwner) {
                        engine.setAppVisible(false)
                        noticeWaitingUpdate()
                    }
                },
            )
        }
    }

    /**
     * A background period is due. It starts an automatic run of [tier] unless background sync is
     * off, downloads are not allowed, or nothing is selected, so it never starts Syncthing for nothing.
     */
    internal fun backgroundRunDue(tier: UpdateTier): Boolean {
        val prefs = settings.preferences.value
        if (!backgroundScheduled(prefs.backgroundSync, prefs.syncNetwork) || prefs.offlineMode) return false
        if (real?.hasSelection() != true) return false
        transfers?.backgroundRunDue()
        return host?.startBackgroundUpdate(tier) == true
    }

    /** Appends the continuation of an automatic run of [tier] while its kind of run is still allowed. */
    internal fun continueUpdate(tier: UpdateTier): Boolean {
        val prefs = settings.preferences.value
        val allowed = if (tier == UpdateTier.AUTOMATIC) prefs.syncNetwork != SyncNetwork.OFF
        else backgroundScheduled(prefs.backgroundSync, prefs.syncNetwork)
        return allowed && !prefs.offlineMode && host?.continueUpdate(tier) == true
    }

    /** With background use restricted by the user, leaving the app says that an update waits. */
    private fun noticeWaitingUpdate() {
        if (host == null) return
        val prefs = settings.preferences.value
        val status = engine.status.value
        val restricted = appContext.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
        if (updateWaitingNotice(restricted, prefs.backgroundSync, prefs.syncNetwork, prefs.offlineMode,
                status.hasPendingFiles, status.sync != null)) {
            TransferNotifications(appContext).apply { createChannel() }.updateWaiting()
        }
    }

    private fun realEngine(context: Context): RestSyncEngine {
        val files = context.filesDir
        GoCrashLog.install(File(files, "go-crash.txt"))
        return RestSyncEngine(
            scope = appScope,
            process = BridgeProcess,
            home = File(files, "syncthing"),
            dataRoot = File(files, "folders"),
            selection = SelectionStore(File(files, "selection.json")),
            cache = StatusCache(File(files, "status.json")),
            catalogue = Catalogue(File(files, "catalogue.json"), File(files, "library"), onReadError = {
                android.util.Log.w("AvoskaEngine", "Could not read the file catalogue", it)
            }),
            networkBlock = networkBlock,
            transferHost = checkNotNull(host),
            network = settings.preferences.map { it.networkJson() }
                .stateIn(appScope, SharingStarted.Eagerly, settings.preferences.value.networkJson()),
            trace = DebugHooks.engineTrace,
            dataUsed = { settings.addDataUsed(YearMonth.now(), it) },
            peerLinks = peerLinks,
            syncPolicy = ::syncPolicy,
            policyChanges = if (network == null) networkBlock else combine(network, settings.preferences, peerLinks) { a, b, c -> Triple(a, b, c) },
            deviceName = preferredDeviceName(
                Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME),
                Build.MODEL,
            ),
        )
    }
}

/** When any folder was last synced, by the wall clock. */
private fun lastSynced(status: EngineStatus): Long? = status.folders.mapNotNull { it.syncedAtMillis }.maxOrNull()

internal fun preferredDeviceName(name: String?, model: String): String = name?.takeIf { it.isNotBlank() } ?: model
