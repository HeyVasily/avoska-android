package app.avoska

import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.backup.BackupManager
import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.avoska.backup.BackupRecord
import app.avoska.backup.BackupSource
import app.avoska.backup.PendingRestore
import app.avoska.backup.RECORD_FILE
import app.avoska.backup.SettingsBackup
import app.avoska.backup.applyLocalRestore
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.DiagnosticRedactor
import app.avoska.engine.BridgeProcess
import app.avoska.engine.Catalogue
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.GoCrashLog
import app.avoska.engine.OpenTarget
import app.avoska.engine.PeerLinks
import app.avoska.engine.RestSyncEngine
import app.avoska.engine.SelectionStore
import app.avoska.engine.StatusCache
import app.avoska.engine.SyncEngine
import app.avoska.engine.SyncKind
import app.avoska.engine.SyncNetworkBlock
import app.avoska.engine.SyncPolicy
import app.avoska.engine.TransferPause
import app.avoska.engine.UserHold
import app.avoska.engine.UserHolds
import app.avoska.player.PlaybackPositions
import app.avoska.transfer.AndroidTransferHost
import app.avoska.transfer.HeldLock
import app.avoska.transfer.localDiscoveryLock
import app.avoska.transfer.SyncJobRefresh
import app.avoska.transfer.TransferNetwork
import app.avoska.transfer.TransferNotifications
import app.avoska.transfer.UpdateRun
import app.avoska.transfer.UpdateTier
import app.avoska.transfer.backgroundScheduled
import app.avoska.transfer.block
import app.avoska.transfer.fallbackDue
import app.avoska.transfer.refusalCancelsSyncJob
import app.avoska.transfer.syncConstraint
import app.avoska.transfer.syncPolicy
import app.avoska.transfer.updateAllowed
import app.avoska.transfer.updateConstraint
import app.avoska.transfer.updatePolicy
import app.avoska.transfer.updateSubnets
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
import java.util.UUID
import java.util.Locale

/**
 * Manual dependency injection: the app's single object graph. [demo] swaps the real engine for
 * the in-memory demo, which only debug screenshot scenes ask for.
 */
class AppContainer(context: Context, demo: Boolean) {
    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val appContext: Context = context.applicationContext

    // Demo scenes start from defaults every time; the real app keeps the user's settings.
    val settings = if (demo) AppSettings() else AppSettings(File(context.filesDir, "settings.properties"))
    internal val playbackPositions = PlaybackPositions(if (demo) null else File(context.filesDir, "playback-positions.json"))
    /**
     * Puts a video in the playback service; without one, or without its file, empties the service and
     * returns false. Only while the service runs. Main thread.
     */
    internal var openVideo: suspend (OpenTarget?, Locale) -> Boolean = { _, _ -> false }
    /** Pauses the video and ends the playback service; nothing while it does not run. Main thread. */
    internal var stopPlayback: () -> Unit = {}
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
    /** The network setting's demand on a run of [kind], read from the current network, setting and links. */
    private fun syncPolicy(kind: SyncKind): SyncPolicy {
        val setting = settings.preferences.value.syncNetwork
        return when {
            network == null -> SyncPolicy(blocked = false)
            kind == SyncKind.UPDATE -> network.value.updatePolicy(setting, updateSubnets())
            else -> network.value.syncPolicy(setting, peerLinks.value)
        }
    }
    private fun updateSubnets(): List<String> =
        network?.value.updateSubnets(settings.preferences.value.syncNetwork, peerLinks.value) { transferNetwork?.tethering().orEmpty() }
    /** The network the Sync job requires now. */
    internal fun syncConstraint(): SyncNetwork =
        network?.value.syncConstraint(settings.preferences.value.syncNetwork, peerLinks.value)

    /** The network an automatic run requires now, except the charging tier's. */
    private fun updateNetwork(): SyncNetwork =
        network?.value.updateConstraint(settings.preferences.value.syncNetwork, updateSubnets())

