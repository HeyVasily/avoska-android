package app.avoska

import android.app.ActivityManager
import android.app.Application
import android.app.KeyguardManager
import android.app.backup.BackupManager
import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.avoska.backup.BackupRecord
import app.avoska.backup.BackupSource
import app.avoska.backup.IdentityStore
import app.avoska.backup.PendingRestore
import app.avoska.backup.RECORD_FILE
import app.avoska.backup.SettingsBackup
import app.avoska.backup.applyLocalRestore
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.DiagnosticRedactor
import app.avoska.engine.BridgeProcess
import app.avoska.engine.Catalogue
import app.avoska.engine.Decision
import app.avoska.engine.DemoSyncEngine
import app.avoska.engine.GoCrashLog
import app.avoska.engine.OpenTarget
import app.avoska.engine.NetworkLevel
import app.avoska.engine.LocalFound
import app.avoska.engine.OneTimeAllowance
import app.avoska.engine.level
import app.avoska.engine.SyncKind
import app.avoska.engine.TransferClass
import app.avoska.engine.PeerLinks
import app.avoska.engine.RestSyncEngine
import app.avoska.engine.SelectionStore
import app.avoska.engine.StatusCache
import app.avoska.engine.SyncEngine
import app.avoska.engine.UserHold
import app.avoska.engine.UserHolds
import app.avoska.engine.bringMovedFilesBack
import app.avoska.engine.decide
import app.avoska.player.BackgroundVideo
import app.avoska.player.PlaybackPositions
import app.avoska.transfer.AndroidTransferHost
import app.avoska.transfer.localDiscoveryLock
import app.avoska.transfer.TransferNetwork
import app.avoska.transfer.RequestNotifications
import app.avoska.transfer.TransferNotifications
import app.avoska.transfer.UpdateRun
import app.avoska.transfer.UpdateTier
import app.avoska.transfer.updateAllowed
import app.avoska.transfer.updateConstraint
import app.avoska.transfer.BackgroundState
import app.avoska.transfer.CHARGE_INTERNET_MILLIS
import app.avoska.transfer.backgroundPlan
import app.avoska.transfer.elapsed
import app.avoska.transfer.isStorageLow
import app.avoska.transfer.tickAction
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
import kotlinx.coroutines.withContext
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
    /** The player screen closed: a video that plays goes on with its sound, any other ends as [stopPlayback]. Main thread. */
    internal var leavePlayer: () -> Unit = {}
    /** Plays or pauses the video in the playback service, as its notification does. Main thread. */
    internal var playOrPause: () -> Unit = {}
    /** The video whose player screen closed, as the running playback service has it; null without one. */
    internal val backgroundVideo = MutableStateFlow<BackgroundVideo?>(null)
    // Activity starts, stops and user transfer results are handled on the main thread.
    internal var visibleActivities = 0
    internal var requestNotificationPermission: () -> Unit = {}
    private val notice = Channel<Unit>(Channel.CONFLATED)
    internal val notificationDenials = notice.receiveAsFlow()
    internal fun notificationsDenied() { notice.trySend(Unit) }
    private val requestTaps = Channel<Unit>(Channel.CONFLATED)
    /** Taps on the notification of requests, which open Your computers. */
    internal val openRequests = requestTaps.receiveAsFlow()
    internal fun requestsTapped() { requestTaps.trySend(Unit) }
    private val transferNetwork = if (demo) null else TransferNetwork(context)
    internal fun isNetworkMetered(): Boolean? = if (transferNetwork == null) false else transferNetwork.currentState()?.metered
    private val network = transferNetwork?.state
    /** No default network at all: a Sync paused for its network waits for one. */
    internal val noNetwork: Boolean get() = network != null && network.value == null
    /** How the running Syncthing reaches its connected devices; the engine publishes it. */
    private val peerLinks = MutableStateFlow(PeerLinks.UNKNOWN)
    /** What the engine's last probe heard while no session ran. */
    private val localFound = MutableStateFlow<LocalFound?>(null)

    /**
     * A computer is local: by the running session's links, or before one runs by the probe on this
     * network.
     */
    private fun local(): Boolean = when (peerLinks.value) {
        PeerLinks.UNKNOWN -> localFound.value?.let { it.networkKey == network?.value?.key } == true
        else -> peerLinks.value == PeerLinks.LOCAL
    }

    /** The user's one-time permission and the pairing screens' hold; never saved. */
    private val allowance = OneTimeAllowance(settings.preferences.value.levels)

    /**
     * What a run of [kind] (null: the visible app's session) may transfer now, read from the current
     * levels, network, links and permissions at each call. Automatic runs get no permission.
     */
    private fun decision(kind: SyncKind? = null): Decision = if (network == null) Decision.ANYWHERE else decide(
        settings.preferences.value.levels, network.value, local = local(), allowance.override(kind, network.value),
    )
    internal val decisions: StateFlow<Decision> = if (network == null) MutableStateFlow(Decision.ANYWHERE) else {
        combine(network, settings.preferences, peerLinks, localFound, allowance.state) { _, _, _, _, _ -> decision() }
            .stateIn(appScope, SharingStarted.Eagerly, decision())
    }

    /** Allows [classes] once on the current network for the next Sync; empty ends the permission. */
    private fun allowOnce(classes: Set<TransferClass>) = allowance.allow(classes, network?.value?.key)

    /**
     * Whether the default network meets [level], a job's network constraint (null: none): any
     * network for Everywhere, else one whose own level is within it. True without network watching.
     */
    internal fun networkMeets(level: NetworkLevel?): Boolean {
        if (level == null || network == null) return true
        val current = network.value ?: return false
        return level == NetworkLevel.EVERYWHERE || current.level() <= level
    }

    private fun deletionWaits(): Boolean = real?.deletionWaitsNow() == true

    /** The network an automatic run requires now. */
    internal fun updateNetwork(): NetworkLevel = updateConstraint(settings.preferences.value.levels)
    /** When the background checks last ran, and whether a charging run hit Android's time limit. */
    internal val background = if (demo) null else BackgroundState(context)
    private val host = if (demo) null else AndroidTransferHost(
        context, ::updateNetwork, ::deletionWaits,
        visible = { ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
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

    /** Backup files and the state of Google's backup, for the screens. */
    internal val backup = SettingsBackup(
        settings, engine, selection, pendingRestore,
        record = if (demo) null else BackupRecord(File(context.filesDir, RECORD_FILE)),
        // Demo scenes show a phone with a screen lock.
        deviceSecure = { demo || appContext.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true },
        identity = pendingRestore?.let { IdentityStore(File(context.filesDir, "syncthing"), it) },
        identityId = BridgeProcess::identityId,
        restorePending = { real?.restoreSaved() },
    )

    /** Reset Avoska…; see [AppReset.start]. */
    internal val reset: () -> ResetOutcome = if (demo) ({ ResetOutcome.UNCHANGED }) else AppReset.of(appContext)::start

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
            secrets = restore.secrets,
            // A kill can have left the local part to do after the install.
            keepsId = restore.idInstalled || restore.secrets?.identity != null,
            hadComputers = cached?.devices.orEmpty().isNotEmpty(),
        )
        runCatching { pending.localApplied(restore.document) }
            .onFailure { android.util.Log.w("AvoskaBackup", "restore: not saved: ${it.javaClass.simpleName}") }
    }

    init {
        DiagnosticLog.redactor = {
            DiagnosticRedactor.forState(settings.preferences.value.networkServers, engine.status.value)
        }
        // Offline mode is a preference; the engine only follows it. The stored value is applied
        // before the app can become visible, so Syncthing never starts in offline mode.
        engine.setOffline(settings.preferences.value.offlineMode)
        if (host?.hasScheduledSync() == true) transfers?.restoreWaitingSync()
        appScope.launch {
            settings.preferences.map { it.offlineMode }.distinctUntilChanged().collect(engine::setOffline)
        }
        // The background checks follow the switch, the last finished sync and their own last runs.
        if (host != null && background != null) appScope.launch(Dispatchers.IO) {
            combine(settings.preferences, engine.status, background.changes) { prefs, status, checks ->
                Triple(prefs.backgroundSync, status.lastSyncMillis, checks)
            }.distinctUntilChanged().collect { (enabled, lastSync, checks) ->
                host.scheduleBackground(enabled, backgroundPlan(System.currentTimeMillis(), lastSync, checks))
                if (!enabled) transfers?.backgroundCancelled()
            }
        }
        // Installed automatic runs follow the Changes level.
        if (host != null) appScope.launch(Dispatchers.IO) {
            settings.preferences.map { updateConstraint(it.levels) }.distinctUntilChanged().collect { host.refreshUpdateNetwork() }
        }
        if (host != null && real != null) appScope.launch(Dispatchers.IO) {
            real.deletionWaits.collect { host.refreshStorage() }
        }
        // A one-time permission ends with its Sync, on another network and with a change of the levels.
        if (network != null) appScope.launch(Dispatchers.Main.immediate) {
            launch { transfers?.state?.collect(allowance::transfer) }
            launch { settings.preferences.map { it.levels }.distinctUntilChanged().collect(allowance::levels) }
            network.map { it?.key }.distinctUntilChanged().collect(allowance::network)
        }
        if (transfers != null) appScope.launch(Dispatchers.Main.immediate) {
            val notifications = TransferNotifications(context)
            notifications.createChannel()
            RequestNotifications(context).createChannel()
            transfers?.syncWaitingForNetwork?.collect(notifications::waitingForNetwork)
        }
        // Syncthing runs while any activity but the player is visible; the process lifecycle ignores rotation.
        appScope.launch(Dispatchers.Main.immediate) {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    private val onScreen = AppOnScreen(appContext::localDiscoveryLock, engine::setPlayerOnly).also {
                        (appContext as Application).registerActivityLifecycleCallbacks(it.screens.callbacks)
                    }

                    override fun onStart(owner: LifecycleOwner) {
                        onScreen.visible(true)
                        allowance.visible(true)
                        engine.setAppVisible(true)
                    }

                    override fun onStop(owner: LifecycleOwner) {
                        onScreen.visible(false)
                        allowance.visible(false)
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
     * Whether a background run of [tier] has work, so it never starts Syncthing for nothing. The
     * check lifts a Stop, but not a pause by the user.
     */
    private fun periodDue(tier: UpdateTier): Boolean =
        updateAllowed(settings.preferences.value.let { it.copy(userHold = it.userHold?.takeIf(UserHold::paused)) }, tier) &&
            real?.hasBackgroundWork() == true

    /**
     * The background check of [run] came, or its second try: it starts an automatic run if one is
     * due. On charge the run uses the internet only [CHARGE_INTERNET_MILLIS] after the last sync,
     * unless [internet] says otherwise (the debug command). A run that may use the internet first
     * tries any network, for a local computer, before it waits for the Changes level's.
     */
    internal fun startPeriod(run: UpdateRun, internet: Boolean? = null): Boolean {
        if (host == null) return false
        if (run.again) {
            return updateAllowed(run.tier) && real?.hasBackgroundWork() == true && host.startBackgroundUpdate(run)
        }
        val now = System.currentTimeMillis()
        background?.ran(run.tier, now)
        if (!periodDue(run.tier)) return false
        transfers?.backgroundRunDue()
        val next = when (run.tier) {
            UpdateTier.CHARGE -> (internet ?: elapsed(engine.status.value.lastSyncMillis, CHARGE_INTERNET_MILLIS, now))
                .let { run.copy(internet = it, anyNetwork = it) }
            UpdateTier.BATTERY -> run.copy(anyNetwork = true)
            else -> run
        }
        return host.startBackgroundUpdate(next)
    }

    /**
     * The daily tick: from 24 hours after the last sync an urgent run for the changes, and from 72
     * to 96 hours the notice that the phone has not synced, whose Sync now opens Avoska.
     */
    internal fun tick() {
        if (host == null) return
        val now = System.currentTimeMillis()
        background?.ran(null, now)
        val action = tickAction(engine.status.value.lastSyncMillis, now)
        if (action.urgent && periodDue(UpdateTier.URGENT)) {
            transfers?.backgroundRunDue()
            host.startBackgroundUpdate(UpdateRun(UpdateTier.URGENT))
        }
        val prefs = settings.preferences.value
        if (action.notify && prefs.backgroundSync && !prefs.offlineMode && real?.hasBackgroundWork() == true) {
            TransferNotifications(appContext).apply { createChannel() }.notSynced()
        }
    }

    /** Whether the run that works as [id] may go on; otherwise it is [installed] again, or gone. */
    internal fun adoptUpdate(id: UUID, tags: Set<String>, installed: () -> Unit): Boolean =
        host?.adopt(id, tags, installed) == true

    /**
     * Puts the continuation [next] in the place of the automatic run [id], which used its time. False
     * when that is not allowed or another run took its place.
     */
    internal fun continueUpdate(id: UUID, next: UpdateRun): Boolean =
        updateAllowed(next.tier) && host?.replace(id, next) == true

    /**
     * Tries [run], at work as [id], once more in a while: when it [UpdateRun.comesAgain], or if its
     * process dies. False when that is not allowed or another run took its place.
     */
    internal fun runAgain(id: UUID, run: UpdateRun): Boolean = updateAllowed(run.tier) && host?.runAgain(id, run) == true

    /** Arms the second try of the ended user-initiated job as [run], or drops it with none. */
    internal fun secondTry(run: UpdateRun?) { host?.secondTry(run) }

    internal fun forgetAgain(id: UUID, tier: UpdateTier) { host?.forgetAgain(id, tier) }

    /** With background use restricted by the user, leaving the app says that an update waits. */
    private fun noticeWaitingUpdate() {
        if (host == null) return
        val prefs = settings.preferences.value
        val status = engine.status.value
        val restricted = appContext.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
        // Sync now opens Avoska, where the links to computers are not known yet.
        val allowed = !prefs.offlineMode && network != null &&
            decide(prefs.levels, network.value, local = false).passes.isNotEmpty()
        if (updateWaitingNotice(restricted, prefs.backgroundSync, allowed, status.hasPendingFiles, status.sync != null)) {
            TransferNotifications(appContext).apply { createChannel() }.updateWaiting()
        }
    }

    private fun realEngine(context: Context): RestSyncEngine {
        val files = context.filesDir
        GoCrashLog.install(files)
        val home = File(files, "syncthing")
        return RestSyncEngine(
            scope = appScope,
            process = BridgeProcess,
            home = home,
            dataRoot = File(files, "folders"),
            selection = checkNotNull(selection),
            cache = StatusCache(File(files, "status.json")),
            catalogue = Catalogue(File(files, "catalogue.json"), File(files, "library"), onReadError = {
                android.util.Log.w("AvoskaEngine", "Could not read the file catalogue", it)
            }, onWriteError = {
                android.util.Log.w("AvoskaEngine", "Could not write the file catalogue yet", it)
            }, onWritten = DebugHooks.engineTrace::catalogueWritten, beforeRead = { bringMovedFilesBack(BridgeProcess, home) }),
            decisions = decisions,
            transferHost = checkNotNull(host),
            userHolds = settings.userHolds(),
            network = settings.preferences.map { it.networkJson() }
                .stateIn(appScope, SharingStarted.Eagerly, settings.preferences.value.networkJson()),
            trace = DebugHooks.engineTrace,
            dataUsed = { settings.addDataUsed(YearMonth.now(), it) },
            peerLinks = peerLinks,
            localFound = localFound,
            decide = ::decision,
            allowOnce = ::allowOnce,
            changesHold = allowance::hold,
            pendingRestore = pendingRestore,
            storageLow = context::isStorageLow,
            identityRefused = { settings.setRestoreNotice(true) },
            requestsRead = { requests ->
                withContext(Dispatchers.Main) {
                    RequestNotifications(context).apply { createChannel() }.update(requests, onScreen = visibleActivities > 0)
                }
            },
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
