package app.avoska.ui.settings

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.avoska.R
import app.avoska.backup.BackupCheck
import app.avoska.backup.BackupFile
import app.avoska.backup.NotStarted
import app.avoska.backup.RestorePreview
import app.avoska.backup.SavedBackup
import app.avoska.backup.SettingsBackup
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** The dialog the backup flow shows; [busy] while it works. */
internal sealed interface BackupDialog {
    val busy: Boolean

    /** Cancel works: only a restore, which changes the phone, goes on to its end. */
    val canCancel: Boolean get() = true

    data class Save(
        val unsentChanges: Boolean,
        val withSecrets: Boolean = false,
        val password: String = "",
        val error: Int? = null,
        override val busy: Boolean = false,
    ) : BackupDialog {
        val canSave: Boolean get() = !busy && (!withSecrets || password.length >= BackupFile.MIN_SECRET_PASSWORD)

        override fun toString() = "Save"
    }

    data class Password(val password: String = "", val wrong: Boolean = false, override val busy: Boolean = false) : BackupDialog {
        override fun toString() = "Password"
    }

    /** [keepId]: the chosen device ID, the previous one or the phone's own; null until chosen. */
    data class Restore(val preview: RestorePreview, val keepId: Boolean? = null, override val busy: Boolean = false) : BackupDialog {
        override val canCancel: Boolean get() = !busy
        val canRestore: Boolean get() = !busy && (!preview.asksId || keepId != null)
    }
}

/** What the flow asks Android's file picker for. */
internal enum class BackupPick { OPEN, CREATE_PLAIN, CREATE_ENCRYPTED }

/**
 * Save backup… and Restore from backup…, from the first dialog to the last message. Passwords, the
 * picked file and what it holds stay here in memory: after a process death the flow starts again.
 */
class BackupFlowViewModel(
    private val backup: SettingsBackup,
    /** A restore starts the setup of the computers it adds: the flow runs on Your computers. */
    private val startsSetup: Boolean = false,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val current = MutableStateFlow<BackupDialog?>(null)
    internal val dialog: StateFlow<BackupDialog?> = current.asStateFlow()

    private val pick = Channel<BackupPick>(Channel.BUFFERED)
    internal val picks = pick.receiveAsFlow()

    private val message = Channel<Int>(Channel.BUFFERED)
    val messages = message.receiveAsFlow()

    /** The backup to write once the user has chosen the file. */
    private var ready: ByteArray? = null

    /** The encrypted file whose password the user is asked for. */
    private var picked: ByteArray? = null

    /** Encrypts or opens a backup; its result is dropped once cancelled. */
    private var work: Job? = null

    /** Shows [dialog]; for screenshot scenes. */
    internal fun show(dialog: BackupDialog) {
        current.value = dialog
    }

    fun startSave() {
        current.value = BackupDialog.Save(backup.hasUnsentChanges())
    }

    fun startRestore() {
        pick.trySend(BackupPick.OPEN)
    }

    fun dismiss() {
        if (current.value?.canCancel == false) return
        work?.cancel()
        current.value = null
        picked = null
    }

    fun setWithSecrets(enabled: Boolean) = editSave { it.copy(withSecrets = enabled, error = null) }

    fun setPassword(text: String) {
        when (val shown = current.value?.takeUnless { it.busy }) {
            is BackupDialog.Save -> current.value = shown.copy(password = text, error = null)
            is BackupDialog.Password -> current.value = shown.copy(password = text, wrong = false)
            else -> Unit
        }
    }

    fun choose(keepId: Boolean) {
        val shown = current.value as? BackupDialog.Restore ?: return
        if (!shown.busy) current.value = shown.copy(keepId = keepId)
    }

    private fun editSave(change: (BackupDialog.Save) -> BackupDialog.Save) {
        (current.value as? BackupDialog.Save)?.takeUnless { it.busy }?.let { current.value = change(it) }
    }

    fun confirmSave() {
        val shown = (current.value as? BackupDialog.Save)?.takeIf { it.canSave } ?: return
        current.value = shown.copy(busy = true, error = null)
        work = viewModelScope.launch {
            when (val saved = withContext(io) { backup.save(shown.password, shown.withSecrets) }) {
                is SavedBackup.Ready -> {
                    ready = saved.bytes
                    current.value = null
                    pick.send(if (shown.password.isEmpty()) BackupPick.CREATE_PLAIN else BackupPick.CREATE_ENCRYPTED)
                }
                is SavedBackup.NeedsSyncthing -> current.value = shown.copy(error = when (saved.reason) {
                    NotStarted.OFFLINE -> R.string.save_backup_offline
                    NotStarted.STARTING -> R.string.save_backup_starting
                    NotStarted.FAILED -> R.string.save_backup_not_started
                    NotStarted.RESTORING -> R.string.save_backup_restoring
                })
                SavedBackup.Failed -> current.value = shown.copy(error = R.string.save_backup_failed)
            }
        }
    }

    /** The user chose where to save, or null for nowhere; [write] returns whether it is written. */
    fun saveTo(write: ((ByteArray) -> Boolean)?) {
        val bytes = ready
        ready = null
        if (write == null) return
        viewModelScope.launch(io) {
            message.send(if (bytes != null && write(bytes)) R.string.save_backup_done else R.string.save_backup_failed)
        }
    }

    /** The user chose the file to restore; [read] returns its bytes, null when it cannot be read. */
    fun open(read: () -> ByteArray?) {
        work = viewModelScope.launch {
            val bytes = withContext(io) { read() }
            if (bytes == null) message.send(R.string.restore_invalid) else check(bytes, null)
        }
    }

    fun confirmPassword() {
        val shown = (current.value as? BackupDialog.Password)?.takeIf { !it.busy && it.password.isNotEmpty() } ?: return
        val bytes = picked ?: return
        current.value = shown.copy(busy = true)
        work = viewModelScope.launch { check(bytes, shown.password) }
    }

    private suspend fun check(bytes: ByteArray, password: String?) {
        when (val checked = withContext(io) { backup.check(bytes, password) }) {
            is BackupCheck.Valid -> {
                picked = null
                current.value = BackupDialog.Restore(checked.preview)
            }
            BackupCheck.NeedsPassword -> {
                picked = bytes
                current.value = BackupDialog.Password()
            }
            BackupCheck.Locked -> current.value = BackupDialog.Password(password.orEmpty(), wrong = true)
            BackupCheck.NotABackup -> {
                picked = null
                current.value = null
                message.send(R.string.restore_invalid)
            }
        }
    }

    fun confirmRestore() {
        val shown = (current.value as? BackupDialog.Restore)?.takeIf { it.canRestore } ?: return
        current.value = shown.copy(busy = true)
        viewModelScope.launch(io) {
            val restored = backup.restore(shown.preview, keepId = shown.keepId == true, startsSetup)
            current.value = null
            message.send(if (restored) R.string.restore_done else R.string.restore_failed)
        }
    }
}

