package app.avoska.ui.files

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.avoska.R
import app.avoska.engine.ChangeProblem
import app.avoska.engine.PhoneChange
import app.avoska.engine.SyncEngine
import app.avoska.open.MimeTypes
import app.avoska.ui.common.AppIcon
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.common.formatSize
import app.avoska.ui.common.percent
import app.avoska.ui.pendingChangesBounds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private const val STOP_TIMEOUT_MILLIS = 5_000L

/** Every folder's waiting changes, counted by state; none while the queue cannot be read. */
internal fun pendingChangesSummary(engine: SyncEngine, scope: CoroutineScope): StateFlow<ChangesSummary> =
    combine(engine.phoneChanges, engine.copies, engine.changeQueueReadable) { queue, copies, readable ->
        if (readable) changesSummary(pendingChangeRows(queue, copies)) else ChangesSummary()
    }.stateIn(scope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), ChangesSummary())

/** The Pending changes screen: every change from the phone no computer has confirmed, with its folder's label. */
class PendingChangesViewModel(private val engine: SyncEngine) : ViewModel() {
    val rows: StateFlow<List<PendingChangeRow>> = combine(engine.phoneChanges, engine.copies, ::pendingChangeRows)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), pendingChangeRows(engine.phoneChanges.value, engine.copies.value))

    val labels: StateFlow<Map<String, String>> = engine.status.map { status -> status.folders.associate { it.id to it.label } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), engine.status.value.folders.associate { it.id to it.label })

    /** False while the queue cannot be read: the screen says so, as Files does with Reset changes. */
    val readable: StateFlow<Boolean> = engine.changeQueueReadable

    private val notCancelled = MutableStateFlow(false)

    /** A cancel came too late: a computer may have the change. */
    val cancelFailed: StateFlow<Boolean> = notCancelled.asStateFlow()

    fun cancel(id: String) {
        viewModelScope.launch { if (!engine.cancelChange(id)) notCancelled.value = true }
    }

    fun cancelFailedShown() { notCancelled.value = false }
}

/**
 * A strip under the tabs of Files and at the top of the folder list while changes from the phone
 * wait, such as "3 changes wait for the next Sync", or [requests] computers ask to connect, which
 * make it stand out; it opens the Pending changes screen.
 */
