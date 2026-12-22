package app.avoska.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.avoska.R
import app.avoska.backup.GoogleBackupState
import java.text.DateFormat
import java.util.Date

/** The Backup section: the Google backup switch with its state, Save backup… and Restore from backup…. */
@Composable
internal fun BackupRows(viewModel: SettingsViewModel, enabled: Boolean, onSave: () -> Unit, onRestore: () -> Unit) {
    val state by viewModel.googleBackup.collectAsStateWithLifecycle()
    LifecycleResumeEffect(viewModel) {
        viewModel.checkBackup()
        onPauseOrDispose {}
    }
    val reveal = remember { BringIntoViewRequester() }
    LaunchedEffect(viewModel) {
        if (viewModel.revealBackup) {
            viewModel.revealBackup = false
            reveal.bringIntoView()
        }
    }
    Column(Modifier.bringIntoViewRequester(reveal)) {
        SettingsRow(
            title = stringResource(R.string.backup_google),
            hint = backupHint(state),
            onClick = { viewModel.setBackupToGoogle(!enabled) },
            trailing = { Switch(checked = enabled, onCheckedChange = viewModel::setBackupToGoogle) },
        )
        SettingsRow(title = stringResource(R.string.save_backup), onClick = onSave)
        SettingsRow(title = stringResource(R.string.restore_backup), onClick = onRestore)
    }
}

@Composable
private fun backupHint(state: GoogleBackupState): String = when (state) {
    GoogleBackupState.Off -> stringResource(R.string.backup_off)
    GoogleBackupState.NoScreenLock -> stringResource(R.string.backup_no_screen_lock)
    GoogleBackupState.NotEncrypted -> stringResource(R.string.backup_not_encrypted)
    GoogleBackupState.NoneYet -> stringResource(R.string.backup_none_yet)
    is GoogleBackupState.Last ->
        stringResource(R.string.backup_last, DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(state.millis)))
}

/** One-time, after a restore: the computers that do not know the phone's device ID have to accept it. */
@Composable
internal fun RestoreNoticeDialog(onShowDeviceId: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.restore_notice_title)) },
        text = { Text(stringResource(R.string.restore_notice_text), fontSize = 15.sp, lineHeight = 22.sp) },
        confirmButton = { TextButton(onClick = onShowDeviceId) { Text(stringResource(R.string.show_my_device_id), fontSize = 15.sp) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close), fontSize = 15.sp) } },
    )
}
