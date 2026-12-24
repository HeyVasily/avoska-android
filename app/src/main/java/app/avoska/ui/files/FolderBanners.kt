package app.avoska.ui.files

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.avoska.R
import app.avoska.engine.FolderOffer
import app.avoska.ui.theme.LocalStatusColors
import app.avoska.engine.Connection
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.common.SettingsAction
import app.avoska.ui.common.FolderAge
import app.avoska.ui.common.folderAgeText
import app.avoska.ui.common.statusText
import app.avoska.ui.common.TextAndActions
import app.avoska.ui.settings.SettingsRow
import app.avoska.ui.settings.passwordProblem

/** The text size, as Android's font scale, from which the header of Files is laid out for large text. */
private const val LARGE_TEXT = 1.5f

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
    val status = connectionText(connection)
    val ageText = folderAgeText(age)
    val statusColor = if (connection is Connection.Online) LocalStatusColors.current.ok else MaterialTheme.colorScheme.onSurfaceVariant
    // Beside the buttons a large text has room for a few letters per line, and the header would fill
    // a small screen: the status then takes one line of its own, and its sheet says all of it.
    val largeText = LocalDensity.current.fontScale >= LARGE_TEXT
    Column {
        AppTopBar(
            title = title,
            onBack = onBack,
            subtitle = status.takeUnless { largeText },
            subtitleSuffix = ageText,
            onSubtitleClick = { showStatus = true },
            subtitleColor = statusColor,
            titleMaxLines = if (largeText) 2 else Int.MAX_VALUE,
            actions = {
                actions()
                SettingsAction(onOpenSettings)
            },
        )
        if (largeText) {
            Text(
                statusText(status, ageText),
                modifier = Modifier.fillMaxWidth().clickable { showStatus = true }.padding(horizontal = 16.dp),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = statusColor,
            )
        }
    }
    if (showStatus) {
        ModalBottomSheet(onDismissRequest = { showStatus = false }) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
                Text(
                    status,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                if (largeText) ageText?.let { Text(it, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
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

/** While [computers] of the setup are not ready; it opens Your computers. */
@Composable
internal fun FinishSetupBanner(computers: Int, onFinishSetup: () -> Unit) {
    if (computers > 0) Banner(pluralStringResource(R.plurals.setup_not_ready, computers, computers)) {
        TextButton(onClick = onFinishSetup) { Text(stringResource(R.string.finish_setup), fontSize = 15.sp) }
    }
}

@Composable
internal fun PendingFolderBanner(
    item: OfferItem,
    onAccept: (FolderOffer) -> Unit,
    onIgnore: (FolderOffer) -> Unit,
    onFolderPassword: (String, String, Boolean) -> Unit,
    /** False while another accept runs. */
    canAccept: Boolean = true,
) {
    val offer = item.offer
    Banner(
        text = stringResource(
            when {
                offer.receiveEncrypted -> R.string.offer_banner_untrusted_phone
                item.joins -> R.string.offer_banner_joins
                else -> R.string.offer_banner
            },
            item.deviceName, offer.label,
        ),
        actions = {
            TextButton(onClick = { onIgnore(offer) }) { Text(stringResource(R.string.ignore), fontSize = 15.sp) }
            if (!offer.receiveEncrypted) {
                TextButton(
                    onClick = {
                        if (item.needsPassword) onFolderPassword(offer.folderId, offer.deviceId, true)
                        else onAccept(offer)
                    },
                    enabled = canAccept || item.needsPassword,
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

/** The queue of changes could not be read: nothing is removed from the phone until it is reset. */
@Composable
internal fun ChangesUnreadableBanner(onReset: () -> Unit) {
    Banner(stringResource(R.string.changes_unreadable)) {
        TextButton(onClick = onReset) { Text(stringResource(R.string.reset_changes), fontSize = 15.sp) }
    }
}

/** The selection could not be read: the user chooses again and says when that is done. */
@Composable
internal fun SelectionLostBanner(onDone: () -> Unit) {
    Banner(stringResource(R.string.selection_lost)) {
        TextButton(onClick = onDone) { Text(stringResource(R.string.done), fontSize = 15.sp) }
    }
}
