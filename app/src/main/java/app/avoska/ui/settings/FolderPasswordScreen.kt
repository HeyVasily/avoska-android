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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.avoska.R
import app.avoska.engine.FolderOffer
import app.avoska.engine.PasswordCheck
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.theme.LocalStatusColors

/** Flow 1 and flow 9: the folder password for an untrusted device. */
@Composable
fun FolderPasswordScreen(
    viewModel: FolderPasswordViewModel,
    onBack: () -> Unit,
    onAccepted: (FolderOffer) -> Unit,
    active: Boolean = true,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(state.acceptance.accepted, active) {
        if (active && state.acceptance.accepted != null) viewModel.consumeAccepted()?.let(onAccepted)
    }
    Scaffold(
        topBar = { AppTopBar(stringResource(R.string.folder_password), onBack = onBack) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            val folder = state.folder
            if (state.choices.size > 1) {
                // The device's result is not tied to one folder: the user picks the folder.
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
                                .selectable(selected = choice == folder, role = Role.RadioButton) { viewModel.selectFolder(choice.id) },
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
                onValueChange = viewModel::onPassword,
                label = { Text(stringResource(R.string.folder_password)) },
                singleLine = true,
                isError = state.check == PasswordCheck.WRONG,
                enabled = !state.acceptance.accepting,
                visualTransformation = if (state.reveal) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                trailingIcon = {
                    TextButton(onClick = viewModel::toggleReveal) {
                        Text(stringResource(if (state.reveal) R.string.password_hide else R.string.password_show))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            state.check?.let { check ->
                val (text, color) = checkText(check, state.connected, state.deviceName)
                Text(text, fontSize = 13.sp, lineHeight = 18.sp, color = color, modifier = Modifier.padding(top = 8.dp))
            }
            val failedOffer = state.acceptance.failed
            val failure = when {
                state.offerUnavailable -> stringResource(R.string.folder_offer_unavailable)
                failedOffer != null -> stringResource(R.string.folder_accept_failed, failedOffer.label)
                else -> null
            }
            failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(
                onClick = { viewModel.save() },
                enabled = state.canSave,
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp).heightIn(min = 48.dp),
            ) {
                val label = when {
                    state.acceptance.accepting -> R.string.folder_accepting
                    state.acceptance.failed != null -> R.string.retry
                    state.forOffer -> R.string.accept
                    else -> R.string.save
                }
                Text(stringResource(label), fontSize = 16.sp)
            }
        }
    }
}

@Composable
private fun checkText(check: PasswordCheck, connected: Boolean, device: String): Pair<String, Color> {
    val error = MaterialTheme.colorScheme.error
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    return when (check) {
        PasswordCheck.CHECKING -> if (connected) {
            stringResource(R.string.password_checking) to quiet
        } else {
            stringResource(R.string.password_checked_on_connect, device) to quiet
        }
        PasswordCheck.ACCEPTED -> stringResource(R.string.password_accepted) to LocalStatusColors.current.ok
        PasswordCheck.WRONG -> stringResource(R.string.password_wrong) to error
        PasswordCheck.REQUIRED -> stringResource(R.string.password_required) to error
        PasswordCheck.NOT_ENCRYPTED -> stringResource(R.string.password_not_encrypted) to error
    }
}

/** A short label for a device row or banner, or null when nothing needs attention. */
fun passwordProblem(check: PasswordCheck?): Int? = when (check) {
    PasswordCheck.WRONG -> R.string.password_problem_wrong
    PasswordCheck.REQUIRED -> R.string.password_problem_required
    PasswordCheck.NOT_ENCRYPTED -> R.string.password_problem_not_encrypted
    else -> null
}
