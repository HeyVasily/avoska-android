package app.avoska.ui.files

import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.avoska.Preferences
import app.avoska.R
import app.avoska.engine.Device
import app.avoska.engine.EngineStatus
import app.avoska.engine.PasswordCheck
import app.avoska.engine.PhoneChange
import app.avoska.engine.SyncFailure
import app.avoska.ui.common.formatSize
import app.avoska.ui.common.lastSeenText
import app.avoska.ui.settings.SettingsRow
import app.avoska.ui.settings.passwordProblem
import app.avoska.ui.theme.LocalStatusColors

/** What the status line and its sheet say: the first [reason] that holds the sync back, or how many [computers] are connected. */
data class SyncDetails(
    val reason: SyncReason?,
    val computers: List<Device>,
    /** The user turned Background sync off. */
    val backgroundOff: Boolean = false,
) {
    val connected: Int get() = computers.count { it.connected }
}

/** Of the computers that can bring [folderId]'s files; of every computer for the folder list, without one. */
internal fun EngineStatus.syncDetails(prefs: Preferences, folderId: String? = null, changes: List<PhoneChange> = emptyList()) =
    SyncDetails(syncReason(this, prefs, folderId, changes), computersOf(folderId), backgroundOff = !prefs.backgroundSync)

/** Where the sheet's one button leads, by the reason. */
internal class StatusActions(
    val onTurnOffOffline: () -> Unit = {},
    val onRetryStart: () -> Unit = {},
    val onNetworkServers: () -> Unit = {},
    val onChangesNetwork: () -> Unit = {},
    /** Your computers: adds one, or shows how to accept the phone. */
    val onComputers: () -> Unit = {},
    val onLookAgain: () -> Unit = {},
    val onFolderPassword: (folderId: String, deviceId: String) -> Unit = { _, _ -> },
    val onResume: () -> Unit = {},
    /** The sync bar's button, which can ask first. */
    val onSync: () -> Unit = {},
    val onFreeSpace: () -> Unit = {},
    val onChanges: () -> Unit = {},
    val onViewLog: () -> Unit = {},
    val onSettings: () -> Unit = {},
)

/** The status line: a few words that fit beside the chevron at twice the text size on a 320 dp screen. */
@Composable
internal fun statusLine(details: SyncDetails): String = when (val reason = details.reason) {
    null -> stringResource(R.string.status_online, details.connected, details.computers.size)
    else -> stringResource(statusWords(reason))
}

@Composable
internal fun statusColor(reason: SyncReason?): Color = when (reason) {
    null -> LocalStatusColors.current.ok
    SyncReason.OfflineMode, SyncReason.Connecting -> MaterialTheme.colorScheme.onSurfaceVariant
    else -> LocalStatusColors.current.warn
}

@StringRes
private fun statusWords(reason: SyncReason): Int = when (reason) {
    SyncReason.OfflineMode -> R.string.status_offline_mode
    is SyncReason.EngineFailed -> R.string.status_syncthing_failed
    SyncReason.NoNetwork -> R.string.status_no_network
    SyncReason.WaitingForWifi -> R.string.status_waiting_wifi
    SyncReason.MeteredWifi -> R.string.status_metered_wifi
    SyncReason.Roaming -> R.string.status_roaming
    SyncReason.LocalOnly -> R.string.status_local_only
    SyncReason.NoComputers, SyncReason.FolderWithoutComputers -> R.string.status_no_computers
    SyncReason.Connecting -> R.string.status_connecting
    is SyncReason.NotAccepted -> R.string.status_not_accepted
    is SyncReason.NotFound -> R.string.status_not_found
    is SyncReason.Password -> when (reason.check) {
        PasswordCheck.WRONG -> R.string.status_password_wrong
        PasswordCheck.REQUIRED -> R.string.status_password_required
        PasswordCheck.NOT_ENCRYPTED, PasswordCheck.POSSIBLE -> R.string.status_password_check
    }
    is SyncReason.NotShared -> R.string.status_not_shared
    is SyncReason.FolderPaused -> R.string.status_folder_paused
    is SyncReason.HeldByUser -> if (reason.stopped) R.string.sync_stopped else R.string.sync_paused
    is SyncReason.NoSpace -> R.string.status_no_space
    is SyncReason.Failed -> if (reason.failure == SyncFailure.CONNECTION_LOST) R.string.status_connection_lost else R.string.failure_other
    is SyncReason.ChangesFailed -> R.string.status_change_failed
}

