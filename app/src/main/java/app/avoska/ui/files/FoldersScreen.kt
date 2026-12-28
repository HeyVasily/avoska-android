package app.avoska.ui.files

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.engine.Connection
import app.avoska.engine.FolderOffer
import app.avoska.engine.SyncEngine
import app.avoska.engine.TransferClass
import app.avoska.ui.common.folderAge
import app.avoska.ui.common.folderAgeText
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import app.avoska.ui.pairing.notReady
import app.avoska.ui.pairing.AcceptMemory
import app.avoska.ui.pairing.offerPlan
import app.avoska.ui.settings.SettingsRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch

data class OfferAcceptance(
    val accepting: Boolean = false,
    val failed: FolderOffer? = null,
    val accepted: FolderOffer? = null,
)

class FoldersViewModel(
    private val engine: SyncEngine,
    private val settings: AppSettings,
    /** The accepts of the setup of computers. */
    val setupAccepts: StateFlow<AcceptMemory> = MutableStateFlow(AcceptMemory()),
) : ViewModel() {
    val status = engine.status
    val preferences = settings.preferences
    private val attempt = MutableStateFlow(OfferAcceptance())
    val acceptance = attempt.asStateFlow()
    private var acceptingOffer: FolderOffer? = null
    private val notChanged = MutableStateFlow(false)

    /** A Stop or Pause could not be saved, so the download goes on. */
    val syncNotChanged = notChanged.asStateFlow()

    fun accept(offer: FolderOffer) {
        if (attempt.value.accepting || attempt.value.accepted != null) return
        val pending = OfferAcceptance(accepting = true)
        acceptingOffer = offer
        attempt.value = pending
        viewModelScope.launch {
            val accepted = engine.acceptFolder(offer)
            if (attempt.value !== pending) return@launch
            acceptingOffer = null
            attempt.value = if (accepted) OfferAcceptance(accepted = offer) else OfferAcceptance(failed = offer)
        }
    }

    fun ignore(offer: FolderOffer) {
        val current = acceptingOffer ?: attempt.value.failed
        if (current?.offerKey == offer.offerKey) {
            acceptingOffer = null
            attempt.value = OfferAcceptance()
        }
        engine.ignoreFolder(offer)
    }

    fun consumeAccepted() = attempt.getAndUpdate { it.copy(accepted = null) }.accepted

    fun finishRetry(offer: FolderOffer, retry: Boolean) {
        if (attempt.value.failed != offer) return
        attempt.value = OfferAcceptance()
        if (retry) accept(offer)
    }

    fun retryEngineStart() = engine.retryEngineStart()

    /** The selection could not be read; the banner stays until a new one is confirmed and saved. */
    val selectionLost: StateFlow<Boolean> = engine.selectionLost
    fun confirmSelection() { viewModelScope.launch { engine.confirmSelection() } }

    /** Every folder's changes from the phone that no computer has confirmed, for the strip that opens them. */
    val changesSummary = pendingChangesSummary(engine, viewModelScope)

    /** The unconfirmed changes from the phone; none while the queue cannot be read. */
    val phoneChanges = engine.phoneChanges
    private val listRefresh = ListRefresh(engine, viewModelScope, folderId = null)
    val refreshing = listRefresh.refreshing
    private val onceState = MutableStateFlow<OnceConfirm?>(null)
    /** The question before something runs once on a network its levels do not allow. */
    val once = onceState.asStateFlow()

    /** Pull to refresh, as on a folder's files. */
    fun refresh() {
        val status = engine.status.value
        refreshConfirm(status)?.let { onceState.value = it; return }
        if (status.changesWait != null && status.network != null) engine.syncOnce(setOf(TransferClass.CHANGES))
        listRefresh.start()
    }

    fun barAction() {
        val confirm = (syncBar(engine.status.value) as? SyncBar.Idle)?.confirm
        if (confirm != null) onceState.value = confirm else sync()
    }

    fun dismissOnce() { onceState.value = null }

    fun confirmOnce() {
        val confirm = onceState.value ?: return
        onceState.value = null
        engine.syncOnce(confirm.classes)
        if (confirm.target == OnceTarget.Refresh) listRefresh.start()
    }
    fun turnOffOffline() = settings.setOfflineMode(false)
    fun sync() { engine.startSync() }
    fun pause() { if (!engine.pauseSync()) notChanged.value = true }
    fun resume() { engine.resumeSync() }

    /** The status sheet's Resume: a pause can outlast the sync it ended, which then starts again. */
    fun resumeHeld() { if (!engine.resumeSync()) sync() }
    fun stop() { if (!engine.stopSync()) notChanged.value = true }
    fun syncNotChangedShown() { notChanged.value = false }
}

