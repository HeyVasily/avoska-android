package app.avoska.ui.settings

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.avoska.R
import app.avoska.backup.BackupDocument
import app.avoska.backup.GoogleBackupState
import app.avoska.backup.ImportPreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** The Backup section: the Google backup switch with its state, Export settings… and Import settings…. */
@Composable
internal fun BackupRows(viewModel: SettingsViewModel, enabled: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by viewModel.googleBackup.collectAsStateWithLifecycle()
    val preview by viewModel.importPreview.collectAsStateWithLifecycle()
    LifecycleResumeEffect(viewModel) {
        viewModel.checkBackup()
        onPauseOrDispose {}
    }
    LaunchedEffect(viewModel, context) {
        viewModel.backupMessages.collect { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val document = uri?.let { viewModel.exportDocument() } ?: return@rememberLauncherForActivityResult
        scope.launch { viewModel.exported(withContext(Dispatchers.IO) { context.write(uri, document) }) }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch { viewModel.openImport(withContext(Dispatchers.IO) { context.read(uri) }) }
    }
    val reveal = remember { BringIntoViewRequester() }
    LaunchedEffect(viewModel) {
        if (viewModel.revealBackup) {
            viewModel.revealBackup = false
            reveal.bringIntoView()
        }
    }
    Column(Modifier.bringIntoViewRequester(reveal)) { Rows(viewModel, enabled, state, { export.launch(EXPORT_NAME) }, { import.launch(arrayOf("*/*")) }) }
    preview?.let { ImportDialog(it, onConfirm = viewModel::confirmImport, onDismiss = viewModel::cancelImport) }
}

@Composable
private fun Rows(viewModel: SettingsViewModel, enabled: Boolean, state: GoogleBackupState, onExport: () -> Unit, onImport: () -> Unit) {
    SettingsRow(
        title = stringResource(R.string.backup_google),
        hint = backupHint(state),
        onClick = { viewModel.setBackupToGoogle(!enabled) },
        trailing = { Switch(checked = enabled, onCheckedChange = viewModel::setBackupToGoogle) },
    )
    SettingsRow(title = stringResource(R.string.export_settings), onClick = onExport)
    SettingsRow(title = stringResource(R.string.import_settings), onClick = onImport)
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

@Composable
internal fun ImportDialog(preview: ImportPreview, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val parts = listOfNotNull(
        preview.computers.takeIf { it.isNotEmpty() }?.let {
            pluralStringResource(R.plurals.import_computers, it.size, it.size, it.joinToString(", "))
        },
        preview.folders.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.import_folders, it, it) },
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.import_title)) },
        text = {
            Text(
                if (parts.isEmpty()) stringResource(R.string.import_text_nothing_new)
                else stringResource(R.string.import_text, parts.joinToString(stringResource(R.string.import_and))),
                fontSize = 15.sp,
                lineHeight = 22.sp,
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.import_action), fontSize = 15.sp) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), fontSize = 15.sp) } },
    )
}

/** One-time, after a restore or import added computers: each has to accept the phone's new device ID. */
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

private const val EXPORT_NAME = "avoska-settings.json"

private fun Context.write(uri: Uri, bytes: ByteArray): Boolean = runCatching {
    checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
}.isSuccess

/** The file's bytes; a file over the size limit reads one byte over it, which the check refuses. */
private fun Context.read(uri: Uri): ByteArray? = runCatching {
    checkNotNull(contentResolver.openInputStream(uri)).use { input ->
        val limit = BackupDocument.MAX_BYTES + 1
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() < limit) {
            val n = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        out.toByteArray()
    }
}.getOrNull()
