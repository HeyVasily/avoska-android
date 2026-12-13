package app.avoska.ui.settings

import android.content.ClipData
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.avoska.R
import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import app.avoska.engine.PublicServers
import app.avoska.engine.ServerList
import app.avoska.engine.ServerProblem
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.common.SettingsAction
import kotlinx.coroutines.launch

/** Flow 9, Discovery and relays: public, no or the user's own internet servers. */
@Composable
fun NetworkServersScreen(
    viewModel: NetworkServersViewModel,
    onBack: () -> Unit,
    /** First run: Settings opens from this editor too. */
    onOpenSettings: (() -> Unit)? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val unsaved by viewModel.unsaved.collectAsStateWithLifecycle()
    val back = { if (viewModel.requestBack()) onBack() }
    BackHandler(enabled = unsaved, onBack = back)
    Scaffold(
        topBar = {
            AppTopBar(
                stringResource(R.string.network_servers),
                onBack = back,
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
            if (state.saved) {
                Text(
                    stringResource(R.string.network_servers_saved),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            if (state.pending) {
                Text(
                    stringResource(R.string.network_servers_pending),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            if (state.draft.mode == NetworkMode.PUBLIC) {
                AddressesToggle(state.addressesShown, viewModel::toggleAddresses)
                if (state.addressesShown) {
                    ServerAddresses(R.string.network_servers_discovery, PublicServers.discovery)
                    ServerAddresses(R.string.network_servers_relays, PublicServers.relays, R.string.network_servers_public_relays_note)
                    ServerAddresses(R.string.network_servers_stun, PublicServers.stun, R.string.network_servers_public_stun_note)
                }
            }
        }
    }
    if (state.confirmDiscard) {
        AlertDialog(
            onDismissRequest = viewModel::keepEditing,
            title = { Text(stringResource(R.string.network_servers_discard_title)) },
            text = { Text(stringResource(R.string.network_servers_discard_text)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.keepEditing()
                    onBack()
                }) { Text(stringResource(R.string.discard)) }
            },
            dismissButton = { TextButton(onClick = viewModel::keepEditing) { Text(stringResource(R.string.keep_editing)) } },
        )
    }
}

/** Shows or hides the public server addresses; a chevron points right when hidden, down when shown. */
@Composable
private fun AddressesToggle(shown: Boolean, onToggle: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .padding(top = 8.dp)
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onToggle)
            .padding(horizontal = 16.dp),
    ) {
        Text(
            stringResource(if (shown) R.string.network_servers_hide_addresses else R.string.network_servers_show_addresses),
            fontSize = 14.sp,
            lineHeight = 20.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        Icon(
            painterResource(R.drawable.ic_next),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp).rotate(if (shown) 90f else 0f),
        )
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

/**
 * Read-only server addresses: long-press selects them for the system's Copy, web addresses open in
 * the browser, and each has a Copy button. Android shows its own confirmation of a copy.
 */
@Composable
private fun ServerAddresses(label: Int, addresses: List<String>, note: Int? = null) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val linkStyle = TextLinkStyles(SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline))
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp)) {
        Text(stringResource(label), fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
        if (note != null) {
            Text(
                stringResource(note),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        addresses.forEach { address ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                SelectionContainer(Modifier.weight(1f)) {
                    Text(serverAddressText(address, linkStyle), fontSize = 14.sp, lineHeight = 20.sp)
                }
                IconButton(onClick = {
                    scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(address, address))) }
                }) {
                    Icon(painterResource(R.drawable.ic_copy), contentDescription = stringResource(R.string.network_servers_copy_address, address), modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

/** [address] with a link to its web page when it has one ([PublicServers.linkTarget]). */
internal fun serverAddressText(address: String, linkStyle: TextLinkStyles? = null): AnnotatedString = buildAnnotatedString {
    val target = PublicServers.linkTarget(address)
    if (target == null) append(address) else withLink(LinkAnnotation.Url(target, linkStyle)) { append(address) }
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