/** The sync bar's detail line: the status line's words, or a few more where the bar has room for the cause. */
@Composable
internal fun barDetail(reason: SyncReason): String = when {
    reason is SyncReason.NoSpace -> stringResource(R.string.space_needed, formatSize(reason.missing))
    reason is SyncReason.Failed && reason.failure != SyncFailure.CONNECTION_LOST -> stringResource(pastFailure(reason.failure))
    else -> stringResource(statusWords(reason))
}

/** [failureTitle] once the sync is over: space that it lacked is free again, else [SyncReason.NoSpace] shows. */
private fun pastFailure(failure: SyncFailure): Int = failureTitle(failure.takeIf { it != SyncFailure.OUT_OF_SPACE } ?: SyncFailure.OTHER)

/** What went wrong in the last sync: the title of the sheet and the text of the notification. */
@StringRes
internal fun failureTitle(failure: SyncFailure): Int = when (failure) {
    SyncFailure.CONNECTION_LOST -> R.string.sheet_connection_lost
    SyncFailure.OUT_OF_SPACE -> R.string.status_no_space
    SyncFailure.NOT_SENT -> R.string.failure_not_sent
    SyncFailure.STORAGE -> R.string.failure_storage
    SyncFailure.LIST_UNREAD -> R.string.failure_list_unread
    SyncFailure.REFUSED -> R.string.failure_refused
    SyncFailure.OTHER -> R.string.failure_other
}

@Composable
private fun sheetTitle(details: SyncDetails): String = when (val reason = details.reason) {
    null -> pluralStringResource(R.plurals.sheet_online, details.computers.size, details.connected, details.computers.size)
    SyncReason.OfflineMode -> stringResource(R.string.sheet_offline_mode)
    is SyncReason.EngineFailed -> stringResource(R.string.sheet_syncthing_failed)
    SyncReason.MeteredWifi -> stringResource(R.string.sheet_metered_wifi)
    SyncReason.Roaming -> stringResource(R.string.sheet_roaming)
    SyncReason.LocalOnly -> stringResource(R.string.sheet_local_only)
    SyncReason.NoComputers -> stringResource(R.string.sheet_no_computers)
    SyncReason.FolderWithoutComputers -> stringResource(R.string.sheet_folder_without_computers)
    is SyncReason.NotAccepted -> stringResource(R.string.sheet_not_accepted, reason.computer.shownName)
    is SyncReason.Password -> stringResource(
        when (reason.check) {
            PasswordCheck.WRONG -> R.string.sheet_password_wrong
            PasswordCheck.REQUIRED -> R.string.sheet_password_required
            PasswordCheck.NOT_ENCRYPTED, PasswordCheck.POSSIBLE -> R.string.sheet_password_check
        },
    )
    is SyncReason.NotShared -> stringResource(R.string.sheet_not_shared, reason.computer.shownName, reason.folder.label)
    is SyncReason.FolderPaused -> stringResource(R.string.sheet_folder_paused, reason.folder.label, reason.computer.shownName)
    is SyncReason.HeldByUser -> stringResource(if (reason.stopped) R.string.sheet_stopped else R.string.sheet_paused)
    is SyncReason.Failed -> stringResource(pastFailure(reason.failure))
    is SyncReason.ChangesFailed -> pluralStringResource(R.plurals.sheet_changes_failed, reason.count, reason.count)
    else -> barDetail(reason)
}

