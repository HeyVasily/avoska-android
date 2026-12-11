package app.avoska.ui.files

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.avoska.R
import app.avoska.engine.FolderOffer
import app.avoska.ui.theme.LocalStatusColors
import app.avoska.engine.Connection
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.settings.passwordProblem

@Composable
internal fun FilesTopBar(title: String, connection: Connection, onBack: (() -> Unit)?, onOpenSettings: () -> Unit) {
    AppTopBar(
        title = title,
        onBack = onBack,
        subtitle = connectionText(connection),
        subtitleColor = if (connection is Connection.Online) {
            LocalStatusColors.current.ok
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        actions = {
            IconButton(onClick = onOpenSettings) {
                Icon(
                    painterResource(R.drawable.ic_gear),
                    contentDescription = stringResource(R.string.settings),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        },
    )
}

@Composable
internal fun FolderBanners(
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
        OfferBanner(
            text = stringResource(
                R.string.password_banner,
                problem.deviceName,
                stringResource(checkNotNull(passwordProblem(problem.check))),
            ),
            actions = {
                // The problem is the device's, not necessarily this folder's: the screen lets the user pick.
                TextButton(onClick = { onFolderPassword("", problem.deviceId, false) }) {
                    Text(stringResource(R.string.password_banner_action), fontSize = 15.sp)
                }
            },
        )
    }
    offers.forEach { PendingFolderBanner(it, onAccept, onIgnore, onFolderPassword) }
}

@Composable
internal fun PendingFolderBanner(
    item: OfferItem,
    onAccept: (FolderOffer) -> Unit,
    onIgnore: (FolderOffer) -> Unit,
    onFolderPassword: (String, String, Boolean) -> Unit,
) {
    val offer = item.offer
    OfferBanner(
        text = if (offer.receiveEncrypted) {
            stringResource(R.string.offer_banner_untrusted_phone, item.deviceName, offer.label)
        } else {
            stringResource(R.string.offer_banner, item.deviceName, offer.label)
        },
        actions = {
            TextButton(onClick = { onIgnore(offer) }) { Text(stringResource(R.string.ignore), fontSize = 15.sp) }
            if (!offer.receiveEncrypted) {
                TextButton(
                    onClick = {
                        if (item.needsPassword) onFolderPassword(offer.folderId, offer.deviceId, true)
                        else onAccept(offer)
                    },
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
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp, end = 4.dp)) {
            Text(
                stringResource(text),
                modifier = Modifier.weight(1f).padding(vertical = 10.dp),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onTurnOff) { Text(stringResource(R.string.turn_off), fontSize = 15.sp) }
        }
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
private fun OfferBanner(text: String, actions: @Composable () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp, end = 4.dp)) {
            Text(
                text,
                modifier = Modifier.weight(1f).padding(vertical = 10.dp),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            actions()
        }
    }
}
