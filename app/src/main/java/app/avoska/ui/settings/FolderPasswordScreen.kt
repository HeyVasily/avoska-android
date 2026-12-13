package app.avoska.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.avoska.R
import app.avoska.engine.Connection
import app.avoska.engine.FolderOffer
import app.avoska.engine.PasswordCheck
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.common.SettingsAction
import app.avoska.ui.files.OfflineBanner
import app.avoska.ui.pairing.PairingStartupFailure
import app.avoska.ui.theme.LocalStatusColors

/** Flow 1 and flow 9: the folder password for an untrusted device. */
@Composable
fun FolderPasswordScreen(
    viewModel: FolderPasswordViewModel,
    onBack: () -> Unit,
    onAccepted: (FolderOffer) -> Unit,
    active: Boolean = true,
    onTurnOffOffline: () -> Unit = {},
    onRetryStart: () -> Unit = {},
    onOpenDiscovery: (() -> Unit)? = null,
    onFolderSelected: (String) -> Unit = {},
    /** First run: Settings opens from this form too. */
    onOpenSettings: (() -> Unit)? = null,
    /** The form submitted, so its result decides where navigation goes. */
    onSubmitted: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(state.accepted, active) {
        if (active && state.accepted != null) viewModel.consumeAccepted()?.let(onAccepted)
    }
    // A settings change or a restart can make a previously blocked restore readable.
    LaunchedEffect(state.connection) {
        if (state.connection != Connection.Disabled && state.connection !is Connection.Failed) {
            viewModel.retryRestore()
        }
    }
    Scaffold(
        topBar = {
            AppTopBar(
                stringResource(R.string.folder_password),
                onBack = onBack,
                actions = { onOpenSettings?.let { SettingsAction(it) } },
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            val restoring = state.operation in setOf(PasswordFormOperation.RESTORING, PasswordFormOperation.READ_FAILED)
            if (restoring && state.connection == Connection.Disabled) OfflineBanner(onTurnOffOffline)
            if (restoring && state.connection is Connection.Failed) PairingStartupFailure(onRetryStart, onOpenDiscovery)
            val folder = state.folder
            if (state.choices.isNotEmpty() && (state.choices.size > 1 || folder == null)) {
                Text(
                    stringResource(R.string.folder_password_pick, state.deviceName),
                    fontSize = 16.sp,
                    lineHeight = 22.sp,
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                )
                Column(Modifier.selectableGroup()) {
                    state.choices.forEach { choice ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp)
                                .selectable(
                                    selected = choice == folder, enabled = state.canEdit, role = Role.RadioButton,
                                ) { if (viewModel.selectFolder(choice.id)) onFolderSelected(choice.id) },
                        ) {
                            RadioButton(selected = choice == folder, onClick = null, modifier = Modifier.padding(end = 12.dp))
                            Column {
                                Text(choice.label, fontSize = 16.sp, lineHeight = 22.sp)
                                Text(
                                    stringResource(if (choice.hasPassword) R.string.folder_password_set else R.string.folder_password_none),
                                    fontSize = 13.sp,
                                    lineHeight = 18.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            } else if (folder != null) {
                Text(
                    stringResource(R.string.folder_password_intro, state.deviceName, folder.label),
                    fontSize = 16.sp,
                    lineHeight = 22.sp,
                    modifier = Modifier.padding(top = 8.dp, bottom = 8.dp),
                )
            }
            Text(
                stringResource(R.string.folder_password_hint),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 16.dp),
            )
            OutlinedTextField(
                value = state.password,
                onValueChange = { text -> folder?.let { viewModel.onPassword(it.id, text) } },
                label = { Text(stringResource(R.string.folder_password)) },
                singleLine = true,
                enabled = state.canEditPassword,
                visualTransformation = if (state.reveal) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                trailingIcon = {
                    TextButton(onClick = viewModel::toggleReveal, enabled = state.canEditPassword) {
                        Text(stringResource(if (state.reveal) R.string.password_hide else R.string.password_show))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            if (folder?.hasPassword == true && state.choices.size <= 1 && !state.forOffer) {
                Text(stringResource(R.string.folder_password_set), modifier = Modifier.padding(top = 8.dp))
            }
            when (state.operation) {
                PasswordFormOperation.SAVED -> if (!state.forOffer) {
                    Text(
                        stringResource(R.string.folder_password_saved), color = LocalStatusColors.current.ok,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                PasswordFormOperation.RETRY -> Text(
                    if (state.forOffer && folder != null) stringResource(R.string.folder_accept_failed, folder.label)
                    else stringResource(R.string.folder_password_save_failed),
                    color = MaterialTheme.colorScheme.error,
                )
                PasswordFormOperation.UNAVAILABLE -> Text(
                    stringResource(if (state.forOffer) R.string.folder_offer_unavailable else R.string.folder_password_share_unavailable),
                    color = MaterialTheme.colorScheme.error,
                )
                PasswordFormOperation.RESTORING -> Text(stringResource(R.string.status_connecting))
                PasswordFormOperation.READ_FAILED -> if (state.connection != Connection.Disabled && state.connection !is Connection.Failed) {
                    Text(stringResource(R.string.folder_password_read_failed), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = viewModel::retryRestore) { Text(stringResource(R.string.retry)) }
                }
                else -> Unit
            }
            Button(
                onClick = { if (viewModel.save()) onSubmitted() },
                enabled = state.canSave,
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp).heightIn(min = 48.dp),
            ) {
                val label = when {
                    state.operation == PasswordFormOperation.SAVING -> R.string.folder_password_saving
                    state.operation == PasswordFormOperation.RETRY -> R.string.retry
                    state.forOffer -> R.string.accept
                    else -> R.string.save
                }
                Text(stringResource(label), fontSize = 16.sp)
            }
        }
    }
}

/** A short label for a device row or banner, or null when nothing needs attention. */
fun passwordProblem(check: PasswordCheck?): Int? = when (check) {
    PasswordCheck.WRONG -> R.string.password_problem_wrong
    PasswordCheck.REQUIRED -> R.string.password_problem_required
    PasswordCheck.NOT_ENCRYPTED -> R.string.password_problem_not_encrypted
    PasswordCheck.POSSIBLE -> R.string.password_problem_possible
    else -> null
}