    /** Gives a waiting Sync job the network it requires now. */
    internal fun refreshSyncJob(): SyncJobRefresh =
        host?.refreshSyncConstraint(syncConstraint(), transfers?.syncWaiting() == true) ?: SyncJobRefresh.KEPT
    private val host = if (demo) null else AndroidTransferHost(
        context, ::syncConstraint, ::updateNetwork,
    ) {
        context.mainExecutor.execute { requestNotificationPermission() }
    }
    private val selection = if (demo) null else SelectionStore(File(context.filesDir, "selection.json"))
    private val pendingRestore = if (demo) null else PendingRestore(File(context.filesDir, BackupSource.RESTORE_FILE))

    init {
        if (selection != null && pendingRestore != null) applyRestoreLocally(File(context.filesDir, "status.json"), selection, pendingRestore)
    }

    private val real = if (demo) null else realEngine(context)
    val engine: SyncEngine = real ?: DemoSyncEngine(appScope)
    internal val transfers get() = real?.transfers

    /** Export, import and the state of Google's backup, for Settings. */
    internal val backup = SettingsBackup(
        settings, engine, selection, pendingRestore,
        record = if (demo) null else BackupRecord(File(context.filesDir, RECORD_FILE)),
        // Demo scenes show a phone with a screen lock.
        deviceSecure = { demo || appContext.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true },
        restorePending = { real?.restoreSaved() },
    )

    /**
     * Applies the local part of a restore that Android saved: the settings, the selection and the
     * status seed, before the engine reads them. An unreadable one is dropped, so it never holds
     * back the next backup.
     */
    private fun applyRestoreLocally(statusFile: File, selection: SelectionStore, pending: PendingRestore) {
        if (!pending.exists()) return
        val restore = pending.read() ?: return pending.clear()
        if (restore.localApplied) return
        val cache = StatusCache(statusFile)
        val cached = cache.load()
        applyLocalRestore(
            restore.document, settings, selection,
            hasFolder = { id -> cached?.folders.orEmpty().any { it.id == id } },
            hasComputer = { id -> id == cached?.thisDeviceId || cached?.devices.orEmpty().any { it.id == id } },
            cache = cache,
        )
        runCatching { pending.write(restore.document, localApplied = true) }
            .onFailure { android.util.Log.w("AvoskaBackup", "restore: not saved", it) }
    }

