package app.avoska.ui.files

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.avoska.R
import app.avoska.engine.FolderOffer
import app.avoska.engine.PhoneChange
import app.avoska.ui.theme.LocalStatusColors
import app.avoska.engine.Connection
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.common.SettingsAction
import app.avoska.ui.common.FolderAge
import app.avoska.ui.common.folderAgeText
import app.avoska.ui.common.TextAndActions
import app.avoska.ui.settings.SettingsRow
import app.avoska.ui.settings.passwordProblem

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FilesTopBar(
    title: String,
    details: ConnectionDetails,
    onBack: (() -> Unit)?,
    onOpenSettings: () -> Unit,
    onRetry: () -> Unit,
    onOpenNetworkServers: () -> Unit,
    age: FolderAge? = null,
    /** Shown before Settings. */
    actions: @Composable () -> Unit = {},
) {
    val connection = details.connection
    var showStatus by rememberSaveable { mutableStateOf(false) }
    AppTopBar(
        title = title,
        onBack = onBack,
        subtitle = connectionText(connection),
        subtitleSuffix = folderAgeText(age),
        onSubtitleClick = { showStatus = true },
        subtitleColor = if (connection is Connection.Online) {
            LocalStatusColors.current.ok
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        actions = {
            actions()
            SettingsAction(onOpenSettings)
        },
    )
    if (showStatus) {
        ModalBottomSheet(onDismissRequest = { showStatus = false }) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
                Text(
                    connectionText(connection),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                details.advice?.let {
                    Text(stringResource(it), modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                }
                details.devices.forEach { device ->
                    val state = passwordProblem(device.password) ?: if (device.connected) R.string.connected else R.string.offline
                    SettingsRow(
                        icon = R.drawable.ic_pc,
                        title = device.name ?: device.id.substringBefore('-'),
                        value = stringResource(state),
                    )
                }
                if (details.canRetry) {
                    TextButton(onClick = {
                        showStatus = false
                        onRetry()
                    }) { Text(stringResource(R.string.retry)) }
                }
                if (details.canOpenDiscovery) {
                    TextButton(onClick = {
                        showStatus = false
                        onOpenNetworkServers()
                    }) {
                        Text(stringResource(R.string.network_servers))
                    }
                }
            }
        }
    }
}

@Composable
internal fun FolderBanners(
    folderId: String,
    connection: Connection,
    offers: List<OfferItem>,
    problem: PasswordProblem?,
    onTurnOff: () -> Unit,
    onAccept: (FolderOffer) -> Unit,
    onIgnore: (FolderOffer) -> Unit,
    onFolderPassword: (String, String, Boolean) -> Unit,
) {
    if (connection == Connection.Disabled) {
        OfflineBanner(onTurnOff = onTurnOff)
    }
    problem?.let { problem ->
        Banner(
            text = stringResource(
                R.string.password_banner,
                problem.deviceName,
                stringResource(checkNotNull(passwordProblem(problem.check))),
            ),
            actions = {
                TextButton(onClick = { onFolderPassword(folderId, problem.deviceId, false) }) {
                    Text(stringResource(R.string.password_banner_action), fontSize = 15.sp)
                }
            },
        )
    }
    offers.forEach { PendingFolderBanner(it, onAccept, onIgnore, onFolderPassword) }
}

@Composable
internal fun PendingFolderBanner(
    item: OfferItem,
    onAccept: (FolderOffer) -> Unit,
    onIgnore: (FolderOffer) -> Unit,
    onFolderPassword: (String, String, Boolean) -> Unit,
) {
    val offer = item.offer
    Banner(
        text = if (offer.receiveEncrypted) {
            stringResource(R.string.offer_banner_untrusted_phone, item.deviceName, offer.label)
        } else {
            stringResource(R.string.offer_banner, item.deviceName, offer.label)
        },
        actions = {
            TextButton(onClick = { onIgnore(offer) }) { Text(stringResource(R.string.ignore), fontSize = 15.sp) }
            if (!offer.receiveEncrypted) {
                TextButton(
                    onClick = {
                        if (item.needsPassword) onFolderPassword(offer.folderId, offer.deviceId, true)
                        else onAccept(offer)
                    },
                ) { Text(stringResource(R.string.accept), fontSize = 15.sp) }
            }
        },
    )
}

@Composable
private fun connectionText(status: Connection): String = when (status) {
    Connection.Connecting -> stringResource(R.string.status_connecting)
    is Connection.Online -> pluralStringResource(R.plurals.status_connected, status.total, status.connected, status.total)
    Connection.NoDevice -> stringResource(R.string.status_offline)
    Connection.Disabled -> stringResource(R.string.status_offline_mode)
    is Connection.Failed -> stringResource(R.string.status_engine_failed)
}

@Composable
internal fun OfflineBanner(onTurnOff: () -> Unit, text: Int = R.string.offline_banner) {
    Banner(stringResource(text)) {
        TextButton(onClick = onTurnOff) { Text(stringResource(R.string.turn_off), fontSize = 15.sp) }
    }
}

@Composable
internal fun IntroducerBanner(offer: IntroducerOffer, onAnswer: (Boolean) -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 10.dp)) {
            Text(
                stringResource(R.string.introducer_offer, offer.deviceName),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (offer.failed) {
                Text(stringResource(R.string.introducer_save_failed), color = MaterialTheme.colorScheme.error)
            }
            Row(Modifier.align(Alignment.End)) {
                TextButton(enabled = !offer.saving, onClick = { onAnswer(false) }) { Text(stringResource(R.string.introducer_dismiss)) }
                TextButton(enabled = !offer.saving, onClick = { onAnswer(true) }) {
                    Text(stringResource(if (offer.failed) R.string.retry else R.string.introducer_enable))
                }
            }
        }
    }
}

