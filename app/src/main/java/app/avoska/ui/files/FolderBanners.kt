package app.avoska.ui.files

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.avoska.R
import app.avoska.engine.FolderOffer
import app.avoska.ui.common.AppIcon
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.common.SettingsAction
import app.avoska.ui.common.FolderAge
import app.avoska.ui.common.folderAgeText
import app.avoska.ui.common.isLargeText
import app.avoska.ui.common.TextAndActions
import app.avoska.ui.settings.passwordProblem

/** The title of a folder or of the app with the sync status and the list's [age] under it; a tap opens the status sheet. */
@Composable
internal fun FilesTopBar(
    title: String,
    details: SyncDetails,
    onBack: (() -> Unit)?,
    onOpenSettings: () -> Unit,
    onOpenStatus: () -> Unit,
    age: FolderAge? = null,
    /** Shown before Settings. */
    actions: @Composable () -> Unit = {},
) {
    val ageText = folderAgeText(age)
    // Beside the buttons a large text has room for a few letters per line, and the header would fill
    // a small screen: the status then takes one line of its own, and its sheet says how old the list is.
    val largeText = isLargeText()
    val openLabel = stringResource(R.string.status_open)
    Column {
        AppTopBar(
            title = title,
            onBack = onBack,
            subtitle = if (largeText) null else ({
                StatusLine(details)
                ageText?.let {
                    Text(
                        it, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 3, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }),
            onTitleClick = onOpenStatus.takeUnless { largeText },
            titleClickLabel = openLabel,
            titleOnOneLine = largeText,
            actions = {
                actions()
                SettingsAction(onOpenSettings)
            },
        )
        if (largeText) {
            StatusLine(
                details,
                Modifier.fillMaxWidth().clickable(onClickLabel = openLabel, role = Role.Button, onClick = onOpenStatus)
                    .heightIn(min = 48.dp).padding(start = 16.dp, end = 8.dp),
                chevronAtEnd = true,
            )
        }
    }
}

@Composable
private fun StatusLine(details: SyncDetails, modifier: Modifier = Modifier, chevronAtEnd: Boolean = false) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(
            statusLine(details),
            modifier = Modifier.weight(1f, fill = chevronAtEnd),
            fontSize = 13.sp,
            lineHeight = 18.sp,
            // Beside the back arrow and three buttons a narrow screen has room for one word per line.
            maxLines = if (chevronAtEnd) 1 else 3,
            overflow = TextOverflow.Ellipsis,
            color = statusColor(details.reason),
        )
        AppIcon(R.drawable.ic_next, Modifier.size(if (chevronAtEnd) 24.dp else 16.dp))
    }
}

@Composable
internal fun FolderBanners(
    folderId: String,
    offline: Boolean,
    offers: List<OfferItem>,
    problem: PasswordProblem?,
    onTurnOff: () -> Unit,
    onAccept: (FolderOffer) -> Unit,
    onIgnore: (FolderOffer) -> Unit,
    onFolderPassword: (String, String, Boolean) -> Unit,
) {
    if (offline) {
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
                modifier = Modifier.padding(end = 8.dp),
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
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            modifier = Modifier.padding(start = 16.dp, end = 4.dp),
            textPadding = 10.dp,
            textEnd = 12.dp,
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