    init {
        DiagnosticLog.redactor = {
            DiagnosticRedactor.forState(settings.preferences.value.networkServers, engine.status.value)
        }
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
                transfers?.setUpdatesEnabled(it != SyncNetwork.OFF)
                if (it == SyncNetwork.OFF) transfers?.stopSync()
            }
        }
        // Background periods follow the switch, the sync network setting and the last finished sync.
        if (host != null) appScope.launch(Dispatchers.IO) {
            combine(settings.preferences, engine.status) { prefs, status ->
                Triple(prefs.backgroundSync, prefs.syncNetwork, status.lastSyncMillis)
            }.distinctUntilChanged().collect { (enabled, network, lastSync) ->
                host.scheduleBackground(enabled, network, lastSync)
                if (!backgroundScheduled(enabled, network)) transfers?.backgroundCancelled()
            }
        }
        // Installed automatic runs follow the sync network setting and tethering, which shows here
        // once a computer connects over it.
        if (host != null && network != null) appScope.launch(Dispatchers.IO) {
            combine(network, settings.preferences.map { it.syncNetwork }.distinctUntilChanged(), peerLinks) { _, _, _ -> }
                .collect { host.refreshUpdateNetwork() }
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
                    /** Lets Syncthing hear the computers' local announcements while the app is on screen. */
                    private var discovery: HeldLock? = null

                    override fun onStart(owner: LifecycleOwner) {
                        discovery = appContext.localDiscoveryLock()
                        engine.setAppVisible(true)
                    }

                    override fun onStop(owner: LifecycleOwner) {
                        discovery?.release()
                        discovery = null
                        engine.setAppVisible(false)
                        noticeWaitingUpdate()
                        // Android then asks the backup agent, which writes only what changed.
                        if (!demo) BackupManager(appContext).dataChanged()
                    }
                },
            )
        }
    }

    /** Whether an automatic run of [tier] may start, work or continue now. */
    internal fun updateAllowed(tier: UpdateTier): Boolean = updateAllowed(settings.preferences.value, tier)

    /**
     * Whether the background period of [tier] has work, so it never starts Syncthing for nothing.
     * The period lifts a Stop, but not a pause by the user.
     */
    private fun periodDue(tier: UpdateTier): Boolean =
        updateAllowed(settings.preferences.value.let { it.copy(userHold = it.userHold?.takeIf(UserHold::paused)) }, tier) &&
            real?.hasSelection() == true &&
            (tier != UpdateTier.FALLBACK || fallbackDue(engine.status.value.lastSyncMillis, System.currentTimeMillis()))

    /** The background period of [run] came, or its second try: it starts an automatic run if one is due. */
    internal fun startPeriod(run: UpdateRun): Boolean {
        if (host == null) return false
        if (run.again) {
            return updateAllowed(run.tier) && real?.hasSelection() == true && host.startBackgroundUpdate(run)
        }
        if (!periodDue(run.tier)) return false
        transfers?.backgroundRunDue()
        return host.startBackgroundUpdate(run)
    }

    /** Whether the run that works as [id] may go on; otherwise it is [installed] again, or gone. */
    internal fun adoptUpdate(id: UUID, tags: Set<String>, installed: () -> Unit): Boolean =
        host?.adopt(id, tags, installed) == true

    /** What an automatic run of [tier] needs beyond the settings, read from the current network. */
    internal fun updatePause(tier: UpdateTier): TransferPause? = tier.pause(network?.value)

    /**
     * Puts the continuation [next] in the place of the automatic run [id], which used its time. False
     * when that is not allowed or another run took its place.
     */
    internal fun continueUpdate(id: UUID, next: UpdateRun): Boolean =
        updateAllowed(next.tier) && host?.replace(id, next) == true

    /**
     * Tries [run], at work as [id], once more in a while: for files it left with their computer
     * connected, or if its process dies. False when that is not allowed or another run took its place.
     */
    internal fun runAgain(id: UUID, run: UpdateRun): Boolean = updateAllowed(run.tier) && host?.runAgain(id, run) == true

    internal fun forgetAgain(id: UUID, tier: UpdateTier) { host?.forgetAgain(id, tier) }

    /** With background use restricted by the user, leaving the app says that an update waits. */
    private fun noticeWaitingUpdate() {
        if (host == null) return
        val prefs = settings.preferences.value
        val status = engine.status.value
        val restricted = appContext.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
        // Sync now opens Avoska, where the links to computers are not known yet.
        val allowed = !prefs.offlineMode && network?.value.block(prefs.syncNetwork) == null
        if (updateWaitingNotice(restricted, prefs.backgroundSync, allowed, status.hasPendingFiles, status.sync != null)) {
            TransferNotifications(appContext).apply { createChannel() }.updateWaiting()
        }
    }

    private fun realEngine(context: Context): RestSyncEngine {
        val files = context.filesDir
        GoCrashLog.install(files)
        return RestSyncEngine(
            scope = appScope,
            process = BridgeProcess,
            home = File(files, "syncthing"),
            dataRoot = File(files, "folders"),
            selection = checkNotNull(selection),
            cache = StatusCache(File(files, "status.json")),
            catalogue = Catalogue(File(files, "catalogue.json"), File(files, "library"), onReadError = {
                android.util.Log.w("AvoskaEngine", "Could not read the file catalogue", it)
            }),
            networkBlock = networkBlock,
            transferHost = checkNotNull(host),
            userHolds = settings.userHolds(),
            network = settings.preferences.map { it.networkJson() }
                .stateIn(appScope, SharingStarted.Eagerly, settings.preferences.value.networkJson()),
            trace = DebugHooks.engineTrace,
            dataUsed = { settings.addDataUsed(YearMonth.now(), it) },
            peerLinks = peerLinks,
            syncPolicy = ::syncPolicy,
            policyChanges = if (network == null) networkBlock else combine(network, settings.preferences, peerLinks) { a, b, c -> Triple(a, b, c) },
            pendingRestore = pendingRestore,
            deviceName = preferredDeviceName(
                Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME),
                Build.MODEL,
            ),
        )
    }
}

/** The user's Stop and Pause in the saved settings. */
private fun AppSettings.userHolds() = object : UserHolds {
    override val current: UserHold? get() = preferences.value.userHold
    override fun save(hold: UserHold?): Boolean = setUserHold(hold)
}

internal fun preferredDeviceName(name: String?, model: String): String = name?.takeIf { it.isNotBlank() } ?: model