@Composable
private fun Banner(text: String, actions: @Composable () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        TextAndActions(
            text = {
                Text(
                    text,
                    modifier = Modifier.padding(vertical = 10.dp),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            modifier = Modifier.padding(start = 16.dp, end = 4.dp),
            actions = actions,
        )
    }
}

/**
 * Changes from the phone waiting for a computer. One change shows as its row; several fold into
 * one summary line until Show lists them all, in a scrolling list of bounded height, each with
 * Cancel (Dismiss on a failed copy).
 */
@Composable
internal fun PhoneChangesBanner(
    changes: List<PendingChangeRow>,
    expanded: Boolean,
    onToggle: () -> Unit,
    onCancel: (String) -> Unit,
) {
    if (changes.isEmpty()) return
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 4.dp, top = 2.dp, bottom = 2.dp).animateContentSize()) {
            if (changes.size == 1) {
                ChangeRow(changes.single(), onCancel)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        summaryText(changesSummary(changes)),
                        modifier = Modifier.weight(1f).padding(vertical = 6.dp),
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val state = stringResource(if (expanded) R.string.changes_expanded else R.string.changes_collapsed)
                    TextButton(onClick = onToggle, modifier = Modifier.semantics { stateDescription = state }) {
                        Text(stringResource(if (expanded) R.string.changes_hide else R.string.changes_show), fontSize = 15.sp)
                    }
                }
                if (expanded) {
                    Column(Modifier.heightIn(max = maxChangesHeight()).verticalScroll(rememberScrollState())) {
                        changes.forEach { ChangeRow(it, onCancel) }
                    }
                }
            }
        }
    }
}

/** A change on one line, its state below, and its Cancel beside them however long the names are. */
@Composable
private fun ChangeRow(row: PendingChangeRow, onCancel: (String) -> Unit) {
    val change = row.change
    val copy = row.copy
    val text = changeText(change)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
            Text(
                text,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                when {
                    copy?.failed == true -> stringResource(R.string.change_copy_failed)
                    copy != null -> copy.totalBytes?.takeIf { it > 0 }
                        ?.let { stringResource(R.string.change_copying_percent, app.avoska.ui.common.percent(copy.doneBytes, it)) }
                        ?: stringResource(R.string.change_copying)
                    change.state == PhoneChange.State.CONFIRMED -> stringResource(R.string.change_confirmed)
                    else -> stringResource(R.string.change_waiting)
                },
                fontSize = 13.sp,
                lineHeight = 18.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Cancel drops a change; on a failed copy it dismisses the line. Each names its change.
        val action = when {
            copy?.failed == true -> R.string.change_dismiss to R.string.change_dismiss_description
            change.state != PhoneChange.State.CONFIRMED -> R.string.cancel to R.string.change_cancel_description
            else -> null
        }
        action?.let { (label, description) ->
            val spoken = stringResource(description, text)
            TextButton(onClick = { onCancel(change.id) }, modifier = Modifier.semantics { contentDescription = spoken }) {
                Text(stringResource(label), fontSize = 15.sp)
            }
        }
    }
}

/** One state: "2 changes wait for the next Sync", "2 changes · sent". Several: "1 sent · 1 waits for the next Sync". */
@Composable
private fun summaryText(summary: ChangesSummary): String {
    val count = summary.count
    val parts = listOf(
        summary.failedCopies to R.plurals.changes_copy_failed,
        summary.copying to R.plurals.changes_copying,
        summary.sent to R.plurals.changes_sent,
        summary.waiting to R.plurals.changes_part_waiting,
    ).filter { it.first > 0 }
    val only = parts.singleOrNull() ?: return parts.map { (n, text) -> pluralStringResource(text, n, n) }
        .joinToString(stringResource(R.string.separator))
    val state = when (only.second) {
        R.plurals.changes_part_waiting -> return pluralStringResource(R.plurals.changes_waiting, count, count)
        R.plurals.changes_copy_failed -> stringResource(R.string.change_copy_failed)
        R.plurals.changes_copying -> stringResource(R.string.change_copying)
        else -> stringResource(R.string.change_confirmed)
    }
    return pluralStringResource(R.plurals.changes_count, count, count) + stringResource(R.string.separator) + state
}

/**
 * About five changes, and at most a third of the window, so in landscape the file list keeps
 * room; more scroll inside the banner.
 */
@Composable
private fun maxChangesHeight(): Dp {
    val window = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    return minOf(240.dp, window / 3)
}

@Composable
private fun changeText(change: PhoneChange): String = when (change.kind) {
    PhoneChange.Kind.NEW -> stringResource(R.string.change_new, change.to.orEmpty().substringAfterLast('/'))
    PhoneChange.Kind.DELETE -> stringResource(R.string.change_delete, change.from.orEmpty().substringAfterLast('/'))
    // A new name in the same directory is a rename; another directory is a move, shown with its path.
    PhoneChange.Kind.RENAME -> {
        val from = change.from.orEmpty()
        val to = change.to.orEmpty()
        if (from.substringBeforeLast('/', "") == to.substringBeforeLast('/', "")) {
            stringResource(R.string.change_rename, from.substringAfterLast('/'), to.substringAfterLast('/'))
        } else {
            stringResource(R.string.change_move, from.substringAfterLast('/'), to)
        }
    }
}

/** The queue of changes could not be read: nothing is removed from the phone until it is reset. */
@Composable
internal fun ChangesUnreadableBanner(onReset: () -> Unit) {
    Banner(stringResource(R.string.changes_unreadable)) {
        TextButton(onClick = onReset) { Text(stringResource(R.string.reset_changes), fontSize = 15.sp) }
    }
}
