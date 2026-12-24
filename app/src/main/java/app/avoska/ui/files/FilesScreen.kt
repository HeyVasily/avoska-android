package app.avoska.ui.files

import android.content.ActivityNotFoundException
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape

import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import app.avoska.ui.common.folderAgeText
import app.avoska.R
import app.avoska.engine.Entry
import app.avoska.engine.EntryState
import app.avoska.engine.FileKind
import app.avoska.engine.FolderOffer
import app.avoska.engine.RunStage
import app.avoska.engine.SyncFailure
import app.avoska.engine.NetworkWait
import app.avoska.engine.TransferClass
import app.avoska.engine.TransferPause
import app.avoska.open.FileOpener
import app.avoska.player.LocalPlaybackBarPlace
import app.avoska.player.playbackBarEdges
import app.avoska.ui.common.AppIcon
import app.avoska.ui.common.AccentOutlinedButton
import app.avoska.ui.common.TextAndActions
import app.avoska.ui.common.ThinProgress
import app.avoska.ui.common.formatProgress
import app.avoska.ui.common.formatSelection
import app.avoska.ui.common.formatSize
import app.avoska.ui.common.isLargeText
import app.avoska.ui.common.percent
import app.avoska.ui.common.timeLeftText
import app.avoska.ui.theme.LocalStatusColors
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