@Composable
fun FoldersScreen(
    viewModel: FoldersViewModel,
    onOpenFolder: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onSyncNetwork: () -> Unit,
    onAccepted: (FolderOffer) -> Unit,
    /** Opens "Download large files on". */
    onLargeNetwork: () -> Unit = onSyncNetwork,
    onFolderPassword: (String, String, Boolean) -> Unit,
    active: Boolean,
    notificationDenials: Flow<Unit> = emptyFlow(),
    onBack: (() -> Unit)? = null,
    onOpenNetworkServers: () -> Unit,
    /** Opens the search of every shared folder. */
    onSearch: () -> Unit = {},
    /** Computers that ask to connect, for the strip that opens the Pending changes screen. */
    connectRequests: Int = 0,
    /** Opens the Pending changes screen from the strip of changes. */
    onOpenChanges: () -> Unit = {},
    /** Opens Your computers from the Finish setup banner and the status sheet. */
    onFinishSetup: () -> Unit = {},
    /** Opens View log from the status sheet. */
    onViewLog: () -> Unit = {},
    /** Opens the files on the phone, the largest first. */
    onStorage: () -> Unit = {},
) {
    val status by viewModel.status.collectAsStateWithLifecycle()
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val acceptance by viewModel.acceptance.collectAsStateWithLifecycle()
    val notChanged by viewModel.syncNotChanged.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    NotificationDenialSnackbar(notificationDenials, snackbar, active)
    val retry = stringResource(R.string.retry)
    val failure = acceptance.failed
    val failureText = failure?.let { stringResource(R.string.folder_accept_failed, it.label) }
    LaunchedEffect(failure, active) {
        if (active && failure != null && failureText != null) {
            val result = snackbar.showSnackbar(failureText, actionLabel = retry, withDismissAction = true)
            viewModel.finishRetry(failure, result == SnackbarResult.ActionPerformed)
        }
    }
    val notChangedText = stringResource(R.string.message_sync_not_changed)
    LaunchedEffect(notChanged, active) {
        if (active && notChanged) {
            try {
                snackbar.showSnackbar(notChangedText)
            } finally {
                viewModel.syncNotChangedShown()
            }
        }
    }
    val once by viewModel.once.collectAsStateWithLifecycle()
    once?.let { confirm ->
        OnceDialog(
            confirm,
            onChangeSetting = {
                viewModel.dismissOnce()
                if (TransferClass.CHANGES in confirm.classes) onSyncNetwork() else onLargeNetwork()
            },
            onDismiss = viewModel::dismissOnce,
            onConfirm = viewModel::confirmOnce,
        )
    }
    LaunchedEffect(acceptance.accepted, active) {
        if (active && acceptance.accepted != null) viewModel.consumeAccepted()?.let(onAccepted)
    }
    val phoneChanges by viewModel.phoneChanges.collectAsStateWithLifecycle()
    val details = status.syncDetails(prefs, changes = phoneChanges)
    var showStatus by rememberSaveable { mutableStateOf(false) }
    if (showStatus) {
        SyncStatusSheet(
            details,
            StatusActions(
                onTurnOffOffline = viewModel::turnOffOffline,
                onRetryStart = viewModel::retryEngineStart,
                onNetworkServers = onOpenNetworkServers,
                onChangesNetwork = onSyncNetwork,
                onComputers = onFinishSetup,
                onLookAgain = viewModel::refresh,
                onFolderPassword = { folder, device -> onFolderPassword(folder, device, false) },
                onResume = viewModel::resumeHeld,
                onSync = viewModel::barAction,
                onFreeSpace = onStorage,
                onChanges = onOpenChanges,
                onViewLog = onViewLog,
                onSettings = onOpenSettings,
            ),
            status.folders.associate { it.id to it.label },
            ageText = null,
            onDismiss = { showStatus = false },
        )
    }
    Scaffold(
        topBar = {
            FilesTopBar(stringResource(R.string.app_name), details, onBack, onOpenSettings, onOpenStatus = { showStatus = true }) {
                SearchAction(onSearch)
            }
        },
        bottomBar = {
            SyncBottomBar(
                syncBar(status), viewModel::barAction, viewModel::pause, viewModel::resume, viewModel::stop,
                onSyncNetwork, details.reason, onOpenStatus = { showStatus = true },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
        val accepts by viewModel.setupAccepts.collectAsStateWithLifecycle()
        ListPullToRefresh(refreshing, viewModel::refresh, padding) { inner ->
            LazyColumn(Modifier.fillMaxSize(), contentPadding = inner) {
                item(key = "/changes") {
                    val changes by viewModel.changesSummary.collectAsStateWithLifecycle()
                    PendingChangesStrip(changes, connectRequests, onOpenChanges)
                }
                if (status.connection == Connection.Disabled) item { OfflineBanner(viewModel::turnOffOffline) }
                item {
                    val selectionLost by viewModel.selectionLost.collectAsStateWithLifecycle()
                    if (selectionLost) SelectionLostBanner(viewModel::confirmSelection)
                }
                item { FinishSetupBanner(status.notReady(prefs.setup).size, onFinishSetup) }
                items(status.offerItems(status.offerPlan(prefs.setup, accepts).asked)) { offer ->
                    PendingFolderBanner(offer, viewModel::accept, viewModel::ignore, onFolderPassword)
                }
                items(status.folders, key = { it.id }) { folder ->
                    SettingsRow(
                        title = folder.label,
                        icon = R.drawable.ic_folder,
                        hint = folderAgeText(folderAge(folder)),
                        value = pluralStringResource(R.plurals.folder_devices, folder.deviceCount, folder.deviceCount),
                        onClick = { onOpenFolder(folder.id) },
                    )
                }
            }
        }
    }
}
