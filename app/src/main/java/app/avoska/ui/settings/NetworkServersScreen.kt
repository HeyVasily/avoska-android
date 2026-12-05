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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.avoska.R
import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import app.avoska.engine.ServerList
import app.avoska.engine.ServerProblem
import app.avoska.ui.common.AppTopBar

/** Flow 9, Discovery and relays: public, no or the user's own internet servers. */
@Composable
fun NetworkServersScreen(viewModel: NetworkServersViewModel, onBack: () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    Scaffold(
        topBar = { AppTopBar(stringResource(R.string.network_servers), onBack = onBack) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(bottom = 16.dp),
        ) {
            Text(
                stringResource(R.string.network_servers_intro),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
            )
            if (state.unreadable) {
                Text(
                    stringResource(R.string.network_servers_unreadable),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            Column(Modifier.selectableGroup()) {
                NetworkMode.entries.forEach { mode ->
                    val selected = mode == state.draft.mode
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 72.dp)
                            .selectable(selected = selected, role = Role.RadioButton) { viewModel.selectMode(mode) }
                            .padding(horizontal = 4.dp),
                    ) {
                        RadioButton(selected = selected, onClick = null, modifier = Modifier.padding(12.dp))
                        Column {
                            Text(stringResource(networkServersTitle(mode)), fontSize = 16.sp, lineHeight = 22.sp)
                            Text(
                                stringResource(networkServersHint(mode)),
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            if (state.draft.mode == NetworkMode.CUSTOM) {
                ServerField(ServerList.DISCOVERY, R.string.network_servers_discovery, state.draft.discovery, state.problems, viewModel)
                ServerField(ServerList.RELAYS, R.string.network_servers_relays, state.draft.relays, state.problems, viewModel)
                ServerField(ServerList.STUN, R.string.network_servers_stun, state.draft.stun, state.problems, viewModel)
            }
            val error = when {
                state.emptyCustom -> stringResource(R.string.network_servers_empty)
                state.rejected != null -> stringResource(R.string.network_servers_rejected, state.rejected!!)
                else -> null
            }
            if (error != null) {
                Text(
                    error,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            Button(
                onClick = { viewModel.save() },
                enabled = state.changed,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().heightIn(min = 48.dp),
            ) { Text(stringResource(R.string.save), fontSize = 16.sp) }
            if (state.pending) {
                Text(
                    stringResource(R.string.network_servers_pending),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }
    }
}

@Composable
private fun ServerField(
    list: ServerList,
    label: Int,
    text: String,
    problems: Map<ServerList, ServerProblem>,
    viewModel: NetworkServersViewModel,
) {
    val problem = problems[list]
    OutlinedTextField(
        value = text,
        onValueChange = { viewModel.edit(list, it) },
        label = { Text(stringResource(label)) },
        isError = problem != null,
        supportingText = {
            Text(
                when (problem) {
                    null -> stringResource(R.string.network_servers_lines_hint, NetworkServers.MAX_ENTRIES)
                    ServerProblem.SCHEME -> stringResource(
                        when (list) {
                            ServerList.DISCOVERY -> R.string.network_servers_bad_discovery
                            ServerList.RELAYS -> R.string.network_servers_bad_relay
                            ServerList.STUN -> R.string.network_servers_bad_stun
                        },
                    )
                    ServerProblem.DUPLICATE -> stringResource(R.string.network_servers_duplicate)
                    ServerProblem.TOO_MANY -> stringResource(R.string.network_servers_too_many, NetworkServers.MAX_ENTRIES)
                },
            )
        },
        minLines = 2,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Uri,
        ),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

fun networkServersTitle(mode: NetworkMode): Int = when (mode) {
    NetworkMode.PUBLIC -> R.string.network_servers_public
    NetworkMode.OFF -> R.string.network_servers_off
    NetworkMode.CUSTOM -> R.string.network_servers_custom
}

private fun networkServersHint(mode: NetworkMode): Int = when (mode) {
    NetworkMode.PUBLIC -> R.string.network_servers_public_hint
    NetworkMode.OFF -> R.string.network_servers_off_hint
    NetworkMode.CUSTOM -> R.string.network_servers_custom_hint
}
