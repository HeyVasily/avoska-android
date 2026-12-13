package app.avoska.ui.pairing

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.avoska.R
import app.avoska.engine.FolderOffer
import app.avoska.engine.SyncEngine
import app.avoska.ui.files.offerItems
import app.avoska.ui.files.offerKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch

/**
 * Accepts or ignores the folder offers shown on a screen. Accept uses [SyncEngine.acceptFolder]:
 * a receive-only folder, created paused, with ignore `*`, then resumed.
 */
open class FolderOffersViewModel(private val engine: SyncEngine) : ViewModel() {
    val status = engine.status
    private val attempt = MutableStateFlow(OfferAcceptance())
    val acceptance = attempt.asStateFlow()
    private var acceptingOffer: FolderOffer? = null

    fun accept(offer: FolderOffer) {
        if (attempt.value.accepting || attempt.value.accepted != null) return
        val pending = OfferAcceptance(accepting = true)
        acceptingOffer = offer
        attempt.value = pending
        viewModelScope.launch {
            val accepted = engine.acceptFolder(offer)
            if (attempt.value !== pending) return@launch
            acceptingOffer = null
            attempt.value = if (accepted) OfferAcceptance(accepted = offer) else OfferAcceptance(failed = offer)
        }
    }

    fun ignore(offer: FolderOffer) {
        val current = acceptingOffer ?: attempt.value.failed
        if (current?.offerKey == offer.offerKey) {
            acceptingOffer = null
            attempt.value = OfferAcceptance()
        }
        engine.ignoreFolder(offer)
    }

    fun consumeAccepted() = attempt.getAndUpdate { it.copy(accepted = null) }.accepted

    fun finishRetry(offer: FolderOffer, retry: Boolean) {
        if (attempt.value.failed != offer) return
        attempt.value = OfferAcceptance()
        if (retry) accept(offer)
    }
}

/**
 * Flow 1: the folder offers of every configured computer as cards on Add a device and My device
 * ID during pairing ([visible]). An accepted offer is reported to [onAccepted] while the screen is
 * [active], also after the cards are hidden; an offer that needs a folder password goes to
 * [onFolderPassword].
 */
@Composable
internal fun FirstRunOffers(
    viewModel: FolderOffersViewModel,
    visible: Boolean,
    active: Boolean,
    onAccepted: (FolderOffer) -> Unit,
    onFolderPassword: (FolderOffer) -> Unit,
) {
    val status by viewModel.status.collectAsStateWithLifecycle()
    val acceptance by viewModel.acceptance.collectAsStateWithLifecycle()
    LaunchedEffect(acceptance.accepted, active) {
        if (active && acceptance.accepted != null) viewModel.consumeAccepted()?.let(onAccepted)
    }
    if (!visible) return
    acceptance.failed?.let { offer ->
        Hint(stringResource(R.string.folder_accept_failed, offer.label))
        TextButton(onClick = { viewModel.finishRetry(offer, retry = true) }) { Text(stringResource(R.string.retry)) }
    }
    if (acceptance.accepting) Hint(stringResource(R.string.folder_accepting))
    status.offerItems().forEach { item ->
        val offer = item.offer
        OfferCard(
            folder = offer.label,
            deviceName = item.deviceName,
            onAccept = when {
                offer.receiveEncrypted -> null
                item.needsPassword -> { { onFolderPassword(offer) } }
                else -> { { viewModel.accept(offer) } }
            },
            onIgnore = { viewModel.ignore(offer) },
            accepting = acceptance.accepting,
        )
    }
}