/**
 * The dialogs and file pickers of [viewModel], for any screen with a button that starts it. On the
 * [firstRun] the phone has no ID a computer knows, so the other choice is a new one.
 */
@Composable
internal fun BackupFlow(viewModel: BackupFlowViewModel, firstRun: Boolean = false) {
    val context = LocalContext.current
    val dialog by viewModel.dialog.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel, context) {
        viewModel.messages.collect { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
    }
    val saveTo = { uri: Uri? -> viewModel.saveTo(uri?.let { { bytes -> context.write(it, bytes) } }) }
    val plain = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json"), saveTo)
    val encrypted = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream"), saveTo)
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.open { context.read(uri) }
    }
    LaunchedEffect(viewModel) {
        viewModel.picks.collect {
            when (it) {
                BackupPick.OPEN -> open.launch(arrayOf("*/*"))
                BackupPick.CREATE_PLAIN -> plain.launch("avoska-backup.json")
                BackupPick.CREATE_ENCRYPTED -> encrypted.launch("avoska-backup.avoska")
            }
        }
    }
    when (val shown = dialog) {
        is BackupDialog.Save -> SaveDialog(shown, viewModel)
        is BackupDialog.Password -> PasswordDialog(shown, viewModel)
        is BackupDialog.Restore -> RestoreDialog(shown, viewModel, firstRun)
        null -> Unit
    }
}

@Composable
private fun SaveDialog(state: BackupDialog.Save, viewModel: BackupFlowViewModel) = FlowDialog(
    R.string.save_backup_title, R.string.save, state.canSave, state.busy, state.canCancel, viewModel::confirmSave, viewModel::dismiss,
) {
    BodyText(stringResource(R.string.save_backup_text))
    if (state.unsentChanges) BodyText(stringResource(R.string.save_backup_unsent), error = true)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
            .toggleable(state.withSecrets, enabled = !state.busy, role = Role.Switch, onValueChange = viewModel::setWithSecrets),
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            BodyText(stringResource(R.string.save_backup_secrets))
            HintText(stringResource(R.string.save_backup_secrets_hint))
        }
        Switch(checked = state.withSecrets, onCheckedChange = null, enabled = !state.busy)
    }
    PasswordField(
        state.password, viewModel::setPassword, enabled = !state.busy,
        label = stringResource(if (state.withSecrets) R.string.backup_password else R.string.backup_password_optional),
        hint = if (state.withSecrets) stringResource(R.string.backup_password_required_hint, BackupFile.MIN_SECRET_PASSWORD)
        else stringResource(R.string.backup_password_hint),
    )
    state.error?.let { BodyText(stringResource(it), error = true) }
}

