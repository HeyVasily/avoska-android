package app.avoska.ui.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.avoska.R
import app.avoska.ResetOutcome
import app.avoska.backup.SettingsBackup
import app.avoska.engine.SyncEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The dialogs of Reset Avoska…: what it does, then the confirmation. */
internal sealed interface ResetDialog {
    /**
     * [unsent]: changes from the phone that no computer has, null when their list is unreadable;
     * [googleCopy]: Android's backup can bring the old state back; [computers]: some list the old ID.
     */
    data class Explain(val unsent: Int?, val googleCopy: Boolean, val computers: Boolean) : ResetDialog

    /** [busy] until Android ends the process; [error]: the text that says how the reset failed. */
    data class Confirm(val busy: Boolean = false, val error: Int? = null) : ResetDialog
}

class ResetViewModel(
    private val engine: SyncEngine,
    private val backup: SettingsBackup,
    /** Clears the app; returns when that failed, or as the process ends. */
    private val reset: () -> ResetOutcome,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val current = MutableStateFlow<ResetDialog?>(null)
    internal val dialog: StateFlow<ResetDialog?> = current.asStateFlow()

    /** Shows [dialog]; for screenshot scenes. */
    internal fun show(dialog: ResetDialog) {
        current.value = dialog
    }

    fun start() {
        current.value = ResetDialog.Explain(
            unsent = engine.phoneChanges.value.size.takeIf { engine.changeQueueReadable.value },
            googleCopy = backup.googleCopyPossible(),
            computers = engine.status.value.devices.isNotEmpty(),
        )
    }

    fun proceed() {
        if (current.value is ResetDialog.Explain) current.value = ResetDialog.Confirm()
    }

    fun dismiss() {
        if ((current.value as? ResetDialog.Confirm)?.busy != true) current.value = null
    }

    fun confirm() {
        if ((current.value as? ResetDialog.Confirm)?.busy != false) return
        current.value = ResetDialog.Confirm(busy = true)
        viewModelScope.launch {
            when (withContext(io) { reset() }) {
                ResetOutcome.STARTED -> Unit
                ResetOutcome.UNCHANGED -> current.value = ResetDialog.Confirm(error = R.string.reset_failed)
                ResetOutcome.AT_NEXT_START -> current.value = ResetDialog.Confirm(error = R.string.reset_at_next_start)
            }
        }
    }
}

/** The dialogs of [viewModel]; [onSaveBackup] covers them until the backup is saved or cancelled. */
@Composable
internal fun ResetFlow(viewModel: ResetViewModel, onSaveBackup: () -> Unit) {
    val dialog by viewModel.dialog.collectAsStateWithLifecycle()
    when (val shown = dialog) {
        is ResetDialog.Explain -> FlowDialog(
            R.string.reset_title, R.string.reset_continue, enabled = true, busy = false, canCancel = true, viewModel::proceed, viewModel::dismiss,
        ) {
            when (shown.unsent) {
                0 -> Unit
                null -> BodyText(stringResource(R.string.reset_unsent_unknown), error = true)
                else -> BodyText(pluralStringResource(R.plurals.reset_unsent, shown.unsent, shown.unsent), error = true)
            }
            BodyText(stringResource(R.string.reset_text))
            if (shown.computers) BodyText(stringResource(R.string.reset_computers))
            if (shown.googleCopy) BodyText(stringResource(R.string.reset_google))
            // Its text starts where the other lines do.
            TextButton(onClick = onSaveBackup, contentPadding = PaddingValues(vertical = 8.dp)) { Text(stringResource(R.string.save_backup), fontSize = 15.sp) }
        }
        is ResetDialog.Confirm -> FlowDialog(
            R.string.reset_confirm_title, R.string.reset_action, enabled = !shown.busy, busy = shown.busy, canCancel = !shown.busy,
            viewModel::confirm, viewModel::dismiss,
        ) {
            BodyText(stringResource(R.string.reset_confirm_text))
            shown.error?.let { BodyText(stringResource(it), error = true) }
        }
        null -> Unit
    }
}