@Composable
private fun sheetText(details: SyncDetails, labels: Map<String, String>): String? = when (val reason = details.reason) {
    null -> null
    SyncReason.OfflineMode -> stringResource(R.string.sheet_offline_mode_text)
    is SyncReason.EngineFailed ->
        stringResource(if (reason.serversUnreadable) R.string.sheet_servers_unreadable_text else R.string.sheet_syncthing_failed_text)
    SyncReason.NoNetwork -> stringResource(R.string.sheet_no_network_text)
    SyncReason.WaitingForWifi -> stringResource(R.string.sheet_waiting_wifi_text)
    SyncReason.MeteredWifi -> stringResource(R.string.sheet_metered_wifi_text)
    SyncReason.Roaming -> stringResource(R.string.sheet_roaming_text)
    SyncReason.LocalOnly -> stringResource(R.string.sheet_local_only_text)
    SyncReason.NoComputers -> stringResource(R.string.sheet_no_computers_text)
    SyncReason.FolderWithoutComputers -> stringResource(R.string.sheet_folder_without_computers_text)
    SyncReason.Connecting -> stringResource(R.string.sheet_connecting_text)
    is SyncReason.NotAccepted -> stringResource(R.string.sheet_not_accepted_text)
    is SyncReason.NotFound -> stringResource(if (reason.localOnly) R.string.sheet_not_found_local_text else R.string.sheet_not_found_text)
    is SyncReason.Password -> {
        val (folder, computer) = reason.folder.label to reason.computer.shownName
        when (reason.check) {
            PasswordCheck.WRONG -> stringResource(R.string.sheet_password_wrong_text, folder, computer)
            PasswordCheck.REQUIRED -> stringResource(R.string.sheet_password_required_text, computer, folder)
            PasswordCheck.NOT_ENCRYPTED, PasswordCheck.POSSIBLE -> stringResource(R.string.sheet_password_check_text, folder, computer)
        }
    }
    is SyncReason.NotShared -> stringResource(R.string.sheet_not_shared_text, reason.computer.shownName)
    is SyncReason.FolderPaused -> stringResource(R.string.sheet_folder_paused_text)
    is SyncReason.HeldByUser -> stringResource(R.string.sheet_held_text, workText(reason.pendingBytes, reason.changes))
    is SyncReason.NoSpace -> stringResource(R.string.sheet_no_space_text, formatSize(reason.pendingBytes), formatSize(reason.freeBytes))
    is SyncReason.Failed -> stringResource(
        when (reason.failure) {
            SyncFailure.CONNECTION_LOST -> R.string.sheet_connection_lost_text
            SyncFailure.NOT_SENT -> R.string.failure_not_sent_text
            SyncFailure.STORAGE -> R.string.failure_storage_text
            SyncFailure.LIST_UNREAD -> R.string.failure_list_unread_text
            SyncFailure.REFUSED -> R.string.failure_refused_text
            SyncFailure.OUT_OF_SPACE, SyncFailure.OTHER -> R.string.sheet_failed_text
        },
    )
    is SyncReason.ChangesFailed -> stringResource(
        R.string.sheet_changes_failed_text,
        changeText(reason.change, labels[reason.change.folderId] ?: reason.change.folderId),
        changeProblemText(reason.change.problem),
    )
}