@Composable
private fun PasswordDialog(state: BackupDialog.Password, viewModel: BackupFlowViewModel) = FlowDialog(
    R.string.restore_password_title, R.string.restore_password_action, !state.busy && state.password.isNotEmpty(), state.busy, state.canCancel,
    viewModel::confirmPassword, viewModel::dismiss,
) {
    PasswordField(
        state.password, viewModel::setPassword, enabled = !state.busy, label = stringResource(R.string.backup_password),
        hint = if (state.wrong) stringResource(R.string.restore_password_wrong) else null, error = state.wrong,
    )
}

@Composable
private fun RestoreDialog(state: BackupDialog.Restore, viewModel: BackupFlowViewModel, firstRun: Boolean) = FlowDialog(
    R.string.restore_title, R.string.restore_action, state.canRestore, state.busy, state.canCancel, viewModel::confirmRestore, viewModel::dismiss,
) {
    val parts = listOfNotNull(
        state.preview.computers.takeIf { it.isNotEmpty() }?.let {
            pluralStringResource(R.plurals.restore_computers, it.size, it.size, it.joinToString(", "))
        },
        state.preview.folders.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.restore_folders, it, it) },
    )
    BodyText(
        if (parts.isEmpty()) stringResource(R.string.restore_text_nothing_new)
        else stringResource(R.string.restore_text, parts.joinToString(stringResource(R.string.restore_and))),
    )
    if (state.preview.idRefused) BodyText(stringResource(R.string.restore_id_refused))
    if (state.preview.asksId) Column(Modifier.selectableGroup()) {
        IdChoice(
            state, viewModel, keepId = true, R.string.restore_keep_id,
            if (state.preview.replacesId) R.string.restore_keep_id_replaces_hint else R.string.restore_keep_id_hint,
        )
        IdChoice(state, viewModel, keepId = false, if (firstRun) R.string.restore_new_id else R.string.restore_own_id, R.string.restore_new_id_hint)
    }
}

@Composable
private fun IdChoice(state: BackupDialog.Restore, viewModel: BackupFlowViewModel, keepId: Boolean, title: Int, hint: Int) = Row(
    verticalAlignment = Alignment.CenterVertically,
    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
        .selectable(state.keepId == keepId, enabled = !state.busy, role = Role.RadioButton) { viewModel.choose(keepId) }
        .padding(vertical = 6.dp),
) {
    RadioButton(selected = state.keepId == keepId, onClick = null, modifier = Modifier.padding(end = 12.dp))
    Column {
        BodyText(stringResource(title))
        HintText(stringResource(hint))
    }
}

@Composable
internal fun FlowDialog(
    title: Int,
    action: Int,
    enabled: Boolean,
    busy: Boolean,
    canCancel: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(title)) },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
    },
    confirmButton = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            TextButton(onClick = onConfirm, enabled = enabled) { Text(stringResource(action), fontSize = 15.sp) }
        }
    },
    dismissButton = { TextButton(onClick = onDismiss, enabled = canCancel) { Text(stringResource(R.string.cancel), fontSize = 15.sp) } },
)

@Composable
internal fun BodyText(text: String, error: Boolean = false) = Text(
    text, fontSize = 15.sp, lineHeight = 22.sp,
    color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
)

@Composable
private fun HintText(text: String) = Text(text, fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun PasswordField(
    password: String,
    onChange: (String) -> Unit,
    enabled: Boolean,
    label: String,
    hint: String?,
    error: Boolean = false,
) {
    var reveal by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = password,
        onValueChange = onChange,
        label = { Text(label) },
        supportingText = hint?.let { { Text(it) } },
        isError = error,
        singleLine = true,
        enabled = enabled,
        visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        trailingIcon = {
            TextButton(onClick = { reveal = !reveal }, enabled = enabled) {
                Text(stringResource(if (reveal) R.string.password_hide else R.string.password_show))
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun Context.write(uri: Uri, bytes: ByteArray): Boolean = runCatching {
    checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
}.isSuccess

/** The file's bytes; a file over the size limit reads one byte over it, which the check refuses. */
private fun Context.read(uri: Uri): ByteArray? = runCatching {
    checkNotNull(contentResolver.openInputStream(uri)).use { input ->
        val limit = BackupFile.MAX_BYTES + 1
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() < limit) {
            val n = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        out.toByteArray()
    }
}.getOrNull()