@Composable
internal fun PendingChangesStrip(summary: ChangesSummary, requests: Int, onOpen: () -> Unit) {
    if (summary.count == 0 && requests == 0) return
    val label = stringResource(if (requests == 0) R.string.pending_changes_open else R.string.device_requests_open)
    Surface(
        color = if (requests == 0) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.primaryContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .pendingChangesBounds(RoundedCornerShape(12.dp)),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .clickable(onClickLabel = label, role = Role.Button, onClick = onOpen)
                .heightIn(min = 40.dp)
                .padding(start = 16.dp, end = 8.dp),
        ) {
            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                if (requests > 0) {
                    Text(
                        pluralStringResource(R.plurals.device_requests, requests, requests),
                        fontSize = 15.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (summary.count > 0) {
                    Text(
                        summaryText(summary),
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = when {
                            requests > 0 -> LocalContentColor.current
                            summary.notSent > 0 || summary.failedCopies > 0 -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
            Icon(painterResource(R.drawable.ic_next), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
fun PendingChangesScreen(
    viewModel: PendingChangesViewModel,
    onBack: () -> Unit,
    /** The questions of computers that ask to connect, above the changes; null when none asks. */
    deviceRequests: (@Composable () -> Unit)? = null,
) {
    val rows by viewModel.rows.collectAsStateWithLifecycle()
    val labels by viewModel.labels.collectAsStateWithLifecycle()
    val cancelFailed by viewModel.cancelFailed.collectAsStateWithLifecycle()
    val readable by viewModel.readable.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val notCancelled = stringResource(R.string.message_change_not_cancelled)
    LaunchedEffect(cancelFailed) {
        if (cancelFailed) {
            viewModel.cancelFailedShown()
            snackbar.showSnackbar(notCancelled)
        }
    }
    // The whole screen grows out of the strip and shrinks back into it.
    Surface(Modifier.fillMaxSize().pendingChangesBounds(RoundedCornerShape(12.dp)), color = MaterialTheme.colorScheme.background) {
        Scaffold(
            topBar = { AppTopBar(stringResource(R.string.pending_changes_title), onBack = onBack) },
            snackbarHost = { SnackbarHost(snackbar) },
            containerColor = MaterialTheme.colorScheme.background,
        ) { padding ->
            val separator = stringResource(R.string.separator)
            LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
                deviceRequests?.let { item(key = "/requests") { Column(Modifier.padding(horizontal = 12.dp)) { it() } } }
                if (!readable || (rows.isEmpty() && deviceRequests == null)) {
                    item(key = "/note") {
                        Text(
                            stringResource(if (readable) R.string.pending_changes_empty else R.string.changes_unreadable),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(24.dp),
                        )
                    }
                }
                if (!readable) return@LazyColumn
                items(rows, key = { it.change.id }) { row ->
                    val change = row.change
                    val label = labels[change.folderId] ?: change.folderId
                    val path = change.from ?: change.to.orEmpty()
                    PendingChangeItem(row, label, searchPath(path.substringBeforeLast('/', ""), label, separator), viewModel::cancel)
                }
            }
        }
    }
}

/** A change on up to two lines, its folder and directory, its state, and Cancel or Dismiss. */
@Composable
private fun PendingChangeItem(row: PendingChangeRow, label: String, place: String, onCancel: (String) -> Unit) {
    val change = row.change
    val text = changeText(change, label)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 16.dp, end = 4.dp),
    ) {
        AppIcon(changeIcon(change))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(text, fontSize = 16.sp, lineHeight = 22.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                place,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                changeStateText(row, full = true),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = changeStateColor(row),
            )
        }
        if (row.cancellable) {
            val (action, description) = if (row.failed) R.string.change_dismiss to R.string.change_dismiss_description
                else R.string.cancel to R.string.change_cancel_description
            val spoken = stringResource(description, text)
            TextButton(onClick = { onCancel(change.id) }, modifier = Modifier.semantics { contentDescription = spoken }) {
                Text(stringResource(action), fontSize = 15.sp)
            }
        }
    }
}

private fun changeIcon(change: PhoneChange): Int = when {
    change.directory -> R.drawable.ic_folder
    MimeTypes.isVideo(change.from ?: change.to.orEmpty()) -> R.drawable.ic_video
    else -> R.drawable.ic_doc
}

/** Why a change was not sent, as part of a sentence: "no computer confirmed it". */
@Composable
internal fun changeProblemText(problem: ChangeProblem?): String = when (problem?.reason) {
    ChangeProblem.Reason.NO_SPACE ->
        if (problem.neededBytes == 0L) stringResource(R.string.change_problem_space_short)
        else stringResource(R.string.change_problem_space, formatSize(problem.neededBytes), formatSize(problem.freeBytes))
    ChangeProblem.Reason.NOT_CONFIRMED -> stringResource(R.string.change_problem_not_confirmed)
    ChangeProblem.Reason.STORAGE -> stringResource(R.string.change_problem_storage)
    ChangeProblem.Reason.OTHER, null -> stringResource(R.string.change_problem_other)
}

/** The same in a few words for the one line of a Files row; null when there is nothing to name. */
@StringRes
private fun shortProblem(problem: ChangeProblem?): Int? = when (problem?.reason) {
    ChangeProblem.Reason.NO_SPACE -> R.string.change_problem_space_short
    ChangeProblem.Reason.NOT_CONFIRMED -> R.string.change_problem_not_confirmed_short
    ChangeProblem.Reason.STORAGE -> R.string.change_problem_storage_short
    ChangeProblem.Reason.OTHER, null -> null
}

/** "sent with the next Sync", "copying… 40%", "sent", "could not copy" or "not sent: not confirmed"; [full] has room for the details. */
@Composable
internal fun changeStateText(row: PendingChangeRow, full: Boolean = false): String {
    if (row.notSent) {
        val problem = if (full) changeProblemText(row.change.problem) else shortProblem(row.change.problem)?.let { stringResource(it) }
        return problem?.let { stringResource(R.string.change_not_sent_because, it) } ?: stringResource(R.string.change_not_sent)
    }
    val copy = row.copy
    return when {
        copy?.failed == true -> stringResource(R.string.change_copy_failed)
        copy != null -> copy.totalBytes?.takeIf { it > 0 }
            ?.let { stringResource(R.string.change_copying_percent, percent(copy.doneBytes, it)) }
            ?: stringResource(R.string.change_copying)
        row.change.state == PhoneChange.State.COPYING -> stringResource(R.string.change_copying)
        row.change.state == PhoneChange.State.CONFIRMED -> stringResource(R.string.change_confirmed)
        else -> stringResource(R.string.change_waiting)
    }
}

@Composable
internal fun changeStateColor(row: PendingChangeRow) =
    if (row.failed || row.notSent) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary

/** "Deleting Notes.pdf", "Renaming A to B", "Moving A to Movies / Courses". */
@Composable
internal fun changeText(change: PhoneChange, label: String): String {
    val name = (change.from ?: change.to).orEmpty().substringAfterLast('/')
    return when (change.shownKind) {
        ChangeKind.ADD -> stringResource(R.string.change_new, name)
        ChangeKind.DELETE -> stringResource(R.string.change_delete, name)
        ChangeKind.RENAME -> stringResource(R.string.change_rename, name, change.to.orEmpty().substringAfterLast('/'))
        ChangeKind.MOVE -> stringResource(R.string.change_move, name, groupTitle(change.to.orEmpty().substringBeforeLast('/', ""), label))
    }
}

/** What a Files row's change does, the line above its state: "Renaming to …", "Deleting with Series". */
@Composable
internal fun rowChangeText(change: RowChange, label: String): String {
    val phone = change.pending.change
    if (change.inside) {
        val folder = phone.from.orEmpty().substringAfterLast('/')
        return when (change.kind) {
            ChangeKind.DELETE -> stringResource(R.string.row_change_inside_delete, folder)
            ChangeKind.RENAME -> stringResource(R.string.row_change_inside_rename, folder)
            ChangeKind.MOVE, ChangeKind.ADD -> stringResource(R.string.row_change_inside_move, folder)
        }
    }
    return when (change.kind) {
        ChangeKind.ADD -> stringResource(R.string.row_change_add)
        ChangeKind.DELETE -> stringResource(R.string.row_change_delete)
        ChangeKind.RENAME -> stringResource(R.string.row_change_rename, phone.to.orEmpty().substringAfterLast('/'))
        ChangeKind.MOVE -> stringResource(R.string.row_change_move, groupTitle(phone.to.orEmpty().substringBeforeLast('/', ""), label))
    }
}

/** The file menu's cancel of a row's change: Cancel deletion, Cancel rename, Cancel move, Cancel adding or Dismiss. */
internal fun cancelLabel(change: RowChange): Int = when {
    change.pending.failed -> R.string.change_dismiss
    else -> when (change.kind) {
        ChangeKind.ADD -> R.string.action_cancel_add
        ChangeKind.DELETE -> R.string.action_cancel_delete
        ChangeKind.RENAME -> R.string.action_cancel_rename
        ChangeKind.MOVE -> R.string.action_cancel_move
    }
}

/** One state: "2 changes wait for the next Sync", "2 changes · sent". Several: "1 sent · 1 waits for the next Sync". */
@Composable
private fun summaryText(summary: ChangesSummary): String {
    val count = summary.count
    val parts = listOf(
        summary.failedCopies to R.plurals.changes_copy_failed,
        summary.notSent to R.plurals.changes_part_not_sent,
        summary.copying to R.plurals.changes_copying,
        summary.sent to R.plurals.changes_sent,
        summary.waiting to R.plurals.changes_part_waiting,
    ).filter { it.first > 0 }
    val only = parts.singleOrNull() ?: return parts.map { (n, text) -> pluralStringResource(text, n, n) }
        .joinToString(stringResource(R.string.separator))
    val state = when (only.second) {
        R.plurals.changes_part_waiting -> return pluralStringResource(R.plurals.changes_waiting, count, count)
        R.plurals.changes_part_not_sent -> return pluralStringResource(R.plurals.changes_not_sent, count, count)
        R.plurals.changes_copy_failed -> stringResource(R.string.change_copy_failed)
        R.plurals.changes_copying -> stringResource(R.string.change_copying)
        else -> stringResource(R.string.change_confirmed)
    }
    return pluralStringResource(R.plurals.changes_count, count, count) + stringResource(R.string.separator) + state
}