/** The sheet's one button: its label and what it does; null while there is nothing to do. */
internal fun sheetButton(reason: SyncReason?, actions: StatusActions, onInternetSettings: () -> Unit): Pair<Int, () -> Unit>? = when (reason) {
    null, SyncReason.Connecting, SyncReason.FolderWithoutComputers -> null
    SyncReason.OfflineMode -> R.string.turn_off to actions.onTurnOffOffline
    is SyncReason.EngineFailed ->
        if (reason.serversUnreadable) R.string.choose_again to actions.onNetworkServers else R.string.try_again to actions.onRetryStart
    SyncReason.NoNetwork -> R.string.open_settings to onInternetSettings
    SyncReason.WaitingForWifi, SyncReason.MeteredWifi, SyncReason.Roaming, SyncReason.LocalOnly ->
        R.string.once_change_setting to actions.onChangesNetwork
    SyncReason.NoComputers -> R.string.add_a_computer to actions.onComputers
    is SyncReason.NotAccepted -> R.string.show_how to actions.onComputers
    is SyncReason.NotFound ->
        if (reason.localOnly) R.string.once_change_setting to actions.onNetworkServers else R.string.look_again to actions.onLookAgain
    is SyncReason.Password -> R.string.password_banner_action to { actions.onFolderPassword(reason.folder.id, reason.computer.id) }
    is SyncReason.NotShared, is SyncReason.FolderPaused -> R.string.look_again to actions.onLookAgain
    is SyncReason.HeldByUser -> when {
        !reason.stopped -> R.string.resume to actions.onResume
        reason.pendingBytes > 0 -> R.string.action_download_now to actions.onSync
        else -> R.string.send_now to actions.onSync
    }
    is SyncReason.NoSpace -> R.string.free_up_space to actions.onFreeSpace
    is SyncReason.Failed ->
        if (reason.failure == SyncFailure.OTHER) R.string.view_log to actions.onViewLog else R.string.try_again to actions.onSync
    is SyncReason.ChangesFailed -> R.string.pending_changes_open to actions.onChanges
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SyncStatusSheet(
    details: SyncDetails,
    actions: StatusActions,
    folderLabels: Map<String, String>,
    ageText: String?,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        // Also picks light or dark system bars; see FileMenuSheet.
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        SyncStatus(details, actions, folderLabels, ageText, onDismiss)
    }
}

/** Why nothing syncs and the one thing to do, then every computer, and a line when background work is off or limited. */
@Composable
internal fun SyncStatus(
    details: SyncDetails,
    actions: StatusActions,
    /** The names of the shared folders by ID. */
    folderLabels: Map<String, String>,
    /** The list's age, where the header has no room for it. */
    ageText: String?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var restricted by remember { mutableStateOf(context.isBackgroundRestricted()) }
    // The user can come back from the system screen that lifts the limit.
    LifecycleResumeEffect(Unit) {
        restricted = context.isBackgroundRestricted()
        onPauseOrDispose {}
    }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
        val side = Modifier.padding(horizontal = 16.dp)
        Text(sheetTitle(details), style = MaterialTheme.typography.titleLarge, modifier = side.padding(vertical = 8.dp))
        ageText?.let { Text(it, modifier = side.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        sheetText(details, folderLabels)?.let { Text(it, modifier = side, fontSize = 16.sp, lineHeight = 24.sp) }
        sheetButton(details.reason, actions) { context.open(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }?.let { (label, action) ->
            Button(
                onClick = {
                    onDismiss()
                    action()
                },
                modifier = side.padding(top = 12.dp),
            ) { Text(stringResource(label)) }
        }
        if (details.computers.isNotEmpty()) {
            Text(
                stringResource(R.string.computers_section),
                modifier = side.padding(top = 16.dp, bottom = 4.dp),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        details.computers.forEach { SettingsRow(title = it.shownName, icon = R.drawable.ic_pc, value = computerState(it)) }
        if (details.backgroundOff || restricted) {
            HorizontalDivider(side.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
            SettingsRow(
                title = stringResource(if (details.backgroundOff) R.string.background_off else R.string.background_restricted),
                hint = stringResource(R.string.background_limited_hint),
                chevron = true,
                onClick = {
                    onDismiss()
                    if (details.backgroundOff) actions.onSettings()
                    else context.open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                },
            )
        }
    }
}

/** "Connected", "Last seen 3 h ago", "Never connected", or what keeps the computer from syncing. */
@Composable
private fun computerState(computer: Device): String {
    val problem = passwordProblem(computer.password)
    return when {
        problem != null -> stringResource(problem)
        computer.connected -> stringResource(R.string.connected)
        computer.awaitingApproval -> stringResource(R.string.status_not_accepted)
        else -> lastSeenText(computer.lastSeen?.toEpochMilli())
    }
}

private fun Context.isBackgroundRestricted(): Boolean = getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true

/** A system screen this phone may not have. */
private fun Context.open(intent: Intent) {
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
    }
}