@Composable
fun FilesScreen(
    viewModel: FilesViewModel,
    onBack: (() -> Unit)?,
    /** Opens a folder of a shared folder: its ID and path. */
    onOpenFolder: (folderId: String, path: String) -> Unit,
    onOpenSettings: () -> Unit,
    onSyncNetwork: () -> Unit = {},
    /** Opens "Download large files on". */
    onLargeNetwork: () -> Unit = onSyncNetwork,
    notificationDenials: Flow<Unit> = emptyFlow(),
    /** Opens the Folder password screen for a folder and device; true to accept the device's offer. */
    onFolderPassword: (folderId: String, deviceId: String, forOffer: Boolean) -> Unit = { _, _, _ -> },
    onAccepted: (FolderOffer) -> Unit = {},
    active: Boolean = true,
    onOpenNetworkServers: () -> Unit = {},
    /** Computers that ask to connect, for the strip that opens the Pending changes screen. */
    connectRequests: Int = 0,
    /** Opens the Pending changes screen from the strip of changes. */
    onOpenChanges: () -> Unit = {},
    /** Opens Your computers from the Finish setup banner and the status sheet. */
    onFinishSetup: () -> Unit = {},
    /** Opens View log from the status sheet. */
    onViewLog: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val query by viewModel.search.query.collectAsStateWithLifecycle()
    // The search screen of its own closes by going back; a folder's search returns to its files.
    val closeSearch = if (viewModel.searchOnly) onBack ?: {} else viewModel.search::close
    BackHandler(enabled = query != null && !viewModel.searchOnly) { viewModel.search.close() }
    val sortMenu = SortMenuState(state.sort, state.sortMenu, viewModel::showSortMenu, viewModel::dismissSortMenu, viewModel::selectSort)
    LaunchedEffect(state.accepted, active) {
        if (active && state.accepted != null) viewModel.consumeAccepted()?.let(onAccepted)
    }
    val snackbar = remember { SnackbarHostState() }
    val message = state.message?.let {
        when (it) {
            FilesMessage.FileMissing -> stringResource(R.string.message_file_missing)
            FilesMessage.NoApp -> stringResource(R.string.message_no_app)
            FilesMessage.DownloadUnavailable -> stringResource(R.string.message_download_unavailable)
            FilesMessage.SyncNotStarted -> stringResource(R.string.message_sync_not_started)
            FilesMessage.SyncNotChanged -> stringResource(R.string.message_sync_not_changed)
            is FilesMessage.DownloadNeedsSpace -> stringResource(R.string.space_needed, formatSize(it.bytes))
            FilesMessage.SelectionNotSaved -> stringResource(R.string.message_selection_not_saved)
            FilesMessage.ChangeNotCancelled -> stringResource(R.string.message_change_not_cancelled)
            is FilesMessage.ChangeRefused -> stringResource(app.avoska.ui.share.refusalText(it.refusal))
            FilesMessage.ChangePending -> stringResource(R.string.message_change_pending)
            FilesMessage.ChangesNotReset -> stringResource(R.string.message_changes_not_reset)
            FilesMessage.SavedToDownloads -> stringResource(R.string.message_saved_to_downloads)
            FilesMessage.SaveFailed -> stringResource(R.string.message_save_failed)
            is FilesMessage.FolderAcceptFailed -> stringResource(R.string.folder_accept_failed, it.offer.label)
        }
    }
    val scope = rememberCoroutineScope()
    NotificationDenialSnackbar(notificationDenials, snackbar, active)
    val retry = stringResource(R.string.retry)
    LaunchedEffect(state.message) {
        if (message != null) {
            // Cleared at once so it never repeats; shown in a scope the cleared state does not cancel.
            val failure = state.message as? FilesMessage.FolderAcceptFailed
            viewModel.messageShown()
            scope.launch {
                val result = snackbar.showSnackbar(
                    message,
                    actionLabel = retry.takeIf { failure != null },
                    withDismissAction = failure != null,
                )
                if (failure != null) viewModel.finishOfferRetry(failure, retry = result == SnackbarResult.ActionPerformed)
            }
        }
    }
    // Leaving cancels a pending open; a configuration change (rotation, theme) does not.
    val activity = LocalActivity.current
    val context = LocalContext.current
    LaunchedEffect(state.open) {
        val request = state.open ?: return@LaunchedEffect
        // Nothing suspends from here on, so the consumed state cannot cancel the open. Started from
        // the current activity, so Back in the other app returns here.
        viewModel.openConsumed()
        val from = activity ?: context
        val result = if (request.share) FileOpener.share(from, request.target) else FileOpener.open(from, request.target, request.chooseApp)
        viewModel.opened(request, result)
    }
    val allowInstallsSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        viewModel.allowInstallsReturned(context.packageManager.canRequestPackageInstalls())
    }
    fun leftScreen() {
        if (activity?.isChangingConfigurations != true) viewModel.cancelPendingOpen()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { leftScreen() }
    DisposableEffect(viewModel) { onDispose { leftScreen() } }

    // The header scrolls away with the list; it stays for search and over a message.
    val header = rememberHeaderScroll()
    val showsRows = query == null && !viewModel.searchOnly && state.list is FilesList.Rows
    SideEffect { if (!showsRows) header.show() }

    var showStatus by rememberSaveable { mutableStateOf(false) }
    Scaffold(
        topBar = {
            // Opaque: nothing behind the header shows around or between its banners.
            CollapsingHeader(header, movable = showsRows) {
                val typed = query
                if (typed != null) {
                    SearchTopBar(typed, viewModel.search::type, closeSearch, sortMenu)
                } else {
                    FilesTopBar(
                        state.title, state.details, onBack, onOpenSettings, onOpenStatus = { showStatus = true }, state.age,
                    ) {
                        SearchAction(viewModel.search::open)
                        SortMenu(sortMenu)
                    }
                }
                if (!viewModel.searchOnly) {
                    FinishSetupBanner(state.notReady, onFinishSetup)
                    FolderBanners(
                        viewModel.folderId, state.offline, state.offers, state.passwordProblem, viewModel::turnOffOfflineMode,
                        viewModel::acceptOffer, viewModel::ignoreOffer, onFolderPassword,
                    )
                    val selectionLost by viewModel.selectionLost.collectAsStateWithLifecycle()
                    if (selectionLost) SelectionLostBanner(viewModel::confirmSelection)
                    if (!state.changesReadable) ChangesUnreadableBanner(viewModel::requestResetChanges)
                    state.introducerOffer?.let { offer ->
                        IntroducerBanner(offer) { accept -> viewModel.answerIntroducerOffer(offer.deviceId, accept) }
                    }
                }
                Tabs(state, viewModel::selectTab)
                if (!viewModel.searchOnly) {
                    val changes by viewModel.changesSummary.collectAsStateWithLifecycle()
                    PendingChangesStrip(changes, connectRequests, onOpenChanges)
                }
            }
        },
        bottomBar = {
            SyncBottomBar(
                bar = (state.bar as? SyncBar.Idle)?.let { idle ->
                    idle.copy(showSelectionHint = (state.list as? FilesList.Rows)?.selectHint ?: idle.showSelectionHint)
                } ?: state.bar,
                onSync = viewModel::barAction,
                onPause = viewModel::pause,
                onResume = viewModel::resume,
                onSyncNetwork = onSyncNetwork,
                onStop = viewModel::stop,
                reason = state.details.reason,
                onOpenStatus = { showStatus = true },
            )
        },
        snackbarHost = {
            Column {
                SnackbarHost(snackbar)
                state.tapDownload?.takeIf { active }?.let { download ->
                    Snackbar(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        action = {
                            TextButton(onClick = { viewModel.cancelTapDownload(download) }) {
                                Text(stringResource(R.string.cancel), color = SnackbarDefaults.actionContentColor)
                            }
                        },
                    ) { Text(stringResource(R.string.tap_downloading)) }
                }
            }
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        @Composable
        fun fileRow(row: FileRow, path: String? = null) = FileRowItem(
            row = row,
            onClick = {
                when {
                    // A file added on the phone is not in the folder yet: only its menu applies.
                    row.added -> viewModel.showMenu(row.entry.ref)
                    row.entry.isFolder -> onOpenFolder(row.entry.ref.folderId, row.entry.ref.path)
                    else -> viewModel.openFile(row)
                }
            },
            onToggle = { viewModel.toggleKeep(row, it) },
            onMenu = { viewModel.showMenu(row.entry.ref) },
            path = path,
            folderLabel = path?.let { state.search?.labels?.get(row.entry.ref.folderId) } ?: state.folderLabel,
        )
        val search = state.search?.takeIf { query != null }
        if (search != null) {
            SearchList(search, padding) { row, path -> fileRow(row, path) }
        } else if (!viewModel.searchOnly) {
            val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
            ListPullToRefresh(refreshing, viewModel::refresh, padding) { inner ->
                when (val list = state.list) {
                    is FilesList.Rows -> {
                        val listState = rememberListStateHeldAtTop()
                        val headerScroll = remember(listState) { header.connection { listState.canScrollForward } }
                        LazyColumn(Modifier.fillMaxSize().nestedScroll(headerScroll), listState, contentPadding = inner) {
                            fun rows(entries: List<FileRow>) {
                                items(entries, key = { it.entry.ref.path }) { row -> fileRow(row) }
                            }
                            val groups = list.groups
                            if (groups == null) rows(list.entries) else groups.forEach { group ->
                                // File paths never start with "/", so these keys stay apart from the rows' keys.
                                item(key = "/" + group.path) {
                                    GroupHeader(
                                        groupTitle(group.path, state.folderLabel), group.localBytes,
                                        onRemove = { viewModel.requestRemoveGroup(group) }.takeIf { group.removable },
                                    )
                                }
                                rows(group.rows)
                            }
                        }
                    }
                    // Scrolls, so a pull on the message refreshes too.
                    else -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { ListMessage(list, inner) }
                }
            }
        }
    }

    if (showStatus) {
        SyncStatusSheet(
            state.details,
            StatusActions(
                onTurnOffOffline = viewModel::turnOffOfflineMode,
                onRetryStart = viewModel::retryEngineStart,
                onNetworkServers = onOpenNetworkServers,
                onChangesNetwork = onSyncNetwork,
                onComputers = onFinishSetup,
                onLookAgain = viewModel::refresh,
                onFolderPassword = { folder, device -> onFolderPassword(folder, device, false) },
                onResume = viewModel::resumeHeld,
                onSync = viewModel::barAction,
                onFreeSpace = viewModel::showLargestOnDevice,
                onChanges = onOpenChanges,
                onViewLog = onViewLog,
                onSettings = onOpenSettings,
            ),
            state.folderLabels,
            ageText = folderAgeText(state.age).takeIf { isLargeText() },
            onDismiss = { showStatus = false },
        )
    }
    state.menu?.let { row ->
        FileMenuSheet(
            row = row,
            canDownload = state.canDownload,
            onAction = { viewModel.onMenuAction(row, it) },
            onDismiss = viewModel::dismissMenu,
        )
    }
    state.confirmDownload?.let {
        MeteredDownloadDialog(it, { viewModel.confirmDownload(it) }, viewModel::dismissDownload)
    }
    state.once?.let { confirm ->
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
    state.confirmRemove?.let { RemoveDialog(it, onConfirm = viewModel::confirmRemove, onDismiss = viewModel::dismissRemove) }
    state.confirmRemoveGroup?.let { group ->
        RemoveGroupDialog(
            group,
            groupTitle(group.path, state.folderLabel),
            onConfirm = { viewModel.confirmRemoveGroup(group) },
            onDismiss = viewModel::dismissRemoveGroup,
        )
    }
    state.fileDetails?.let { DetailsDialog(it, onDismiss = viewModel::dismissDetails) }
    state.confirmDelete?.let { DeleteDialog(it, onConfirm = viewModel::confirmDelete, onDismiss = viewModel::dismissDelete) }
    state.change?.let { dialog ->
        if (dialog.move) {
            val dirs by viewModel.moveDirs.collectAsStateWithLifecycle()
            // A search result can be in another shared folder.
            val label = state.search?.labels?.get(dialog.ref.folderId) ?: state.folderLabel
            MoveDialog(dialog, label, dirs, viewModel::moveIn, onConfirm = { viewModel.confirmChange(dialog.ref.name) }, onDismiss = viewModel::dismissChange)
        } else {
            RenameDialog(dialog, onConfirm = viewModel::confirmChange, onDismiss = viewModel::dismissChange)
        }
    }
    if (state.confirmReset) ResetChangesDialog(onConfirm = viewModel::confirmResetChanges, onDismiss = viewModel::dismissResetChanges)
    state.noPlayer?.let { noPlayer ->
        NoPlayerDialog(
            showAddress = noPlayer.showAddress,
            onGetVlc = { viewModel.vlcPageOpened(FileOpener.getVlc(activity ?: context)) },
            onDismiss = viewModel::dismissNoPlayer,
        )
    }
    state.allowInstalls?.takeIf { !it.inSettings }?.let {
        AllowInstallsDialog(
            onOpenSettings = {
                try {
                    allowInstallsSettings.launch(FileOpener.allowInstallsIntent(context))
                    viewModel.allowInstallsInSettings()
                } catch (_: ActivityNotFoundException) {
                    viewModel.dismissAllowInstalls()
                }
            },
            onDismiss = viewModel::dismissAllowInstalls,
        )
    }
}

/**
 * A list at its top stays there when rows arrive above the first one, as they do after a start: the files
 * on the device come first, the others once the index is read. By default the list follows its first row.
 */
@Composable
private fun rememberListStateHeldAtTop(): LazyListState {
    val state = rememberLazyListState()
    SideEffect {
        val atTop = state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0
        if (atTop && !state.isScrollInProgress) state.requestScrollToItem(0)
    }
    return state
}

@Composable
private fun Tabs(state: FilesUiState, onSelect: (FilesTab) -> Unit) {
    val selected = state.tab.ordinal
    PrimaryTabRow(
        selectedTabIndex = selected,
        containerColor = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.primary,
        indicator = {
            TabRowDefaults.SecondaryIndicator(
                Modifier.tabIndicatorOffset(selected, matchContentSize = false),
                height = 3.dp,
                color = MaterialTheme.colorScheme.primary,
            )
        },
        divider = { HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant) },
    ) {
        val labels = listOf(
            stringResource(R.string.tab_all_files),
            state.onDeviceBytes?.takeUnless { isLargeText() }?.let { stringResource(R.string.tab_on_device, formatSize(it)) }
                ?: stringResource(R.string.tab_on_device_plain),
        )
        FilesTab.entries.forEachIndexed { i, tab ->
            Tab(
                selected = i == selected,
                onClick = { onSelect(tab) },
                selectedContentColor = MaterialTheme.colorScheme.primary,
                unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ) {
                Box(
                    Modifier.heightIn(min = 48.dp).padding(horizontal = 8.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(labels[i], style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

/** Search results with each row's folder under its name, or the message that nothing matches. */
@Composable
private fun SearchList(
    search: SearchResults,
    padding: PaddingValues,
    row: @Composable (FileRow, String) -> Unit,
) {
    search.waiting?.let {
        ListMessage(it, padding)
        return
    }
    if (search.rows.isEmpty()) {
        Column(Modifier.padding(padding)) {
            if (search.unsearched > 0) UnsearchedNote()
            Text(
                stringResource(R.string.search_no_match, search.query),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(24.dp),
            )
        }
        return
    }
    val separator = stringResource(R.string.separator)
    LazyColumn(Modifier.fillMaxSize(), rememberLazyListState(), contentPadding = padding) {
        if (search.unsearched > 0) item(key = "/unsearched") { UnsearchedNote() }
        // Folder IDs never contain a newline, so the keys of different folders stay apart.
        items(search.rows, key = { it.entry.ref.folderId + "\n" + it.entry.ref.path }) { found ->
            val ref = found.entry.ref
            row(found, searchPath(ref.parent, search.labels[ref.folderId] ?: ref.folderId, separator))
        }
    }
}

/** Above search results while some shared folders could not be searched yet. */
@Composable
private fun UnsearchedNote() {
    Text(
        stringResource(R.string.search_some_unsearched),
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

/** Why a list has no rows: getting it, unavailable, offline, empty and the like. */
@Composable
private fun ListMessage(list: FilesList, padding: PaddingValues) {
    val text = when (list) {
        is FilesList.Rows -> return
        FilesList.Removed -> stringResource(R.string.folder_removed)
        FilesList.NothingKept -> stringResource(R.string.empty_on_device)
        FilesList.Empty -> stringResource(R.string.empty_folder)
        FilesList.Offline -> stringResource(R.string.file_list_offline)
        FilesList.Unavailable -> stringResource(R.string.file_list_unavailable)
        is FilesList.Getting -> list.device?.let { stringResource(R.string.getting_file_list_from, it) }
            ?: stringResource(R.string.getting_file_list)
        is FilesList.NoPeer -> list.device?.let { stringResource(R.string.file_list_no_named_peer, it) }
            ?: stringResource(R.string.file_list_no_peer)
    }
    Row(
        Modifier.padding(padding).padding(24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (list is FilesList.Getting) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** An On device group's heading: its folder and "Remove (14.2 GB)". */
@Composable
private fun GroupHeader(title: String, localBytes: Long, onRemove: (() -> Unit)?) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp),
    ) {
        Text(
            title,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        if (onRemove != null) {
            TextButton(onClick = onRemove) {
                Text(stringResource(R.string.remove_group, formatSize(localBytes)), fontSize = 14.sp)
            }
        } else {
            // Keeps the heading's height without the button.
            Spacer(Modifier.heightIn(min = 40.dp))
        }
    }
}

@Composable
private fun FileRowItem(
    row: FileRow,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onMenu: () -> Unit,
    /** A search result's folder, shown under its name. */
    path: String? = null,
    /** The shared folder's label, for a move to its root. */
    folderLabel: String = "",
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .clickable(onClick = onClick)
            .padding(start = 16.dp),
    ) {
        val entry = row.entry
        AppIcon(rowIcon(entry))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
            Text(entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 16.sp, lineHeight = 22.sp)
            if (path != null) {
                Text(
                    path,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val state = entry.state
            val change = row.change
            if (change != null) {
                // What the change does, then its state, in place of the size and state.
                Text(
                    rowChangeText(change, folderLabel),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    changeStateText(change.pending),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = changeStateColor(change.pending),
                )
            } else if (state is EntryState.Downloading) {
                ThinProgress(
                    progress = state.doneBytes.toFloat() / state.totalBytes.coerceAtLeast(1),
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp).heightIn(max = 4.dp),
                )
                Text(
                    progressSizes(state.doneBytes, state.totalBytes),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.primary,
                )
            } else {
                Text(secondLine(row), fontSize = 13.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.width(12.dp))
        val keepLabel = stringResource(R.string.keep_on_device)
        Switch(
            checked = entry.keep,
            onCheckedChange = onToggle,
            // Until a computer has confirmed its change, the file stays on the phone.
            enabled = !(row.pending && entry.keep) && row.change == null,
            modifier = Modifier.semantics { contentDescription = keepLabel },
        )
        IconButton(onClick = onMenu) {
            Icon(
                painterResource(R.drawable.ic_more),
                contentDescription = stringResource(R.string.more_actions, entry.name),
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
        Spacer(Modifier.width(4.dp))
    }
}

fun rowIcon(entry: Entry): Int = when (entry.kind) {
    FileKind.FOLDER -> R.drawable.ic_folder
    FileKind.VIDEO -> R.drawable.ic_video
    FileKind.DOCUMENT -> R.drawable.ic_doc
}

@Composable
private fun secondLine(row: FileRow) = buildAnnotatedString {
    val entry = row.entry
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val status = LocalStatusColors.current
    val sep = stringResource(R.string.separator)
    withStyle(SpanStyle(color = dim)) { append(sizeText(entry)) }
    // On the On device tab "On device" goes without saying.
    val onDeviceTab = row.onDeviceTab
    val (text, color) = when (val state = entry.state) {
        EntryState.NotSelected -> null to dim
        EntryState.SomeSelected -> null to dim // the size part already says "selected"
        is EntryState.Waiting -> stringResource(
            if (state.queued) R.string.state_waiting else R.string.state_waiting_for_sync,
        ) to MaterialTheme.colorScheme.primary
        EntryState.OnDevice -> (if (onDeviceTab) null else stringResource(R.string.state_on_device)) to status.ok
        EntryState.Outdated -> stringResource(R.string.state_outdated) to status.warn
        is EntryState.Downloading -> null to dim
    }
    if (text != null) {
        withStyle(SpanStyle(color = dim)) { append(sep) }
        withStyle(SpanStyle(color = color)) { append(text) }
    }
}

@Composable
internal fun SyncBottomBar(
    bar: SyncBar,
    onSync: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onSyncNetwork: () -> Unit,
    /** What holds the sync back: the detail line says it, and a tap on it opens the status sheet. */
    reason: SyncReason? = null,
    onOpenStatus: () -> Unit = {},
) {
    // Only when there is work, or as the first hint while nothing is chosen.
    if (bar is SyncBar.Idle && bar.action == null && !bar.showSelectionHint) return
    val place = LocalPlaybackBarPlace.current
    DisposableEffect(place?.transferBars) {
        place?.run { transferBars.intValue++ }
        onDispose { place?.run { transferBars.intValue-- } }
    }
    val video = place?.beside
    val low = video != null || isLargeText()
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
        Row(
            Modifier.windowInsetsPadding(if (video == null) WindowInsets.navigationBars else playbackBarEdges),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                Modifier.weight(3f)
                    .padding(start = 20.dp, end = 16.dp, top = if (low) 8.dp else 16.dp, bottom = if (low) 8.dp else 24.dp),
            ) {
                when (bar) {
                    is SyncBar.Idle -> IdleBar(bar, onSync, reason, onOpenStatus)
                    is SyncBar.Running -> RunningBar(bar, onPause, onResume, onStop, onSyncNetwork, reason, onOpenStatus)
                }
            }
            video?.invoke(Modifier.weight(2f))
        }
    }
}

/**
 * The bar while nothing runs, shown only when there is work: what waits, why, and a small tonal
 * button (36 dp, 48 dp to touch). Download now and Send now ask first where the work waits for its
 * network; the answer runs once on this network.
 */
@Composable
private fun IdleBar(bar: SyncBar.Idle, onAction: () -> Unit, reason: SyncReason?, onOpenStatus: () -> Unit) {
    val action = bar.action ?: return SyncBarRow(stringResource(R.string.select_before_sync), null) {}
    val title = workText(bar.pendingBytes, bar.changes)
    val detail = when {
        reason != null -> barDetail(reason)
        bar.largeWait != null -> largeWaitText(bar.largeWait)
        else -> stringResource(R.string.free_on_device, formatSize(bar.freeBytes))
    }
    SyncBarRow(title, detail, onDetail = onOpenStatus.takeIf { reason != null }) {
        FilledTonalButton(
            onClick = onAction,
            enabled = bar.block == null,
            modifier = Modifier.height(36.dp),
            contentPadding = PaddingValues(horizontal = 16.dp),
        ) {
            val label = when (action) {
                BarAction.DOWNLOAD_NOW -> R.string.action_download_now
                BarAction.SEND_NOW -> R.string.send_now
                BarAction.TRY_AGAIN -> R.string.try_again
            }
            Text(stringResource(label), fontSize = 14.sp)
        }
    }
}

@Composable
private fun RunningBar(
    bar: SyncBar.Running,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onSyncNetwork: () -> Unit,
    reason: SyncReason?,
    onOpenStatus: () -> Unit,
) {
    val autoNetworkPause = bar.pauseReason == TransferPause.NETWORK
    val networkBlocked = bar.resumeBlock.isNetworkBlock()
    val stage = bar.stage
    val title = when {
        bar.starting -> stringResource(R.string.sync_starting)
        bar.paused -> stringResource(R.string.sync_paused)
        stage == RunStage.SENDING_CHANGES -> stringResource(R.string.sending_changes)
        stage == RunStage.PREPARING -> stringResource(R.string.sync_starting)
        else -> stringResource(R.string.syncing_percent, percent(bar.doneBytes, bar.totalBytes))
    }
    // A sync that waits for the network or a computer says for which, as the status line does.
    val held = reason.takeIf { !bar.starting && (bar.resumeBlock != null || (bar.waitingForDevice && !bar.paused)) }
    val detail = when {
        held != null -> barDetail(held)
        bar.starting -> stringResource(R.string.to_download, formatSize(bar.totalBytes))
        bar.resumeBlock != null || autoNetworkPause -> stringResource(R.string.update_waiting_network)
        bar.waitingForDevice && !bar.paused -> stringResource(R.string.sync_waiting_for_device)
        stage == RunStage.SENDING_CHANGES -> pluralStringResource(R.plurals.changes_left, bar.changesLeft, bar.changesLeft)
        stage == RunStage.PREPARING -> bar.totalBytes.takeIf { it > 0 }?.let { stringResource(R.string.to_download, formatSize(it)) }
        else -> stringResource(
            R.string.sync_file_progress,
            progressSizes(bar.doneBytes, bar.totalBytes),
            bar.fileNumber,
            bar.fileCount,
        )
    }
    SyncBarRow(title, detail, bar.secondsLeft.takeIf { stage == RunStage.DOWNLOADING }, onOpenStatus.takeIf { held != null }) {
        if (!bar.starting && (networkBlocked || !autoNetworkPause)) {
            AccentOutlinedButton(
                onClick = when {
                    networkBlocked -> onSyncNetwork
                    bar.paused -> onResume
                    else -> onPause
                },
                enabled = networkBlocked || bar.resumeBlock == null,
                modifier = Modifier.heightIn(min = 48.dp),
                contentPadding = PaddingValues(horizontal = 18.dp),
            ) {
                val label = when {
                    networkBlocked -> R.string.change
                    bar.paused -> R.string.resume
                    else -> R.string.pause
                }
                Text(stringResource(label), fontSize = 15.sp)
            }
        }
        AccentOutlinedButton(
            onClick = onStop,
            modifier = Modifier.heightIn(min = 48.dp),
            contentPadding = PaddingValues(horizontal = 18.dp),
        ) { Text(stringResource(R.string.stop), fontSize = 15.sp) }
    }
    ThinProgress(
        progress = bar.doneBytes.toFloat() / bar.totalBytes.coerceAtLeast(1),
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
    )
}

/** What waits: "6.8 GB to download", "1 change to send", or both. */
@Composable
internal fun workText(bytes: Long, changes: Int): String {
    val sends = pluralStringResource(R.plurals.changes_to_send, changes, changes)
    return when {
        bytes > 0 && changes > 0 -> stringResource(R.string.to_download_and_send, formatSize(bytes), sends)
        bytes > 0 || changes == 0 -> stringResource(R.string.to_download, formatSize(bytes))
        else -> sends
    }
}

@Composable
private fun SyncBarRow(
    title: String,
    detail: String?,
    secondsLeft: Long? = null,
    /** Opens the status sheet from the text, which then has a chevron. */
    onDetail: (() -> Unit)? = null,
    actions: @Composable () -> Unit,
) {
    TextAndActions(
        text = {
            val color = MaterialTheme.colorScheme.onSurfaceVariant
            Column(
                if (onDetail == null) Modifier else Modifier.heightIn(min = 48.dp)
                    .clickable(onClickLabel = stringResource(R.string.status_open), role = Role.Button, onClick = onDetail),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(title, fontSize = 16.sp)
                if (detail != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(detail, Modifier.weight(1f, fill = false), fontSize = 13.sp, lineHeight = 18.sp, color = color)
                    if (onDetail != null) AppIcon(R.drawable.ic_next, Modifier.size(if (isLargeText()) 24.dp else 16.dp))
                }
            }
            secondsLeft?.let {
                Text(timeLeftText(LocalResources.current, it), fontSize = 13.sp, lineHeight = 18.sp, color = color)
            }
        },
        actions = actions,
    )
}

private fun SyncBlock?.isNetworkBlock() = this == SyncBlock.NETWORK_NOT_ALLOWED

@Composable
internal fun sizeText(entry: Entry): String = when (val label = sizeLabel(entry)) {
    is SizeLabel.Size -> formatSize(label.bytes)
    is SizeLabel.Selected -> {
        val (selected, total) = formatSelection(label.bytes, label.totalBytes)
        stringResource(R.string.size_selected, selected, total)
    }
}

@Composable
private fun progressSizes(doneBytes: Long, totalBytes: Long): String {
    val (done, total) = formatProgress(doneBytes, totalBytes)
    return stringResource(R.string.progress_sizes, done, total)
}

@Composable
internal fun NotificationDenialSnackbar(denials: Flow<Unit>, snackbar: SnackbarHostState, active: Boolean) {
    val message = stringResource(R.string.message_notifications_off)
    LaunchedEffect(denials, message, active) {
        if (active) denials.collect { snackbar.showSnackbar(message) }
    }
}
