package app.avoska.ui.files

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.avoska.R
import app.avoska.engine.EngineStatus
import app.avoska.engine.FileRef
import app.avoska.engine.NetworkLevel
import app.avoska.engine.NetworkWait
import app.avoska.engine.TransferClass
import app.avoska.engine.classOf
import app.avoska.ui.common.formatSize

/** The button of the sync bar, shown only when there is work. */
enum class BarAction { DOWNLOAD_NOW, SEND_NOW, TRY_AGAIN }

/** What a one-time permission is asked for. */
sealed interface OnceTarget {
    /** The bar's Download now or Send now: a Sync. */
    data object Sync : OnceTarget
    /** Pull to refresh while roaming: the list, and a Sync of the changes. */
    data object Refresh : OnceTarget
    /** Download now of a file or folder from its menu. */
    data class Download(val ref: FileRef) : OnceTarget
}

/**
 * The question before [target] runs once on a network its levels do not allow: [bytes] to fetch,
 * and [changes] to send with [sendBytes] of new files, over [network], for [classes]. The setting
 * stays as it is.
 */
data class OnceConfirm(
    val target: OnceTarget,
    val classes: Set<TransferClass>,
    val bytes: Long,
    val changes: Int,
    val network: NetworkLevel,
    val sendBytes: Long = 0,
)

/**
 * The permission the bar's Sync needs on this network: the waiting classes with the bytes and the
 * changes they hold back, a large file from the phone too. Null when the levels allow the work, or without a network.
 */
internal fun syncConfirm(status: EngineStatus): OnceConfirm? {
    val network = status.network ?: return null
    val waits = status.networkWaits.keys
    if (waits.isEmpty()) return null
    val changes = status.waitingChanges
    if (status.waitingBytes == 0L && changes == 0) return null
    return OnceConfirm(OnceTarget.Sync, waits, status.waitingBytes, changes, network, status.waitingSendBytes)
}

/** Pull to refresh asks only while roaming; elsewhere it allows the changes at once. */
internal fun refreshConfirm(status: EngineStatus): OnceConfirm? =
    if (status.changesWait != null && status.network == NetworkLevel.EVERYWHERE) {
        OnceConfirm(OnceTarget.Refresh, setOf(TransferClass.CHANGES), 0, 0, NetworkLevel.EVERYWHERE)
    } else null

/**
 * Download now of [ref] ([bytes], a folder's total) asks when its class waits on this network.
 * Download now itself ignores the levels, so the answer only confirms it.
 */
internal fun downloadConfirm(status: EngineStatus, ref: FileRef, bytes: Long, folder: Boolean, largeBytes: Long): OnceConfirm? {
    val network = status.network ?: return null
    val waits = status.networkWaits.keys
    val waiting = TransferClass.CHANGES in waits ||
        (TransferClass.LARGE in waits && (folder || classOf(bytes, largeBytes) == TransferClass.LARGE))
    return if (waiting) OnceConfirm(OnceTarget.Download(ref), waits, bytes, 0, network) else null
}

/**
 * The bar's button: Try again after a failure on a network the levels allow, Download now for
 * files, Send now for changes alone.
 */
internal fun barAction(status: EngineStatus): BarAction? {
    val downloads = status.hasPendingFiles
    val sends = status.queuedChanges > 0
    return when {
        !downloads && !sends -> null
        (status.failure != null || status.failedChanges > 0) && status.networkWaits.isEmpty() -> BarAction.TRY_AGAIN
        downloads -> BarAction.DOWNLOAD_NOW
        else -> BarAction.SEND_NOW
    }
}

/** The title of [OnceDialog] and the sizes it names, download before send. */
internal fun onceTitle(confirm: OnceConfirm): Pair<Int, List<Long>> {
    fun pick(roaming: Int, mobile: Int, internet: Int) = when (confirm.network) {
        NetworkLevel.EVERYWHERE -> roaming
        NetworkLevel.WIFI_MOBILE -> mobile
        else -> internet
    }
    return when {
        confirm.target == OnceTarget.Refresh -> R.string.once_refresh_roaming to emptyList()
        confirm.bytes > 0 && confirm.sendBytes > 0 ->
            pick(R.string.once_both_roaming, R.string.once_both_mobile, R.string.once_both_internet) to listOf(confirm.bytes, confirm.sendBytes)
        confirm.bytes > 0 ->
            pick(R.string.once_download_roaming, R.string.once_download_mobile, R.string.once_download_internet) to listOf(confirm.bytes)
        confirm.sendBytes > 0 ->
            pick(R.string.once_send_size_roaming, R.string.once_send_size_mobile, R.string.once_send_size_internet) to listOf(confirm.sendBytes)
        else -> pick(R.string.once_send_roaming, R.string.once_send_mobile, R.string.once_send_internet) to emptyList()
    }
}

/** "Download 3.5 GB over mobile data?" and its kin: runs once on the current network, the setting unchanged. */
@Composable
internal fun OnceDialog(confirm: OnceConfirm, onChangeSetting: () -> Unit, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val title = onceTitle(confirm).let { (res, sizes) -> stringResource(res, *sizes.map { formatSize(it) }.toTypedArray()) }
    val action = when {
        confirm.target == OnceTarget.Refresh -> R.string.once_refresh
        confirm.bytes > 0 && confirm.sendBytes > 0 -> R.string.once_sync
        confirm.bytes > 0 -> R.string.once_download
        else -> R.string.once_send
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(stringResource(R.string.once_text)) },
        // One row, Change setting apart at the start: the dialog's own button row wraps three.
        confirmButton = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onChangeSetting) { Text(stringResource(R.string.once_change_setting)) }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                TextButton(onClick = onConfirm) { Text(stringResource(action)) }
            }
        },
    )
}

/** The detail line while only large files wait for their network. */
@Composable
internal fun largeWaitText(wait: NetworkWait): String = stringResource(
    when (wait) {
        NetworkWait.WIFI -> R.string.large_wait_wifi
        NetworkWait.NOT_ROAMING -> R.string.large_wait_not_roaming
        NetworkWait.LOCAL -> R.string.large_wait_local
        NetworkWait.NO_NETWORK -> R.string.status_no_network
    },
)
